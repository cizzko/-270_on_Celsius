package core.graphic.effects;

import core.graphic.effects.particle.Particle;

public abstract class ExplosionEffect<PT extends Particle> extends InstancedParticleEffect<PT> {

    protected ExplosionEffect(int maxParticles) {
        super(maxParticles);
    }

    public abstract void explode(float x, float y);

    public boolean active() {
        return active;
    }

    @Override
    public void update(float dt) {
        if (!active) {
            return;
        }
        super.update(dt);
        if (aliveCount <= 0) {
            setActive(false);
        }
    }
}
