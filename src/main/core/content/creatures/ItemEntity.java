package core.content.creatures;

import core.Time;
import core.World.Creatures.Physics;
import core.World.Creatures.Player.Inventory.Inventory;
import core.content.ItemStack;
import core.content.blocks.Block;
import core.content.entity.comp.InventoryComponent;
import core.content.entity.comp.PhysicalBody;
import core.content.entity.LivingEntity;
import core.g2d.Fill;
import core.g2d.Lines;
import core.g2d.StackfulRender;
import core.graphic.Color;
import core.graphic.ShadowMap;
import core.graphic.WorldDrawing;
import core.math.AABB;
import core.math.TmpShapes;
import core.math.Vector2d;
import core.math.Vector2f;
import core.util.Debug;

import static core.Global.*;
import static core.WorldCoordinates.*;

public final class ItemEntity implements LivingEntity {
    public static final int ITEM_DROPPED_SIZE   = 32; // пиксели
    public static final int MOVE_DST            = 3;  // блоки

    private static final byte FLAG_DEAD     = 1 << 0;
    private static final byte FLAG_PREVIEW  = 1 << 1;
    private static final byte FLAG_SELECTED = 1 << 2;
    private static final byte FLAG_PINNED   = 1 << 3;

    public short id;
    public long flags;

    private double x, y;
    private double lastX, lastY;

    public final ItemStack itemStack;

    public float hp, phase;
    private float bendPhase;
    private final Vector2f velocity = new Vector2f();
    private final Vector2f acceleration = new Vector2f();

    public void setPhase(float phase) {
        this.phase = phase;
    }

    public ItemEntity(ItemStack itemStack) {
        this.itemStack = itemStack;
    }

    private void setFlag(int flag, boolean st) {
        if (st) {
            this.flags |= flag;
        } else {
            this.flags &= ~flag;
        }
    }
    private void flipFlag(int flag) {
        flags ^= flag;
    }
    private boolean isFlag(int flag) { return (flags & flag) != 0; }

    public boolean isPreview() { return isFlag(FLAG_PREVIEW); }
    public void setPreview(boolean state) { setFlag(FLAG_PREVIEW, state); }

    public boolean isSelected() { return isFlag(FLAG_SELECTED); }
    public void setSelected(boolean state) { setFlag(FLAG_SELECTED, state); }

    public boolean isPinned() { return isFlag(FLAG_PINNED); }
    public void setPinned(boolean state) { setFlag(FLAG_PINNED, state); }

    public short id() {
        return id;
    }

    public void setId(short id) {
        this.id = id;
    }

    public float hp() { return hp; }

    public void hitboxTo(AABB out) {
        out.setRectangle(x, y, width(), height());
    }

    public CollisionResult onCollide(PhysicalBody them) {
        if (isPreview()) {
            return CollisionResult.WALKTHROUGH;
        }
        if (them instanceof InventoryComponent comp) {
            comp.addItem(itemStack);
            remove();
        } else if (them instanceof ItemEntity other && other.itemStack.isSame(itemStack)) {
            if (itemStack.count() > other.itemStack.count() && itemStack.merge(other.itemStack) > 0) {
                other.remove();
            } else {
                if (other.itemStack.merge(itemStack) > 0) {
                    remove();
                }
            }
        }
        return CollisionResult.WALKTHROUGH;
    }

    public void updateLastPosition() {
        lastX = x;
        lastY = y;
    }

    public double lastX() { return lastX; }
    public double lastY() { return lastY; }

    public float width()  { return toWorld(ITEM_DROPPED_SIZE); }
    public float height() { return toWorld(ITEM_DROPPED_SIZE); }

    public void update() {
        if (isPreview()) {
            return;
        }

        var hitbox = TmpShapes.aabb1;
        player.hitboxTo(hitbox);
        double pcx = hitbox.centerX();
        double pcy = hitbox.centerY();

        float dstToPlayer = (float) Math.sqrt(dstSq(pcx, pcy));
        if (dstToPlayer <= MOVE_DST && dstToPlayer > INV_BLOCK_SIZE &&
                    raycastTo(player.blockX(), player.blockY(), (x, y) ->
                            world.getBlockId(x, y) != 0)) {
            float acceleration = Math.min(3, 1.45f * (mass() * Physics.WEIGHT_FACTOR) * (1f - (dstToPlayer / MOVE_DST)));
            var dir = TmpShapes.v1d.set(pcx, pcy)
                    .sub(x, y)
                    .nor()
                    .scale(acceleration * Time.delta);
            velocity.add(dir.xf(), dir.yf());
        }
    }

    public interface RaycastChecker {
        boolean check(int x, int y);
    }

    public boolean raycastTo(int x, int y, RaycastChecker checker) {
        return raycastTo(blockX(), blockY(), x, y, checker);
    }

    public static boolean raycastTo(int x1, int y1, int x2, int y2, RaycastChecker checker) {
        int dx = Math.abs(x2 - x1);
        int dy = Math.abs(y2 - y1);

        int sx = (x1 < x2) ? 1 : -1;
        int sy = (y1 < y2) ? 1 : -1;

        int err = dx - dy;

        do {
            int e2 = 2 * err;

            if (e2 > -dy) {
                err -= dy;
                x1 += sx;
            }

            if (e2 < dx) {
                err += dx;
                y1 += sy;
            }

            if (x1 == x2 && y1 == y2) {
                return true;
            }
            if (checker.check(x1, y1)) {
                return false;
            }
        } while (true);
    }

    @Override
    public boolean isVisible(AABB viewport) {
        return viewport.overlaps(drawX(), drawY(), drawX() + width(), drawY() + height());
    }

    public float bobOffset() {
        float amplitude = 1 / 4f;
        float frequency = 0.45f;
        float tSeconds = phase / Time.ONE_SECOND;

        return amplitude * 0.5f * (1f - (float) Math.cos(2f * Math.PI * frequency * tSeconds));
    }

    private static float smoothstep01(float x) {
        float t = Math.min(1f, Math.max(0f, x));
        return t * t * (3f - 2f * t);
    }

    private static float linkEndTo(float x0, float y0, float itemX, float itemY, float half, float maxEnd) {
        float dx = itemX - x0;
        float dy = itemY - y0;
        float len = (float) Math.hypot(dx, dy);
        if (len <= 0.01f) {
            return 0f;
        }
        float ux = dx / len;
        float uy = dy / len;
        float end = Math.min(len - Math.min(half / Math.max(Math.abs(ux), 1e-4f),
                half / Math.max(Math.abs(uy), 1e-4f)), maxEnd);
        if (end <= 0.01f) {
            return 0f;
        }
        TmpShapes.v1f.set(x0 + ux * end, y0 + uy * end);
        return end;
    }

    private boolean linkBroken() {
        return Inventory.isDragged(this) && Inventory.isDraggingOutside();
    }

    public static Vector2d linkStart(PlayerEntity pl) {
        pl.hitboxTo(TmpShapes.aabb1);
        return TmpShapes.v1d.set(TmpShapes.aabb1.centerX() - toWorld(15f),
                TmpShapes.aabb1.centerY() - toWorld(7f));
    }

    private void drawPlayerLink(float itemX, float itemY, float halfSize) {
        if (player == null) {
            return;
        }
        Vector2f center = camera.relativize(linkStart(player));
        float x0 = center.x;
        float y0 = center.y;
        float end = linkEndTo(x0, y0, itemX, itemY, halfSize, linkBroken() ? toWorld(18f) : Float.MAX_VALUE);
        if (end <= 0.01f) {
            return;
        }

        float distPx = toPixels((float) Math.hypot(itemX - x0, itemY - y0));
        int segs = (int) Math.min(Lines.BEAM_MAX_SEGMENTS, Math.max(1f, distPx / 14f));
        bendPhase += Time.delta * (0.4f / Time.ONE_SECOND) * (1f + smoothstep01(distPx / 150f) * 2f);
        if (bendPhase >= (float) (Math.PI * 2)) {
            bendPhase -= (float) (Math.PI * 2);
        }
        float seed = id() * 0.61803399f;
        float dirX = (TmpShapes.v1f.x - x0) / end;
        float arcW = smoothstep01((distPx - 25f) / (150f - 25f)) * smoothstep01(Math.abs(dirX));
        float arcAmp = Math.min(end * 0.07f, toWorld(14f)) * arcW;
        float noiseAmp = toWorld(1.5f) * (1f - 0.9f * arcW);

        Lines.drawBeam(x0, y0, TmpShapes.v1f.x, TmpShapes.v1f.y,
                toWorld(30f) * 0.5f, toWorld(5f) * 0.5f,
                arcAmp, noiseAmp, segs, seed, bendPhase, 1f);
    }

    public double drawX() { return Physics.applyAlpha(lastX, x); }
    public double drawY() { return Physics.applyAlpha(lastY, y) + bobOffset(); }

    public void splatLinkLight(ShadowMap.Emitter out, PlayerEntity player) {
        if (!isPreview() || player == null) {
            return;
        }
        if (linkBroken()) {
            return;
        }

        Vector2d start = linkStart(player);
        float x0 = (float) start.x;
        float y0 = (float) start.y;

        float half = width() * 0.5f;
        float end = linkEndTo(x0, y0, (float) drawX() + half, (float) drawY() + half, half, Float.MAX_VALUE);
        if (end <= 0.01f) {
            return;
        }
        ShadowMap.splatBeam(out, x0, y0, TmpShapes.v1f.x, TmpShapes.v1f.y, 0.187f);
    }

    public void draw(float dx) {
        float periodTicks = Time.ONE_SECOND / 0.45f;

        phase = (phase + Time.delta) % periodTicks;
        if (phase < 0f) {
            phase += periodTicks;
        }
        double rx = drawX() + dx;
        double ry = drawY();
        var pos = camera.relativize(rx, ry);
        float posX = pos.x;
        float posY = pos.y;

        float w = width();
        Color shadow = ShadowMap.getEntityColorTo(rx, ry, w, w, TmpShapes.c1);

        if (isPreview() && Inventory.inventoryOpen) {
            drawPlayerLink(posX + w * 0.5f, posY + w * 0.5f, w * 0.5f);
        }

        StackfulRender.draw(itemStack.item().texture, shadow.rgba8888(), posX, posY, w, w);
        float framePad = toWorld(2f);
        if (isSelected()) {
            Fill.rectangleBorder(posX - framePad, posY - framePad, w + framePad * 2f, w + framePad * 2f,
                    toWorld(1.5f), Color.rgba8888(255, 255, 255, 210));
        }
        if (isPinned()) {
            Fill.rectangleBorder(posX - framePad, posY - framePad, w + framePad * 2f, w + framePad * 2f,
                    toWorld(1.5f), Color.rgba8888(255, 196, 74, 235));
        }
        if (itemStack.count() > 1) {
            WorldDrawing.drawGameText(posX, posY, String.valueOf(itemStack.count()), shadow.rgba8888());
        }
    }

    public float maxHp() {
        return 100;
    }

    public boolean isDead() {
        return isFlag(FLAG_DEAD);
    }

    public void setHp(float hp) {
        this.hp = hp;
        if (hp <= 0) {
            remove();
        }
    }

    public void damage(float d, DamageSource source) {
        if (source == DamageSource.FALL || isDead()) {
            return;
        }

        this.hp -= d;
        if (hp <= 0) {
            remove();
        }
    }

    public double x() { return x; }
    public double y() { return y; }

    public void setPosition(double x, double y) {
        this.x = x;
        this.y = y;
    }
    public void mirrorX(double dx) { this.x += dx; this.lastX += dx; }
    public void setY(double y) { this.y = y; }

    public double dstSq(double x, double y) {
        double dx = x - this.x;
        double dy = y - this.y;
        return dx * dx + dy * dy;
    }

    public Vector2f velocity() {
        return velocity;
    }
    public Vector2f acceleration() {
        return acceleration;
    }

    public float mass() {
        return itemStack.item().mass;
    }

    public void remove() {
        LivingEntity.super.remove();
        setFlag(FLAG_DEAD, true);
        hp = 0;
        velocity.set(0, 0);
        acceleration.set(0, 0);
    }

    public String toString() {
        return "Item[" + itemStack + "]#" + id;
    }
}
