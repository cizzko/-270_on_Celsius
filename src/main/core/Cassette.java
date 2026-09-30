package core;

import java.util.concurrent.ThreadLocalRandom;

import core.assets.AssetsManager;
import core.g2d.GifAnimation;
import core.g2d.StackfulRender;
import core.g2d.Texture;
import core.graphic.Color;
import core.math.AABB;
import core.math.Interpolation;
import core.ui.animation.Action;
import core.ui.animation.Actions;
import core.ui.animation.MoveAction;
import core.ui.animation.ParallelAction;
import core.ui.animation.ScaleAction;
import core.util.FutureUtil;

import static core.Global.assets;

public final class Cassette implements MoveAction.Positioned, ScaleAction.Scaled {

    public enum State {
        CLOSED,
        OPENING,
        OPEN,
        CLOSING
    }

    //todo
    public static final String TEXTURE_CLOSED = "World/Other/floppy_closed";
    public static final String TEXTURE_OPEN = "World/Other/floppy_open";
    public static final String ANIM_OPENING = "World/Other/floppy_opening";
    public static final String ANIM_CLOSING = "World/Other/floppy_closing";
    public static final float START_SCALE = 0.35f;
    public static final float MAX_SHAKE_AMPLITUDE = 0.05f;

    //дырка для записи в координатах спрайта кассеты
    //хардкор а как иначе
    public static final float HOLE_MIN_X = 55f;
    public static final float HOLE_MAX_X = 63f;
    public static final float HOLE_MIN_Y = 62f;
    public static final float HOLE_MAX_Y = 77f;

    private State state = State.CLOSED;
    private Texture closedTexture;
    private Texture openTexture;
    private GifAnimation openingAnim;
    private GifAnimation closingAnim;

    private float x, y;
    private float scale = START_SCALE;
    private Action<Cassette> action;
    private float shakeIntensity;
    private float shakeTimer;
    private boolean malfunction;
    private boolean destroyed;

    public void preload() {
        //рофляночка
        if (closedTexture == null) {
            closedTexture = FutureUtil.join(assets.load(Texture.class, TEXTURE_CLOSED, AssetsManager.LoadType.SYNC));
        }
        if (openTexture == null) {
            openTexture = FutureUtil.join(assets.load(Texture.class, TEXTURE_OPEN, AssetsManager.LoadType.SYNC));
        }
        if (openingAnim == null) {
            openingAnim = FutureUtil.join(assets.load(GifAnimation.class, ANIM_OPENING, AssetsManager.LoadType.SYNC));
        }
        if (closingAnim == null) {
            closingAnim = FutureUtil.join(assets.load(GifAnimation.class, ANIM_CLOSING, AssetsManager.LoadType.SYNC));
        }
        if (closedTexture == null || openTexture == null || openingAnim == null || closingAnim == null) {
            Application.log.warn("Cassette: asset not loaded (closed={}, open={}, opening={}, closing={})",
                    closedTexture != null, openTexture != null, openingAnim != null, closingAnim != null);
        }
    }

    public void begin(float startX, float startY) {
        x = startX;
        y = startY;
        scale = START_SCALE;
        shakeIntensity = 0f;
        shakeTimer = 0f;
        action = null;
        state = State.CLOSED;
        malfunction = false;
        destroyed = false;
        preload();
        if (openingAnim != null) {
            openingAnim.reset();
        }
        if (closingAnim != null) {
            closingAnim.reset();
        }
    }

    public State state() {
        return state;
    }

    public void triggerMalfunction() {
        this.malfunction = true;
        this.shakeIntensity = 0f;
    }

    public void destroy() {
        this.destroyed = true;
        this.shakeIntensity = 0f;
    }

    public boolean destroyed() {
        return destroyed;
    }

    public void startOpening() {
        state = State.OPENING;
        if (openingAnim != null) {
            openingAnim.reset();
            openingAnim.play(false);
        }
    }

    public void startClosing() {
        state = State.CLOSING;
        if (closingAnim != null) {
            closingAnim.reset();
            closingAnim.play(false);
        }
    }

    public boolean isClosingDone() {
        return state == State.CLOSED || (closingAnim != null && closingAnim.finished());
    }

    public void setShakeIntensity(float intensity) {
        if (malfunction || destroyed) {
            return;
        }
        this.shakeIntensity = Math.max(0f, Math.min(1f, intensity));
    }

    public float shakeIntensity() {
        return shakeIntensity;
    }

    public void startExit(float targetX, float targetY, float duration) {
        MoveAction<Cassette> move = Actions.move(targetX, targetY, duration, Interpolation.smoothstep);
        ScaleAction<Cassette> scale = Actions.scale(1f, duration, Interpolation.smoothstep);
        ParallelAction<Cassette> parallel = Actions.parallel(move, scale);
        parallel.setActor(this);
        action = parallel;
    }

    public void startEnter(float targetX, float targetY, float duration) {
        MoveAction<Cassette> move = Actions.move(targetX, targetY, duration, Interpolation.smoothstep);
        ScaleAction<Cassette> scale = Actions.scale(START_SCALE, duration, Interpolation.smoothstep);
        ParallelAction<Cassette> parallel = Actions.parallel(move, scale);
        parallel.setActor(this);
        action = parallel;
    }

    public boolean isActionDone() {
        return action == null;
    }

    public boolean update(float delta) {
        float dtSec = delta / Time.ONE_SECOND;
        if (shakeIntensity > 0f) {
            shakeTimer += dtSec * (100f + 90f * shakeIntensity);
        }

        if (state == State.OPENING) {
            if (openingAnim != null) {
                openingAnim.update(dtSec);
                if (openingAnim.finished()) {
                    state = State.OPEN;
                }
            } else {
                state = State.OPEN;
            }
        } else if (state == State.CLOSING) {
            if (closingAnim != null) {
                closingAnim.update(dtSec);
                if (closingAnim.finished()) {
                    state = State.CLOSED;
                }
            } else {
                state = State.CLOSED;
            }
        }

        if (action == null) {
            return true;
        }
        if (action.act(delta)) {
            action = null;
            return true;
        }
        return false;
    }

    public Texture activeTexture() {
        Texture tex = switch (state) {
            case CLOSED -> closedTexture;
            case OPENING -> openingAnim != null ? openingAnim.currentFrame() : null;
            case OPEN -> openTexture;
            case CLOSING -> closingAnim != null ? closingAnim.currentFrame() : null;
        };
        //кассета не должна исчезать ни в одном состоянии
        if (tex == null) {
            tex = closedTexture;
        }
        return tex;
    }

    public void draw() {
        if (destroyed) {
            return;
        }
        Texture tex = activeTexture();
        if (tex == null) {
            return;
        }
        float drawX = x;
        float drawY = y;
        if (malfunction) {
            ThreadLocalRandom rnd = ThreadLocalRandom.current();
            float microAmp = 0.016f;

            drawX += (rnd.nextFloat() * 2f - 1f) * microAmp;
            drawY += (rnd.nextFloat() * 2f - 1f) * microAmp;
        } else if (shakeIntensity > 0f) {
            float amp = MAX_SHAKE_AMPLITUDE * shakeIntensity;
            ThreadLocalRandom rnd = ThreadLocalRandom.current();

            float jx = (rnd.nextFloat() * 2f - 1f) * 0.35f;
            float jy = (rnd.nextFloat() * 2f - 1f) * 0.35f;
            float nx = (float) Math.sin(shakeTimer) * 0.65f + jx;
            float ny = (float) Math.cos(shakeTimer * 1.13) * 0.65f + jy;

            drawX += nx * amp;
            drawY += ny * amp;
        }
        float w = WorldCoordinates.toWorld(tex.width()) * scale;
        float h = WorldCoordinates.toWorld(tex.height()) * scale;
        StackfulRender.draw(tex, Color.white, drawX - w / 2, drawY - h / 2, w, h);
    }

    public boolean writeHoleBounds(AABB out) {
        Texture tex = activeTexture();
        if (tex == null) {
            return false;
        }
        float texW = tex.width();
        float texH = tex.height();
        if (texW <= 0f || texH <= 0f) {
            return false;
        }
        float w = WorldCoordinates.toWorld(texW) * scale;
        float h = WorldCoordinates.toWorld(texH) * scale;
        float left = x - w / 2f;
        float top = y + h / 2f;
        float sx = w / texW;
        float sy = h / texH;

        out.minX = left + HOLE_MIN_X * sx;
        out.maxX = left + HOLE_MAX_X * sx;
        out.minY = top - (texH - HOLE_MIN_Y) * sy;
        out.maxY = top - (texH - HOLE_MAX_Y) * sy;

        return true;
    }

    public float x() {
        return x;
    }

    public float y() {
        return y;
    }

    public void moveTo(float x, float y) {
        this.x = x;
        this.y = y;
    }

    public float scale() {
        return scale;
    }

    public void scaleTo(float scale) {
        this.scale = scale;
    }
}
