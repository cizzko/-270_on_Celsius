package core.graphic.effects.particle;

import core.g2d.Shader;

public final class ParticleType {
    public final String name;
    public final GpuParticleBuffer buffer;
    public final Shader shader;
    public final int maxInstances;
    public final int floatStride;

    public static final int SPHERE_FLOATS = 7;

    public ParticleType(String name, GpuParticleBuffer buffer, Shader shader, int maxInstances) {
        this.name = name;
        this.buffer = buffer;
        this.shader = shader;
        this.maxInstances = maxInstances;
        this.floatStride = SPHERE_FLOATS;
    }

    @Override
    public String toString() {
        return "ParticleType{" +
               "name='" + name + '\'' +
               ", maxInstances=" + maxInstances +
               ", floatStride=" + floatStride +
               ", shader=" + shader +
               '}';
    }
}
