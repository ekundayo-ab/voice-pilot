package app.voicepilot;

import android.content.Context;
import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;

/** Saves the last crash (error and where it happened) so the app can show it next time: Pilot is never silently dead. */
final class Crash {
    private static boolean installed;

    static synchronized void install(Context ctx) {
        if (installed) return;
        installed = true;
        File file = file(ctx);
        Thread.UncaughtExceptionHandler android = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            try {
                StringWriter trace = new StringWriter();
                e.printStackTrace(new PrintWriter(trace));
                Files.write(file.toPath(), (new java.util.Date() + " in " + thread.getName() + "\n" + trace).getBytes());
            } catch (Exception ignored) {}
            if (android != null) android.uncaughtException(thread, e);
        });
    }

    /** The last crash in the past hour, as two lines (when, what), or null: an old crash must not hide the activity. */
    static String last(Context ctx) {
        try {
            File f = file(ctx);
            if (System.currentTimeMillis() - f.lastModified() > 3_600_000) return null;
            String[] lines = new String(Files.readAllBytes(f.toPath())).split("\n", 3);
            String s = lines[0] + (lines.length > 1 ? "\n" + lines[1] : "");
            return s.length() > 300 ? s.substring(0, 300) + "…" : s;
        } catch (Exception e) {
            return null;
        }
    }

    private static File file(Context ctx) { return new File(ctx.getApplicationContext().getFilesDir(), "last-crash.txt"); }

    private Crash() {}
}
