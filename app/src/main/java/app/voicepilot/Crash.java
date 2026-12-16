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

    /** The last crash report, shortened, or null. */
    static String last(Context ctx) {
        try {
            String s = new String(Files.readAllBytes(file(ctx).toPath()));
            return s.length() > 1500 ? s.substring(0, 1500) + "…" : s;
        } catch (Exception e) {
            return null;
        }
    }

    private static File file(Context ctx) { return new File(ctx.getApplicationContext().getFilesDir(), "last-crash.txt"); }

    private Crash() {}
}
