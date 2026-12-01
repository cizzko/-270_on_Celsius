package core.ui.world;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.jetbrains.annotations.Nullable;

import core.Time;
import core.g2d.Atlas;
import core.g2d.Fill;
import core.g2d.Font;
import core.g2d.Lines;
import core.g2d.Render;
import core.g2d.Shaders;
import core.g2d.StackfulRender;
import core.graphic.Color;
import core.graphic.ShadowMap;
import core.math.Vector2d;
import core.ui.effect.ProjectorEffect;

import static core.Global.atlas;
import static core.Global.camera;
import static core.Global.input;
import static core.WorldCoordinates.toWorld;
import static org.lwjgl.glfw.GLFW.GLFW_MOUSE_BUTTON_LEFT;

public final class WorldMenu {
    private static final float DEFAULT_FOLLOW_SPEED = 0.1f;
    private static final int FAN_RAY_COUNT = 128;

    private final String backgroundName;
    private final float targetHeight;
    private final float followSpeed;
    private final List<WorldMenuPart> parts = new ArrayList<>();
    private final ProjectorEffect projector = new ProjectorEffect();

    private @Nullable Supplier<@Nullable Vector2d> beamOriginSupplier;
    private boolean open;
    private boolean posInitialized;
    private double worldX, worldY;
    private float cachedScale = 1f;
    private float cachedBgWidth, cachedBgHeight;
    private float beamTime;

    public WorldMenu(String backgroundName, float targetHeight) {
        this(backgroundName, targetHeight, DEFAULT_FOLLOW_SPEED);
    }

    public WorldMenu(String backgroundName, float targetHeight, float followSpeed) {
        this.backgroundName = backgroundName;
        this.targetHeight = targetHeight;
        this.followSpeed = followSpeed;
    }

    public WorldMenu add(WorldMenuPart part) {
        parts.add(part);
        return this;
    }

    public WorldMenu beamOrigin(@Nullable Supplier<@Nullable Vector2d> originSupplier) {
        beamOriginSupplier = originSupplier;
        return this;
    }

    public ProjectorEffect projector() {
        return projector;
    }

    public boolean isOpen() {
        return open;
    }

    public Atlas.Region background() {
        return atlas.get(backgroundName);
    }

    private Atlas.Region refreshMetrics() {
        Atlas.Region bg = background();
        cachedBgWidth = bg.width();
        cachedBgHeight = bg.height();
        cachedScale = cachedBgHeight > 0f ? targetHeight / cachedBgHeight : 1f;
        return bg;
    }

    public float pixelToWorld(float px) {
        return toWorld(px * cachedScale);
    }

    public float worldWidth() {
        refreshMetrics();
        return pixelToWorld(cachedBgWidth);
    }

    public float worldHeight() {
        refreshMetrics();
        return pixelToWorld(cachedBgHeight);
    }

    public float worldPixelsToLayout(float worldPx) {
        return cachedScale > 0f ? worldPx / cachedScale : worldPx;
    }

    public float toWorldX(float px, float py) {
        float normY = cachedBgHeight > 0f ? py / cachedBgHeight : 0.5f;
        return (float) worldX + pixelToWorld(px) + projector.contentOffsetX(normY, pixelToWorld(1f));
    }

    public float toWorldY(float py) {
        return (float) worldY + pixelToWorld(py);
    }

    public int applyTextTint(int rgba8888) {
        return projector.applyTint(rgba8888);
    }

    public void drawRect(float px, float py, float pw, float ph, int rgba8888) {
        Fill.rect(toWorldX(px, py + ph * 0.5f), toWorldY(py), pixelToWorld(pw), pixelToWorld(ph), applyTextTint(rgba8888));
    }

    public void drawRectBorder(float px, float py, float pw, float ph, float thicknessPx, int rgba8888) {
        float thickness = pixelToWorld(thicknessPx);
        float height = pixelToWorld(ph);
        if (height <= thickness * 2f) {
            return;
        }
        Fill.rectangleBorder(toWorldX(px, py + ph * 0.5f), toWorldY(py), pixelToWorld(pw), height, thickness, applyTextTint(rgba8888));
    }

    public void drawSprite(Atlas.Region region, float px, float py, float pw, float ph) {
        drawSprite(region, px, py, pw, ph, Color.white);
    }

    public void drawSprite(Atlas.Region region, float px, float py, float pw, float ph, int rgba8888) {
        StackfulRender.draw(region, applyTextTint(rgba8888), toWorldX(px, py + ph * 0.5f), toWorldY(py), pixelToWorld(pw), pixelToWorld(ph));
    }

    public float fitIconScale(Atlas.Region tex, float worldIconSize) {
        float layoutIconMax = worldPixelsToLayout(worldIconSize);
        int maxSide = Math.max(tex.width(), tex.height());
        return maxSide > 0 ? layoutIconMax / maxSide : 1f;
    }

    public void drawIconFit(Atlas.Region tex, float px, float py, float boxW, float boxH, float worldIconSize, int rgba8888) {
        float scale = fitIconScale(tex, worldIconSize);
        float iw = tex.width() * scale;
        float ih = tex.height() * scale;
        drawSprite(tex, px + (boxW - iw) * 0.5f, py + (boxH - ih) * 0.5f, iw, ih, rgba8888);
    }

    public void drawText(float px, float py, CharSequence text, Font font, int rgba8888) {
        drawText(px, py, text, font, 1f, rgba8888);
    }

    public void drawText(float px, float py, CharSequence text, Font font, float fontScale, int rgba8888) {
        drawText(px, py, text, font, fontScale, rgba8888, true);
    }

    public void drawTextRaw(float px, float py, CharSequence text, Font font, float fontScale, int rgba8888) {
        drawText(px, py, text, font, fontScale, rgba8888, false);
    }

    private void drawText(float px, float py, CharSequence text, Font font, float fontScale, int rgba8888, boolean withShadow) {
        float unit = pixelToWorld(1f) * fontScale;
        float x = toWorldX(px, py);
        float y = toWorldY(py);
        float shadowOff = unit * 1.2f;
        int shadowColor = withShadow ? applyTextTint(Color.rgba8888(15, 20, 45, 195)) : 0;
        int tinted = applyTextTint(rgba8888);
        for (int i = 0; i < text.length(); i++) {
            Font.Glyph glyph = font.getGlyph(text.charAt(i));
            if (glyph == null) {
                glyph = font.unknownGlyph();
            }
            if (glyph == null) {
                continue;
            }
            float w = glyph.width() * unit;
            float h = glyph.height() * unit;
            if (withShadow) {
                StackfulRender.draw(glyph, shadowColor, x + shadowOff, y - shadowOff, w, h);
            }
            StackfulRender.draw(glyph, tinted, x, y, w, h);
            x += w;
        }
    }

    public void setOpen(boolean openState) {
        open = openState;
        if (!openState) {
            posInitialized = false;
        }
    }

    public void openAt(double blockX, double blockY) {
        refreshMetrics();
        open = true;
        worldX = blockX;
        worldY = blockY;
        posInitialized = true;
        projector.triggerGlitch(0.14f);
    }

    public void close() {
        setOpen(false);
    }

    private float localMouseX(double mouseWorldX, float mousePxY, float unit) {
        float normY = cachedBgHeight > 0f ? mousePxY / cachedBgHeight : 0.5f;
        double shiftedX = worldX + projector.contentOffsetX(normY, unit);
        return unit > 0f ? (float) ((mouseWorldX - shiftedX) / unit) : -1f;
    }

    public boolean isMouseOver() {
        if (!open) {
            return false;
        }
        refreshMetrics();
        Vector2d mw = input.mouseWorldPos();
        float unit = pixelToWorld(1f);
        float mousePxY = unit > 0f ? (float) ((mw.y - worldY) / unit) : -1f;
        float mousePxX = localMouseX(mw.x, mousePxY, unit);
        return mousePxX >= 0f && mousePxX <= cachedBgWidth && mousePxY >= 0f && mousePxY <= cachedBgHeight;
    }

    public void update(double targetBlockX, double targetBlockY) {
        if (!open) {
            return;
        }
        refreshMetrics();
        projector.update(Time.delta);
        if (beamOriginSupplier != null) {
            beamTime = (beamTime + Time.delta / Time.ONE_SECOND) % 10000f;
        }
        if (!posInitialized) {
            worldX = targetBlockX;
            worldY = targetBlockY;
            posInitialized = true;
        } else {
            float alpha = 1f - (float) Math.exp(-followSpeed * Time.delta);
            worldX += (targetBlockX - worldX) * alpha;
            worldY += (targetBlockY - worldY) * alpha;
        }

        Vector2d mw = input.mouseWorldPos();
        float unit = pixelToWorld(1f);
        float mousePxY = unit > 0f ? (float) ((mw.y - worldY) / unit) : -1f;
        float mousePxX = localMouseX(mw.x, mousePxY, unit);
        boolean clicked = input.justClicked(GLFW_MOUSE_BUTTON_LEFT);
        float scrollDelta = input.scrollDelta();

        for (WorldMenuPart part : parts) {
            if (part.handleInput(this, mousePxX, mousePxY, clicked, scrollDelta)) {
                break;
            }
        }
    }

    public void draw() {
        if (!open) {
            return;
        }
        Atlas.Region bg = refreshMetrics();
        float unit = pixelToWorld(1f);
        float w = bg.width() * unit;
        float h = bg.height() * unit;

        try (StackfulRender.StateFrame state = StackfulRender.pushState()) {
            StackfulRender.z(Render.LAYER_GUI);
            StackfulRender.camera(camera);
            StackfulRender.shader(Shaders.defaultShader);

            drawBeams(w, h, unit);
            projector.drawSprite(bg, (float) worldX, (float) worldY, w, h, Color.white, unit);
            for (WorldMenuPart part : parts) {
                part.draw(this);
            }
            projector.drawOverlay((float) worldX, (float) worldY, w, h, unit);
        }
    }

    public void splatBeamsLight(ShadowMap.Emitter out) {
        if (!open || beamOriginSupplier == null) {
            return;
        }
        Vector2d origin = beamOriginSupplier.get();
        if (origin == null) {
            return;
        }
        refreshMetrics();
        float unit = pixelToWorld(1f);
        float w = cachedBgWidth * unit;
        float x0 = (float) origin.x;
        float y0 = (float) origin.y;
        float ty = (float) worldY;
        float intensity = 0.06f * projector.flicker();

        int lightRays = 5;
        for (int i = 0; i < lightRays; i++) {
            float xNorm = 0.08f + (0.84f * i) / (lightRays - 1);
            ShadowMap.splatBeam(out, x0, y0, (float) worldX + xNorm * w, ty, intensity);
        }
    }

    private void drawBeams(float w, float h, float unit) {
        if (beamOriginSupplier == null) {
            return;
        }
        Vector2d origin = beamOriginSupplier.get();
        if (origin == null) {
            return;
        }
        float x0 = (float) origin.x;
        float y0 = (float) origin.y;
        float baseLeft = (float) worldX + projector.contentOffsetX(0f, unit);
        float baseY = (float) worldY + pixelToWorld(1.5f);
        float flicker = projector.flicker();
        float rateMul = projector.isGlitching() ? 2.2f : 1f;

        try (StackfulRender.StateFrame beamState = StackfulRender.pushState()) {
            StackfulRender.z(Render.LAYER_BLOCKS);
            StackfulRender.blending(Render.BLENDING_ADD);

            float haloWidth = toWorld(46f);
            int haloColor = Color.rgba8888(55, 130, 255, Math.clamp(Math.round(0.042f * 255f * flicker), 0, 255));
            int haloCount = 8;
            for (int c = 0; c < haloCount; c++) {
                float cx = baseLeft + ((c + 0.5f) / haloCount) * w;
                Lines.beamGlow(x0, y0, cx, baseY, haloWidth, haloColor, 0.06f, 0.64f);
            }

            for (int i = 0; i < FAN_RAY_COUNT; i++) {
                float rayHz = (8f + (i % 11) * 1.45f) * rateMul;
                int step = (int) Math.floor(beamTime * rayHz + i * 0.43f);
                float hPos = hash01(i, step);
                float hBlink = hash01(i + 131, step * 3 + 7);
                float hWidth = hash01(i + 263, step);
                float hHue = hash01(i + 397, step * 5 + 1);

                if (hBlink < 0.09f) {
                    continue;
                }

                float pulse = 0.5f + 0.5f * (float) Math.sin(beamTime * (15f + (i % 9) * 2.8f) + i * 1.7f);
                float alpha = (0.09f + 0.28f * hBlink) * pulse * flicker;
                int cr = Math.round(55f + 70f * hHue);
                int cg = Math.round(135f + 85f * hHue);
                int cb = 255;
                int rayColor = Color.rgba8888(cr, cg, cb, Math.clamp(Math.round(alpha * 255f), 0, 255));

                float xNorm;
                if (i % 4 < 3) {
                    float slot = (i + 0.5f) / FAN_RAY_COUNT;
                    float sway = 0.012f * (float) Math.sin(beamTime * (3.6f + (i % 6) * 0.8f) + i);
                    xNorm = Math.clamp(slot + (hPos - 0.5f) * 0.025f + sway, 0.002f, 0.998f);
                } else {
                    xNorm = 0.004f + hPos * 0.992f;
                }

                float tx = baseLeft + xNorm * w;
                float rayWidth = toWorld(1.1f + hWidth * 1.1f);
                Lines.beamLine(x0, y0, tx, baseY, rayWidth, rayColor, 0.10f, 0.62f);
            }
        }
    }

    private static float hash01(int seedA, int seedB) {
        int h = seedA * 0x27d4eb2d ^ seedB * 0x165667b1;
        h ^= h >>> 15;
        h *= 0x85ebca6b;
        h ^= h >>> 13;
        return (h & 0xFFFF) / 65535f;
    }
}
