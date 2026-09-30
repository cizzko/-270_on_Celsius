package core.graphic.effects.particle;

public final class ParticleType {
    public final String name;
    public final GpuParticleBuffer buffer;
    public final GpuInstancedShader shader;
    public final int maxInstances;
    public final int floatStride;

    public static final int SPHERE_FLOATS = 8;

    public ParticleType(String name, GpuParticleBuffer buffer, GpuInstancedShader shader, int maxInstances) {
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
