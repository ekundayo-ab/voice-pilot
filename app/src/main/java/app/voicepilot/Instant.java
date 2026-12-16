package app.voicepilot;

import java.util.Locale;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Simple requests done on the phone in milliseconds, with no call to Claude: "open WhatsApp", "scroll down",
 * "go back", "pause", "next song", "louder", "flashlight on", "type hello", "again". Anything longer or less
 * clear (e.g. "open WhatsApp and message Anna") returns false and goes to Claude as usual.
 */
final class Instant {
    private static final Pattern OPEN = p("(?:open|launch|start|öffne|starte|öffnen) (?:the )?(?:app )?([\\p{L}\\p{N} .&'-]{2,30}?)(?: app)?");
    private static final Pattern TYPE = p("(?:please |bitte |pilot )?(?:type|schreib|tippe) (.+)");

    private static Supplier<String> last; // for "again"

    /** True if done here. Call off the main thread. */
    static boolean run(String request) {
        PilotService pilot = PilotService.instance;
        if (pilot == null) return false;
        String r = request.toLowerCase(Locale.ROOT).replaceAll("[.!?,]+$", "").replaceAll("^(please|bitte|pilot) ", "").trim();
        Supplier<String> action = parse(pilot, request, r);
        if (action == null) return false;
        long t = System.currentTimeMillis();
        String result = action.get();
        Trace.log("instant, no Claude: \"" + r + "\" in " + (System.currentTimeMillis() - t) + " ms: " + result);
        if (failed(result)) return false; // e.g. no text box focused: Claude can find one
        pilot.say(result, 1500);
        return true;
    }

    private static boolean failed(String result) {
        String l = result.toLowerCase();
        return l.startsWith("no ") || l.contains("refused") || l.contains("fail") || l.contains("could not") || l.contains("can't");
    }

    private static Supplier<String> parse(PilotService pilot, String original, String r) {
        if (r.matches("again|nochmal|noch mal|once more|more|mehr")) return last;
        Supplier<String> a = known(pilot, r);
        if (a == null) {
            Matcher m = TYPE.matcher(original.trim());
            // Only literal text: quoted, or a few words. "Type into Claude what you think of yourself" is a task.
            if (m.matches()) {
                String text = m.group(1).trim();
                boolean quoted = text.matches("[\"“„'].*[\"”“']");
                if (quoted) text = text.substring(1, text.length() - 1);
                if (quoted || text.split("\\s+").length <= 3 && !text.matches("(?i).*\\b(into|in|on|the|what|your|ins|was)\\b.*")) {
                    String t = text;
                    a = () -> pilot.typeText(t, false);
                }
            }
        }
        if (a == null) {
            Matcher m = OPEN.matcher(r);
            // Opening only: anything that chains a second step is Claude's job.
            if (m.matches() && !r.matches(".*\\b(and|then|und|dann)\\b.*")) {
                String app = m.group(1).trim();
                if (app.matches("it|this|that|them|one|es|das|die|den|ihn|sie")) return null; // needs context: Claude
                if (app.matches("(a|an|ein|eine) .*")) return null;                            // "start a timer…" is a task
                String result = pilot.openApp(app);
                if (!result.startsWith("Opened")) return null; // unknown name (maybe misheard): let Claude work it out
                return () -> result;
            }
        }
        if (a != null) last = a;
        return a;
    }

    private static final Pattern NUMBER = Pattern.compile("(\\d{1,3})\\s*(%|percent|prozent)?");
    private static final String UP = ".*\\b(up|increase|raise|higher|more|brighter|louder|max|maximum|full|hoch|heller|lauter|erhöh\\w*|mehr)\\b.*";
    private static final String DOWN = ".*\\b(down|reduce|lower|decrease|less|dim|darker|quieter|min|minimum|runter|dunkler|leiser|weniger|reduzier\\w*)\\b.*";

    /** Phrasings vary ("reduce my screen brightness", "turn the volume down a bit"): match on meaning words. */
    private static Supplier<String> flexible(PilotService pilot, String r) {
        if (r.split(" ").length > 9 || r.matches(".*\\b(and|then|und|dann)\\b.*")) return null;
        if (r.matches(".*\\b(keep|continue|auto|weiter)\\w* scroll.*|.*scroll\\w* (continuously|automatically|slowly|weiter).*")) {
            boolean down = !r.matches(".*\\b(up|hoch|nach oben)\\b.*");
            return () -> pilot.startAutoScroll(down);
        }
        if (r.matches("(scroll|swipe|go) (down|up|hoch|runter)( .*)?|(scroll|wisch) .*\\b(nach unten|nach oben)\\b.*")) {
            boolean down = r.matches(".*\\b(down|runter|nach unten)\\b.*");
            return () -> pilot.scroll(down);
        }
        boolean bright = r.matches(".*\\b(bright\\w*|helligkeit|heller|dunkler|dim)\\b.*") || r.matches("(make it |make the screen )?(darker|brighter)");
        boolean volume = r.matches(".*\\b(volume|lautstärke|louder|quieter|lauter|leiser)\\b.*");
        if (!bright && !volume) return null;
        Matcher n = NUMBER.matcher(r);
        Integer percent = null;
        if (n.find()) percent = Integer.valueOf(n.group(1));
        else if (r.matches(".*\\b(max|maximum|full|voll)\\b.*")) percent = 100;
        else if (r.matches(".*\\b(min|minimum|lowest)\\b.*")) percent = bright ? 5 : 0;
        Integer p = percent;
        int dir = r.matches(DOWN) ? -1 : r.matches(UP) ? 1 : 0;
        if (percent == null && dir == 0) return null;
        if (bright) return p != null ? () -> pilot.brightness(p) : () -> pilot.brightnessStep(dir);
        return p != null ? () -> pilot.volume(p) : () -> pilot.volumeStep(dir);
    }

    private static Supplier<String> known(PilotService pilot, String r) {
        Supplier<String> f = flexible(pilot, r);
        if (f != null) return f;
        switch (r) {
            case "scroll down": case "down": case "runter": case "nach unten": case "scroll runter": return () -> pilot.scroll(true);
            case "scroll up": case "up": case "hoch": case "nach oben": case "scroll hoch": return () -> pilot.scroll(false);
            case "back": case "go back": case "zurück": case "geh zurück": return () -> pilot.pressKey("back");
            case "home": case "go home": case "home screen": case "startbildschirm": return () -> pilot.pressKey("home");
            case "recent apps": case "recents": case "letzte apps": return () -> pilot.pressKey("recents");
            case "notifications": case "show notifications": case "benachrichtigungen": return () -> pilot.pressKey("notifications");
            case "pause": case "pause it": case "pause the music": case "stop the music": case "stop music": case "pausieren":
            case "musik stoppen": case "musik aus": return () -> pilot.media("pause");
            case "play": case "resume": case "play music": case "continue": case "weiter": case "abspielen": case "musik an":
                return () -> pilot.media("play");
            case "next": case "next song": case "skip": case "skip this song": case "skip song": case "nächstes lied": case "nächster song":
                return () -> pilot.media("next");
            case "previous": case "previous song": case "last song": case "go back a song": case "vorheriges lied":
                return () -> pilot.media("previous");
            case "louder": case "volume up": case "turn it up": case "lauter": return () -> pilot.volumeStep(1);
            case "quieter": case "volume down": case "turn it down": case "leiser": return () -> pilot.volumeStep(-1);
            case "mute": case "stumm": case "ton aus": return () -> pilot.volumeStep(0);
            case "flashlight on": case "torch on": case "turn on the flashlight": case "taschenlampe an": return () -> pilot.flashlight(true);
            case "flashlight off": case "torch off": case "turn off the flashlight": case "taschenlampe aus": return () -> pilot.flashlight(false);
            default: return null;
        }
    }

    private static Pattern p(String regex) { return Pattern.compile(regex, Pattern.CASE_INSENSITIVE); }

    private Instant() {}
}
