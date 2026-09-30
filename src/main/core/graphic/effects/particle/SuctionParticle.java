package core.graphic.effects.particle;

import java.util.concurrent.ThreadLocalRandom;

public final class SuctionParticle extends SphereParticle {
    public float targetX, targetY;
    public float accel;

    public static final float MAX_SPEED = 24f;
    public static final float KILL_RADIUS = 0.05f;
    public static final float SAFETY_TIMEOUT = 2.5f;

    private float age;

    public void init(float x, float y, float targetX, float targetY, float accel, float size, int rgba8888) {
        pos.set(x, y);
        vel.set(0, 0);
        this.targetX = targetX;
        this.targetY = targetY;
        this.accel = accel;
        this.size = size;
        angle = (float) (ThreadLocalRandom.current().nextDouble() * (Math.PI * 2));
        color = Float.intBitsToFloat(rgba8888);
        alpha = 0f;
        pulse = 0f;
        texIndex = 0;
        age = 0f;
        alive = true;
    }

    @Override
    public void update(float dt) {
        float dx = targetX - pos.x;
        float dy = targetY - pos.y;
        float dist = (float) Math.sqrt(dx * dx + dy * dy);

        if (dist < KILL_RADIUS) {
            alive = false;
            return;
        }

        float inv = 1f / Math.max(dist, 0.001f);
        vel.x += dx * inv * accel * dt;
        vel.y += dy * inv * accel * dt;
        float speed = (float) Math.sqrt(vel.x * vel.x + vel.y * vel.y);
        if (speed > MAX_SPEED) {
            vel.x *= MAX_SPEED / speed;
            vel.y *= MAX_SPEED / speed;
        }

        if (speed * dt >= dist) {
            pos.set(targetX, targetY);
            alive = false;
            return;
        }

        pos.x += vel.x * dt;
        pos.y += vel.y * dt;

        age += dt;
        if (age > SAFETY_TIMEOUT) {
            alive = false;
            return;
        }

        alpha = Math.min(1f, age / 0.1f) * Math.min(1f, dist / 0.2f);
    }

    @Override
    public void draw() {
    }

    @Override
    public void reset() {
        super.reset();
        targetX = targetY = 0;
        accel = 0;
        age = 0f;
    }
}
