package core.graphic.effects;

import java.util.concurrent.ThreadLocalRandom;

import core.g2d.Shaders;
import core.graphic.effects.particle.GpuInstancedShader;
import core.graphic.effects.particle.GpuParticleBuffer;
import core.graphic.effects.particle.Particle;
import core.graphic.effects.particle.ParticleType;
import core.graphic.effects.particle.SparkParticle;

public final class SparkExplosionEffect extends ExplosionEffect {

    public static final int POOL_SIZE = 256;
    public static final int SPARKS_COUNT = 110;

    public SparkExplosionEffect() {
        super(POOL_SIZE);
    }

    @Override
    protected ParticleType createType() {
        return new ParticleType("sparkExplosion", new GpuParticleBuffer(POOL_SIZE, ParticleType.SPHERE_FLOATS), new GpuInstancedShader(Shaders.particleQuad), POOL_SIZE);
    }

    @Override
    protected Particle createParticle() {
        return new SparkParticle();
    }

    @Override
    protected boolean shouldSpawn(float dtSec) {
        return false;
    }

    @Override
    protected void initParticle(Particle p) {
    }

    @Override
    public void explode(float x, float y) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int count = Math.min(SPARKS_COUNT, pool.length);

        for (int i = 0; i < count; i++) {
            SparkParticle sp = (SparkParticle) pool[i];
            if (sp == null) {
                sp = new SparkParticle();
                pool[i] = sp;
            }

            float vx, vy;
            if (i < (int) (count * 0.82f)) {
                float angle = (float) (Math.PI * (0.16 + rnd.nextDouble() * 0.68));
                float speed = 12.0f + rnd.nextFloat() * 16.0f;
                vx = (float) Math.cos(angle) * speed;
                vy = (float) Math.sin(angle) * speed + (4.0f + rnd.nextFloat() * 8.0f);
            } else {
                float angle = (float) (rnd.nextDouble() * Math.PI * 2);
                float speed = 8.0f + rnd.nextFloat() * 12.0f;
                vx = (float) Math.cos(angle) * speed;
                vy = (float) Math.sin(angle) * speed;
            }

            sp.init(x, y, vx, vy,
                    0.035f + rnd.nextFloat() * 0.035f,
                    0.85f + rnd.nextFloat() * 0.55f,
                    1.0f + rnd.nextFloat() * 0.8f,
                    14.0f + rnd.nextFloat() * 6.0f);
        }

        for (int i = count; i < pool.length; i++) {
            if (pool[i] != null) {
                pool[i].alive = false;
            }
        }

        aliveCount = count;
        setActive(true);
    }
}
