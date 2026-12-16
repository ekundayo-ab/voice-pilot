package app.voicepilot;

import android.content.Context;
import android.content.Intent;
import android.media.AudioFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * The phone's own speech recognition (Google's, as in keyboard voice typing): free, far more accurate than the
 * small offline models, and good at German too. Pilot records the microphone itself and hands the audio over
 * (Android 13+), so the recognizer never takes the mic: no beep, and music keeps playing.
 * One Session per sentence: begin when speech starts, write while it lasts, end when it stops.
 */
final class GoogleSpeech {
    interface Callback {
        void partial(String words);
        void done(String text);   // null if nothing was recognised
        void failed(int error);   // the caller falls back to the offline model
    }

    private static volatile boolean onDeviceFailed; // fall back to Google's online recognizer after one failure

    private final Context ctx;
    private final String language; // e.g. "en-US"
    private final Handler main = new Handler(Looper.getMainLooper());

    GoogleSpeech(Context ctx, String language) { this.ctx = ctx.getApplicationContext(); this.language = language; }

    static boolean supported(Context ctx) {
        return Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isRecognitionAvailable(ctx);
    }

    Session begin(Callback callback) throws IOException { return new Session(callback); }

    final class Session {
        private final LinkedBlockingQueue<byte[]> audio = new LinkedBlockingQueue<>();
        private static final byte[] END = new byte[0];
        private final Callback callback;
        private static final long RESULT_TIMEOUT_MS = 1200; // after this, the live words are the answer
        private SpeechRecognizer recognizer;
        private boolean onDevice, delivered;
        private volatile String lastPartial;

        private Session(Callback callback) throws IOException {
            this.callback = callback;
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            // Writes go through their own thread, so a slow reader can never stall the microphone loop.
            new Thread(() -> pump(new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])), "speech-pipe").start();
            main.post(() -> start(pipe[0]));
        }

        /** Audio at 16 kHz, -1..1. Call from the microphone thread. */
        void write(float[] samples) {
            byte[] pcm = new byte[samples.length * 2];
            for (int i = 0; i < samples.length; i++) {
                short s = (short) Math.max(-32768, Math.min(32767, Math.round(samples[i] * 32767)));
                pcm[2 * i] = (byte) s;
                pcm[2 * i + 1] = (byte) (s >> 8);
            }
            audio.offer(pcm);
        }

        /** The sentence is over: ask for the final text now, and never wait long for it. */
        void end() {
            audio.offer(END);
            // Wait for the final text: the live words lag behind the voice, so acting on them lost your last words.
            main.post(() -> { if (recognizer != null) recognizer.stopListening(); });
            main.postDelayed(() -> {
                if (delivered) return;
                if (lastPartial != null) deliver(lastPartial, 0); else deliver(null, -1);
            }, RESULT_TIMEOUT_MS);
        }

        /** Exactly once per sentence, on the main thread. error 0 = text (or nothing heard), else failed. */
        private void deliver(String text, int error) {
            if (delivered) return;
            delivered = true;
            finish();
            if (error == 0) callback.done(text); else callback.failed(error);
        }

        private void pump(OutputStream out) {
            try (OutputStream o = out) {
                for (byte[] b; (b = audio.take()) != END; ) o.write(b);
            } catch (IOException | InterruptedException ignored) {
                // the recognizer stopped reading; its own callback reports why
            }
        }

        private void start(ParcelFileDescriptor source) {
            onDevice = !onDeviceFailed && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx);
            recognizer = onDevice ? SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx) : SpeechRecognizer.createSpeechRecognizer(ctx);
            recognizer.setRecognitionListener(new Listener());
            recognizer.startListening(new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5) // the other guesses can hold a misheard "pause"
                    // Pilot decides where the sentence ends (Silero); don't let Google cut it off at a short pause.
                    .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000)
                    .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 3000)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, source)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1));
        }

        private void finish() {
            audio.offer(END);
            if (recognizer != null) { recognizer.destroy(); recognizer = null; }
        }

        private class Listener implements RecognitionListener {
            @Override public void onPartialResults(Bundle b) {
                String t = first(b);
                if (t != null && !delivered) { lastPartial = t; callback.partial(t); }
            }
            @Override public void onResults(Bundle b) {
                String t = stopReading(b);
                deliver(t != null ? t : lastPartial, 0);
            }
            @Override public void onError(int error) {
                if (onDevice && error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    onDeviceFailed = true; // e.g. no on-device language pack: use the online one from now on
                }
                if (lastPartial != null) deliver(lastPartial, 0); // the live words are good enough
                else if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) deliver(null, 0);
                else deliver(null, error);
            }
            @Override public void onReadyForSpeech(Bundle b) {}
            @Override public void onBeginningOfSpeech() {}
            @Override public void onRmsChanged(float rms) {}
            @Override public void onBufferReceived(byte[] buffer) {}
            @Override public void onEndOfSpeech() {}
            @Override public void onEvent(int type, Bundle b) {}
        }
    }

    /**
     * The best guess, unless another guess is a stop or pause and the best one isn't: over a video's voices,
     * "…pause the video" often comes out first as "…cause the video". A wrong pause costs a tap; a missed one, the user's trust.
     */
    private static String stopReading(Bundle b) {
        String best = first(b);
        ArrayList<String> r = b == null ? null : b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (best == null || r == null || Attention.isStop(best)) return best;
        for (String guess : r) {
            if (guess != null && Attention.isStop(guess)) { Trace.log("heard \"" + best + "\", but also \"" + guess + "\": stopping"); return guess.trim(); }
        }
        return best;
    }

    private static String first(Bundle b) {
        ArrayList<String> r = b == null ? null : b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return r == null || r.isEmpty() || r.get(0).isBlank() ? null : r.get(0).trim();
    }
}
