package app.voicepilot;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.view.View;
import android.view.animation.LinearInterpolator;

/** Pilot's face on the home screen: a slowly turning, breathing orb of light. Brighter and livelier when on. */
class OrbView extends View {
    private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG), core = new Paint(Paint.ANTI_ALIAS_FLAG),
            shine = new Paint(Paint.ANTI_ALIAS_FLAG), ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix spin = new Matrix();
    private final ValueAnimator clock = ValueAnimator.ofFloat(0f, 1f);
    private float t, energy = 0.4f, targetEnergy = 0.4f;
    private float size = 0.30f, glow = 1.9f; // orb radius and halo, as parts of the view

    /** Fills its box: for a small orb inside a button. */
    void compact() { size = 0.40f; glow = 1.2f; }

    OrbView(Context ctx) {
        super(ctx);
        ring.setStyle(Paint.Style.STROKE);
        clock.setDuration(8000);
        clock.setRepeatCount(ValueAnimator.INFINITE);
        clock.setInterpolator(new LinearInterpolator());
        clock.addUpdateListener(a -> { t = (float) a.getAnimatedValue(); energy += (targetEnergy - energy) * 0.05f; invalidate(); });
    }

    void setActive(boolean on) { targetEnergy = on ? 1f : 0.4f; }

    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); clock.start(); }
    @Override protected void onDetachedFromWindow() { clock.cancel(); super.onDetachedFromWindow(); }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        float cx = w / 2f, cy = h / 2f, r = Math.min(w, h) * size;
        halo.setShader(new RadialGradient(cx, cy, r * glow, new int[]{0x887C5CFF, 0x3300D4FF, 0x00000000},
                new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        core.setShader(new SweepGradient(cx, cy, new int[]{0xFF7C5CFF, 0xFF00D4FF, 0xFF3CF0A0, 0xFFFF5CA8, 0xFF7C5CFF}, null));
        shine.setShader(new RadialGradient(cx - r * 0.35f, cy - r * 0.4f, r * 1.1f, new int[]{0xCCFFFFFF, 0x22FFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
        ring.setShader(new SweepGradient(cx, cy, new int[]{0x00FFFFFF, 0xAAFFFFFF, 0x00FFFFFF}, null));
    }

    @Override
    protected void onDraw(Canvas c) {
        float cx = getWidth() / 2f, cy = getHeight() / 2f, r = Math.min(getWidth(), getHeight()) * size;
        double phase = t * Math.PI * 2;
        float breathe = 1 + (float) Math.sin(phase * 2) * 0.04f * energy;

        halo.setAlpha(Math.round(120 + 135 * energy));
        c.drawCircle(cx, cy, r * glow * breathe, halo);

        spin.setRotate(t * 360 * (0.5f + energy), cx, cy);
        core.getShader().setLocalMatrix(spin);
        core.setAlpha(Math.round(170 + 85 * energy));
        c.drawCircle(cx, cy, r * breathe, core);
        c.drawCircle(cx, cy, r * breathe, shine);

        // A thin light that runs around the rim while Pilot is on.
        if (energy > 0.5f) {
            spin.setRotate(-t * 720, cx, cy);
            ring.getShader().setLocalMatrix(spin);
            ring.setStrokeWidth(r * 0.04f);
            ring.setAlpha(Math.round(255 * (energy - 0.5f) * 2));
            c.drawCircle(cx, cy, r * breathe + r * 0.12f, ring);
        }
    }
}
