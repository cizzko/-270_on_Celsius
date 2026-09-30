package core.graphic.effects.particle;

import java.nio.FloatBuffer;

import core.math.Vector2f;

public abstract class Particle {
    public Vector2f pos = new Vector2f();
    public Vector2f vel = new Vector2f();
    public float life;
    public float maxLife;
    public float size;
    public float alpha = 1f;
    public boolean alive;

    public abstract void update(float dt);

    public abstract void draw();

    public abstract void writeToInstance(FloatBuffer dst, int instanceIndex);

    public void reset() {
        alive = false;
        life = 0;
        alpha = 0;
    }
}
