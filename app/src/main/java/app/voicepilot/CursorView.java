package app.voicepilot;

import android.content.Context;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.animation.ValueAnimator;
import android.view.View;

/** A small mouse-pointer arrow whose glow shows what Voice Pilot is doing: colour = state, pulsing = busy. */
class CursorView extends View {
    private static final int SIZE_DP = 40;

    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrow = new Path();
    private final float d;
    private final ValueAnimator pulse = ValueAnimator.ofFloat(0.35f, 1f);

    CursorView(Context ctx) {
        super(ctx);
        d = ctx.getResources().getDisplayMetrics().density;
        setLayerType(LAYER_TYPE_SOFTWARE, null); // blur needs software drawing
        glow.setColor(0xCC5B7CFF);
        glow.setMaskFilter(new BlurMaskFilter(8 * d, BlurMaskFilter.Blur.NORMAL));
        fill.setColor(Color.WHITE);
        edge.setColor(0xFF2A3A8C);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(1.5f * d);
        edge.setStrokeJoin(Paint.Join.ROUND);

        pulse.setDuration(600);
        pulse.setRepeatMode(ValueAnimator.REVERSE);
        pulse.setRepeatCount(ValueAnimator.INFINITE);
        pulse.addUpdateListener(a -> { glow.setAlpha(Math.round((float) a.getAnimatedValue() * 255)); invalidate(); });

        // Classic pointer shape on a 24-unit grid, offset so the glow has room.
        float u = d, o = 8 * d;
        arrow.moveTo(o, o);
        arrow.lineTo(o, o + 20 * u);
        arrow.lineTo(o + 5 * u, o + 15 * u);
        arrow.lineTo(o + 9 * u, o + 23 * u);
        arrow.lineTo(o + 12 * u, o + 21.5f * u);
        arrow.lineTo(o + 8 * u, o + 14 * u);
        arrow.lineTo(o + 15 * u, o + 14 * u);
        arrow.close();
    }

    private float level; // your voice, 0..1, smoothed: the glow swells as you speak

    /** Called ~30 times a second while the mic hears something: instant, visible proof it hears you. */
    void setLevel(float target) {
        level = target <= 0 ? 0 : target > level ? target : level * 0.8f + target * 0.2f; // jump up, ease down; 0 = done
        invalidate();
    }

    void setGlow(int color, boolean pulsing) {
        glow.setColor(color);
        if (pulsing) { if (!pulse.isRunning()) pulse.start(); }
        else { pulse.cancel(); glow.setAlpha(255); }
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() { pulse.cancel(); super.onDetachedFromWindow(); }

    @Override
    protected void onMeasure(int w, int h) {
        int px = Math.round(SIZE_DP * d);
        setMeasuredDimension(px, px);
    }

    @Override
    protected void onDraw(Canvas c) {
        if (level > 0.02f) {
            float s = 1 + level * 0.9f, cx = 14 * d, cy = 20 * d;
            c.save();
            c.scale(s, s, cx, cy);
            c.drawPath(arrow, glow);
            c.restore();
        }
        c.drawPath(arrow, glow);
        c.drawPath(arrow, fill);
        c.drawPath(arrow, edge);
    }
}
