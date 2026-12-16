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

    /** Must be obeyed at once, even mid-speech: stop, or back off. */
    static boolean urgent(String sentence) {
        return STOP.matcher(sentence.trim().replaceAll("[.!?,]+$", "")).matches() || BACK_OFF.matcher(sentence).find();
    }

    void hear(String sentence) {
        if (STOP.matcher(sentence.trim().replaceAll("[.!?,]+$", "")).matches()) { stopEverything(); return; }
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
                            + "dialogue from it: IGNORE those. Lines about the media itself (stop, pause, skip, louder) are DO.\n" : "")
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
