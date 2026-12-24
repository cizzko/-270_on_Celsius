package core.graphic.effects.particle;

import java.nio.FloatBuffer;

public abstract class SphereParticle extends Particle {
    public float angle;
    public float pulse;
    public float color;

    private static final int INSTANCE_FLOATS = 7;

    @Override
    public void writeTo(FloatBuffer dst, int instanceIndex) {
        int base = instanceIndex * INSTANCE_FLOATS;
        dst.put(base, pos.x);
        dst.put(base + 1, pos.y);
        dst.put(base + 2, size);
        dst.put(base + 3, alpha);
        dst.put(base + 4, angle);
        dst.put(base + 5, pulse);
        dst.put(base + 6, color);
    }
}
