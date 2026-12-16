package app.voicepilot;

import android.content.Context;
import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.helpers.BetaMessageAccumulator;
import com.anthropic.models.beta.messages.BetaRawMessageStreamEvent;
import com.anthropic.core.JsonValue;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaBase64ImageSource;
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral;
import com.anthropic.models.beta.messages.BetaContentBlock;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaTool;
import com.anthropic.models.beta.messages.BetaToolResultBlockParam;
import com.anthropic.models.beta.messages.BetaToolUseBlock;
import com.anthropic.models.beta.messages.MessageCreateParams;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Carries out one spoken request: shows Claude the screen, runs the taps/typing it asks for,
 * shows it the result, and repeats until it is done. A new request cancels the one running.
 */
class Agent {
    /** Fast: Haiku answers in about a second. Smart: Sonnet, slower but better on tricky screens. */
    enum Mode {
        FAST("claude-haiku-5-5", "Fast"), SMART("claude-sonnet-5-5", "Smart");
        final String model, label;
        Mode(String model, String label) { this.model = model; this.label = label; }
    }

    private static final int MAX_STEPS = 40;
    private static final int HARD_AFTER_STEPS = 5;
    private static final java.util.concurrent.ScheduledExecutorService TICKER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private static final String ARTIST_MODEL = "claude-opus-5-5";

    private static boolean isDrawing(String request) {
        String r = request.toLowerCase();
        for (String w : new String[]{"draw", "sketch", "paint", "illustrat", "zeichne", "mal "}) if (r.contains(w)) return true;
        return false;
    }
    /** Marking up what is on screen (circle it, label it, annotate the photo): drawn over the screen, not in an editor app. */
    static boolean isAnnotating(String request) {
        return java.util.regex.Pattern.compile("annotat|mark (it|this|that|them)? ?up|markup|\\bcircle|highlight|\\blabel|point out|underline|"
                + "\\barrow|beschrift|markier|einkreis|kreis (es|das|ihn|sie) ein", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(request).find();
    }

    /** What Pilot did lately, so "what's up with you?" gets a real answer instead of a screen description. */
    private static final java.util.ArrayDeque<String> lately = new java.util.ArrayDeque<>();
    private static synchronized void note(String request, String outcome) {
        lately.addFirst("\"" + request + "\" → " + outcome);
        while (lately.size() > 3) lately.removeLast();
    }
    private static synchronized String lately() { return lately.isEmpty() ? "nothing yet" : String.join("; ", lately); }

    private static final int FEW_ELEMENTS = 8; // below this the text list can't describe the screen; send pixels

    private static volatile Agent current;
    private static final LinkedBlockingQueue<String> answers = new LinkedBlockingQueue<>();
    private static volatile boolean waitingForAnswer;
    private static final java.util.List<String> queued = new java.util.ArrayList<>(); // standing-job updates
    private static volatile String standingJob = "";
    private static AnthropicClient client;  // kept warm: reusing the connection saves a handshake per step
    private static String clientKey = "";

    private final Context ctx;
    private final String request;
    private volatile boolean cancelled;

    private Agent(Context ctx, String request) { this.ctx = ctx; this.request = request; }

    static boolean isRunning() { return current != null; }
    static boolean isWaitingForAnswer() { return waitingForAnswer; }
    static void answer(String said) { answers.offer(said); }
    static String standingJob() { return standingJob; }

    /** For standing-job updates: runs after the current task instead of replacing it. */
    static synchronized void enqueue(Context ctx, String request) {
        if (current == null) { start(ctx, request); return; }
        queued.add(request);
    }

    private static synchronized void startQueued(Context ctx) {
        if (queued.isEmpty() || current != null) return;
        String batch = String.join("\n", queued);
        queued.clear();
        start(ctx, batch);
    }

    static void start(Context ctx, String request) {
        stop();
        Agent agent = new Agent(ctx.getApplicationContext(), request);
        current = agent;
        new Thread(agent::run).start();
    }

    static void stop() {
        synchronized (Agent.class) { queued.clear(); }
        Agent a = current;
        if (a != null) a.cancelled = true;
        current = null;
        answers.offer(""); // wake a pending ask_user
    }

    // --- Settings, stored only on this phone ---

    private static android.content.SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    static String apiKey(Context ctx) { return prefs(ctx).getString("api_key", ""); }
    static void saveApiKey(Context ctx, String key) { prefs(ctx).edit().putString("api_key", key.trim()).apply(); }
    static boolean alwaysListening(Context ctx) { return prefs(ctx).getBoolean("always_listening", true); }
    static void setAlwaysListening(Context ctx, boolean on) { prefs(ctx).edit().putBoolean("always_listening", on).apply(); }
    static boolean speakReplies(Context ctx) { return prefs(ctx).getBoolean("speak_replies", true); }
    static void setSpeakReplies(Context ctx, boolean on) { prefs(ctx).edit().putBoolean("speak_replies", on).apply(); }

    private static volatile long lastWarm;

    /** A tiny request that opens (or keeps open) the encrypted connection, so the real one skips the handshake. */
    static void warmUp(Context ctx) {
        String key = apiKey(ctx);
        long now = System.currentTimeMillis();
        if (key.isEmpty() || now - lastWarm < 30_000) return;
        lastWarm = now;
        new Thread(() -> {
            try { client(key).models().list(); } catch (Exception ignored) {}
        }).start();
    }

    /** One short call to the fast model, no tools: for judging a batch of text (the feed reader). */
    static String quick(Context ctx, String system, String user) {
        BetaMessage m = client(apiKey(ctx)).beta().messages().create(MessageCreateParams.builder()
                .model(Mode.FAST.model).maxTokens(600L).system(system).addUserMessage(user)
                .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW).build()).build());
        StringBuilder text = new StringBuilder();
        for (BetaContentBlock b : m.content()) b.text().ifPresent(t -> text.append(t.text()));
        return text.toString().trim();
    }

    static synchronized AnthropicClient client(String key) {
        if (client == null || !clientKey.equals(key)) {
            client = AnthropicOkHttpClient.builder().apiKey(key).build();
            clientKey = key;
        }
        return client;
    }

    // --- The loop ---

    private void run() {
        PilotService pilot = PilotService.instance;
        if (pilot == null) return;
        try {
            if (replay(pilot)) return;
            boolean art = isDrawing(request); // pictures need a real artist; speed matters less there
            annotating = !art && isAnnotating(request); sent = null; struggling = false;
            // Every task starts on the fastest model; it steps up only when the task proves hard (see below).
            // Marking up a picture needs the stronger eye from the start: it has to place shapes on what it sees.
            String model = art ? ARTIST_MODEL : annotating ? Mode.SMART.model : Mode.FAST.model;
            currentModel = model;
            MessageCreateParams.Builder params = MessageCreateParams.builder()
                    .model(model)
                    .maxTokens(32000L)
                    .system(systemPrompt())
                    .outputConfig(BetaOutputConfig.builder()
                            .effort(art ? BetaOutputConfig.Effort.HIGH : BetaOutputConfig.Effort.LOW).build())
                    .cacheControl(BetaCacheControlEphemeral.builder().build());
            if (!model.equals(Mode.FAST.model)) {
                // Retry on another model if a safety check declines. (Haiku has no server-side fallback.)
                params.fallbacksDefault().addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01);
            }
            TOOLS.forEach(params::addTool);

            List<BetaContentBlockParam> first = new ArrayList<>();
            first.add(BetaContentBlockParam.ofText("Now: " + java.time.LocalDateTime.now().format(
                    java.time.format.DateTimeFormatter.ofPattern("EEEE yyyy-MM-dd HH:mm")) + ". Request: " + request + (annotating
                    ? "\n(This is a mark-up: draw it over the screen with the draw tool, shapes and short labels placed exactly on "
                    + "the things in the screenshot. Do not open an editing app. If the photo is not on screen yet, open it first. After drawing, call look once to check it sits right.)" : "")));
            first.addAll(screenBlocks(pilot, annotating));
            params.addMessage(BetaMessageParam.ofUserOfContentBlockParams(first));

            for (int step = 0; step < MAX_STEPS && !cancelled; step++) {
                pilot.setState(Overlay.State.THINKING);
                long t0 = System.currentTimeMillis();
                Map<String, String> ranEarly = new java.util.HashMap<>();
                Live live = new Live(pilot, art ? Language.current(ctx).drawing : Language.current(ctx).thinking, t0,
                        (id, name, in) -> {
                            if (name.equals("ask_user") || name.equals("wait")) return; // these block; run them after the reply
                            pilot.setState(Overlay.State.ACTING);
                            ranEarly.put(id, runTool(pilot, name, in));
                        });
                BetaMessageAccumulator whole = BetaMessageAccumulator.create();
                try (StreamResponse<BetaRawMessageStreamEvent> stream =
                             client(apiKey(ctx)).beta().messages().createStreaming(params.build())) {
                    stream.stream().forEach(event -> {
                        if (cancelled) throw new java.util.concurrent.CancellationException();
                        live.on(whole.accumulate(event));
                    });
                } finally {
                    live.close();
                }
                BetaMessage reply = whole.message();
                Trace.log("step " + (step + 1) + " " + model + ": " + (System.currentTimeMillis() - t0) + " ms, "
                        + reply.usage().outputTokens() + " tokens out");
                if (cancelled) return;
                params.addMessage(reply); // full content, thinking blocks included, unchanged

                BetaStopReason stop = reply.stopReason().orElse(BetaStopReason.END_TURN);
                if (stop.equals(BetaStopReason.REFUSAL)) { pilot.say("Claude declined that request."); return; }
                if (stop.equals(BetaStopReason.PAUSE_TURN)) continue;
                if (!stop.equals(BetaStopReason.TOOL_USE)) { remember(reply); sayFinalText(pilot, reply); return; }

                pilot.setState(Overlay.State.ACTING);
                List<BetaContentBlockParam> next = new ArrayList<>();
                boolean wantsPixels = false;
                for (BetaContentBlock block : reply.content()) {
                    if (cancelled) return;
                    if (block.toolUse().isEmpty()) continue;
                    BetaToolUseBlock use = block.toolUse().get();
                    if (use.name().equals("look")) wantsPixels = true;
                    String result = ranEarly.containsKey(use.id()) ? ranEarly.get(use.id())
                            : runTool(pilot, use.name(), use._input().convert(Map.class));
                    next.add(BetaContentBlockParam.ofToolResult(BetaToolResultBlockParam.builder()
                            .toolUseId(use.id()).content(result).build()));
                }
                if (next.isEmpty()) { remember(reply); sayFinalText(pilot, reply); return; }
                if (sent != null) { note(request, sent); pilot.say(sent); return; } // confirmed by the app itself: no extra check
                if (model.equals(Mode.FAST.model) && (struggling || step + 1 >= HARD_AFTER_STEPS)) {
                    model = Mode.SMART.model; // something failed, or it's taking long: bring in the stronger model
                    params.model(model).fallbacksDefault().addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01);
                    Trace.log("stepping up to " + model);
                }
                next.addAll(screenBlocks(pilot, wantsPixels)); // the fresh screen, after the tool results
                params.addMessage(BetaMessageParam.ofUserOfContentBlockParams(next));
            }
            if (!cancelled) pilot.say("I stopped after " + MAX_STEPS + " steps. Tell me how to continue.");
        } catch (Exception e) {
            Trace.log("error: " + e);
            note(request, "failed: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            if (!cancelled) pilot.say("Something went wrong (" + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()) + "). Say it again?");
        } finally {
            waitingForAnswer = false;
            if (current == this) { current = null; pilot.setState(Overlay.State.IDLE); }
            if (!cancelled) startQueued(ctx);
        }
    }

    /** The element list always; the screenshot only on request, at the start, or when the list says little. */
    private List<BetaContentBlockParam> screenBlocks(PilotService pilot, boolean pixels) throws Exception {
        Screen screen = pilot.capture(pixels);
        if (!pixels && screen.count < FEW_ELEMENTS) { screen = pilot.capture(true); pixels = true; }
        List<BetaContentBlockParam> blocks = new ArrayList<>();
        blocks.add(BetaContentBlockParam.ofText("Screen " + screen.width + "x" + screen.height
                + " px. Elements: #number [left,top,right,bottom]:\n" + screen.elements));
        if ((pixels || screen.count < FEW_ELEMENTS) && screen.hasPicture()) {
            blocks.add(BetaContentBlockParam.ofImage(BetaBase64ImageSource.builder()
                    .mediaType(BetaBase64ImageSource.MediaType.IMAGE_JPEG).data(screen.jpegBase64()).build()));
        }
        return blocks;
    }

    private static String firstSentence(String text) {
        String first = text.trim().split("(?<=[.!?])\\s+")[0];
        if (first.length() <= 90) return first;
        int cut = first.lastIndexOf(' ', 87);
        return first.substring(0, cut > 40 ? cut : 87) + "…";
    }

    private void sayFinalText(PilotService pilot, BetaMessage reply) {
        StringBuilder text = new StringBuilder();
        for (BetaContentBlock b : reply.content()) b.text().ifPresent(t -> text.append(t.text()));
        String answer = text.length() > 0 ? text.toString().trim() : "Done.";
        // A mark-up that drew nothing is not done, whatever the model says.
        if (annotating && !drew) answer = Language.current(ctx) == Language.GERMAN
                ? "Ich konnte es nicht markieren." : "I couldn't mark it up. Is the picture on screen?";
        note(request, answer);
        pilot.say(acted && !isQuestion(request) ? firstSentence(answer) : answer); // a job's receipt: one line
        // Talk when talked to (a question, a chat); a job just gets done, with the bubble as the receipt.
        if (!acted || isQuestion(request)) Mouth.speak(ctx, answer);
    }

    /**
     * Shows Claude's work as it happens: a clock until the first words arrive, then its narration word by word,
     * and drawings shape by shape while the SVG is still being written.
     */
    private static final class Live {
        private static final long DRAW_EVERY_MS = 200; // re-parsing the growing SVG more often is wasted work

        private final PilotService pilot;
        private final java.util.concurrent.ScheduledFuture<?> clock;
        interface Runner { void run(String id, String name, Map<String, Object> input); }

        private final Runner runner;
        private final StringBuilder words = new StringBuilder(), toolJson = new StringBuilder();
        private volatile boolean started;
        private String toolId, toolName; // the tool call being written right now, if any
        private long lastDraw;

        Live(PilotService pilot, String waiting, long t0, Runner runner) {
            this.pilot = pilot;
            this.runner = runner;
            clock = TICKER.scheduleAtFixedRate(() -> {
                if (!started) pilot.show(waiting + " " + (System.currentTimeMillis() - t0) / 1000 + " s");
            }, 1, 1, TimeUnit.SECONDS);
        }

        void on(BetaRawMessageStreamEvent event) {
            event.contentBlockStart().ifPresent(start -> {
                toolId = start.contentBlock().toolUse().map(BetaToolUseBlock::id).orElse(null);
                toolName = start.contentBlock().toolUse().map(BetaToolUseBlock::name).orElse(null);
                toolJson.setLength(0);
            });
            // A tool call is complete: do it now, while Claude is still writing the next one.
            event.contentBlockStop().ifPresent(stop -> {
                if (toolId == null) return;
                String id = toolId;
                toolId = null;
                started = true; // the tool shows its own bubbles ("Send it to Sam?"): the clock must not paint over them
                runner.run(id, toolName, Recipes.parse(toolJson.toString()));
            });
            event.contentBlockDelta().ifPresent(d -> {
                d.delta().text().ifPresent(t -> { started = true; words.append(t.text()); pilot.show(words.toString().trim()); });
                d.delta().inputJson().ifPresent(j -> {
                    toolJson.append(j.partialJson());
                    if (!"draw".equals(toolName)) return;
                    started = true;
                    long now = System.currentTimeMillis();
                    if (now - lastDraw < DRAW_EVERY_MS) return;
                    lastDraw = now;
                    String svg = partialString(toolJson, "svg");
                    if (svg != null) pilot.streamSvg(svg);
                });
            });
        }

        void close() { clock.cancel(false); }

        /** The value of "key" in a JSON object that is still arriving: decoded as far as it goes. */
        static String partialString(CharSequence json, String key) {
            String s = json.toString();
            int k = s.indexOf("\"" + key + "\"");
            if (k < 0) return null;
            int q = s.indexOf('"', s.indexOf(':', k) + 1);
            if (q < 0) return null;
            StringBuilder out = new StringBuilder();
            for (int i = q + 1; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '"') break;
                if (c != '\\') { out.append(c); continue; }
                if (i + 1 >= s.length()) break; // escape cut in half: wait for the rest
                char e = s.charAt(++i);
                switch (e) {
                    case 'n': out.append('\n'); break;
                    case 't': out.append('\t'); break;
                    case 'r': out.append('\r'); break;
                    case 'u':
                        if (i + 4 >= s.length()) return out.toString();
                        out.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16)); i += 4; break;
                    default: out.append(e); // \" \\ \/
                }
            }
            return out.toString();
        }
    }

    // --- Tools ---

    // --- Cache ---

    // Steps that depend on the moment (what's on screen, what the user says) are never replayed blindly.
    private static final java.util.Set<String> UNREPEATABLE =
            java.util.Set.of("look", "draw", "taps", "ask_user", "wait", "set_standing_job", "clear_standing_job", "swipe", "long_press",
                "add_event"); // "tomorrow at 1" replayed next week would land on the wrong day

    private final List<Map<String, Object>> recorded = new ArrayList<>();
    private String currentModel = Mode.FAST.model; // named in the system prompt, so "which model are you?" has an answer
    private boolean repeatable = true;
    private boolean struggling;

    /** Runs one tool, waits for the app to settle, and records it for the cache. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private String runTool(PilotService pilot, String name, Map in) {
        long t = System.currentTimeMillis();
        record(pilot, name, (Map<String, Object>) in);
        String result;
        try {
            result = execute(pilot, name, (Map<String, Object>) in);
            pilot.waitForScreenToSettle();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "Interrupted.";
        }
        String r = result.toLowerCase();
        if (r.contains("fail") || r.contains("could not") || r.contains("not found") || r.contains("no element")) {
            repeatable = false;
            struggling = true; // a real failure: bring in the stronger model (looking or waiting is not one)
        }
        Trace.log("  " + name + " + settle: " + (System.currentTimeMillis() - t) + " ms");
        return result;
    }

    private static final java.util.Set<String> NOT_ACTIONS = java.util.Set.of("look", "say", "ask_user", "wait");
    private boolean acted; // did this request change anything on the phone? Then it was a job, not a chat.
    private boolean annotating, drew;
    private String sent; // the app confirmed it (a message sent, an event added): done, nothing left to check

    private static final java.util.regex.Pattern READ_ME = java.util.regex.Pattern.compile(
        "(?i)\\b(read me|tell me about|keep scrolling|lies mir|vorlesen)\\b");
    private static final java.util.regex.Pattern SEARCH_URL = java.util.regex.Pattern.compile(
        "(?i)^(https?://[^/?#]+)/(?:search|explore|hashtag)\\b.*|^(https?://[^/?#]+)/?\\?.*\\bq=.*");

    /** "Open Reddit and read me anything about AI" wants the feed itself, read for AI, not a search for "AI" (which
     *  also shows fewer posts and, on Reddit, may be blocked). The prompt says so, but the fast model sometimes
     *  searches anyway: a search link on such a request goes to the site's front page instead. */
    /** The fast model sometimes runs the next screen header into the topic ("AIScreen 540x1200 px…"): cut it off. */
    static String cleanTopic(String topic) {
        return topic == null ? "" : topic.replaceFirst("(?s)\\s*(Screen \\d+x\\d+|Elements:|\\n).*$", "").trim();
    }

    private static final java.util.regex.Pattern PICK = java.util.regex.Pattern.compile("^\\s*(\\d+)\\s*[:.)\\-–]\\s*(.+?)\\s*$");

    /** The picker's lines "3: sentence" as post number → sentence. Anything else (its notes, NONE) is never spoken. */
    static Map<Integer, String> picks(String answer, int posts) {
        Map<Integer, String> out = new java.util.LinkedHashMap<>();
        for (String line : answer.split("\n")) {
            java.util.regex.Matcher m = PICK.matcher(line);
            if (!m.matches()) continue;
            int n = Integer.parseInt(m.group(1));
            String said = m.group(2).replaceAll("^[\"“]|[\"”]$", "");
            if (n >= 1 && n <= posts && !out.containsKey(n) && !said.toLowerCase(java.util.Locale.ROOT).matches(".*\\bnot about\\b.*"))
                out.put(n, said);
        }
        return out;
    }

    /** The same post seen again, maybe cut off at the top or bottom of the screen: most of its words match. */
    static boolean alreadyRead(List<String> read, String post) {
        java.util.Set<String> words = words(post);
        for (String r : read) {
            java.util.Set<String> other = words(r), both = new java.util.HashSet<>(words);
            both.retainAll(other);
            if (!words.isEmpty() && both.size() >= 0.6 * Math.min(words.size(), other.size())) return true;
        }
        return false;
    }

    private static java.util.Set<String> words(String s) {
        java.util.Set<String> w = new java.util.HashSet<>();
        for (String t : s.toLowerCase(java.util.Locale.ROOT).split("[^\\p{L}\\p{N}]+")) if (t.length() > 2) w.add(t);
        return w;
    }

    static String feedHome(String request, String url) {
        if (request == null || url == null || !READ_ME.matcher(request).find()) return url;
        if (request.toLowerCase(java.util.Locale.ROOT).matches(".*\\b(search|such)\\w*\\b.*")) return url; // a search was asked for
        java.util.regex.Matcher m = SEARCH_URL.matcher(url);
        if (!m.matches()) return url;
        return (m.group(1) != null ? m.group(1) : m.group(2)) + "/";
    }

    private static boolean isQuestion(String request) {
        String r = request.trim().toLowerCase();
        return r.endsWith("?") || r.matches("(what|who|why|how|when|where|which|whose|tell me|explain|"
                + "was|wer|warum|wie|wann|wo|welche|erklär)\\b.*"); // not "can you…": that's usually a job
    }

    private void record(PilotService pilot, String name, Map<String, Object> in) {
        if (!NOT_ACTIONS.contains(name)) acted = true;
        if (UNREPEATABLE.contains(name)) { repeatable = false; return; }
        Map<String, Object> step = new java.util.HashMap<>(in);
        step.put("tool", name);
        if (in.containsKey("element")) {
            Screen screen = pilot.lastScreen();
            String label = screen == null ? null : screen.label(num(in, "element"));
            if (label == null) { repeatable = false; return; } // an unnamed element can't be found again
            step.remove("element");
            step.put("label", label);
        }
        recorded.add(step);
    }

    private void remember(BetaMessage reply) {
        if (!repeatable || recorded.isEmpty() || cancelled) return;
        List<Map<String, Object>> steps = new ArrayList<>(recorded);
        StringBuilder text = new StringBuilder();
        for (BetaContentBlock b : reply.content()) b.text().ifPresent(t -> text.append(t.text()));
        steps.add(Map.of("tool", "done", "text", text.toString().trim()));
        Recipes.put(ctx, request, steps);
        Trace.log("cached: " + Recipes.key(request));
    }

    /** Does a cached request on the phone alone. False if there is none, or a step no longer fits the screen. */
    private boolean replay(PilotService pilot) throws Exception {
        List<Map<String, Object>> steps = Recipes.get(ctx, request);
        if (steps == null) return false;
        long t = System.currentTimeMillis();
        pilot.setState(Overlay.State.ACTING);
        for (Map<String, Object> saved : steps) {
            if (cancelled) return true;
            Map<String, Object> in = new java.util.HashMap<>(saved);
            String name = (String) in.remove("tool");
            if (name.equals("done")) {
                pilot.say(String.valueOf(in.getOrDefault("text", "Done."))); // a known job: silent
                Trace.log("replayed from cache in " + (System.currentTimeMillis() - t) + " ms");
                return true;
            }
            if (in.containsKey("label")) {
                int n = pilot.capture(false).find((String) in.remove("label"));
                if (n < 0) { Recipes.forget(ctx, request); Trace.log("cache miss, asking Claude"); return false; }
                in.put("element", n);
            }
            execute(pilot, name, in);
            pilot.waitForScreenToSettle();
        }
        return true;
    }

    // --- Tools ---

    private String execute(PilotService pilot, String name, Map<String, Object> in) throws InterruptedException {
        switch (name) {
            case "tap":
                pilot.show("Tapping");
                return in.containsKey("element") ? pilot.tapElement(num(in, "element")) : pilot.tap(px(in, "x"), px(in, "y"));
            case "long_press": pilot.show("Pressing"); return pilot.longPress(px(in, "x"), px(in, "y"));
            case "swipe":
                pilot.show("Scrolling");
                return pilot.swipe(px(in, "x1"), px(in, "y1"), px(in, "x2"), px(in, "y2"),
                        in.containsKey("duration_ms") ? num(in, "duration_ms") : 300);
            case "type_text": {
                pilot.show("Typing “" + str(in, "text") + "”");
                boolean replace = Boolean.TRUE.equals(in.get("replace")), submit = Boolean.TRUE.equals(in.get("submit"));
                if (in.containsKey("element")) return pilot.typeInto(num(in, "element"), str(in, "text"), replace, submit);
                String r = pilot.typeText(str(in, "text"), replace);
                return submit ? r + " " + pilot.pressKey("enter") : r;
            }
            case "press_key": return pilot.pressKey(str(in, "key"));
            case "taps": return taps(pilot, in);
            case "media": return pilot.media(str(in, "action"));
            case "brightness": return pilot.brightness(num(in, "percent"));
            case "move_cursor": return pilot.moveCursor(px(in, "x"), px(in, "y"));
            case "volume": return pilot.volume(num(in, "percent"));
            case "set_alarm": return pilot.alarm(num(in, "hour"), num(in, "minute"), in.containsKey("label") ? str(in, "label") : "");
            case "set_timer": return pilot.timer(num(in, "seconds"), in.containsKey("label") ? str(in, "label") : "");
            case "flashlight": return pilot.flashlight(Boolean.TRUE.equals(in.get("on")));
            case "open_app": pilot.show("Opening " + str(in, "name")); return pilot.openApp(str(in, "name"));
            case "open_url": {
                String url = feedHome(request, str(in, "url"));
                pilot.show("Opening " + url.replaceFirst("^https?://(www\\.)?", "").replaceFirst("/$", ""));
                return pilot.openUrl(url);
            }
            case "message": {
                pilot.show("Messaging " + str(in, "to"));
                String r = pilot.message(str(in, "to"), str(in, "text"), in.containsKey("app") ? str(in, "app") : "sms");
                if (!r.startsWith("Opened")) return r;
                pilot.waitForScreenToSettle();
                // Ask once and send ourselves: no model round trip between the user's "yes" and the message going out.
                boolean de = Language.current(ctx) == Language.GERMAN;
                String heard = askUser(pilot, de ? "An " + str(in, "to") + " senden?" : "Send it to " + str(in, "to") + "?");
                String said = heard.toLowerCase();
                if (said.matches("the user said: \\W*(yes|yeah|yep|yup|sure|ok|okay|send|send it|go|go ahead|do it|please|ja|jo|klar|senden|mach)\\b.*"))
                    if (pilot.tapSend()) { sent = (de ? "An " + str(in, "to") + " gesendet." : "Sent to " + str(in, "to") + "."); return sent; }
                    else return r + " The Send button was not found: tap it.";
                if (said.matches("the user said: \\W*(no|nope|don't|do not|stop|cancel|wait|nein|nicht|stopp)\\b.*"))
                    return "Not sent: the user said no. The chat stays open with the text typed.";
                return r + " Asked \"Send it?\"; " + heard + " Do what they want (e.g. change the text with type_text replace=true), then ask again.";
            }
            case "read_chat": pilot.show(Language.current(ctx) == Language.GERMAN ? "Lese den Chat mit " + str(in, "from")
                    : "Reading " + str(in, "from") + "'s messages");
                return pilot.readChat(str(in, "from"), in.containsKey("app") ? str(in, "app") : "sms");
            case "draw": pilot.show("Drawing"); {
                String r = draw(pilot, in);
                if (r.startsWith("Drawing failed")) return r;
                drew = true;
                // Pilot's screenshots leave out its own overlay, so a look would never show the drawing and invite a
                // pointless clear-and-redraw: the drawing reported "Drawn", it is on screen, the task is done.
                if (r.startsWith("Drawn")) sent = Language.current(ctx) == Language.GERMAN ? "Fertig." : "There you go.";
                return r;
            }
            case "add_event": pilot.show("Adding " + str(in, "title"));
            {
                String r = pilot.addEvent(str(in, "title"), str(in, "start"), in.containsKey("minutes") ? num(in, "minutes") : 60,
                        in.containsKey("where") ? str(in, "where") : "");
                if (r.startsWith("Added")) sent = r.substring(0, r.indexOf(" (")) + "."; // confirmed by the calendar itself
                return r;
            }
            case "navigate": {
                pilot.show("Directions to " + str(in, "place"));
                String r = pilot.navigate(str(in, "place"), Boolean.TRUE.equals(in.get("nearest")), in.containsKey("mode") ? str(in, "mode") : "");
                if (r.equals("Navigation started")) {
                    boolean de = Language.current(ctx) == Language.GERMAN;
                    sent = (de ? "Navigation zu " : "Navigating to ") + (Boolean.TRUE.equals(in.get("nearest")) ? (de ? "nächstgelegen: " : "the nearest ") : "")
                            + str(in, "place") + ".";
                }
                return r;
            }
            case "read_feed": {
                String topic = cleanTopic(str(in, "topic"));
                boolean de = Language.current(ctx) == Language.GERMAN;
                String lang = Language.current(ctx).label;
                List<String> read = new ArrayList<>(); // posts already read aloud: never again, even scrolled half off
                String started = pilot.startReading(batch -> {
                    List<String> posts = new ArrayList<>();
                    for (String p : batch) if (!alreadyRead(read, p)) posts.add(p);
                    if (posts.isEmpty()) return new ArrayList<>();
                    StringBuilder numbered = new StringBuilder();
                    for (int i = 0; i < posts.size(); i++) numbered.append(i + 1).append(". ").append(posts.get(i)).append("\n---\n");
                    String picked = quick(ctx, "You listen to a social feed for the user and pick out posts about: " + topic + ". "
                            + "For each numbered post below that is really about it, write one line: its number, a colon, and one short "
                            + "spoken sentence (under 25 words) saying what it says, like a friend reading it out, in " + lang + ". "
                            + "Example: \"3: Epic says AI will make games faster to build.\" Only those lines: no other words, nothing "
                            + "about the posts you skip. If none is about it, reply exactly NONE.", numbered.toString());
                    List<String> out = new ArrayList<>();
                    for (Map.Entry<Integer, String> e : picks(picked, posts.size()).entrySet()) {
                        String post = posts.get(e.getKey() - 1);
                        if (alreadyRead(read, post)) continue;
                        read.add(post);
                        out.add(e.getValue());
                    }
                    return out;
                });
                if (!started.equals("Reading.")) return started; // something in the way: the model clears it and calls again
                sent = de ? "Ich lese mit und sage dir alles über " + topic + ". Sag stopp." : "Reading along for anything about " + topic + ". Say stop.";
                return sent;
            }
            case "clear_drawing": pilot.clearDrawing(); return "Cleared.";
            case "look": return "Screenshot attached below.";
            case "say": pilot.show(str(in, "text")); return "Shown.";
            case "ask_user": return askUser(pilot, str(in, "question"));
            case "set_standing_job": standingJob = str(in, "job"); return "Standing job set. New relevant speech will reach you as updates.";
            case "clear_standing_job": standingJob = ""; return "Standing job cleared.";
            case "wait": Thread.sleep(Math.min(num(in, "seconds"), 10) * 1000L); return "Waited.";
            default: return "Unknown tool " + name;
        }
    }

    private String taps(PilotService pilot, Map<String, Object> in) {
        List<int[]> points = new ArrayList<>();
        for (Object o : (List<?>) in.get("taps")) {
            Map<?, ?> t = (Map<?, ?>) o;
            points.add(new int[]{Math.round(((Number) t.get("x")).intValue() / Screen.SCALE),
                    Math.round(((Number) t.get("y")).intValue() / Screen.SCALE), Boolean.TRUE.equals(t.get("double")) ? 1 : 0});
        }
        int gap = in.containsKey("gap_ms") ? Math.max(60, num(in, "gap_ms")) : 350;
        pilot.show("Playing " + points.size() + " moves");
        return pilot.taps(points, gap);
    }

    private String draw(PilotService pilot, Map<String, Object> in) {
        Screen last = pilot.lastScreen();
        if (last == null) return "No screen yet.";
        try {
            String r = pilot.drawSvg(str(in, "svg"), last.width, last.height);
            Trace.log("  drawing: " + r);
            return r;
        } catch (Exception e) {
            return "Drawing failed: " + e; // reported back so Claude can retry, rather than ending the task
        }
    }

    /** Shows the question; the next sentence anyone says is the answer (no wake word needed). */
    private String askUser(PilotService pilot, String question) throws InterruptedException {
        answers.clear();
        waitingForAnswer = true;
        pilot.setState(Overlay.State.LISTENING);
        pilot.show(question);
        if (Trace.toLogcat) android.util.Log.i("VoicePilot", "asking: " + question);
        Mouth.speak(ctx, question);
        String reply = answers.poll(25, TimeUnit.SECONDS); // not longer: meanwhile every sentence counts as the answer
        waitingForAnswer = false;
        pilot.setState(Overlay.State.ACTING);
        return reply == null || reply.isEmpty() ? "The user did not answer." : "The user said: " + reply;
    }

    private static int px(Map<String, Object> in, String key) { return Math.round(num(in, key) / Screen.SCALE); }
    private static int num(Map<String, Object> in, String key) { return ((Number) in.get(key)).intValue(); }
    private static String str(Map<String, Object> in, String key) { return String.valueOf(in.get(key)); }

    private String systemPrompt() {
        return "You are Pilot, a voice assistant app on the user's Android phone, powered by Anthropic's Claude "
            + "(this step runs on the model " + currentModel + "). You operate the phone for them: they speak a request, "
            + "you act with tools until it is done. If they just ask a question (about you, the screen, or anything), "
            + "answer it right away in one or two short sentences, with no tools unless the answer is on the screen. "
            + "Be fast: the user is watching and waiting.\n"
            + "- Questions about you (\"what's up with you?\", \"are you okay?\", \"what happened?\", \"why did you do that?\") are "
            + "about Pilot, not the screen: answer from what you did lately, honestly, in one or two sentences. Lately: " + lately() + "\n"
            + "- Never claim something happened that you did not see happen. After a change the user should see, check the "
            + "next screen (call look if it is visual) before saying it is done; if it did not work, say so plainly.\n"
            + "- To annotate, mark up, circle, label or point something out: draw over the screen with the draw tool, "
            + "shapes and short labels placed on the things you see in the screenshot. Never open an editor app for it.\n"
            + "- When a task is done, end with one short sentence on the result (under 12 words), e.g. \"Playing it now.\" "
            + "Never recount the steps you took, pop-ups you closed or what you checked: the user watched it happen.\n"
            + "- Narrate like a person working: before each set of tool calls write one short sentence (under 10 words) "
            + "on what you are doing now, e.g. \"Opening WhatsApp to find Anna.\" It appears live next to your cursor.\n"
            + "- The request comes from speech-to-text and is often wrong: misheard words, wrong names, words that only "
            + "sound alike (e.g. \"what's up\" for WhatsApp, \"you too\" for YouTube). Work out what they most likely "
            + "meant from the sound, the screen and the apps installed, and act on that best guess right away. "
            + "Never ask what they meant. Use ask_user only before sending, posting, paying or deleting something.\n"
            + "- Each turn you get a numbered list of on-screen elements. Prefer tap with element and type_text with element: "
            + "they are exact. Use x,y pixel coordinates only for things not in the list.\n"
            + "- When you know the next several steps, call several tools in one turn (e.g. type_text with submit, or "
            + "open_app then tap). They run in order.\n"
            + "- You get a screenshot only when the list is nearly empty, or after you call look. "
            + "Call look when you need to see pixels (images, games, maps, unclear layouts).\n"
            + "- Shortcuts first: brightness, media, volume, set_alarm, set_timer, flashlight and open_url links (calls, messages, "
            + "WhatsApp, maps, search) finish in one step. Only tap through screens when no shortcut fits.\n"
            + "- To text or WhatsApp someone, call message: it finds the contact, types the text, asks the user and sends. "
            + "Write the text as the user would, first person (\"I'm 10 minutes late\"), not about them.\n"
            + "- \"Keep scrolling and tell me about X\", \"read me anything about X\": open the feed (open_app or open_url), "
            + "then read_feed with the topic. Do not search; the feed itself is wanted.\n"
            + "- Directions, \"take me to\", \"navigate to\": navigate (one step). To just show places on a map: "
            + "open_url geo:0,0?q=<place>. Never tap around a map.\n"
            + "- Something someone wrote (\"the address in Anna's message\", \"what time did Sam say\"): read_chat, then act on it "
            + "at once (an address: navigate to it, with the city if the message implies it). Never open the messaging app by hand for this.\n"
            + "- Calendar: add_event (one step). Reminders at a time: set_alarm with a label; in N minutes: set_timer. "
            + "A bare hour means the next one coming (at 6 in the afternoon = 18:00).\n"
            + "- Prefer open_app and open_url over hunting for icons.\n"
            + "- The phone's language may differ from the user's: apps and buttons may be named in German (Gallery = Galerie, "
            + "Settings = Einstellungen, Camera = Kamera, Clock = Uhr, Files = Eigene Dateien). Match by meaning, not spelling.\n"
            + "- A short request naming an app or a thing to do is an order, not a question: do it. Never talk about pixels, "
            + "screen size, coordinates or element numbers; those are for you only.\n"
            + "- Games and puzzles: call look, read the board carefully (rules text, grid, colours), solve it fully in your "
            + "head, then play every move in one taps call. Look again to check, and keep going until the game is won. "
            + "If the user says faster, lower gap_ms each time (e.g. 350, 200, 120, 60). Watch for double-tap rules.\n"
            + "- Drawings: plan first, like an illustrator. Get the subject's real proportions and defining features "
            + "(e.g. a Porsche 911: low sloping fastback roof running into the tail, round headlights, wide rear wheel "
            + "arches, two wheels with tyres and multi-spoke rims). Build it in layers with fills and gradients: "
            + "shadow, body, windows, wheels, lights, details. Use most of the free screen. Then call look, compare "
            + "with what was asked, and fix or redraw (clear_drawing) until it is clearly right.\n"
            + "- The user may ask for an ongoing job (e.g. keep turning our talk into a diagram). Do the first part, then call "
            + "set_standing_job; later requests that start with new content are updates to that job. Standing job now: "
            + (standingJob.isEmpty() ? "none" : standingJob) + "\n"
            + "- Diagrams: use excalidraw.com in the browser. Its menu has \"Mermaid to Excalidraw\": type Mermaid code "
            + "into its text box and insert. To update a diagram, select all, delete, and insert the full new version.\n"
            + "- When finished, reply with one short sentence saying what you did. Speak " + Language.current(ctx).label + ".";
    }

    private static final Map<String, Object> INT = Map.of("type", "integer");
    private static final Map<String, Object> STR = Map.of("type", "string");
    private static final Map<String, Object> BOOL = Map.of("type", "boolean");

    private static final List<BetaTool> TOOLS = List.of(
        tool("tap", "Tap an element by its #number, or a point by x,y.", Map.of("element", INT, "x", INT, "y", INT)),
        tool("long_press", "Press and hold a point.", Map.of("x", INT, "y", INT), "x", "y"),
        tool("swipe", "Swipe between two points, e.g. to scroll (swipe up to scroll down).",
            Map.of("x1", INT, "y1", INT, "x2", INT, "y2", INT, "duration_ms", INT), "x1", "y1", "x2", "y2"),
        tool("type_text", "Type text. With element, types straight into that text box; without, into the focused one. "
            + "replace=true clears it first; submit=true presses enter after.",
            Map.of("text", STR, "element", INT, "replace", BOOL, "submit", BOOL), "text"),
        tool("press_key", "Press a system key.",
            Map.of("key", Map.of("type", "string", "enum", List.of("back", "home", "recents", "notifications", "enter"))), "key"),
        tool("open_app", "Open an installed app by its name.", Map.of("name", STR), "name"),
        tool("navigate", "Start turn-by-turn directions in Google Maps in one step. nearest=true for the closest match "
            + "(\"nearest pharmacy\", \"a supermarket\"); false for a named place or address. mode: drive (default), walk, bike.",
            Map.of("place", STR, "nearest", BOOL, "mode", Map.of("type", "string", "enum", List.of("drive", "walk", "bike"))), "place"),
        tool("read_feed", "Keep scrolling the feed that is on screen (X, Reddit, news, LinkedIn…) and read aloud every post about "
            + "topic, until the user says stop. Open the feed first; then call this once and finish.",
            Map.of("topic", STR), "topic"),
        tool("add_event", "Add an event to the phone's calendar in one step (no app). start: local time like 2026-12-17T15:00; "
            + "minutes: length (default 60); where: optional place.",
            Map.of("title", STR, "start", STR, "minutes", INT, "where", STR), "title", "start"),
        tool("message", "Open the chat with a contact (their name as spoken, or a number) with the text already typed in. "
            + "Then it asks the user \"Send it?\" itself and sends on yes. app: sms (default) or whatsapp.",
            Map.of("to", STR, "text", STR, "app", Map.of("type", "string", "enum", List.of("sms", "whatsapp"))), "to", "text"),
        tool("read_chat", "Open the chat with a contact and read its messages, in one step (no look needed). For anything "
            + "about what someone wrote: an address to go to, a time to put in the calendar, a question to answer. app: sms (default) or whatsapp.",
            Map.of("from", STR, "app", Map.of("type", "string", "enum", List.of("sms", "whatsapp"))), "from"),
        tool("open_url", "Open a link. Besides web pages: tel:<number> (dialer), sms:<number>?body=<text>, "
            + "mailto:<address>?subject=..&body=.., geo:0,0?q=<place> (maps), google.navigation:q=<place> (start navigation), "
            + "https://wa.me/<number with country code>?text=<text> (WhatsApp chat with the message typed in), "
            + "https://www.youtube.com/results?search_query=<q>, https://open.spotify.com/search/<q>. URL-encode the text.",
            Map.of("url", STR), "url"),
        tool("taps", "Tap many points in one go, fast: single or double taps, in order. For games, puzzles, keypads. "
            + "gap_ms is the time per tap (default 350; 120 is very fast, 60 is the limit).",
            Map.of("taps", Map.of("type", "array", "items", Map.of("type", "object",
                    "properties", Map.of("x", INT, "y", INT, "double", BOOL), "required", List.of("x", "y"))),
                "gap_ms", INT), "taps"),
        tool("media", "Control whatever music or video is playing, instantly.",
            Map.of("action", Map.of("type", "string", "enum", List.of("play_pause", "play", "pause", "next", "previous", "stop"))), "action"),
        tool("move_cursor", "Move your own glowing cursor (with its text bubble) to x,y and leave it there. "
            + "Use when the user asks to move your icon, cursor or yourself, e.g. to the top of the screen.",
            Map.of("x", INT, "y", INT), "x", "y"),
        tool("brightness", "Set the screen brightness, 0-100, instantly.", Map.of("percent", INT), "percent"),
        tool("volume", "Set the media volume, 0-100.", Map.of("percent", INT), "percent"),
        tool("set_alarm", "Set an alarm (24h clock).", Map.of("hour", INT, "minute", INT, "label", STR), "hour", "minute"),
        tool("set_timer", "Start a countdown timer.", Map.of("seconds", INT, "label", STR), "seconds"),
        tool("flashlight", "Turn the flashlight on or off.", Map.of("on", BOOL), "on"),
        tool("look", "Get a screenshot of the screen after this turn.", Map.of()),
        tool("draw", "Draw on top of the screen. Give a complete <svg> element whose coordinates are screenshot pixels "
            + "(no viewBox needed). Use filled shapes, <circle>/<ellipse>, gradients and layers like an illustrator; "
            + "it is traced live in front of the user, in document order. Several calls add to the same picture.",
            Map.of("svg", STR), "svg"),
        tool("clear_drawing", "Remove everything you drew.", Map.of()),
        tool("say", "Show the user a short progress note.", Map.of("text", STR), "text"),
        tool("ask_user", "Ask the user a question, or ask them to do a step themselves, and wait for their spoken reply.",
            Map.of("question", STR), "question"),
        tool("wait", "Wait for something to load.", Map.of("seconds", INT), "seconds"),
        tool("set_standing_job", "Keep doing something as people keep talking, e.g. \"turn our discussion into a diagram in "
            + "Excalidraw\". From then on, relevant new sentences come to you as requests to update the job.",
            Map.of("job", STR), "job"),
        tool("clear_standing_job", "Stop the standing job.", Map.of()));

    private static BetaTool tool(String name, String description, Map<String, ?> props, String... required) {
        BetaTool.InputSchema.Properties.Builder p = BetaTool.InputSchema.Properties.builder();
        props.forEach((k, v) -> p.putAdditionalProperty(k, JsonValue.from(v)));
        return BetaTool.builder().name(name).description(description)
                .inputSchema(BetaTool.InputSchema.builder().properties(p.build()).required(List.of(required)).build())
                .build();
    }
}
