package core.graphic.effects.particle;

import java.nio.FloatBuffer;

public abstract class SphereParticle extends Particle {
    public float angle;
    public float pulse;
    public int texIndex;
    public float color;

    private static final int INSTANCE_FLOATS = 8;

    @Override
    public void writeToInstance(FloatBuffer dst, int instanceIndex) {
        int base = instanceIndex * INSTANCE_FLOATS;
        dst.put(base, pos.x);
        dst.put(base + 1, pos.y);
        dst.put(base + 2, size);
        dst.put(base + 3, alpha);
        dst.put(base + 4, angle);
        dst.put(base + 5, pulse);
        dst.put(base + 6, texIndex);
        dst.put(base + 7, color);
    }
}
