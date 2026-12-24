package core.g2d;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import org.lwjgl.system.MemoryUtil;

import core.Application;
import core.Global;
import core.graphic.BitMap;
import core.graphic.Color;

import static org.lwjgl.opengl.GL46.*;

public final class Lines {
    public static final int BEAM_MAX_SEGMENTS = 24;
    private static final float[] BEAM_POINTS = new float[(BEAM_MAX_SEGMENTS + 1) * 2];
    private static final float[] BEAM_NORMALS = new float[BEAM_MAX_SEGMENTS * 2];

    private Lines() {}

    private static final int TEX_W = 64;
    private static final float FALL_START = 0.55f;
    private static final float CORE_PROFILE = 0.18f;
    private static final float CORE_HUE_TIGHT = 0.5f;
    private static final int CORE_R = 255, CORE_G = 150, CORE_B = 70;
    private static final int EDGE_R = 70, EDGE_G = 205, EDGE_B = 245;

    private static volatile Texture gradient;
    private static volatile Texture glow;
    private static volatile Texture whiteGradient;
    private static volatile Texture whiteGlow;
    private static volatile boolean requested;

    public static void requestGradient() {
        if ((gradient != null && glow != null && whiteGradient != null && whiteGlow != null) || requested) {
            return;
        }
        RenderThread rt = Global.renderThread;
        if (rt == null) {
            return;
        }
        requested = true;

        rt.submit(() -> {
            try {
                gradient = build(16, false, false);
                glow = build(16, true, false);
                whiteGradient = build(16, false, true);
                whiteGlow = build(16, true, true);
            } catch (Throwable t) {
                Application.log.error("Lines: failed to create gradient texture", t);
            }
            return null;
        });
    }

    private static Texture build(int texH, boolean soft, boolean neutralWhite) {
        long size = (long) TEX_W * texH * Integer.BYTES;
        MemorySegment segment = MemorySegment.ofAddress(MemoryUtil.nmemAlignedAllocChecked(Integer.BYTES, size)).reinterpret(size);

        for (int y = 0; y < texH; y++) {
            float d = Math.abs(2f * (y + 0.5f) / texH - 1f);
            float across = soft ? gaussian(d) : falloff(d);
            int cr = 255;
            int cg = 255;
            int cb = 255;
            if (!neutralWhite) {
                float mix = soft ? across : 1f - smoothstep(CORE_HUE_TIGHT, 1f, d);
                cr = Math.round(EDGE_R + (CORE_R - EDGE_R) * mix);
                cg = Math.round(EDGE_G + (CORE_G - EDGE_G) * mix);
                cb = Math.round(EDGE_B + (CORE_B - EDGE_B) * mix);
            }
            for (int x = 0; x < TEX_W; x++) {
                segment.setAtIndex(ValueLayout.JAVA_INT, (long) y * TEX_W + x,
                        Integer.reverseBytes(Color.rgba8888(cr, cg, cb,
                                Math.round(255f * linkProfile((x + 0.5f) / TEX_W) * across))));
            }
        }
        return Texture.load(new BitMap((short) TEX_W, (short) texH, segment, GL_RGBA, GL_UNSIGNED_BYTE),
                GL_TEXTURE_2D, GL_LINEAR, GL_LINEAR, GL_CLAMP_TO_EDGE, GL_CLAMP_TO_EDGE);
    }

    private static float gaussian(float d) {
        return (float) Math.exp(-d * d * 4f);
    }

    public static float linkProfile(float s) {
        return Math.min(1f, s / 0.16f) * linkLightProfile(s);
    }

    public static float linkLightProfile(float s) {
        return 1f - smoothstep(FALL_START, 1f, s);
    }

    private static float falloff(float d) {
        float t = Math.min(1f, Math.max(0f, (1f - d) / (1f - CORE_PROFILE)));
        return t * t * (3f - 2f * t);
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = Math.min(1f, Math.max(0f, (x - edge0) / (edge1 - edge0)));
        return t * t * (3f - 2f * t);
    }

    public static void softLine(float x0, float y0, float x1, float y1, float width, int rgba8888) {
        softLine(x0, y0, x1, y1, width, rgba8888, 0f, 1f);
    }

    public static void softLine(float x0, float y0, float x1, float y1, float width, int rgba8888,
                                float uFrom, float uTo) {
        drawTexturedLine(gradient, x0, y0, x1, y1, width, rgba8888, uFrom, uTo);
    }

    public static void glowLine(float x0, float y0, float x1, float y1, float width, int rgba8888) {
        glowLine(x0, y0, x1, y1, width, rgba8888, 0f, 1f);
    }

    public static void glowLine(float x0, float y0, float x1, float y1, float width, int rgba8888,
                                float uFrom, float uTo) {
        drawTexturedLine(glow, x0, y0, x1, y1, width, rgba8888, uFrom, uTo);
    }

    public static void beamLine(float x0, float y0, float x1, float y1, float width, int rgba8888,
                                float uFrom, float uTo) {
        drawTexturedLine(whiteGradient, x0, y0, x1, y1, width, rgba8888, uFrom, uTo);
    }

    public static void beamGlow(float x0, float y0, float x1, float y1, float width, int rgba8888,
                                float uFrom, float uTo) {
        drawTexturedLine(whiteGlow, x0, y0, x1, y1, width, rgba8888, uFrom, uTo);
    }

    public static void softLine(float x0, float y0, float ox0, float oy0,
                                float x1, float y1, float ox1, float oy1,
                                int rgba8888, float uFrom, float uTo) {
        drawTexturedEdge(gradient, x0, y0, ox0, oy0, x1, y1, ox1, oy1, rgba8888, uFrom, uTo);
    }

    public static void glowLine(float x0, float y0, float ox0, float oy0,
                                float x1, float y1, float ox1, float oy1,
                                int rgba8888, float uFrom, float uTo) {
        drawTexturedEdge(glow, x0, y0, ox0, oy0, x1, y1, ox1, oy1, rgba8888, uFrom, uTo);
    }

    private static void drawTexturedLine(Texture tex, float x0, float y0, float x1, float y1,
                                         float width, int rgba8888, float uFrom, float uTo) {
        if (tex == null) {
            requestGradient();
            return;
        }
        quadUv(tex, x0, y0, x1, y1, width, rgba8888, uFrom, uTo);
    }

    private static void drawTexturedEdge(Texture tex, float x0, float y0, float ox0, float oy0,
                                         float x1, float y1, float ox1, float oy1,
                                         int rgba8888, float uFrom, float uTo) {
        if (tex == null) {
            requestGradient();
            return;
        }
        quadEdgeUv(tex, x0, y0, ox0, oy0, x1, y1, ox1, oy1, rgba8888, uFrom, uTo);
    }

    private static void quadUv(Texture tex, float x0, float y0, float x1, float y1, float width,
                               int rgba8888, float uFrom, float uTo) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float len = (float) Math.sqrt(dx * dx + dy * dy);

        if (len < 1e-4f) {
            return;
        }
        float hw = width * 0.5f;
        float nx = -dy / len * hw;
        float ny = dx / len * hw;
        quadEdgeUv(tex, x0, y0, nx, ny, x1, y1, nx, ny, rgba8888, uFrom, uTo);
    }

    public static void drawBeam(float x0, float y0, float x1, float y1,
                                float glowHalf, float coreHalf,
                                float arcAmp, float noiseAmp,
                                int segs, float seed, float bendPhase, float alphaScale) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float end = (float) Math.hypot(dx, dy);
        if (end <= 0.01f) {
            return;
        }
        int clampedSegs = Math.clamp(segs, 1, BEAM_MAX_SEGMENTS);
        float dirX = dx / end;
        float dirY = dy / end;

        for (int i = 0; i <= clampedSegs; i++) {
            float t = (float) i / clampedSegs;
            float hump = 4f * t * (1f - t);
            float offNoise = hump * noiseAmp * ((float) Math.sin(1.6f * t * (float) (Math.PI * 2) + seed + bendPhase)
                    + 0.4f * (float) Math.sin(3.1f * t * (float) (Math.PI * 2) + seed * 1.7f + bendPhase));

            BEAM_POINTS[i * 2] = x0 + dirX * end * t - dirY * offNoise;
            BEAM_POINTS[i * 2 + 1] = y0 + dirY * end * t + dirX * offNoise - hump * arcAmp;
        }

        for (int i = 0; i < clampedSegs; i++) {
            float sx = BEAM_POINTS[(i + 1) * 2] - BEAM_POINTS[i * 2];
            float sy = BEAM_POINTS[(i + 1) * 2 + 1] - BEAM_POINTS[i * 2 + 1];
            float segLen = (float) Math.hypot(sx, sy);

            if (segLen < 1e-6f) {
                BEAM_NORMALS[i * 2] = 0f;
                BEAM_NORMALS[i * 2 + 1] = 0f;
                continue;
            }
            BEAM_NORMALS[i * 2] = -sy / segLen;
            BEAM_NORMALS[i * 2 + 1] = sx / segLen;
        }

        int glowColor = Color.rgba8888(255, 255, 255, Math.clamp(Math.round(0.04f * 255f * alphaScale), 0, 255));
        int coreColor = Color.rgba8888(255, 255, 255, Math.clamp(Math.round(0.12f * 255f * alphaScale), 0, 255));

        try (StackfulRender.StateFrame _ = StackfulRender.pushState()) {
            StackfulRender.z(Render.LAYER_SCENERY);
            StackfulRender.blending(Render.BLENDING_ADD);

            for (int i = 0; i < clampedSegs; i += 2) {
                int j = Math.min(i + 2, clampedSegs);
                int endNormal = Math.min(j, clampedSegs - 1);

                glowLine(BEAM_POINTS[i * 2], BEAM_POINTS[i * 2 + 1],
                        BEAM_NORMALS[i * 2] * glowHalf, BEAM_NORMALS[i * 2 + 1] * glowHalf,
                        BEAM_POINTS[j * 2], BEAM_POINTS[j * 2 + 1],
                        BEAM_NORMALS[endNormal * 2] * glowHalf, BEAM_NORMALS[endNormal * 2 + 1] * glowHalf,
                        glowColor,
                        (float) i / clampedSegs, (float) j / clampedSegs);
            }
            StackfulRender.blending(Render.BLENDING_PREMUL);

            for (int i = 0; i < clampedSegs; i++) {
                int endNormal = Math.min(i + 1, clampedSegs - 1);

                softLine(BEAM_POINTS[i * 2], BEAM_POINTS[i * 2 + 1],
                        BEAM_NORMALS[i * 2] * coreHalf, BEAM_NORMALS[i * 2 + 1] * coreHalf,
                        BEAM_POINTS[(i + 1) * 2], BEAM_POINTS[(i + 1) * 2 + 1],
                        BEAM_NORMALS[endNormal * 2] * coreHalf, BEAM_NORMALS[endNormal * 2 + 1] * coreHalf,
                        coreColor,
                        (float) i / clampedSegs, (float) (i + 1) / clampedSegs);
            }
        }
    }

    private static void quadEdgeUv(Texture tex, float x0, float y0, float ox0, float oy0,
                                   float x1, float y1, float ox1, float oy1,
                                   int rgba8888, float uFrom, float uTo) {
        StackfulRender.rectUv(tex, rgba8888,
                x0 + ox0, y0 + oy0,
                x0 - ox0, y0 - oy0,
                x1 - ox1, y1 - oy1,
                x1 + ox1, y1 + oy1,
                BytePack.toB16(uFrom), tex.v(),
                BytePack.toB16(uTo), tex.v2());
    }
}
