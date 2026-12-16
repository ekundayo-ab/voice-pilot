package app.voicepilot;

import android.content.Context;
import com.anthropic.models.beta.messages.BetaContentBlock;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.MessageCreateParams;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Decides, sentence by sentence, whether people are talking TO Pilot or just near it.
 * "Pilot, ..." always counts. Otherwise (in always-listening mode) a quick Claude Haiku call reads the recent
 * conversation and answers IGNORE, STOP, DO (a new request) or UPDATE (feeds the standing job, e.g. a live diagram).
 */
class Attention {
    private static final java.util.regex.Pattern WAKE = java.util.regex.Pattern.compile(
            "\\b(pilot|pilots|pilate|pilates|pylot|pilo|piloot|pi lot)\\b", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern MISHEARD_NAME = java.util.regex.Pattern.compile(
            "(thailand|pirate|pilar|piloto|pilotes|highlight|violet|pile it|pie lot|by lot|hi lot|pallet|palette|pilau)[,.!]?\\s+",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final int CONTEXT_LINES = 12;
    private static final java.util.regex.Pattern COMMAND = java.util.regex.Pattern.compile(
            "(please |bitte |can you |kannst du )?((what|who|which|how)('s| is| are| do| did| does)? (you|your)|"
            + "(was|wer|wie) (bist|ist dein|ist deine|kannst) |open|close|call|text|send|message|play|pause|stop|skip|next|set|turn|"
            + "switch|show|go to|go home|go back|find|search|navigate|take|draw|write|type|scroll|tap|click|read|reply|start|move|"
            + "reduce|increase|lower|raise|dim|keep|make|mute|unmute|resume|louder|quieter|brighter|darker|"
            + "öffne|schließ|ruf|schick|spiel|pausier|stopp|zeig|such|mach|schreib|zeichne|geh|starte)\\b",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    private final Context ctx;
    private final ExecutorService ordered = Executors.newSingleThreadExecutor(); // keeps sentences in order
    private final Deque<String> recent = new ArrayDeque<>();

    Attention(Context ctx) { this.ctx = ctx.getApplicationContext(); }

    /** "Stop" is handled at once, never queued behind other sentences or sent to Claude. */
    private static final java.util.regex.Pattern STOP = java.util.regex.Pattern.compile(
            "(?:pilot,? )?(stop|stopp|stop it|stop that|stop now|stop stop|halt|enough|that's enough|cancel|abbrechen|aufhören|hör auf)",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    // "Shut up", "I'm not talking to you": hush at once, and only answer to "Pilot" for a while.
    private static final java.util.regex.Pattern BACK_OFF = java.util.regex.Pattern.compile(
            "shut up|be quiet|quiet,? pilot|not talking to you|leave me alone|go away|sei (doch )?still|halt die klappe|ruhe,? pilot|(ich rede|ich spreche) nicht mit dir",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final long BACK_OFF_MS = 3 * 60_000;
    private volatile long nameOnlyUntil;

    // "Okay, stop.", "stop, stop, stop", "stop scrolling", "pause the video", or a "pause" at the end of a long line
    // that a video's dialogue ran into ("…valley pores": speech-to-text's usual "pause"): what you say last is what counts.
    // Never "don't stop" or "can't stop".
    private static final java.util.regex.Pattern STOP_LAST = java.util.regex.Pattern.compile(
            "(?:^|\\s)(?<!(?:don't|dont|never|can't|cant|won't|not|nicht) )(stop|stopp|pause|paws|pores|halt|cancel|abbrechen|aufhören)"
            + "(?: (?:it|that|now|please|scrolling|the video|the music|bitte|jetzt|stop|pause))*$");
    private static final java.util.regex.Pattern STOP_FIRST = java.util.regex.Pattern.compile(
            "^(?:(?:ok|okay|hey|pilot|please|no|wait|bitte|nein)\\s)*(stop|stopp|pause|halt|hör auf)"
            + "(?: (?:it|that|now|please|pilot|scrolling|everything|the video|the music|right now|bitte|jetzt|stop|pause))*$");

    /** A stop or pause, however it is worded around it. */
    static boolean isStop(String sentence) {
        String s = sentence.toLowerCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}' ]+", " ").replaceAll("\\s+", " ").trim();
        return !s.isEmpty() && (STOP.matcher(s).matches() || STOP_LAST.matcher(s).find() || STOP_FIRST.matcher(s).matches());
    }

    /** Must be obeyed at once, even mid-speech: stop, or back off. */
    static boolean urgent(String sentence) {
        return isStop(sentence) || BACK_OFF.matcher(sentence).find();
    }

    private volatile long stoppedAt;

    /**
     * The words so far, while you are still talking (or a video talks over you): a stop at the end is obeyed now,
     * not when the sentence ends. Only while something is moving, so a sentence that merely starts with "stop" is safe.
     */
    void hearPartial(String words) {
        duckOnName(words);
        if (!isStop(words) || System.currentTimeMillis() - stoppedAt < 3000) return;
        PilotService p = PilotService.instance;
        boolean moving = Agent.isRunning() || (p != null && p.isAutoScrolling())
                || ctx.getSystemService(android.media.AudioManager.class).isMusicActive() || Mouth.busy();
        if (moving) { Trace.log("stop heard mid-sentence: " + words); stopEverything(); }
    }

    // While a video talks, "Pilot" turns it down at once (as any phone assistant does), so what you say next is heard
    // over it instead of being lost in its dialogue. The volume comes back once the sentence is handled, or after 8 s.
    private static final long DUCK_MS = 8000;
    private final android.os.Handler later = new android.os.Handler(android.os.Looper.getMainLooper());
    private int duckedFrom = -1, duckedTo = -1;

    private synchronized void duckOnName(String words) {
        if (duckedFrom >= 0 || !WAKE.matcher(words).find()) return;
        android.media.AudioManager audio = ctx.getSystemService(android.media.AudioManager.class);
        if (!audio.isMusicActive()) return;
        int volume = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
        duckedFrom = volume;
        duckedTo = Math.max(1, volume / 4);
        audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, duckedTo, 0);
        PilotService p = PilotService.instance;
        if (p != null) later.post(() -> p.show("Listening…"));
        later.postDelayed(this::unduck, DUCK_MS);
        Trace.log("heard my name over the media: turned it down " + volume + " → " + duckedTo);
    }

    private synchronized void unduck() {
        if (duckedFrom < 0) return;
        android.media.AudioManager audio = ctx.getSystemService(android.media.AudioManager.class);
        // Only if nobody changed it meanwhile ("louder" during the dip is the user's choice).
        if (audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) == duckedTo)
            audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, duckedFrom, 0);
        duckedFrom = duckedTo = -1;
        later.removeCallbacksAndMessages(null);
    }

    void hear(String sentence) {
        later.postDelayed(this::unduck, 400); // the sentence is in: back up (after an instant "pause" has landed)
        if (isStop(sentence)) { if (System.currentTimeMillis() - stoppedAt > 3000) stopEverything(); return; }
        if (BACK_OFF.matcher(sentence).find()) {
            Mouth.hush();
            if (Agent.isRunning()) Agent.stop();
            nameOnlyUntil = System.currentTimeMillis() + BACK_OFF_MS;
            PilotService p = PilotService.instance;
            if (p != null) p.say("Okay, I'll stay out of it. Say \"Pilot\" when you need me.", 2500);
            Trace.log("told to back off: only answering to \"Pilot\" for 3 minutes");
            return;
        }
        if (ordered.isShutdown()) return; // a stopped listener's last words: drop them, don't crash
        ordered.execute(() -> decide(sentence));
    }

    /** Stops whatever is moving: Claude's task, auto-scrolling, Pilot's voice; if nothing is, the music or video. */
    private void stopEverything() {
        stoppedAt = System.currentTimeMillis();
        Mouth.hush();
        PilotService p = PilotService.instance;
        boolean busy = Agent.isRunning() || (p != null && p.isAutoScrolling());
        if (p != null) p.stopAutoScroll();
        if (busy) { Agent.stop(); say(Language.current(ctx).stopped); }
        else if (p != null && ctx.getSystemService(android.media.AudioManager.class).isMusicActive()) p.say(p.media("pause"), 1500);
        Trace.log("stop, instantly");
    }

    void shutdown() { ordered.shutdownNow(); }

    private void decide(String sentence) {
        remember(sentence);
        if (Agent.isWaitingForAnswer()) { Agent.answer(sentence); return; }

        PilotService screen = PilotService.instance;
        if (screen != null && screen.dictatedOnScreen(sentence)) { Trace.log("you were dictating to another app: ignored"); return; }

        // Speech-to-text often turns a first "Pilot" into a near-sound ("Thailand open YouTube"):
        // a known mishearing right before a command is the name.
        java.util.regex.Matcher heardAs = MISHEARD_NAME.matcher(sentence.trim());
        if (heardAs.lookingAt() && COMMAND.matcher(sentence.trim().substring(heardAs.end())).lookingAt())
            sentence = "Pilot, " + sentence.trim().substring(heardAs.end());

        java.util.regex.Matcher m = WAKE.matcher(sentence);
        int at = m.find() ? m.start() : -1;
        if (at >= 0) {
            String request = sentence.substring(m.end()).replaceFirst("^[\\s,.!?]+", "").trim();
            String words = request.toLowerCase().replaceAll("[^a-zäöüß ]", "").trim();
            if (words.equals("stop") || words.equals("stopp")) { stopEverything(); return; }
            // Over a video, its dialogue runs on after the command: "pilot pause and the water always…".
            if (ctx.getSystemService(android.media.AudioManager.class).isMusicActive()
                    && words.matches("(?:okay |ok |please )?(stop|stopp|pause|paws|pores)(?: .*)?")) { stopEverything(); return; }
            if (!request.isEmpty()) act(request, false);
            return;
        }
        if (!Agent.alwaysListening(ctx) || Agent.apiKey(ctx).isEmpty()) return;
        if (System.currentTimeMillis() < nameOnlyUntil) { Trace.log("backed off, not addressed: ignored"); return; }
        boolean mediaPlaying = ctx.getSystemService(android.media.AudioManager.class).isMusicActive();
        // A plain command ("open WhatsApp") needs no second opinion: saves a whole round trip.
        // Not while media plays, where a lyric can sound like a command.
        if (!mediaPlaying && COMMAND.matcher(sentence.trim()).lookingAt()) { Trace.log("command, acting at once"); act(sentence, false); return; }

        long t0 = System.currentTimeMillis();
        String verdict = ask(mediaPlaying);
        Trace.log("attention " + (System.currentTimeMillis() - t0) + " ms: " + verdict);
        if (verdict.startsWith("STOP")) stopEverything();
        else if (verdict.startsWith("DO:")) act(verdict.substring(3).trim(), false);
        else if (verdict.startsWith("UPDATE:")) act(verdict.substring(7).trim(), true);
    }

    private void act(String request, boolean jobUpdate) {
        if (PilotService.instance != null) PilotService.instance.acknowledge(request);
        if (!jobUpdate && Instant.run(request)) return; // done on the phone in milliseconds, no Claude (or key) needed
        if (Agent.apiKey(ctx).isEmpty()) { say(Language.current(ctx).noKey); return; }
        if (jobUpdate) Agent.enqueue(ctx, request); // don't interrupt the job's previous update
        else Agent.start(ctx, request);
    }

    private void stop() {
        Mouth.hush();
        if (!Agent.isRunning()) return;
        Agent.stop();
        say(Language.current(ctx).stopped);
    }

    private void say(String text) { if (PilotService.instance != null) PilotService.instance.say(text); }

    private void remember(String sentence) {
        recent.addLast(sentence);
        while (recent.size() > CONTEXT_LINES) recent.removeFirst();
    }

    /** One fast Haiku call. Any failure means IGNORE: better to miss a line than act on a wrong one. */
    private String ask(boolean mediaPlaying) {
        StringBuilder transcript = new StringBuilder();
        int i = 0;
        for (String line : recent) transcript.append(++i == recent.size() ? "LATEST: " : "- ").append(line).append('\n');
        String job = Agent.standingJob();
        try {
            BetaMessage reply = Agent.client(Agent.apiKey(ctx)).beta().messages().create(MessageCreateParams.builder()
                    .model(Agent.Mode.FAST.model)
                    .maxTokens(1024L)
                    .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW).build())
                    .system("You are the attention filter of Pilot, a voice assistant that operates the user's phone. "
                        + "The phone hears everything said nearby, transcribed by speech-to-text (expect errors). "
                        + "Decide about the LATEST line only, using the earlier lines as context.\n"
                        + "Reply with exactly one line:\n"
                        + "IGNORE - people talking to each other, thinking aloud, TV, song lyrics.\n"
                        + "STOP - they want Pilot to stop or cancel what it is doing.\n"
                        + "DO: <request> - the line asks the assistant to do something, or asks it a question (about itself, "
                        + "the screen, or anything at all), even without its name. "
                        + "Write the request so it stands alone, resolving words like \"that\" from context. The transcript is often misheard: fix it to the closest thing a person would ask a phone (\"what's up\" means WhatsApp). Never add things they did not ask for; a stray word at the start is usually a misheard \"Pilot\": drop it.\n"
                        + (job.isEmpty() ? "" : "UPDATE: <what to add> - the line carries content for the standing job below; "
                            + "say what to add or change.\nStanding job: " + job + "\n")
                        + (mediaPlaying ? "Music or a video is playing on the phone right now, so some lines are lyrics or "
                            + "dialogue from it: IGNORE those. Lines about the media itself (stop, pause, skip, louder) are DO. "
                            + "Speech-to-text runs the video's voices and the user's into one line: if the line ENDS with a "
                            + "command to the phone, or a mishearing of one (\"pores\", \"paws\" = pause; \"next\", \"louder\", "
                            + "\"go back\"), answer DO with just that command.\n" : "")
                        + "If the LATEST line is a command or question a phone assistant could act on (open, call, send, write, draw, find, play, set, show, what/how/where...), answer DO, even when unsure. IGNORE only clear chatter.")
                    .addUserMessage(transcript.toString())
                    .build());
            StringBuilder text = new StringBuilder();
            for (BetaContentBlock b : reply.content()) b.text().ifPresent(t -> text.append(t.text()));
            return text.toString().trim();
        } catch (Exception e) {
            Trace.log("attention error: " + e);
            say("Claude error: " + e.getMessage());
            return "IGNORE";
        }
    }
}
