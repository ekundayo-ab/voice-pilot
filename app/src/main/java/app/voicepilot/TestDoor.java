package app.voicepilot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Lets a developer drive Pilot from a computer, without touching the mic or the screen. Only the system
 * and adb can send these (the receiver requires android.permission.DUMP), so other apps can't.
 *
 *   adb shell am broadcast -n app.voicepilot/.TestDoor -a log   --ez on true   # copy the log to logcat
 *   adb shell am broadcast -n app.voicepilot/.TestDoor -a start                # same as tapping the bar
 *   adb shell am broadcast -n app.voicepilot/.TestDoor -a hear  --es text "open gallery"
 */
public class TestDoor extends BroadcastReceiver {
    static volatile boolean startRequested;

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String a = String.valueOf(intent.getAction());
        switch (a) {
            case "log" -> Trace.toLogcat = intent.getBooleanExtra("on", true);
            case "start" -> {
                startRequested = true; // read by MainActivity in this process; other apps can't set it
                ctx.startActivity(new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            }
            case "hear" -> {
                String text = intent.getStringExtra("text");
                ListenService s = ListenService.current;
                if (text == null || s == null) { Trace.log("test: not listening, start first"); return; }
                android.util.Log.i("VoicePilot", "test heard: " + text); // logcat only: the app shows what a real voice would
                s.onSentence(text);
            }
            case "clear" -> Trace.clear();
            // A recorded sentence (16 kHz mono 16-bit WAV in Pilot's files folder) heard as if through the mic.
            case "hear-audio" -> hearAudio(ctx, intent.getStringExtra("file"));
            // Test speech for demos from any of the phone's voices: list them, or say a sentence into a WAV file.
            case "voices" -> withVoice(ctx, null, tts -> {
                StringBuilder all = new StringBuilder();
                for (android.speech.tts.Voice v : tts.getVoices()) all.append(v.getName()).append(' ');
                android.util.Log.i("VoicePilot", "test voices: " + all);
            });
            case "say-to-file" -> {
                String text = intent.getStringExtra("text"), file = intent.getStringExtra("file");
                withVoice(ctx, intent.getStringExtra("voice"), tts -> tts.synthesizeToFile(text, null,
                        new java.io.File(ctx.getExternalFilesDir(null), String.valueOf(file)), "test"));
            }
            // Save each spoken reply as a WAV next to it too (for demo videos): files/voice/<time>.wav
            case "record-voice" -> Mouth.recordTo(ctx, intent.getBooleanExtra("on", true) ? new java.io.File(ctx.getExternalFilesDir(null), "voice") : null);
            // A test key from the computer (make emu-key), saved as if pasted. Never logged.
            case "key" -> { String k = intent.getStringExtra("key"); if (k != null && !k.isBlank()) { Agent.saveApiKey(ctx, k); Trace.log("test: key saved"); } }
            case "lang" -> { try { Language.set(ctx, Language.valueOf(String.valueOf(intent.getStringExtra("lang")))); } catch (IllegalArgumentException e) { Trace.log("test: unknown language"); } }
            case "stop" -> ctx.stopService(new Intent(ctx, ListenService.class)); // same as tapping the bar
            default -> Trace.log("test: unknown action " + a);
        }
    }

    private static void hearAudio(Context ctx, String name) {
        try {
            byte[] wav = java.nio.file.Files.readAllBytes(new java.io.File(ctx.getExternalFilesDir(null), String.valueOf(name)).toPath());
            int at = 12; // after "RIFF", size, "WAVE": find the "data" chunk
            while (at + 8 <= wav.length && !new String(wav, at, 4, java.nio.charset.StandardCharsets.US_ASCII).equals("data"))
                at += 8 + java.nio.ByteBuffer.wrap(wav, at + 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
            java.nio.ShortBuffer body = java.nio.ByteBuffer.wrap(wav, at + 8, wav.length - at - 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            short[] pcm = new short[body.remaining()];
            body.get(pcm);
            Ears.inject(pcm);
            android.util.Log.i("VoicePilot", "test: playing " + name + " into the mic (" + pcm.length / 16 + " ms)");
        } catch (Exception e) {
            Trace.log("test: can't play " + name + ": " + e.getMessage());
        }
    }

    private static android.speech.tts.TextToSpeech testVoice;

    /** A separate voice engine for test speech (Pilot's own stays untouched); the voice is picked by its name. */
    private static void withVoice(Context ctx, String name, java.util.function.Consumer<android.speech.tts.TextToSpeech> use) {
        Runnable go = () -> {
            if (name != null)
                for (android.speech.tts.Voice v : testVoice.getVoices())
                    if (v.getName().equals(name)) testVoice.setVoice(v);
            use.accept(testVoice);
        };
        if (testVoice != null) { go.run(); return; }
        testVoice = new android.speech.tts.TextToSpeech(ctx.getApplicationContext(), st -> {
            if (st == android.speech.tts.TextToSpeech.SUCCESS) go.run();
        }, "com.google.android.tts");
    }
}
