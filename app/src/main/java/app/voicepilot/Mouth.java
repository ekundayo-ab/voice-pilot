package app.voicepilot;

import android.content.Context;
import android.media.AudioAttributes;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import java.util.Locale;

/**
 * Pilot's spoken replies, with the phone's built-in voice (free, offline). While it talks, and for a moment
 * after, the ears ignore what they hear, so Pilot never answers its own voice. But the moment you start talking
 * over it, it stops (barge-in): it learns how loud its own voice comes back through the mic, and a voice clearly
 * louder than that, for a sixth of a second, is you. Like a person, it finishes the word it is on, then pauses;
 * if all you said was "yeah" or "mm-hm", it picks up where it left off.
 */
final class Mouth {
    private static final long ECHO_MS = 600; // the room still rings briefly after the last word

    private static TextToSpeech tts;
    private static volatile boolean talking;
    private static final java.util.concurrent.atomic.AtomicInteger pending = new java.util.concurrent.atomic.AtomicInteger();
    private static volatile boolean audible; // sound is actually coming out (not just queued)
    private static volatile long quietSince;
    private static volatile long talkingUntil; // a hard limit: a voice engine that never reports back can't mute Pilot

    private static Context appCtx;

    /** Switch to the online twin of the current offline voice; false if there is none or it's already online. */
    private static boolean useOnlineTwin() {
        android.speech.tts.Voice v = tts.getVoice();
        if (v == null || !v.getName().endsWith("-local") || tts.getVoices() == null) return false;
        for (android.speech.tts.Voice o : tts.getVoices())
            if (o.getName().equals(v.getName().replace("-local", "-network"))) {
                tts.setVoice(o);
                Trace.log("voice: offline voice failed, using " + o.getName());
                return true;
            }
        return false;
    }

    static void start(Context ctx) {
        if (tts != null) return;
        appCtx = ctx.getApplicationContext();
        Locale locale = Language.current(ctx) == Language.GERMAN ? Locale.GERMANY : Locale.US;
        tts = new TextToSpeech(ctx.getApplicationContext(), status -> {
            if (status != TextToSpeech.SUCCESS) return;
            tts.setLanguage(locale);
            pickNaturalVoice(locale);
            tts.setSpeechRate(1.0f); // natural pace; faster sounds robotic
            tts.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { talking = true; audible = true; }
                @Override public void onDone(String id) {
                    if (pending.decrementAndGet() > 0) return; // more queued: still talking
                    talking = false; audible = false; quietSince = System.currentTimeMillis();
                }
                @Override public void onError(String id) { onDone(id); }
                @Override public void onError(String id, int code) {
                    String text = speaking;
                    onDone(id);
                    // The offline voice can be listed but missing its data (a fresh phone): the same speaker online, once.
                    if (useOnlineTwin()) main.post(() -> speak(appCtx, text));
                }
                // Each word as it starts. When interrupted, stop here: the previous word has just been finished.
                @Override public void onRangeStart(String id, int start, int end, int frame) {
                    wordStart = start;
                    if (yielding) pauseAfterWord();
                }
            });
        }, "com.google.android.tts");
    }

    /**
     * The phone ships several voices; the default is often the flattest. Take the most natural one for
     * the language that runs on the phone itself (no network wait), preferring the right country.
     */
    private static void pickNaturalVoice(Locale locale) {
        android.speech.tts.Voice best = null;
        int bestScore = -1;
        java.util.Set<android.speech.tts.Voice> voices = tts.getVoices();
        if (voices == null) return;
        for (android.speech.tts.Voice v : voices) {
            if (!v.getLocale().getLanguage().equals(locale.getLanguage())) continue;
            if (v.getFeatures() != null && v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
            int score = v.getQuality() * 10
                    + (v.isNetworkConnectionRequired() ? 0 : 5)
                    + (v.getLocale().getCountry().equals(locale.getCountry()) ? 3 : 0);
            if (score > bestScore) { bestScore = score; best = v; }
        }
        if (best != null) { tts.setVoice(best); Trace.log("voice: " + best.getName() + " (quality " + best.getQuality() + ")"); }
    }

    private static final long FINISH_WORD_MS = 200;  // if the engine reports no word boundary by then, stop anyway
    private static final long RESUME_WITHIN_MS = 8000;
    private static final java.util.regex.Pattern BACKCHANNEL = java.util.regex.Pattern.compile(
            "(yeah|yes|yep|okay|ok|mm+|mhm|mm-?hm|uh-?huh|right|sure|go on|i see|cool|got it|ja|genau|okay|aha|stimmt)[.!]?",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private static volatile String speaking = "", leftOver;
    private static volatile int wordStart;
    private static volatile boolean yielding;
    private static volatile long yieldedAt;

    private static final int MAX_SPOKEN_WORDS = 25; // a person answers in a sentence or two, then lets you talk
    private static volatile String said = "";
    private static volatile long lastSpokeAt;       // everything said in this stretch of talking, to spot its echo

    private static volatile java.io.File recordDir; // test mode: each reply also saved as a WAV (TestDoor)
    private static TextToSpeech recorder;              // its own engine, so the live voice's callbacks stay untouched
    private static volatile boolean recorderReady;
    private static volatile String lastRecorded;

    static void recordTo(Context ctx, java.io.File dir) {
        recordDir = dir;
        if (dir == null) return;
        dir.mkdirs();
        if (recorder != null) return;
        recorder = new TextToSpeech(ctx.getApplicationContext(), st -> {
            if (st != TextToSpeech.SUCCESS) { Trace.log("test: reply recorder failed"); return; }
            android.speech.tts.Voice v = tts != null ? tts.getVoice() : null;
            if (v != null) recorder.setVoice(v);
            // A fresh test device often lacks the offline voice data: the same speaker online then.
            if (v != null && v.getName().endsWith("-local") && recorder.getVoices() != null)
                for (android.speech.tts.Voice o : recorder.getVoices())
                    if (o.getName().equals(v.getName().replace("-local", "-network"))) recorder.setVoice(o);
            recorderReady = true;
        });
    }

    /** Saved as files/voice/<device ms when it was said>.wav */
    private static void record(String text) {
        java.io.File dir = recordDir;
        if (dir == null) return;
        if (!recorderReady) { Trace.log("test: reply recorder not ready"); return; }
        if (text.equals(lastRecorded)) return; // the same line again (the online voice retrying it)
        lastRecorded = text;
        String at = String.valueOf(System.currentTimeMillis());
        if (recorder.synthesizeToFile(text, null, new java.io.File(dir, at + ".wav"), at) != TextToSpeech.SUCCESS)
            Trace.log("test: reply not recorded");
    }

    static void speak(Context ctx, String text) {
        if (tts == null || !Agent.speakReplies(ctx) || text == null || text.isBlank()) return;
        text = brief(text);
        said = talking ? said + " " + text : text;
        lastSpokeAt = System.currentTimeMillis();
        speaking = text;
        wordStart = 0;
        leftOver = null;
        yielding = false;
        long start = Math.max(System.currentTimeMillis(), talking ? talkingUntil : 0); // queued after what is still playing
        talkingUntil = start + 1500 + text.length() * 90L; // generous for ~11 chars a second
        pending.incrementAndGet();
        talking = true; // set now, not on onStart: the mic must not catch the first syllable
        record(text);
        if (tts.speak(text, TextToSpeech.QUEUE_ADD, null, "reply") != TextToSpeech.SUCCESS) {
            pending.decrementAndGet();
            talking = false; // the engine isn't ready or refused: stay listening
            Trace.log("voice engine refused to speak");
        }
    }

    /** Stops speaking politely, remembering the rest in case you only said "mm-hm". */
    private static synchronized void pauseAfterWord() {
        if (!yielding) return;
        yielding = false;
        if (tts != null) tts.stop();
        pending.set(0);
        String s = speaking;
        leftOver = wordStart > 0 && wordStart < s.length() ? s.substring(wordStart) : null;
        yieldedAt = System.currentTimeMillis();
        Trace.log("you talked over me: paused after a word");
    }

    /** "Yeah" / "mm-hm" right after an interruption means "go on": carry on talking. True if it did. */
    static boolean resumeIfJustListening(Context ctx, String heard) {
        String rest = leftOver;
        if (rest == null || System.currentTimeMillis() - yieldedAt > RESUME_WITHIN_MS) return false;
        if (!BACKCHANNEL.matcher(heard.trim()).matches()) { leftOver = null; return false; }
        leftOver = null;
        speak(ctx, rest);
        return true;
    }

    static void hush() { if (tts != null) tts.stop(); pending.set(0); talking = false; audible = false; quietSince = System.currentTimeMillis(); }

    // Pilot used to cut itself off: it measured its echo before the sound had started (silence), so its own
    // voice then looked like you talking over it. Now it measures only while sound plays, keeps measuring
    // (a louder word raises the bar), and needs you clearly louder for a quarter of a second.
    private static final int LEARN_WINDOWS = 12;  // ~0.4 s of real playback
    private static final int BARGE_WINDOWS = 5;   // ~0.16 s of you being louder
    private static final float MARGIN = 0.10f;
    private static int heardWindows, louder;
    private static float echo;

    /** Every mic window (32 ms) while Pilot talks. Pauses politely when someone clearly talks over it. */
    static void listen(float level, boolean voice) {
        busy(); // applies the time limit
        if (!talking || !audible) { heardWindows = 0; louder = 0; echo = 0; return; }
        if (heardWindows++ < LEARN_WINDOWS) { echo = Math.max(echo, level); return; }
        boolean over = voice && level > echo * 1.2f + MARGIN;
        if (!over) { echo = Math.max(echo * 0.995f, level); louder = 0; return; }
        if (++louder >= BARGE_WINDOWS && !yielding) {
            Trace.log(String.format(java.util.Locale.US, "you talked over me (%.2f vs echo %.2f)", level, echo));
            yielding = true;  // stop at the end of this word (onRangeStart), or shortly anyway
            talking = false;  // your words count from now on
            quietSince = 0;
            main.postDelayed(Mouth::pauseAfterWord, FINISH_WORD_MS);
        }
    }

    /**
     * Words the recogniser caught while Pilot was talking. Three or more that Pilot isn't saying means you are
     * talking: stop, however quiet you are compared with Pilot's echo.
     */
    static void heardWhileTalking(String partial) {
        if (!talking || yielding || isEcho(partial)) return; // my own voice, even misheard ("720 by 1560")
        java.util.Set<String> mine = new java.util.HashSet<>(java.util.Arrays.asList(said.toLowerCase(Locale.ROOT).split("[^\\p{L}']+")));
        int foreign = 0;
        for (String w : partial.toLowerCase(Locale.ROOT).split("[^\\p{L}']+")) if (w.length() > 1 && !mine.contains(w)) foreign++;
        if (foreign < 3) return; // 3, not 2: a misheard echo of my own voice can produce a stray word or two
        Trace.log("heard you over my voice: \"" + partial + "\"");
        yielding = true;
        talking = false;
        quietSince = 0;
        main.postDelayed(Mouth::pauseAfterWord, FINISH_WORD_MS);
    }

    /** Whole sentences up to about 25 words; the full text still shows in the bubble. */
    static String brief(String text) {
        String[] sentences = text.trim().split("(?<=[.!?])\\s+");
        StringBuilder out = new StringBuilder();
        for (String s : sentences) {
            if (out.length() > 0 && (out + " " + s).split("\\s+").length > MAX_SPOKEN_WORDS) break;
            out.append(out.length() > 0 ? " " : "").append(s);
        }
        return out.toString();
    }

    /** Pilot's own phrases coming back through the mic: an echo repeats its word pairs, you say new ones. */
    static boolean isEcho(String heard) {
        java.util.List<String> mine = words(said), h = words(heard);
        if (h.isEmpty()) return true;
        if (h.size() == 1) return mine.contains(h.get(0));
        java.util.Set<String> pairs = new java.util.HashSet<>();
        for (int i = 1; i < mine.size(); i++) pairs.add(mine.get(i - 1) + " " + mine.get(i));
        int hits = 0;
        for (int i = 1; i < h.size(); i++) if (pairs.contains(h.get(i - 1) + " " + h.get(i))) hits++;
        return hits >= (h.size() - 1) * 0.5;
    }

    private static java.util.List<String> words(String s) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String w : s.toLowerCase(Locale.ROOT).split("[^\\p{L}']+")) if (!w.isEmpty()) out.add(w);
        return out;
    }

    /** A sentence that repeats what Pilot said in the last 20 s: its own voice, caught by the mic. */
    static boolean recentEcho(String heard) {
        return System.currentTimeMillis() - lastSpokeAt < 20_000 && !said.isEmpty() && isEcho(heard);
    }

    /** True while Pilot is speaking or its voice may still be in the room. */
    static boolean busy() {
        long now = System.currentTimeMillis();
        if (talking && now > talkingUntil) { talking = false; Trace.log("voice engine went silent: listening again"); }
        return talking || now - quietSince < ECHO_MS;
    }

    static void stop() {
        if (tts != null) { tts.shutdown(); tts = null; }
        talking = false;
    }

    private Mouth() {}
}
