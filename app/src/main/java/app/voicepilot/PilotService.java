package app.voicepilot;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The accessibility service: the part allowed to see the screen, draw over every app and act in it.
 * Turned on by the user in Settings > Accessibility. Other classes reach it through `instance`.
 * Action methods block and may be called from any thread; they return a short result for Claude.
 */
public class PilotService extends AccessibilityService {
    static PilotService instance;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Overlay overlay;

    @Override
    protected void onServiceConnected() {
        Crash.install(this);
        instance = this;
        overlay = new Overlay(this);
        if (ListenService.running) overlay.show();
    }

    // --- Overlay (safe from any thread) ---

    void showOverlay() { onMain(() -> overlay.show()); }
    void hideOverlay() { onMain(() -> overlay.hide()); }
    void say(String text) { onMain(() -> overlay.say(text)); }
    void say(String text, int hideAfterMs) { onMain(() -> overlay.say(text, hideAfterMs)); }
    void show(String text) { onMain(() -> overlay.show(text)); }
    void setState(Overlay.State state) { onMain(() -> overlay.setState(state)); }
    void setLevel(float level) { onMain(() -> overlay.setLevel(level)); }

    /** "Got it": a light tick you can feel, and the busy glow, the instant a request is accepted. */
    void acknowledge(String request) {
        android.os.Vibrator v = getSystemService(android.os.Vibrator.class);
        if (v != null) v.vibrate(android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_TICK));
        onMain(() -> { overlay.setState(Overlay.State.THINKING); overlay.show("“" + request + "”"); });
    }

    void setWorking(boolean working) { onMain(() -> overlay.setCursorTouchable(!working)); }

    /** Draws an SVG (coordinates in screenshot pixels), animated; blocks until it is finished. */
    String drawSvg(String svg, int viewW, int viewH) throws Exception {
        CompletableFuture<String> done = new CompletableFuture<>();
        onMain(() -> overlay.drawSvg(svg, viewW, viewH, done::complete));
        return done.get(3, TimeUnit.MINUTES); // big pictures take a while to trace
    }

    void streamSvg(String partialSvg) {
        Screen last = lastScreen;
        if (last != null) onMain(() -> overlay.streamSvg(partialSvg, last.width, last.height));
    }

    String moveCursor(int x, int y) {
        glide(x, y);
        return "Your cursor is now at " + x + "," + y + " (screen pixels) and stays there.";
    }

    /** Glides the cursor to a point and waits until it arrives, so you see where it is going. */
    private void glide(int x, int y) {
        CompletableFuture<Integer> ms = new CompletableFuture<>();
        onMain(() -> ms.complete(overlay.glideTo(x, y)));
        try { Thread.sleep(waitFor(ms)); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    private static long waitFor(CompletableFuture<Integer> ms) {
        try { return ms.get(2, TimeUnit.SECONDS) + 30; } catch (Exception e) { return 0; }
    }

    void clearDrawing() { onMain(() -> overlay.clearDrawing()); }

    // --- Seeing ---

    private volatile long lastChange;
    private static final long PASS_THROUGH_MS = 80;
    private volatile Screen lastScreen;

    /**
     * Returns as soon as the app stops changing (no UI events for QUIET_MS), instead of a fixed pause.
     * Capped so animations that never stop don't stall us.
     */
    void waitForScreenToSettle() throws InterruptedException {
        final long QUIET_MS = 250, MIN_MS = 120, MAX_MS = 1000;
        long start = System.currentTimeMillis();
        while (true) {
            long now = System.currentTimeMillis();
            if (now - start >= MAX_MS) return;
            if (now - start >= MIN_MS && now - lastChange >= QUIET_MS) return;
            Thread.sleep(40);
        }
    }

    /** The element list; with pixels, also a screenshot (slow: the system takes 100-300 ms for one). */
    Screen capture(boolean pixels) throws Exception {
        if (pixels) {
            // A busy screen (a page still loading) can drop the screenshot: try again, then go on with the element list.
            for (int attempt = 1; attempt <= 2; attempt++) {
                try {
                    return screenshot();
                } catch (Exception e) {
                    Trace.log("screenshot " + attempt + " failed: " + e);
                }
            }
        }
        android.graphics.Rect size = getSystemService(android.view.WindowManager.class).getMaximumWindowMetrics().getBounds();
        lastScreen = Screen.of(null, size.width(), size.height(), getWindows());
        return lastScreen;
    }

    private Screen screenshot() throws Exception {
        CompletableFuture<Bitmap> shot = new CompletableFuture<>();
        takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
            @Override public void onSuccess(ScreenshotResult r) {
                Bitmap hw = Bitmap.wrapHardwareBuffer(r.getHardwareBuffer(), r.getColorSpace());
                shot.complete(hw.copy(Bitmap.Config.ARGB_8888, false));
                r.getHardwareBuffer().close();
            }
            @Override public void onFailure(int code) {
                shot.completeExceptionally(new Exception("screenshot failed (code " + code + ")"));
            }
        });
        Bitmap bitmap = shot.get(3, TimeUnit.SECONDS);
        lastScreen = Screen.of(bitmap, bitmap.getWidth(), bitmap.getHeight(), getWindows());
        return lastScreen;
    }

    // --- Acting (coordinates in real screen pixels) ---

    /**
     * Taps a point. A button there gets a direct click: permission pop-ups and other protected screens ignore touches
     * while Pilot's overlay is on screen (tapjacking protection), but accept clicks. Maps, games, drawings: a real touch.
     */
    String tap(int x, int y) {
        AccessibilityNodeInfo button = buttonAt(x, y);
        if (button != null) {
            glide(x, y);
            if (button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { Trace.log("  click at " + x + "," + y); return "Tapped."; }
        }
        Trace.log("  touch at " + x + "," + y);
        return gesture(x, y, x, y, 60, "Tapped.");
    }

    /** The smallest clickable thing under a point, in the topmost app window there; null if it's big (a map, a canvas). */
    private AccessibilityNodeInfo buttonAt(int x, int y) {
        java.util.List<android.view.accessibility.AccessibilityWindowInfo> windows = new java.util.ArrayList<>(getWindows());
        windows.sort((a, b) -> b.getLayer() - a.getLayer());
        android.graphics.Rect r = new android.graphics.Rect();
        for (android.view.accessibility.AccessibilityWindowInfo w : windows) {
            if (w.getType() == android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue; // our own
            w.getBoundsInScreen(r);
            if (!r.contains(x, y)) continue;
            AccessibilityNodeInfo hit = deepestAt(w.getRoot(), x, y);
            for (AccessibilityNodeInfo n = hit; n != null; n = n.getParent()) {
                if (!n.isClickable()) continue;
                n.getBoundsInScreen(r);
                android.graphics.Rect screen = getSystemService(android.view.WindowManager.class).getMaximumWindowMetrics().getBounds();
                return (long) r.width() * r.height() < (long) screen.width() * screen.height() / 5 ? n : null;
            }
            return null; // the top window here has no button at this point: a real touch
        }
        return null;
    }

    private static AccessibilityNodeInfo deepestAt(AccessibilityNodeInfo n, int x, int y) {
        if (n == null || !n.isVisibleToUser()) return null;
        android.graphics.Rect r = new android.graphics.Rect();
        n.getBoundsInScreen(r);
        if (!r.contains(x, y)) return null;
        for (int i = n.getChildCount() - 1; i >= 0; i--) { // later children draw on top
            AccessibilityNodeInfo hit = deepestAt(n.getChild(i), x, y);
            if (hit != null) return hit;
        }
        return n;
    }

    /** Taps element #n from the last screen: a direct click if it accepts one, else a tap on its centre. */
    String tapElement(int n) {
        AccessibilityNodeInfo node = element(n);
        if (node == null) return "No element #" + n + " on the last screen.";
        android.graphics.Rect r = new android.graphics.Rect();
        node.getBoundsInScreen(r);
        glide(r.centerX(), r.centerY());
        for (AccessibilityNodeInfo n2 = node; n2 != null; n2 = n2.getParent()) {
            if (n2.isClickable()) {
                boolean ok = n2.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                Trace.log("  click #" + n + " " + n2.getViewIdResourceName() + ": " + (ok ? "accepted" : "refused, tapping"));
                return ok ? "Tapped." : tap(r.centerX(), r.centerY());
            }
        }
        return tap(r.centerX(), r.centerY());
    }

    /** Types into element #n (no tap needed). submit=true presses enter afterwards. */
    String typeInto(int n, String text, boolean replace, boolean submit) {
        AccessibilityNodeInfo node = element(n);
        if (node == null || !node.isEditable()) return "Element #" + n + " is not a text box.";
        android.graphics.Rect r = new android.graphics.Rect();
        node.getBoundsInScreen(r);
        glide(r.centerX(), r.centerY());
        node.performAction(AccessibilityNodeInfo.ACTION_CLICK); // focus it, so enter goes to the right box
        String result = setText(node, text, replace);
        if (submit) node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        return result;
    }

    Screen lastScreen() { return lastScreen; }

    private AccessibilityNodeInfo element(int n) {
        Screen s = lastScreen;
        return s == null || n < 0 || n >= s.count ? null : s.nodes.get(n);
    }
    String longPress(int x, int y) { return gesture(x, y, x, y, 800, "Long-pressed."); }

    String swipe(int x1, int y1, int x2, int y2, int ms) { return gesture(x1, y1, x2, y2, Math.max(ms, 100), "Swiped."); }

    /**
     * A quick series of taps (single or double), e.g. moves in a game. gapMs is the time per tap, glide included:
     * smaller is faster.
     */
    String taps(java.util.List<int[]> points, int gapMs) {
        int done = 0;
        for (int[] p : points) {
            long start = System.currentTimeMillis();
            int x = p[0], y = p[1];
            CompletableFuture<Integer> ms = new CompletableFuture<>();
            onMain(() -> ms.complete(overlay.glideTo(x, y, gapMs / 2)));
            try { Thread.sleep(waitFor(ms)); } catch (InterruptedException e) { break; }
            String r = dispatch(p[2] == 1 ? doubleTap(x, y) : stroke(x, y, x, y, 40), 40, "ok");
            if (!r.equals("ok")) return "Stopped after " + done + " taps: " + r;
            done++;
            long left = gapMs - (System.currentTimeMillis() - start);
            if (left > 0) try { Thread.sleep(left); } catch (InterruptedException e) { break; }
        }
        return "Did " + done + " of " + points.size() + " taps.";
    }

    private static GestureDescription stroke(int x1, int y1, int x2, int y2, int ms) {
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        return new GestureDescription.Builder().addStroke(new GestureDescription.StrokeDescription(path, 0, ms)).build();
    }

    private static GestureDescription doubleTap(int x, int y) {
        Path path = new Path();
        path.moveTo(x, y);
        return new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 40))
                .addStroke(new GestureDescription.StrokeDescription(path, 120, 40)).build();
    }

    private String gesture(int x1, int y1, int x2, int y2, int ms, String ok) {
        glide(x1, y1);
        if (x1 != x2 || y1 != y2) onMain(() -> overlay.follow(x1, y1, x2, y2, ms));
        return dispatch(stroke(x1, y1, x2, y2, ms), ms, ok);
    }

    private String dispatch(GestureDescription g, int ms, String ok) {
        CompletableFuture<String> done = new CompletableFuture<>();
        setWorking(true); // the drag area sits under the cursor: let this touch pass through to the app
        // Android applies that a moment later; a touch sent before then lands on Pilot itself and is lost.
        try { Thread.sleep(PASS_THROUGH_MS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        onMain(() -> dispatchGesture(g, new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription d) { done.complete(ok); }
            @Override public void onCancelled(GestureDescription d) { done.complete("Gesture was cancelled by the system."); }
        }, null));
        try {
            return done.get(ms + 3000L, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            return "Gesture failed: " + e.getMessage();
        } finally {
            setWorking(false);
        }
    }

    String pressKey(String key) {
        int action;
        switch (key) {
            case "back": action = GLOBAL_ACTION_BACK; break;
            case "home": action = GLOBAL_ACTION_HOME; break;
            case "recents": action = GLOBAL_ACTION_RECENTS; break;
            case "notifications": action = GLOBAL_ACTION_NOTIFICATIONS; break;
            case "enter": {
                AccessibilityNodeInfo field = focusedField();
                return field != null && field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())
                        ? "Pressed enter." : "No text box is focused to press enter in.";
            }
            default: return "Unknown key: " + key;
        }
        return performGlobalAction(action) ? "Pressed " + key + "." : "Could not press " + key + ".";
    }

    /** Types into the focused text box in any app. replace=false appends to what is there. */
    String typeText(String text, boolean replace) {
        AccessibilityNodeInfo field = focusedField();
        if (field == null) return "No text box is focused. Tap one first.";
        return setText(field, text, replace);
    }

    private String setText(AccessibilityNodeInfo field, String text, boolean replace) {
        CharSequence current = field.isShowingHintText() || field.getText() == null ? "" : field.getText();
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                replace || current.length() == 0 ? text : current + text);
        return field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) ? "Typed." : "The text box refused the text.";
    }

    private AccessibilityNodeInfo focusedField() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        AccessibilityNodeInfo field = root == null ? null : root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        return field != null && field.isEditable() ? field : null;
    }

    /** Opens the installed app whose name best matches, e.g. "Chrome" or "WhatsApp". */
    // Phone in German, user speaking English (or the other way round): the same app, two names.
    private static final String[][] SAME_APP = {
        {"gallery", "galerie", "photos", "fotos", "pictures", "bilder"}, {"camera", "kamera"}, {"calendar", "kalender"},
        {"clock", "uhr", "alarm", "wecker"}, {"settings", "einstellungen"}, {"contacts", "kontakte"},
        {"messages", "nachrichten", "sms"}, {"phone", "telefon", "dialer"}, {"files", "my files", "eigene dateien", "dateien"},
        {"calculator", "rechner"}, {"notes", "notizen", "samsung notes"}, {"weather", "wetter"}, {"music", "musik"},
        {"email", "mail", "e-mail"}, {"browser", "internet", "chrome"}, {"maps", "karten", "google maps"},
        {"translate", "übersetzer", "google translate"}, {"recorder", "voice recorder", "sprachrekorder"},
        {"play store", "store", "google play"}, {"reminders", "erinnerungen"},
    };

    String openApp(String name) {
        PackageManager pm = getPackageManager();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        String wanted = name.trim().toLowerCase();
        java.util.List<String> names = new java.util.ArrayList<>(java.util.List.of(wanted));
        for (String[] group : SAME_APP) if (java.util.Arrays.asList(group).contains(wanted)) names.addAll(java.util.Arrays.asList(group));

        ResolveInfo exact = null, partial = null, close = null;
        StringBuilder all = new StringBuilder();
        for (ResolveInfo app : pm.queryIntentActivities(launcher, 0)) {
            String label = app.loadLabel(pm).toString();
            all.append(label).append(", ");
            String l = label.toLowerCase(), joined = l.replace(" ", "");
            for (String n : names) {
                String w = n.replace(" ", "");
                if (l.equals(n) || joined.equals(w)) exact = app;
                else if (partial == null && (l.contains(n) || joined.contains(w))) partial = app;
                else if (close == null && w.length() >= 5 && editDistance(joined, w) <= 2) close = app; // misheard: "galery"
            }
            if (exact != null) break;
        }
        ResolveInfo best = exact != null ? exact : partial != null ? partial : close;
        if (best == null) return "No app called \"" + name + "\". Installed apps: " + all;
        Intent open = pm.getLaunchIntentForPackage(best.activityInfo.packageName);
        if (open == null) return "That app can't be opened directly.";
        startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        return "Opened " + best.loadLabel(pm) + ".";
    }

    private static int editDistance(String a, String b) {
        int[] row = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) row[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            int diag = row[0];
            row[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int up = row[j];
                row[j] = Math.min(Math.min(row[j] + 1, row[j - 1] + 1), diag + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
                diag = up;
            }
        }
        return row[b.length()];
    }

    static volatile String[] permissionsWanted;

    /** A permission Pilot needs mid-task: shows the system prompt once, waits up to 30 s for Allow, then carries on. */
    boolean ensure(String why, String... perms) {
        if (granted(perms)) return true;
        permissionsWanted = perms;
        startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        show(why);
        for (int i = 0; i < 60 && !granted(perms); i++) {
            try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return granted(perms);
    }

    private boolean granted(String... perms) {
        for (String p : perms) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    /** Puts an event straight into the phone's main calendar: no app, no screens. start: local "2026-12-17T15:00". */
    String addEvent(String title, String start, int minutes, String where) {
        if (!ensure("Allow calendar so I can add " + title, android.Manifest.permission.READ_CALENDAR, android.Manifest.permission.WRITE_CALENDAR))
            return "The user did not allow calendar access.";
        java.time.LocalDateTime at;
        try { at = java.time.LocalDateTime.parse(start.length() == 16 ? start : start.substring(0, 16)); }
        catch (Exception e) { return "Bad start \"" + start + "\": use local time like 2026-12-17T15:00."; }
        long from = at.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        long calendar = -1;
        android.net.Uri cals = android.provider.CalendarContract.Calendars.CONTENT_URI;
        // The account's own calendar (owner = account) first; else the first one we may write to.
        try (android.database.Cursor c = getContentResolver().query(cals, new String[]{"_id", "ownerAccount", "account_name"},
                "calendar_access_level>=500 AND visible=1", null, null)) {
            while (c != null && c.moveToNext()) {
                if (calendar < 0) calendar = c.getLong(0);
                if (c.getString(1) != null && c.getString(1).equals(c.getString(2))) { calendar = c.getLong(0); break; }
            }
        } catch (Exception e) { return "Could not read the calendars: " + e.getMessage(); }
        if (calendar < 0) return "This phone has no calendar to write to (no account signed in). Tell the user.";
        android.content.ContentValues v = new android.content.ContentValues();
        v.put("calendar_id", calendar);
        v.put("title", title);
        v.put("dtstart", from);
        v.put("dtend", from + Math.max(minutes, 5) * 60_000L);
        v.put("eventTimezone", java.util.TimeZone.getDefault().getID());
        if (where != null && !where.isEmpty()) v.put("eventLocation", where);
        android.net.Uri made = getContentResolver().insert(android.provider.CalendarContract.Events.CONTENT_URI, v);
        if (made == null) return "The calendar refused the event.";
        android.content.ContentValues alert = new android.content.ContentValues(); // a heads-up 30 minutes before
        alert.put("event_id", Long.parseLong(made.getLastPathSegment()));
        alert.put("minutes", 30);
        alert.put("method", android.provider.CalendarContract.Reminders.METHOD_ALERT);
        getContentResolver().insert(android.provider.CalendarContract.Reminders.CONTENT_URI, alert);
        // Show it: the calendar opens on that day with the new event in it, proof you can see at a glance.
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("content://com.android.calendar/time/" + from))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception ignored) { } // no calendar app: the spoken confirmation is enough
        return "Added to the calendar: " + title + ", " + at.format(java.time.format.DateTimeFormatter.ofPattern("EEEE d MMMM, HH:mm"))
            + " (" + minutes + " min), with a reminder 30 minutes before.";
    }

    /** Opens the chat with a contact (by name, misheard names allowed, or a number), the text already typed. Sends nothing. */
    String message(String to, String text, String app) {
        String number = to.replaceAll("[^0-9+]", "");
        String name = to;
        if (number.replace("+", "").length() < 5) {
            if (!ensure("Allow contacts so I can find " + to, android.Manifest.permission.READ_CONTACTS))
                return "The user did not allow contacts access. Find " + to + " in the messaging app by hand instead.";
            String[] hit = findContact(to);
            if (hit == null) return "No contact matches \"" + to + "\". Ask the user for the name as saved, or the number.";
            name = hit[0];
            number = hit[1].replaceAll("[^0-9+]", "");
        }
        Intent open;
        boolean wa = app != null && app.toLowerCase().contains("whats");
        if (wa) {
            String pkg = installed("com.whatsapp") ? "com.whatsapp" : installed("com.whatsapp.w4b") ? "com.whatsapp.w4b" : null;
            if (pkg == null) return "WhatsApp is not installed.";
            open = new Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=" + number.replace("+", "")
                + "&text=" + Uri.encode(text))).setPackage(pkg);
        } else {
            open = new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number))).putExtra("sms_body", text);
        }
        try {
            startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            return "Could not open the chat: " + e.getMessage();
        }
        // Go on only once the chat is really there (up to 4 s for a cold start): its Send button, or with nothing typed
        // (no Send button yet in most apps) its text field.
        for (int i = 0; i < 40; i++) {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (text.isEmpty() ? hasEditable(root) : findSend(root) != null) break;
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        if (text.isEmpty()) return "Opened the " + (wa ? "WhatsApp" : "SMS") + " chat with " + name + " (" + number + ").";
        return "Opened the " + (wa ? "WhatsApp" : "SMS") + " chat with " + name + " (" + number + "), the text typed in.";
    }

    /**
     * Opens the chat with a contact and reads it off the screen in the same step: no screenshot, no extra permission,
     * SMS or WhatsApp. "The address in Anna's last message" is then one step away.
     */
    String readChat(String from, String app) throws InterruptedException {
        String r = message(from, "", app);
        if (!r.startsWith("Opened")) return r;
        waitForScreenToSettle();
        java.util.List<String> lines = new java.util.ArrayList<>();
        collectTexts(getRootInActiveWindow(), lines);
        if (lines.isEmpty()) return r + " No messages could be read on screen: call look.";
        java.util.List<String> last = lines.subList(Math.max(0, lines.size() - 25), lines.size());
        return r.replaceFirst("\\.$", "") + ". On screen, top to bottom (the newest message is at the bottom, above the text field):\n- "
            + String.join("\n- ", last);
    }

    private static boolean hasEditable(AccessibilityNodeInfo n) {
        if (n == null) return false;
        if (n.isEditable()) return true;
        for (int i = 0; i < n.getChildCount(); i++) if (hasEditable(n.getChild(i))) return true;
        return false;
    }

    /** Every visible text in screen order, skipping the text field: what a person reads in a chat. */
    private static void collectTexts(AccessibilityNodeInfo n, java.util.List<String> out) {
        if (n == null || !n.isVisibleToUser() || n.isEditable()) return;
        CharSequence t = n.getText() != null ? n.getText() : n.getChildCount() == 0 ? n.getContentDescription() : null;
        if (t != null && t.toString().trim().length() > 1) out.add(t.toString().trim().replace('\n', ' '));
        for (int i = 0; i < n.getChildCount(); i++) collectTexts(n.getChild(i), out);
    }

    /** Taps the chat's Send button (SMS, WhatsApp, most messengers; English or German): by label or view id. */
    boolean tapSend() {
        AccessibilityNodeInfo send = findSend(getRootInActiveWindow());
        // The label often sits on an inner part: tap the nearest tappable parent.
        for (int up = 0; send != null && !send.isClickable() && up < 4; up++) send = send.getParent();
        return send != null && send.isEnabled() && send.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    }

    private static final java.util.regex.Pattern SEND_LABEL =
        java.util.regex.Pattern.compile("(?i)\\s*(send|senden|sms senden|send sms|send message|nachricht senden)\\b.*");

    private static AccessibilityNodeInfo findSend(AccessibilityNodeInfo n) {
        if (n == null) return null;
        CharSequence d = n.getContentDescription() != null ? n.getContentDescription() : n.getText();
        String id = n.getViewIdResourceName();
        if ((d != null && SEND_LABEL.matcher(d).matches())
                || (id != null && id.matches("(?i).*(:id/send|draft:send|send_button|sendbutton)\\b.*"))) return n;
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo hit = findSend(n.getChild(i));
            if (hit != null) return hit;
        }
        return null;
    }

    private boolean installed(String pkg) {
        try { getPackageManager().getPackageInfo(pkg, 0); return true; } catch (PackageManager.NameNotFoundException e) { return false; }
    }

    /** Best match for a spoken name among the phone's contacts: exact, then starts with, then contains, then sounds close. */
    private String[] findContact(String spoken) {
        String want = spoken.trim().toLowerCase();
        String[] exact = null, starts = null, part = null, close = null;
        try (android.database.Cursor c = getContentResolver().query(android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                new String[]{android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER}, null, null, null)) {
            while (c != null && c.moveToNext()) {
                String n = c.getString(0), num = c.getString(1);
                if (n == null || num == null) continue;
                String l = n.toLowerCase();
                String[] hit = {n, num};
                if (l.equals(want)) { exact = hit; break; }
                if (starts == null && (l.startsWith(want + " ") || l.split(" ")[0].equals(want))) starts = hit;
                else if (part == null && l.contains(want)) part = hit;
                else if (close == null && want.length() >= 3 && editDistance(l.split(" ")[0], want) <= Math.max(1, want.length() / 4)) close = hit;
            }
        }
        return exact != null ? exact : starts != null ? starts : part != null ? part : close;
    }

    /** Starts turn-by-turn in Maps. "Near me" makes Maps pick the nearest match and start at once (plain "pharmacy" lists them). */
    String navigate(String place, boolean nearest, String mode) {
        String q = place.trim() + (nearest ? " near me" : "");
        String m = mode == null ? "" : mode.startsWith("walk") ? "&mode=w" : mode.startsWith("bi") ? "&mode=b" : "";
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(q) + m))
                .setPackage("com.google.android.apps.maps").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            return "Google Maps is not installed: " + e.getMessage();
        }
        for (int i = 0; i < 10; i++) { // a first trip asks for location: hand that back, it needs one tap
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return "Stopped."; }
            for (android.view.accessibility.AccessibilityWindowInfo w : getWindows()) {
                CharSequence t = w.getTitle();
                if (t != null && t.toString().matches("(?is).*(allow|zulassen|erlauben).*(location|standort).*"))
                    return "Maps asks to use location: tap \"While using the app\" (or \"Bei Nutzung der App\"), then you are done.";
            }
        }
        return "Navigation started";
    }

    String openUrl(String url) {
        if (!url.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:.*")) url = "https://" + url; // keep tel:, sms:, geo:, mailto:
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return "Opened " + url + ".";
        } catch (Exception e) {
            return "Could not open " + url + ": " + e.getMessage();
        }
    }

    // --- Direct actions: one step instead of tapping through screens ---

    String media(String action) {
        int key;
        switch (action) {
            case "play": key = android.view.KeyEvent.KEYCODE_MEDIA_PLAY; break;
            case "pause": key = android.view.KeyEvent.KEYCODE_MEDIA_PAUSE; break;
            case "next": key = android.view.KeyEvent.KEYCODE_MEDIA_NEXT; break;
            case "previous": key = android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS; break;
            case "stop": key = android.view.KeyEvent.KEYCODE_MEDIA_STOP; break;
            default: key = android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
        }
        android.media.AudioManager audio = getSystemService(android.media.AudioManager.class);
        audio.dispatchMediaKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, key));
        audio.dispatchMediaKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, key));
        return "Sent " + action + " to the media player.";
    }

    /** +1 louder, -1 quieter, 0 mute/unmute. */
    String volumeStep(int direction) {
        android.media.AudioManager audio = getSystemService(android.media.AudioManager.class);
        int adjust = direction > 0 ? android.media.AudioManager.ADJUST_RAISE
                : direction < 0 ? android.media.AudioManager.ADJUST_LOWER : android.media.AudioManager.ADJUST_TOGGLE_MUTE;
        for (int i = 0; i < (direction == 0 ? 1 : 2); i++) // two notches: one is barely audible
            audio.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, adjust, 0);
        int max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        return "Volume " + Math.round(100f * audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) / max) + "%";
    }

    /** Most of a page down (or up), from the middle. Slow enough not to fling: it stops where it says. */
    String scroll(boolean down) {
        android.graphics.Rect s = getSystemService(android.view.WindowManager.class).getMaximumWindowMetrics().getBounds();
        int x = s.width() / 2, top = s.height() * 25 / 100, bottom = s.height() * 75 / 100;
        return surelyScroll(down, x, top, bottom, 450) ? (down ? "Scrolled down." : "Scrolled up.") : "Nothing here scrolls that way.";
    }

    /**
     * A visible swipe like a finger; if the page didn't move (the app ignored it, or it hit an edge case), the
     * page is scrolled directly instead. Either way the content moves.
     */
    private boolean surelyScroll(boolean down, int x, int top, int bottom, int ms) {
        String before = layout();
        if (down) swipe(x, bottom, x, top, ms); else swipe(x, top, x, bottom, ms);
        // Judge by what is on screen, not by scroll events: Chrome often sends none, and an ad carousel sends its own.
        for (int i = 0; i < 6; i++) {
            try { Thread.sleep(60); } catch (InterruptedException e) { return false; }
            if (!layout().equals(before)) return true;
        }
        AccessibilityNodeInfo list = biggestScrollable(getRootInActiveWindow());
        boolean moved = list != null && list.performAction(down
                ? AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.getId()
                : AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.getId());
        Trace.log("swipe didn't scroll; direct scroll " + (moved ? "worked" : "found nothing"));
        return moved;
    }

    /** Where the first few texts on screen sit: changes when the page moves. */
    private String layout() {
        StringBuilder b = new StringBuilder();
        layout(getRootInActiveWindow(), b, new int[] {0});
        return b.toString();
    }

    private static void layout(AccessibilityNodeInfo n, StringBuilder b, int[] count) {
        if (n == null || count[0] >= 30) return;
        CharSequence t = n.getText() != null ? n.getText() : n.getContentDescription();
        if (t != null && t.length() > 0 && n.isVisibleToUser()) {
            Rect r = new Rect();
            n.getBoundsInScreen(r);
            b.append(r.top).append(':').append(t, 0, Math.min(t.length(), 20)).append('|');
            count[0]++;
        }
        for (int i = 0; i < n.getChildCount(); i++) layout(n.getChild(i), b, count);
    }

    private static AccessibilityNodeInfo biggestScrollable(AccessibilityNodeInfo node) {
        if (node == null) return null;
        AccessibilityNodeInfo best = node.isScrollable() && node.isVisibleToUser() ? node : null;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo c = biggestScrollable(node.getChild(i));
            if (c != null && (best == null || area(c) > area(best))) best = c;
        }
        return best;
    }

    private static long area(AccessibilityNodeInfo n) {
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        return (long) r.width() * r.height();
    }

    private volatile Thread autoScroll;

    /** Keeps scrolling, a steady half page at a time, until stopAutoScroll ("stop"). */
    String startAutoScroll(boolean down) {
        stopAutoScroll();
        Thread t = new Thread(() -> {
            android.graphics.Rect s = getSystemService(android.view.WindowManager.class).getMaximumWindowMetrics().getBounds();
            int x = s.width() / 2, from = s.height() * 62 / 100, to = s.height() * 38 / 100;
            int stuck = 0;
            while (autoScroll == Thread.currentThread()) {
                // The end of the page: stop by itself instead of swiping forever.
                stuck = surelyScroll(down, x, to, from, 700) ? 0 : stuck + 1;
                if (stuck >= 2) { if (autoScroll == Thread.currentThread()) autoScroll = null; say("End of the page.", 1500); return; }
                try { Thread.sleep(1100); } catch (InterruptedException e) { return; } // time to read
            }
        }, "auto-scroll");
        autoScroll = t;
        t.start();
        return "Scrolling " + (down ? "down" : "up") + ". Say stop.";
    }

    /**
     * Reads a feed: scrolls by itself a page at a time, sends each page's new posts to pick (Claude), and says what it
     * picks aloud, until "stop" or the end. Runs as the auto-scroll, so everything that stops scrolling stops this.
     */
    String startReading(java.util.function.Function<java.util.List<String>, java.util.List<String>> pick) {
        stopAutoScroll();
        android.graphics.Rect s = getSystemService(android.view.WindowManager.class).getMaximumWindowMetrics().getBounds();
        int x = s.width() / 2, top = s.height() * 25 / 100, bottom = s.height() * 80 / 100;
        for (int wait = 0; wait < 8 && postsOnScreen().size() < 3; wait++) { // the feed is still loading
            try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return "Stopped."; }
        }
        // A cookie banner, an "open in the app" sheet or a sign-in nag blocks the feed: hand it back to be cleared first.
        if (!surelyScroll(true, x, top, bottom, 600) || !surelyScroll(false, x, top, bottom, 600))
            return "The feed won't scroll: something is in the way (a cookie banner, a pop-up, an \"open in app\" or sign-in "
                + "sheet). Close it (for cookies: reject optional ones), then call read_feed again.";
        Thread t = new Thread(() -> {
            java.util.Set<String> seen = new java.util.HashSet<>();
            int stuck = 0;
            for (int page = 0; page < 60 && autoScroll == Thread.currentThread(); page++) {
                java.util.List<String> fresh = new java.util.ArrayList<>();
                for (String p : postsOnScreen()) if (seen.add(p)) fresh.add(p);
                Trace.log("feed page " + (page + 1) + ": " + fresh.size() + " new posts");
                if (!fresh.isEmpty()) {
                    try {
                        for (String line : pick.apply(fresh)) {
                            if (autoScroll != Thread.currentThread()) return;
                            show(line);
                            Trace.log("feed says: " + line);
                            Mouth.speak(this, line);
                            Thread.sleep(400);
                            while (Mouth.busy() && autoScroll == Thread.currentThread()) Thread.sleep(150); // read it out before moving on
                        }
                    } catch (InterruptedException e) { return; }
                    catch (Exception e) { Trace.log("feed: " + e.getMessage()); }
                }
                if (autoScroll != Thread.currentThread()) return;
                stuck = surelyScroll(true, x, top, bottom, 600) ? 0 : stuck + 1;
                if (stuck >= 2) break;
                try { Thread.sleep(700); } catch (InterruptedException e) { return; }
            }
            if (autoScroll == Thread.currentThread()) { autoScroll = null; say("That's the end of the feed.", 2000); }
        }, "feed-reader");
        autoScroll = t;
        t.start();
        return "Reading.";
    }

    /** The readable posts on screen: every text of 30+ characters in the app's window (not Pilot's own bubble). */
    private java.util.List<String> postsOnScreen() {
        java.util.List<String> out = new java.util.ArrayList<>();
        collectText(getRootInActiveWindow(), out, 0);
        return out;
    }

    private static void collectText(AccessibilityNodeInfo n, java.util.List<String> out, int depth) {
        if (n == null || depth > 60 || !n.isVisibleToUser()) return;
        CharSequence t = n.getText() != null ? n.getText() : n.getContentDescription();
        if (t != null && t.length() >= 30 && out.size() < 40) out.add(t.toString().trim());
        for (int i = 0; i < n.getChildCount(); i++) collectText(n.getChild(i), out, depth + 1);
    }

    void stopAutoScroll() { Thread t = autoScroll; autoScroll = null; if (t != null) t.interrupt(); }

    boolean isAutoScrolling() { return autoScroll != null; }

    /** Screen brightness 0-100. Needs the one-time "Modify system settings" permission. */
    String brightness(int percent) {
        if (!android.provider.Settings.System.canWrite(this)) {
            openWriteSettings();
            return "Allow Voice Pilot to modify system settings (one time), then ask again.";
        }
        android.content.ContentResolver cr = getContentResolver();
        android.provider.Settings.System.putInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
                android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
        int p = Math.max(0, Math.min(100, percent));
        // Eyes see brightness roughly on a square curve: 50% should look half as bright, not almost full.
        android.provider.Settings.System.putInt(cr, android.provider.Settings.System.SCREEN_BRIGHTNESS,
                Math.max(1, Math.round(255 * (p / 100f) * (p / 100f))));
        return "Brightness " + p + "%.";
    }

    /** +1 brighter, -1 darker, by a clearly visible step. */
    String brightnessStep(int direction) { return brightness(currentBrightness() + direction * 20); }

    private int currentBrightness() {
        int raw = android.provider.Settings.System.getInt(getContentResolver(), android.provider.Settings.System.SCREEN_BRIGHTNESS, 128);
        return Math.round(100 * (float) Math.sqrt(raw / 255f));
    }

    private void openWriteSettings() {
        startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + getPackageName()))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    String volume(int percent) {
        android.media.AudioManager audio = getSystemService(android.media.AudioManager.class);
        int max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, Math.round(max * Math.max(0, Math.min(100, percent)) / 100f), 0);
        return "Media volume set to " + percent + "%.";
    }

    String alarm(int hour, int minute, String label) {
        return launch(new Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
                .putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour).putExtra(android.provider.AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label).putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true),
                "Alarm set for " + hour + ":" + String.format(java.util.Locale.ROOT, "%02d", minute) + ".");
    }

    String timer(int seconds, String label) {
        return launch(new Intent(android.provider.AlarmClock.ACTION_SET_TIMER)
                .putExtra(android.provider.AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label).putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true),
                "Timer set for " + seconds + " seconds.");
    }

    String flashlight(boolean on) {
        try {
            android.hardware.camera2.CameraManager cams = getSystemService(android.hardware.camera2.CameraManager.class);
            for (String id : cams.getCameraIdList()) {
                Boolean flash = cams.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (Boolean.TRUE.equals(flash)) { cams.setTorchMode(id, on); return "Flashlight " + (on ? "on." : "off."); }
            }
            return "No flashlight found.";
        } catch (Exception e) {
            return "Flashlight failed: " + e.getMessage();
        }
    }

    private String launch(Intent intent, String ok) {
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return ok;
        } catch (Exception e) {
            return "Failed: " + e.getMessage();
        }
    }

    private void onMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) r.run(); else main.post(r);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        overlay.hide();
        instance = null;
        return super.onUnbind(intent);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        // Our own bubble and cursor change every step; they must not count as the app still moving.
        if (getPackageName().contentEquals(String.valueOf(event.getPackageName()))) return;
        lastChange = System.currentTimeMillis();
    }
    @Override public void onInterrupt() {}

    /**
     * True when what Pilot just heard is already written in a text box on screen: you are dictating to
     * another app (Claude, WhatsApp, the keyboard's mic), not talking to Pilot. Free: no AI, no screenshot.
     */
    boolean dictatedOnScreen(String heard) {
        java.util.Set<String> said = words(heard);
        if (said.size() < 4) return false; // too short to tell
        try {
            for (android.view.accessibility.AccessibilityWindowInfo w : getWindows()) {
                if (w.getType() == android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue; // our own bubble
                AccessibilityNodeInfo root = w.getRoot();
                if (root != null && holdsMost(root, said, 0)) return true;
            }
        } catch (RuntimeException e) { return false; } // the screen changed under us: assume not
        return false;
    }

    private static boolean holdsMost(AccessibilityNodeInfo node, java.util.Set<String> said, int depth) {
        if (depth > 40) return false;
        CharSequence text = node.getText();
        // Only text boxes: dictation lands there. A button or label that happens to share the words ("tap While using
        // the app") is the user talking to Pilot about the screen.
        if (text != null && text.length() > 10 && node.isEditable()) {
            java.util.Set<String> shown = words(text.toString());
            int hits = 0;
            for (String w : said) if (shown.contains(w)) hits++;
            if (hits >= said.size() * 0.6) return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null && holdsMost(child, said, depth + 1)) return true;
        }
        return false;
    }

    private static java.util.Set<String> words(String s) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (String w : s.toLowerCase(java.util.Locale.ROOT).split("[^\\p{L}\\p{N}']+")) if (w.length() > 1) out.add(w);
        return out;
    }
}
