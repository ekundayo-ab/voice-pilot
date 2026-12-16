package app.voicepilot;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * Everything Voice Pilot shows on top of other apps: the glowing cursor, the text bubble to its right,
 * and Claude's drawings.
 *
 * Smoothness: all of it lives in ONE full-screen, see-through, untouchable window, and moves by view
 * translation (drawn by the GPU). Re-placing windows every frame is what made earlier versions janky.
 * A second, invisible window sits exactly over the cursor and bubble so you can drag them; it is only
 * re-placed when they come to rest, never during an animation.
 */
class Overlay {
    private static final int BUBBLE_MS = 5000;
    private static final int FADE_MS = 160;

    private final Context ctx;
    private final WindowManager wm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable hideBubble = this::hideBubble;

    private final FrameLayout stage;
    private final WindowManager.LayoutParams stageParams;
    private final View handle;
    private final WindowManager.LayoutParams handleParams;
    private final CursorView cursor;
    private final TextView bubble;
    private final GradientDrawable bubbleBg;
    private final SvgCanvas drawing;
    private final EdgeGlow glow;
    private boolean shown, working;

    Overlay(Context ctx) {
        this.ctx = ctx;
        wm = ctx.getSystemService(WindowManager.class);

        drawing = new SvgCanvas(ctx, (x, y) -> setTip(x, y)); // the cursor follows the pen
        cursor = new CursorView(ctx);
        glow = new EdgeGlow(ctx);
        bubble = new TextView(ctx);
        bubble.setTextColor(Color.WHITE);
        bubble.setTextSize(17);
        bubble.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        bubble.setLineSpacing(0, 1.1f);
        bubble.setMaxWidth(dp(280));
        bubble.setPadding(dp(18), dp(12), dp(18), dp(13));
        // Deep glass with a violet-to-cyan rim, lifted off the page by a soft shadow.
        bubbleBg = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xF21B1440, 0xF20C1A2E});
        bubbleBg.setCornerRadius(dp(22));
        bubbleBg.setStroke(dp(1.5f), 0xCC8B7CFF);
        bubble.setBackground(bubbleBg);
        bubble.setElevation(dp(10));
        bubble.setVisibility(View.GONE);
        // The bubble's size changes with its text; re-place it (and the drag area) once it is measured.
        bubble.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> { placeBubble(); placeHandle(); });

        stage = new FrameLayout(ctx);
        stage.addView(glow, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        stage.addView(drawing, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        stage.addView(cursor, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        stage.addView(bubble, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        stageParams = params(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        stageParams.width = WindowManager.LayoutParams.MATCH_PARENT;
        stageParams.height = WindowManager.LayoutParams.MATCH_PARENT;

        handle = new View(ctx);
        handle.setOnTouchListener(new Drag());
        handleParams = params(0);

        setTip(dp(40), dp(300));
    }

    private WindowManager.LayoutParams params(int flags) {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                flags | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.START;
        // Screen pixel 0,0 is the window's 0,0, even on phones with a camera notch.
        p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        return p;
    }

    void show() {
        setState(State.IDLE);
        if (shown) return;
        wm.addView(stage, stageParams);
        wm.addView(handle, handleParams);
        shown = true;
        placeHandle();
    }

    void hide() {
        if (!shown) return;
        main.removeCallbacksAndMessages(null);
        drawing.clear();
        bubble.setVisibility(View.GONE);
        wm.removeView(handle);
        wm.removeView(stage);
        shown = false;
    }

    // --- State and text ---

    enum State {
        IDLE(0xCC5B7CFF, false),      // blue: waiting for "Pilot"
        LISTENING(0xEE34C759, true),  // green: hearing your request
        THINKING(0xEEFFB020, true),   // amber: Claude is deciding
        ACTING(0xEE5B7CFF, true);     // blue pulse: tapping / typing
        final int color; final boolean pulsing;
        State(int color, boolean pulsing) { this.color = color; this.pulsing = pulsing; }
    }

    /** Cursor, screen edge and bubble rim all take the same colour, so they read as one thing. */
    void setState(State state) {
        cursor.setGlow(state.color, state.pulsing);
        glow.setState(state);
        bubbleBg.setStroke(dp(state == State.IDLE ? 1.5f : 2f), state.color);
    }

    void setLevel(float level) { if (shown) { cursor.setLevel(level); glow.setLevel(level); } }

    /** Text that stays up until replaced (live transcript, current step). */
    void show(String text) { say(text, 0); }

    void say(String text) { say(text, BUBBLE_MS); }

    void say(String text, int hideAfterMs) {
        if (!shown) return;
        bubble.setText(text);
        main.removeCallbacks(hideBubble);
        if (bubble.getVisibility() != View.VISIBLE) {
            bubble.setAlpha(0f);
            bubble.setVisibility(View.VISIBLE);
            bubble.animate().alpha(1f).setDuration(FADE_MS).start();
        }
        if (hideAfterMs > 0) main.postDelayed(hideBubble, hideAfterMs);
    }

    private void hideBubble() {
        bubble.animate().alpha(0f).setDuration(FADE_MS).withEndAction(() -> {
            bubble.setVisibility(View.GONE);
            placeHandle();
        }).start();
    }

    // --- Cursor position (the tip of the arrow is the point that matters) ---

    private int tipX() { return Math.round(cursor.getTranslationX()) + dp(8); }
    private int tipY() { return Math.round(cursor.getTranslationY()) + dp(8); }

    /** Moves the cursor tip, kept on screen so the cursor can never be dragged out of reach. */
    private void setTip(float x, float y) {
        x = Math.max(dp(8), Math.min(x, screenW() - dp(32)));
        y = Math.max(dp(8), Math.min(y, screenH() - dp(32)));
        cursor.setTranslationX(x - dp(8));
        cursor.setTranslationY(y - dp(8));
        placeBubble();
    }

    // The stage covers the whole screen, so its size is the screen's (falls back before first layout).
    private int screenW() { return stage.getWidth() > 0 ? stage.getWidth() : ctx.getResources().getDisplayMetrics().widthPixels; }
    private int screenH() { return stage.getHeight() > 0 ? stage.getHeight() : ctx.getResources().getDisplayMetrics().heightPixels; }

    /**
     * Bubble on the right of the cursor, or on the left when the cursor is in the right part of the screen.
     * Its width is limited to the space on that side, so it never runs off the edge.
     */
    private void placeBubble() {
        int gap = dp(4), margin = dp(8);
        float cursorLeft = cursor.getTranslationX(), cursorRight = cursorLeft + dp(40);
        float spaceRight = screenW() - cursorRight - gap - margin, spaceLeft = cursorLeft - gap - margin;
        boolean onRight = spaceRight >= dp(200) || spaceRight >= spaceLeft;
        int maxWidth = (int) Math.max(dp(120), Math.min(dp(280), onRight ? spaceRight : spaceLeft));
        if (bubble.getMaxWidth() != maxWidth) bubble.setMaxWidth(maxWidth); // changes only when crossing sides
        float x = onRight ? cursorRight + gap : cursorLeft - gap - bubble.getWidth();
        float y = Math.min(cursor.getTranslationY() + dp(4), screenH() - bubble.getHeight() - margin);
        bubble.setTranslationX(Math.max(margin, Math.min(x, screenW() - bubble.getWidth() - margin)));
        bubble.setTranslationY(Math.max(margin, y));
    }

    /** Puts the invisible drag area over the cursor and bubble. Only when they are at rest. */
    private void placeHandle() {
        if (!shown) return;
        int left = Math.round(cursor.getTranslationX()), top = Math.round(cursor.getTranslationY());
        int right = left + Math.max(cursor.getWidth(), dp(40)), bottom = top + Math.max(cursor.getHeight(), dp(40));
        if (bubble.getVisibility() == View.VISIBLE) {
            left = Math.min(left, Math.round(bubble.getTranslationX()));
            top = Math.min(top, Math.round(bubble.getTranslationY()));
            right = Math.max(right, Math.round(bubble.getTranslationX()) + bubble.getWidth());
            bottom = Math.max(bottom, Math.round(bubble.getTranslationY()) + bubble.getHeight());
        }
        int pad = dp(10); // easier to grab than the exact pixels
        handleParams.x = left - pad;
        handleParams.y = top - pad;
        handleParams.width = right - left + 2 * pad;
        handleParams.height = bottom - top + 2 * pad;
        wm.updateViewLayout(handle, handleParams);
    }

    /** Puts the cursor's tip on a screen point at once. */
    void moveCursorTo(int x, int y) {
        if (!shown) return;
        setTip(x, y);
    }

    /** During one of Pilot's own gestures the touch must reach the app underneath, not the drag area. */
    void setCursorTouchable(boolean touchable) {
        if (!shown) return;
        working = !touchable;
        if (touchable) handleParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        else handleParams.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        placeHandle();
    }

    // --- Animations ---

    /** Glides the cursor tip to a screen point. Returns how long the glide takes, in ms. */
    int glideTo(int x, int y) { return glideTo(x, y, 220); } // visible, but never holding up the tap

    /** maxMs caps the glide, so fast play (games) isn't held up by the animation. */
    int glideTo(int x, int y, int maxMs) {
        if (!shown) return 0;
        float fromX = tipX(), fromY = tipY();
        double distance = Math.hypot(x - fromX, y - fromY);
        int ms = (int) Math.min(maxMs, 80 + distance / 6);
        if (ms <= 0) { setTip(x, y); return 0; }
        animate(ms, new DecelerateInterpolator(1.5f), t -> setTip(fromX + (x - fromX) * t, fromY + (y - fromY) * t));
        return ms;
    }

    /** Moves the cursor along a straight line over ms, e.g. while a swipe runs. */
    void follow(int x1, int y1, int x2, int y2, int ms) {
        if (!shown) return;
        animate(ms, new LinearInterpolator(), t -> setTip(x1 + (x2 - x1) * t, y1 + (y2 - y1) * t));
    }

    private interface Frame { void at(float t); }

    private void animate(int ms, android.animation.TimeInterpolator curve, Frame frame) {
        ValueAnimator a = ValueAnimator.ofFloat(0, 1).setDuration(ms);
        a.setInterpolator(curve);
        a.addUpdateListener(v -> frame.at((float) v.getAnimatedValue()));
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator anim) { placeHandle(); }
        });
        a.start();
    }

    /** Draws Claude's SVG (in screenshot pixels viewW x viewH) over the whole screen, traced live. */
    void drawSvg(String svg, int viewW, int viewH, java.util.function.Consumer<String> onDone) {
        if (!shown) { onDone.accept("The overlay is not showing."); return; }
        drawing.draw(svg, viewW, viewH, result -> { placeHandle(); onDone.accept(result); });
    }

    void streamSvg(String partialSvg, int viewW, int viewH) { if (shown) drawing.stream(partialSvg, viewW, viewH); }

    void clearDrawing() { drawing.clear(); }

    int dp(float v) { return Math.round(v * ctx.getResources().getDisplayMetrics().density); }

    /** Drag the cursor or the bubble: both move together. The drag area catches up when you let go. */
    private class Drag implements View.OnTouchListener {
        private float startX, startY, originX, originY;

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            if (working) return false;
            switch (e.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    startX = e.getRawX(); startY = e.getRawY();
                    originX = tipX(); originY = tipY();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    setTip(originX + e.getRawX() - startX, originY + e.getRawY() - startY);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    placeHandle();
                    return true;
            }
            return false;
        }
    }
}
