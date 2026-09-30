package core.graphic.effects.particle;

import java.nio.FloatBuffer;

import core.graphic.Color;

public class SparkParticle extends SphereParticle {
    public float drag;
    public float gravity;
    private float initialSize;

    public void init(float x, float y, float vx, float vy, float size, float maxLife, float drag) {
        init(x, y, vx, vy, size, maxLife, drag, 14.0f);
    }

    public void init(float x, float y, float vx, float vy, float size, float maxLife, float drag, float gravity) {
        this.pos.set(x, y);
        this.vel.set(vx, vy);
        this.size = size;
        this.initialSize = size;
        this.maxLife = Math.max(0.05f, maxLife);
        this.life = 0f;
        this.drag = drag;
        this.gravity = gravity;
        this.alpha = 1f;
        this.pulse = 0f;
        this.texIndex = 0;
        this.color = Float.intBitsToFloat(Color.white);
        this.alive = true;
    }

    @Override
    public void update(float dt) {
        if (!alive) {
            return;
        }

        life += dt;
        if (life >= maxLife) {
            alive = false;
            return;
        }

        float dragFactor = Math.max(0f, 1f - drag * dt);
        vel.x *= dragFactor;
        vel.y = vel.y * dragFactor - gravity * dt;

        pos.x += vel.x * dt;
        pos.y += vel.y * dt;

        float t = life / maxLife;

        int r = 255;
        int g, b;
        if (t < 0.20f) {
            float k = t / 0.20f;

            g = 255;
            b = (int) (255 * (1f - k * 0.85f));
        } else if (t < 0.55f) {
            float k = (t - 0.20f) / 0.35f;

            g = (int) (255 * (1f - k * 0.65f));
            b = (int) (38 * (1f - k));
        } else {
            float k = (t - 0.55f) / 0.45f;

            r = (int) (255 * (1f - k * 0.40f));
            g = (int) (89 * (1f - k));
            b = 0;
        }

        if (t < 0.75f) {
            alpha = 1f;
        } else {
            alpha = (1f - t) / 0.25f;
        }

        size = initialSize * (1f - 0.35f * t);
        color = Float.intBitsToFloat(Color.rgba8888(r, g, b, (int) (alpha * 255)));
    }

    @Override
    public void draw() {

    }

    @Override
    public void reset() {
        super.reset();
        maxLife = 0f;
        drag = 0f;
        gravity = 0f;
        initialSize = 0f;
    }
}
