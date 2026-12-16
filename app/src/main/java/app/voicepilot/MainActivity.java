package app.voicepilot;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.TypefaceSpan;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Home screen, one page on any phone, light or dark. Top to bottom: name and live status; six tiles, one
 * tap each (hands-free, voice, language, theme, key, accessibility); the activity feed, which takes
 * whatever height is left; and the power bar at the bottom, where the thumb is.
 */
public class MainActivity extends Activity {
    private static final int ON1 = 0xFF7C5CFF, ON2 = 0xFF3D8BFF, GOOD = 0xFF34D399, WARN = 0xFFFFB020;
    private static final String[] THEMES = {"Auto", "Light", "Dark"};

    /** Colours for one theme. */
    private record Palette(int bg, int surface, int edge, int text, int muted) {}
    private static final Palette DARK = new Palette(0xFF0A0D18, 0xFF141A2C, 0xFF232B45, 0xFFF2F4FF, 0xFF8A93B5);
    private static final Palette LIGHT = new Palette(0xFFF4F5FA, 0xFFFFFFFF, 0xFFE3E6F0, 0xFF10132A, 0xFF6B7290);

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() { public void run() { refresh(); main.postDelayed(this, 1000); } };
    private Palette c;
    private boolean dark;
    private TextView statusPill, feed, powerTitle, powerHint;
    private LinearLayout power;
    private OrbView orb;
    private final Tile[] tiles = new Tile[6];

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Crash.install(this);
        dark = isDark(this);
        c = dark ? DARK : LIGHT;
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(c.bg);
        // Keep clear of the status bar, camera cutout and gesture bar on every phone.
        page.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left + dp(16), bars.top + dp(8), bars.right + dp(16), bars.bottom + dp(12));
            return WindowInsets.CONSUMED;
        });

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(4), dp(6), dp(4), dp(14));
        TextView name = text("Pilot", 28, c.text, true);
        name.setLetterSpacing(-0.02f);
        head.addView(name);
        TextView version = text("v" + versionName(), 13, c.muted, false);
        version.setPadding(dp(8), dp(10), 0, 0);
        head.addView(version, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        statusPill = text("", 13, c.muted, false);
        statusPill.setPadding(dp(12), dp(6), dp(12), dp(6));
        statusPill.setBackground(box(c.surface, c.edge, 20));
        head.addView(statusPill);
        page.addView(head);

        GridLayout grid = new GridLayout(this);
        grid.setColumnCount(2);
        tiles[0] = new Tile("HANDS-FREE", () -> Agent.setAlwaysListening(this, !Agent.alwaysListening(this)));
        tiles[1] = new Tile("VOICE REPLIES", () -> { boolean on = !Agent.speakReplies(this); Agent.setSpeakReplies(this, on); if (!on) Mouth.hush(); });
        tiles[2] = new Tile("LANGUAGE", this::nextLanguage);
        tiles[3] = new Tile("THEME", this::nextTheme);
        tiles[4] = new Tile("CLAUDE KEY", this::askForKey);
        tiles[5] = new Tile("ACCESSIBILITY", () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        for (int i = 0; i < tiles.length; i++) {
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams(GridLayout.spec(i / 2), GridLayout.spec(i % 2, 1f));
            lp.width = 0;
            lp.height = dp(68);
            lp.setMargins(i % 2 == 0 ? 0 : dp(4), i < 2 ? 0 : dp(8), i % 2 == 0 ? dp(4) : 0, 0);
            grid.addView(tiles[i].view, lp);
        }
        page.addView(grid);

        // Activity: fills the leftover height, so small phones show fewer lines instead of scrolling the page.
        LinearLayout act = new LinearLayout(this);
        act.setOrientation(LinearLayout.VERTICAL);
        act.setPadding(dp(14), dp(14), dp(14), dp(6));
        act.setBackground(box(c.surface, c.edge, 20));
        act.addView(caption("ACTIVITY"));
        feed = text("", 14, c.text, false);
        feed.setLineSpacing(dp(6), 1f);
        feed.setTextIsSelectable(true);
        ScrollView feedScroll = new ScrollView(this);
        feedScroll.setPadding(0, dp(8), 0, 0);
        feedScroll.addView(feed);
        act.addView(feedScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        actLp.topMargin = dp(12);
        page.addView(act, actLp);

        power = new LinearLayout(this);
        power.setGravity(Gravity.CENTER_VERTICAL);
        power.setPadding(dp(10), 0, dp(20), 0);
        orb = new OrbView(this);
        orb.compact();
        power.addView(orb, new LinearLayout.LayoutParams(dp(60), dp(60)));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPadding(dp(12), 0, 0, 0);
        powerTitle = text("", 20, Color.WHITE, true);
        powerHint = text("", 13, Color.WHITE, false);
        words.addView(powerTitle);
        words.addView(powerHint);
        power.addView(words);
        power.setOnClickListener(v -> onPower());
        LinearLayout.LayoutParams powerLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(76));
        powerLp.topMargin = dp(12);
        page.addView(power, powerLp);

        setContentView(page);
        // Only after setContentView: before it the window has no bars to colour (that crashed 0.46-0.47 on open).
        int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        getWindow().getInsetsController().setSystemBarsAppearance(dark ? 0 : light, light);
    }

    @Override protected void onResume() { super.onResume(); startIfRequested(); main.post(tick); }
    // Already on screen: the test door's start arrives here instead of onResume.
    @Override protected void onNewIntent(Intent intent) { super.onNewIntent(intent); startIfRequested(); }
    private void startIfRequested() {
        if (TestDoor.startRequested && !ListenService.running) { TestDoor.startRequested = false; onPower(); }
        if (PilotService.contactsWanted && checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            PilotService.contactsWanted = false; // Pilot asked to message someone by name: one system prompt, then back to work
            requestPermissions(new String[]{Manifest.permission.READ_CONTACTS}, 2);
        }
    }
    @Override protected void onPause() { main.removeCallbacks(tick); super.onPause(); }

    // --- State ---

    private void refresh() {
        boolean on = ListenService.running, access = PilotService.instance != null, key = !Agent.apiKey(this).isEmpty();
        tiles[0].show(Agent.alwaysListening(this) ? "On" : "Off", Agent.alwaysListening(this), false);
        tiles[1].show(Agent.speakReplies(this) ? "On" : "Off", Agent.speakReplies(this), false);
        tiles[2].show(Language.current(this).label, false, false);
        tiles[3].show(THEMES[theme(this)], false, false);
        tiles[4].show(key ? "Saved ✓" : "Add key", false, !key);
        tiles[5].show(access ? "On ✓" : "Off · fix", false, !access);

        String status = !access || !key ? "Needs setup" : on ? "Listening" : "Asleep";
        SpannableStringBuilder pill = new SpannableStringBuilder("● " + status);
        pill.setSpan(new ForegroundColorSpan(!access || !key ? WARN : on ? GOOD : c.muted), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        statusPill.setText(pill);

        orb.setActive(on);
        powerTitle.setText(on ? "Listening" : !access ? "Switch me on" : !key ? "Add your key" : "Asleep");
        powerHint.setText(on ? "Just talk · tap to stop" : !access ? "Tap, then turn on Voice Pilot" : !key ? "Tap to paste your Claude key" : "Tap to wake Pilot");
        if (on || !access || !key) {
            GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, on ? new int[]{ON1, ON2} : new int[]{0xFFFF8A3D, WARN});
            g.setCornerRadius(dp(38));
            power.setBackground(g);
            powerTitle.setTextColor(Color.WHITE);
            powerHint.setTextColor(0xD9FFFFFF);
        } else {
            power.setBackground(box(c.surface, c.edge, 38));
            powerTitle.setTextColor(c.text);
            powerHint.setTextColor(c.muted);
        }
        showFeed();
    }

    /** Newest first; the time is small and grey, the words are what matter. */
    private void showFeed() {
        String crash = Crash.last(this);
        SpannableStringBuilder b = new SpannableStringBuilder();
        if (crash != null) {
            b.append("Last crash: ").append(crash).append("\n");
            b.setSpan(new ForegroundColorSpan(WARN), 0, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        String log = Trace.dump();
        if (log.startsWith("(")) {
            int s = b.length();
            b.append("What Pilot hears and does shows up here.");
            b.setSpan(new ForegroundColorSpan(c.muted), s, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else for (String line : log.split("\n")) {
            int cut = line.indexOf("  ");
            int s = b.length();
            b.append(cut > 0 ? line.substring(0, cut) : "").append("  ");
            b.setSpan(new ForegroundColorSpan(c.muted), s, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            b.setSpan(new TypefaceSpan("monospace"), s, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            b.append(cut > 0 ? line.substring(cut + 2) : line).append("\n");
        }
        if (!b.toString().equals(feed.getText().toString())) feed.setText(b);
    }

    private String versionName() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (PackageManager.NameNotFoundException e) { return "?"; }
    }

    // --- Actions ---

    private void onPower() {
        power.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
        power.animate().scaleX(0.97f).scaleY(0.97f).setDuration(80).withEndAction(
                () -> power.animate().scaleX(1f).scaleY(1f).setDuration(200).start()).start();
        if (ListenService.running) { stopService(new Intent(this, ListenService.class)); refresh(); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}, 1);
            return;
        }
        if (PilotService.instance == null) {
            Toast.makeText(this, "Turn on Voice Pilot. Greyed out? App info › ⋮ › Allow restricted settings.", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }
        if (Agent.apiKey(this).isEmpty()) { askForKey(); return; }
        // Don't touch ListenService.running here: the service sets it, and skips starting if it's already set.
        startForegroundService(new Intent(this, ListenService.class));
        refresh();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        // Only the microphone request starts Pilot; contacts (code 2) is asked mid-task and must not toggle it.
        if (code == 1 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) onPower();
        if (code == 2) moveTaskToBack(true); // back to where the user was; Pilot carries on with the message
    }

    private void nextLanguage() {
        Language[] all = Language.values();
        Language.set(this, all[(Language.current(this).ordinal() + 1) % all.length]);
        if (ListenService.running) { // listen in the new language from now on
            stopService(new Intent(this, ListenService.class));
            startForegroundService(new Intent(this, ListenService.class));
        }
    }

    private void nextTheme() {
        getSharedPreferences("settings", MODE_PRIVATE).edit().putInt("theme", (theme(this) + 1) % THEMES.length).apply();
        if (isDark(this) != dark) recreate();
    }

    private static int theme(Context ctx) { return ctx.getSharedPreferences("settings", MODE_PRIVATE).getInt("theme", 0); }

    private static boolean isDark(Context ctx) {
        int t = theme(ctx);
        if (t != 0) return t == 2;
        return (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private void askForKey() {
        EditText key = new EditText(this);
        key.setHint(Agent.apiKey(this).isEmpty() ? "Paste your Claude API key" : "Paste a new key to replace");
        key.setSingleLine(true);
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        key.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL)); // the password type switches to monospace
        key.setTextColor(dark ? 0xFFF2F4FF : 0xFF10132A);                 // the dialog follows the theme; the defaults didn't
        key.setHintTextColor(dark ? 0xFF8A93B5 : 0xFF6B7290);
        LinearLayout holder = new LinearLayout(this);
        holder.setPadding(dp(22), dp(8), dp(22), 0);
        holder.addView(key, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this, dark ? android.R.style.Theme_DeviceDefault_Dialog_Alert : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
                .setTitle("Claude API key")
                .setMessage("Stays on this phone. Only sent to Anthropic.")
                .setView(holder)
                .setPositiveButton("Save", (d, w) -> {
                    String k = key.getText().toString().trim();
                    if (!k.isEmpty()) Agent.saveApiKey(this, k);
                    refresh();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // --- Building blocks ---

    /** A square-ish tap target: small caption, big value. Filled with colour when it is switched on. */
    private class Tile {
        final LinearLayout view = new LinearLayout(MainActivity.this);
        final TextView cap, value;

        Tile(String caption, Runnable onTap) {
            view.setOrientation(LinearLayout.VERTICAL);
            view.setGravity(Gravity.CENTER_VERTICAL);
            view.setPadding(dp(14), 0, dp(10), 0);
            cap = caption(caption);
            value = text("", 18, c.text, true);
            value.setSingleLine(true);
            value.setPadding(0, dp(4), 0, 0);
            view.addView(cap);
            view.addView(value);
            view.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                onTap.run();
                refresh();
            });
        }

        void show(String text, boolean on, boolean warn) {
            value.setText(text);
            if (on) {
                GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{ON1, ON2});
                g.setCornerRadius(dp(20));
                view.setBackground(g);
            } else view.setBackground(box(c.surface, warn ? WARN : c.edge, 20));
            value.setTextColor(on ? Color.WHITE : warn ? WARN : c.text);
            cap.setTextColor(on ? 0xB3FFFFFF : c.muted);
        }
    }

    private TextView caption(String s) {
        TextView t = text(s, 11, c.muted, true);
        t.setLetterSpacing(0.1f);
        return t;
    }

    private GradientDrawable box(int fill, int stroke, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setStroke(dp(1), stroke);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(Typeface.create(bold ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return t;
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
