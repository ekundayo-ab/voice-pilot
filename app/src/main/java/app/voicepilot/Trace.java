package app.voicepilot;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.Locale;

/** Last 60 timing lines (heard, decided, each Claude step), shown in the app so slowness can be pinned down. */
final class Trace {
    private static final int MAX = 60;
    private static final Deque<String> lines = new ArrayDeque<>();
    private static final SimpleDateFormat CLOCK = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);

    static volatile boolean toLogcat; // switched on from a computer, see TestDoor

    static synchronized void log(String line) {
        lines.addFirst(CLOCK.format(new Date()) + "  " + line);
        if (toLogcat) android.util.Log.i("VoicePilot", line); // off by default: what you say stays in the app
        while (lines.size() > MAX) lines.removeLast();
    }

    static synchronized void clear() { lines.clear(); }

    static synchronized String dump() { return lines.isEmpty() ? "(nothing yet)" : String.join("\n", lines); }

    private Trace() {}
}
