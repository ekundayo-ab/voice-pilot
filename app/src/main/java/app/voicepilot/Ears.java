package app.voicepilot;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig;
import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Listens nonstop and for free: the microphone (with the phone's echo cancellation, so music it is playing
 * itself is subtracted), Silero to find where speech starts and ends, and the phone's own Google speech
 * recognition to write it down live (GoogleSpeech). Offline Whisper takes over when that is unavailable.
 * It records the microphone itself, so it never pauses your music and never beeps.
 */
class Ears {
    interface Listener {
        void onSpeaking(boolean speaking); // voice detected / gone, for instant feedback
        void onSentence(String text);       // one finished sentence
        void onPartial(String text);        // the words so far, while still speaking
        void onLevel(float level);          // loudness 0..1, every 32 ms
    }

    private static final int PREROLL = 40; // windows (~1.3 s): voice detection fires mid-word, and Google dropped "Pilot" at 0.5 s

    private static final int RATE = 16000;
    private static final int WINDOW = 512; // Silero's step: 32 ms

    private final SpeechModels models;
    private final String language;
    private final Listener listener;
    private final ExecutorService transcriber = Executors.newSingleThreadExecutor();
    private volatile boolean running;
    private static final int ABANDON_MS = 1500; // a sound too short to be a sentence: close its session
    private final GoogleSpeech google; // null: Whisper only
    private Thread thread;

    Ears(android.content.Context ctx, SpeechModels models, String language, Listener listener) {
        this.models = models; this.language = language; this.listener = listener;
        google = GoogleSpeech.supported(ctx) ? new GoogleSpeech(ctx, language.equals("de") ? "de-DE" : "en-US") : null;
    }

    void start() {
        running = true;
        thread = new Thread(this::loop, "ears");
        thread.start();
    }

    void stop() {
        running = false;
        if (thread != null) thread.interrupt();
        transcriber.shutdownNow();
    }

    /** Test audio from the computer (TestDoor "hear-audio"): played into the loop in place of the mic, window by window. */
    private static final java.util.concurrent.ConcurrentLinkedQueue<short[]> injected = new java.util.concurrent.ConcurrentLinkedQueue<>();

    static void inject(short[] pcm16k) {
        for (int i = 0; i < pcm16k.length; i += WINDOW)
            injected.add(java.util.Arrays.copyOfRange(pcm16k, i, Math.min(i + WINDOW, pcm16k.length)));
    }

    @SuppressLint("MissingPermission") // granted before the service starts
    private void loop() {
        Vad vad = new Vad(null, vadConfig());
        OfflineRecognizer whisper = new OfflineRecognizer(null, whisperConfig());
        int bufBytes = Math.max(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), WINDOW * 8);
        // VOICE_COMMUNICATION is the source the phone's echo canceller and noise suppressor work on.
        AudioRecord mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes);
        OtherMic.ownSession = mic.getAudioSessionId();
        AcousticEchoCanceler aec = AcousticEchoCanceler.isAvailable() ? AcousticEchoCanceler.create(mic.getAudioSessionId()) : null;
        NoiseSuppressor ns = NoiseSuppressor.isAvailable() ? NoiseSuppressor.create(mic.getAudioSessionId()) : null;
        if (aec != null) aec.setEnabled(true);
        if (ns != null) ns.setEnabled(true);

        short[] pcm = new short[WINDOW];
        float[] samples = new float[WINDOW];
        boolean wasSpeaking = false;
        java.util.ArrayDeque<float[]> preroll = new java.util.ArrayDeque<>();
        GoogleSpeech.Session session = null; // the sentence being spoken, streaming to Google
        Sentence heard = null;
        long lastVoice = 0;
        mic.startRecording();
        try {
            while (running) {
                int n = mic.read(pcm, 0, WINDOW); // keeps real time, also while test audio plays
                short[] test = injected.poll();
                if (test != null) { java.util.Arrays.fill(pcm, (short) 0); System.arraycopy(test, 0, pcm, 0, test.length); n = WINDOW; }
                if (n <= 0) continue;
                for (int i = 0; i < n; i++) samples[i] = pcm[i] / 32768f;
                float[] chunk = java.util.Arrays.copyOf(samples, n);
                listener.onLevel(loudness(chunk));
                vad.acceptWaveform(chunk);

                boolean speaking = vad.isSpeechDetected();
                if (speaking != wasSpeaking) { listener.onSpeaking(speaking); wasSpeaking = speaking; debug("voice " + (speaking ? "starts" : "ends")); }

                preroll.addLast(chunk);
                if (preroll.size() > PREROLL) preroll.removeFirst();
                if (speaking) lastVoice = System.currentTimeMillis();
                if (google != null) {
                    if (session == null && speaking) {
                        heard = new Sentence(whisper);
                        try {
                            session = google.begin(heard);
                            debug("google session begins");
                            for (float[] c : preroll) session.write(c);
                        } catch (java.io.IOException e) {
                            session = null; // Whisper handles this sentence
                        }
                    } else if (session != null) {
                        session.write(chunk);
                        if (!speaking && System.currentTimeMillis() - lastVoice > ABANDON_MS) { session.end(); session = null; debug("google session abandoned"); }
                    }
                }

                while (!vad.empty()) {
                    float[] audio = vad.front().getSamples();
                    vad.pop();
                    if (session != null) { // Google has been hearing it all along: only the ending is left
                        session.write(new float[RATE / 4]); // a little silence so the last word is complete
                        session.end();
                        session = null;
                        heard.ended(audio);
                    } else {
                        transcriber.execute(() -> transcribe(whisper, audio));
                    }
                }
            }
        } finally {
            if (session != null) session.end();
            mic.stop();
            mic.release();
            if (aec != null) aec.release();
            if (ns != null) ns.release();
        }
    }

    private static void debug(String s) { if (Trace.toLogcat) android.util.Log.d("VoicePilot", "ears: " + s); }

    /** Speech-range loudness on a 0..1 scale (RMS in dB, -50 dB = 0, -10 dB = 1). */
    private static float loudness(float[] s) {
        double sum = 0;
        for (float v : s) sum += v * v;
        double db = 10 * Math.log10(sum / s.length + 1e-10);
        return (float) Math.max(0, Math.min(1, (db + 50) / 40));
    }

    private void transcribe(OfflineRecognizer whisper, float[] audio) {
        long t0 = System.currentTimeMillis();
        OfflineStream stream = whisper.createStream();
        stream.acceptWaveform(audio, RATE);
        whisper.decode(stream);
        String text = whisper.getResult(stream).getText().trim();
        stream.release();
        Trace.log("heard (" + (audio.length / RATE) + " s speech, transcribed in " + (System.currentTimeMillis() - t0) + " ms): " + text);
        if (!text.isEmpty() && !isNoise(text)) listener.onSentence(text);
    }

    /** Whisper invents these on breaths, clicks and music; never real requests. */
    private static boolean isNoise(String t) {
        String s = t.toLowerCase().replaceAll("[^a-zäöüß ]", "").trim();
        return s.isEmpty() || s.equals("you") || s.equals("thank you") || s.equals("thanks for watching")
                || s.equals("untertitel im auftrag des zdf") || s.startsWith("music") || s.equals("musik");
    }

    /** One sentence on its way through Google; if Google fails, its audio goes to Whisper instead. */
    private final class Sentence implements GoogleSpeech.Callback {
        private final OfflineRecognizer whisper;
        private final long start = System.currentTimeMillis();
        private float[] audio;
        private boolean failed;

        Sentence(OfflineRecognizer whisper) { this.whisper = whisper; }

        @Override public void partial(String words) { listener.onPartial(words); }

        @Override public void done(String text) {
            Trace.log("heard via Google in " + (System.currentTimeMillis() - start) + " ms from first sound: " + text);
            if (text == null || text.isBlank()) { failed(-2); return; } // Google heard nothing: Whisper still has the audio
            if (!isNoise(text)) listener.onSentence(text);
        }

        @Override public synchronized void failed(int error) {
            Trace.log("Google speech error " + error + ", using Whisper");
            failed = true;
            if (audio != null) fallBack();
        }

        synchronized void ended(float[] sentence) {
            audio = sentence;
            if (failed) fallBack();
        }

        private void fallBack() {
            float[] a = audio;
            audio = null;
            if (a != null) transcriber.execute(() -> transcribe(whisper, a));
        }
    }

    private VadModelConfig vadConfig() {
        SileroVadModelConfig silero = new SileroVadModelConfig();
        silero.setModel(models.vad.getAbsolutePath());
        silero.setThreshold(0.5f);
        silero.setMinSilenceDuration(0.8f); // 0.4 s cut people off mid-sentence ("what is" … pause … "the weather")
        silero.setMinSpeechDuration(0.25f);
        silero.setMaxSpeechDuration(20f);
        VadModelConfig c = new VadModelConfig();
        c.setSileroVadModelConfig(silero);
        c.setSampleRate(RATE);
        return c;
    }

    private OfflineRecognizerConfig whisperConfig() {
        OfflineWhisperModelConfig w = new OfflineWhisperModelConfig();
        w.setEncoder(models.encoder.getAbsolutePath());
        w.setDecoder(models.decoder.getAbsolutePath());
        w.setLanguage(language);
        OfflineModelConfig m = new OfflineModelConfig();
        m.setWhisper(w);
        m.setTokens(models.tokens.getAbsolutePath());
        m.setNumThreads(4);
        OfflineRecognizerConfig c = new OfflineRecognizerConfig();
        c.setModelConfig(m);
        return c;
    }
}
