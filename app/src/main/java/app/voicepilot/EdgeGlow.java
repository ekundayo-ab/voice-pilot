package app.voicepilot;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SweepGradient;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * A flowing band of colour around the whole screen, like light leaking in at the edges. It swells with your
 * voice while you talk, shimmers warm while Claude thinks, and glows cool while Pilot acts. Drawn in a few soft
 * strokes on the GPU (no blur pass), so it costs almost nothing.
 */
class EdgeGlow extends View {
    private static final int[] VOICE = {0xFF7C5CFF, 0xFF00D4FF, 0xFF3CF0A0, 0xFFFF5CA8, 0xFF7C5CFF};
    private static final int[] THINK = {0xFFFFB020, 0xFFFF5CA8, 0xFF7C5CFF, 0xFFFFB020};
    private static final int[] ACT = {0xFF00D4FF, 0xFF5B7CFF, 0xFF7C5CFF, 0xFF00D4FF};

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix spin = new Matrix();
    private final RectF edge = new RectF();
    private final ValueAnimator clock = ValueAnimator.ofFloat(0f, 360f);
    private final float d;
    private int[] colors = VOICE;
    private float base, level, shown; // base: how strongly the state glows; level: your voice; shown: eased total
    private float angle;

    EdgeGlow(Context ctx) {
        super(ctx);
        d = ctx.getResources().getDisplayMetrics().density;
        paint.setStyle(Paint.Style.STROKE);
        clock.setDuration(3200);
        clock.setRepeatCount(ValueAnimator.INFINITE);
        clock.setInterpolator(new LinearInterpolator());
        clock.addUpdateListener(a -> { angle = (float) a.getAnimatedValue(); step(); });
    }

    void setState(Overlay.State state) {
        switch (state) {
            case LISTENING: colors = VOICE; base = 0.55f; break;
            case THINKING: colors = THINK; base = 0.45f; break;
            case ACTING: colors = ACT; base = 0.35f; break;
            default: base = 0f;
        }
        paint.setShader(null); // rebuilt with the new colours on the next frame
        wake();
    }

    /** Your voice, 0..1. */
    void setLevel(float l) { level = l; wake(); }

    private void wake() { if (!clock.isRunning() && (base > 0 || level > 0 || shown > 0.01f)) clock.start(); }

    private void step() {
        float target = Math.min(1f, base + level * 0.6f);
        shown += (target - shown) * (target > shown ? 0.45f : 0.08f); // swell fast, fade slowly
        if (shown < 0.01f && target == 0) { shown = 0; clock.cancel(); }
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        if (shown <= 0) return;
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        if (paint.getShader() == null) paint.setShader(new SweepGradient(cx, cy, colors, null));
        spin.setRotate(angle, cx, cy);
        paint.getShader().setLocalMatrix(spin);
        // Three passes, wide and faint to thin and bright: reads as a glow without a blur.
        float[] widths = {26, 14, 5}, alphas = {0.22f, 0.45f, 1f};
        for (int i = 0; i < 3; i++) {
            float w = widths[i] * d * (0.55f + shown * 0.7f);
            paint.setStrokeWidth(w);
            paint.setAlpha(Math.round(255 * alphas[i] * shown));
            edge.set(0, 0, getWidth(), getHeight());
            c.drawRect(edge, paint); // square: the screen's own rounded corners trim it, so it fills them exactly
        }
    }

    @Override
    protected void onDetachedFromWindow() { clock.cancel(); super.onDetachedFromWindow(); }
}
