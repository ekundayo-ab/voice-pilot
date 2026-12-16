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
                ctx.startActivity(new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
            case "hear" -> {
                String text = intent.getStringExtra("text");
                ListenService s = ListenService.current;
                if (text == null || s == null) { Trace.log("test: not listening, start first"); return; }
                android.util.Log.i("VoicePilot", "test heard: " + text); // logcat only: the app shows what a real voice would
                s.onSentence(text);
            }
            case "clear" -> Trace.clear();
            // A test key from the computer (make emu-key), saved as if pasted. Never logged.
            case "key" -> { String k = intent.getStringExtra("key"); if (k != null && !k.isBlank()) { Agent.saveApiKey(ctx, k); Trace.log("test: key saved"); } }
            case "lang" -> { try { Language.set(ctx, Language.valueOf(String.valueOf(intent.getStringExtra("lang")))); } catch (IllegalArgumentException e) { Trace.log("test: unknown language"); } }
            case "stop" -> ctx.stopService(new Intent(ctx, ListenService.class)); // same as tapping the bar
            default -> Trace.log("test: unknown action " + a);
        }
    }
}
