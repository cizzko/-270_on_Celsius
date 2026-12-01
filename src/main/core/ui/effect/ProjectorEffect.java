package core.ui.effect;

import core.Time;
import core.g2d.Drawable;
import core.g2d.Fill;
import core.g2d.StackfulRender;
import core.graphic.Color;

import java.util.Arrays;

public final class ProjectorEffect {
    private static final int STRIP_COUNT = 14;
    private static final int MAX_GLITCH_BARS = 4;

    private final float[] stripShifts = new float[STRIP_COUNT];
    private final float[] barXNorm = new float[MAX_GLITCH_BARS];
    private final float[] barYNorm = new float[MAX_GLITCH_BARS];
    private final float[] barWNorm = new float[MAX_GLITCH_BARS];
    private final float[] barHNorm = new float[MAX_GLITCH_BARS];

    private boolean enabled = true;
    private float intensity = 1f;
    private float phase;
    private float scanPos;
    private float glitchTimer;
    private float cooldownTimer = 1.8f;
    private int rngState = 0x5F3759DF;

    private float flicker = 1f;
    private float globalShift;
    private float ghostShiftUnits;
    private int ghostAlpha;
    private int barCount;

    public boolean enabled() {
        return enabled;
    }

    public ProjectorEffect enabled(boolean state) {
        enabled = state;
        return this;
    }

    public ProjectorEffect intensity(float value) {
        intensity = Math.max(0f, value);
        return this;
    }

    public boolean isGlitching() {
        return enabled && glitchTimer > 0f && intensity > 0f;
    }

    public float flicker() {
        return enabled ? flicker : 1f;
    }

    public void triggerGlitch(float durationSeconds) {
        glitchTimer = Math.max(glitchTimer, durationSeconds);
        reseedGlitchFrame();
    }

    public void update(float dtTicks) {
        if (!enabled || dtTicks <= 0f) {
            flicker = 1f;
            globalShift = 0f;
            ghostShiftUnits = 0f;
            ghostAlpha = 0;
            barCount = 0;
            return;
        }
        float dt = dtTicks / Time.ONE_SECOND;
        phase = (phase + dt * 9f) % ((float) Math.PI * 200f);
        scanPos = (scanPos + dt * 0.42f) % 1f;

        if (glitchTimer > 0f) {
            glitchTimer -= dt;
            if (nextInt(100) < 35) {
                reseedGlitchFrame();
            }
            if (glitchTimer <= 0f) {
                glitchTimer = 0f;
                clearStrips();
                cooldownTimer = 2.0f + nextFloat() * 2.6f;
            }
        } else {
            cooldownTimer -= dt;
            if (cooldownTimer <= 0f) {
                glitchTimer = 0.11f + nextFloat() * 0.13f;
                reseedGlitchFrame();
            }
        }

        float baseFlicker = 0.96f + 0.04f * (float) Math.sin(phase);
        if (isGlitching()) {
            flicker = Math.clamp(baseFlicker - (0.06f + nextFloat() * 0.14f) * intensity, 0.55f, 1f);
            globalShift = (nextFloat() * 2f - 1f) * 2.2f * intensity;
            ghostShiftUnits = (2.2f + nextFloat() * 1.6f) * intensity;
            ghostAlpha = (int) (Math.min(1f, intensity) * (45 + nextInt(45)));
        } else {
            flicker = baseFlicker;
            globalShift = 0f;
            ghostShiftUnits = 0f;
            ghostAlpha = 0;
            barCount = 0;
        }
    }

    public int applyTint(int rgba8888) {
        if (!enabled) {
            return rgba8888;
        }
        int a = (int) ((rgba8888 & 0xFF) * flicker);
        int rgb = rgba8888 & 0xFFFFFF00;
        return rgb | Math.clamp(a, 0, 255);
    }

    public float contentOffsetX(float normY, float pixelUnit) {
        if (!isGlitching()) {
            return 0f;
        }
        int strip = Math.clamp((int) (normY * STRIP_COUNT), 0, STRIP_COUNT - 1);
        return (globalShift + stripShifts[strip]) * pixelUnit;
    }

    public void drawSprite(Drawable tex, float x, float y, float w, float h, int rgba8888, float pixelUnit) {
        int tinted = applyTint(rgba8888);
        if (!isGlitching() || w <= 0f || h <= 0f) {
            StackfulRender.draw(tex, tinted, x, y, w, h);
            return;
        }

        float ghostShift = ghostShiftUnits * pixelUnit;
        int cyanGhost = Color.rgba8888(90, 225, 255, ghostAlpha);
        int magentaGhost = Color.rgba8888(255, 95, 135, ghostAlpha);
        StackfulRender.draw(tex, cyanGhost, x - ghostShift, y, w, h);
        StackfulRender.draw(tex, magentaGhost, x + ghostShift, y, w, h);

        float u1 = tex.u();
        float u2 = tex.u2();
        int uvTop = Short.toUnsignedInt((short) tex.v());
        int uvBottom = Short.toUnsignedInt((short) tex.v2());

        for (int i = 0; i < STRIP_COUNT; i++) {
            float t0 = (float) i / STRIP_COUNT;
            float t1 = (float) (i + 1) / STRIP_COUNT;
            float sy0 = y + h * t0;
            float sy1 = y + h * t1;
            float sx = x + (globalShift + stripShifts[i]) * pixelUnit;
            float vBottom = (short) Math.round(uvBottom + (uvTop - uvBottom) * t0);
            float vTop = (short) Math.round(uvBottom + (uvTop - uvBottom) * t1);

            StackfulRender.rectUv(tex, tinted,
                    sx, sy0,
                    sx, sy1,
                    sx + w, sy1,
                    sx + w, sy0,
                    u1, vTop, u2, vBottom);
        }
    }

    public void drawOverlay(float x, float y, float w, float h, float pixelUnit) {
        if (!enabled || w <= 0f || h <= 0f) {
            return;
        }

        float step = Math.max(pixelUnit * 5f, h / 44f);
        float lineH = Math.max(pixelUnit * 1.2f, step * 0.28f);
        int scanColor = Color.rgba8888(12, 36, 48, (int) (24 * Math.min(1.5f, intensity)));
        for (float sy = y; sy + lineH <= y + h; sy += step) {
            Fill.rect(x, sy, w, lineH, scanColor);
        }

        float beamH = Math.min(h * 0.12f, Math.max(pixelUnit * 14f, h * 0.06f));
        float beamY = y + (h - beamH) * (1f - scanPos);
        int beamColor = Color.rgba8888(150, 235, 255, (int) (18 * Math.min(1.5f, intensity)));
        Fill.rect(x, beamY, w, beamH, beamColor);

        if (!isGlitching()) {
            return;
        }

        for (int i = 0; i < barCount; i++) {
            float bh = Math.max(pixelUnit * 1.5f, h * barHNorm[i]);
            float by = y + barYNorm[i] * Math.max(0f, h - bh);
            float bw = w * barWNorm[i];
            float bx = x + barXNorm[i] * Math.max(0f, w - bw);
            int barColor = i == 0 ? Color.rgba8888(220, 250, 255, 80) : Color.rgba8888(95, 220, 255, 65);

            Fill.rect(bx, by, bw, bh, barColor);
        }
    }

    private void reseedGlitchFrame() {
        clearStrips();
        int active = 3 + nextInt(4);
        for (int i = 0; i < active; i++) {
            int idx = nextInt(STRIP_COUNT);
            stripShifts[idx] = (nextFloat() * 2f - 1f) * 6.5f * intensity;
        }
        barCount = 2 + nextInt(MAX_GLITCH_BARS - 1);
        for (int i = 0; i < barCount; i++) {
            barHNorm[i] = 0.01f + nextFloat() * 0.025f;
            barYNorm[i] = nextFloat();
            barWNorm[i] = 0.25f + nextFloat() * 0.7f;
            barXNorm[i] = nextFloat();
        }
    }

    private void clearStrips() {
        Arrays.fill(stripShifts, 0f);
        barCount = 0;
    }

    private int nextInt(int bound) {
        rngState ^= rngState << 13;
        rngState ^= rngState >>> 17;
        rngState ^= rngState << 5;
        return (rngState & 0x7FFFFFFF) % bound;
    }

    private float nextFloat() {
        return nextInt(10000) / 10000f;
    }
}
