package core.graphic.effects;

public abstract class ExplosionEffect extends InstancedParticleEffect {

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
