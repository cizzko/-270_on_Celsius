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
    private Lines() {}

    private static final int TEX_W = 64;
    private static final float FALL_START = 0.55f;
    private static final float CORE_PROFILE = 0.18f;
    private static final float CORE_HUE_TIGHT = 0.5f;
    private static final int CORE_R = 255, CORE_G = 150, CORE_B = 70;
    private static final int EDGE_R = 70, EDGE_G = 205, EDGE_B = 245;

    private static volatile Texture gradient;
    private static volatile Texture glow;
    private static volatile boolean requested;

    public static void requestGradient() {
        if ((gradient != null && glow != null) || requested) {
            return;
        }
        RenderThread rt = Global.renderThread;
        if (rt == null) {
            return;
        }
        requested = true;

        rt.submit(() -> {
            try {
                gradient = build(16, false);
                glow = build(16, true);
            } catch (Throwable t) {
                Application.log.error("Lines: failed to create gradient texture", t);
            }
            return null;
        });
    }

    private static Texture build(int texH, boolean soft) {
        long size = (long) TEX_W * texH * Integer.BYTES;
        MemorySegment segment = MemorySegment.ofAddress(MemoryUtil.nmemAlignedAllocChecked(Integer.BYTES, size)).reinterpret(size);

        for (int y = 0; y < texH; y++) {
            float d = Math.abs(2f * (y + 0.5f) / texH - 1f);
            float across = soft ? gaussian(d) : falloff(d);
            float mix = soft ? across : 1f - smoothstep(CORE_HUE_TIGHT, 1f, d);
            int cr = Math.round(EDGE_R + (CORE_R - EDGE_R) * mix);
            int cg = Math.round(EDGE_G + (CORE_G - EDGE_G) * mix);
            int cb = Math.round(EDGE_B + (CORE_B - EDGE_B) * mix);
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
        if (gradient == null) {
            requestGradient();
            return;
        }
        quadUv(gradient, x0, y0, x1, y1, width, rgba8888, uFrom, uTo);
    }

    public static void glowLine(float x0, float y0, float x1, float y1, float width, int rgba8888) {
        glowLine(x0, y0, x1, y1, width, rgba8888, 0f, 1f);
    }

    public static void glowLine(float x0, float y0, float x1, float y1, float width, int rgba8888,
                                float uFrom, float uTo) {
        if (glow == null) {
            requestGradient();
            return;
        }
        quadUv(glow, x0, y0, x1, y1, width, rgba8888, uFrom, uTo);
    }

    public static void softLine(float x0, float y0, float ox0, float oy0,
                                float x1, float y1, float ox1, float oy1,
                                int rgba8888, float uFrom, float uTo) {
        if (gradient == null) {
            requestGradient();
            return;
        }
        quadEdgeUv(gradient, x0, y0, ox0, oy0, x1, y1, ox1, oy1, rgba8888, uFrom, uTo);
    }

    public static void glowLine(float x0, float y0, float ox0, float oy0,
                                float x1, float y1, float ox1, float oy1,
                                int rgba8888, float uFrom, float uTo) {
        if (glow == null) {
            requestGradient();
            return;
        }
        quadEdgeUv(glow, x0, y0, ox0, oy0, x1, y1, ox1, oy1, rgba8888, uFrom, uTo);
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