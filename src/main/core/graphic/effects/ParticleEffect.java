package core.graphic.effects;

import core.Global;
import core.Time;
import core.graphic.effects.particle.Particle;

import java.util.Arrays;

public abstract class ParticleEffect<ParticleType extends Particle> extends Effect {

    public static final float LOD_RADIUS = 50f;
    public static final int LOD_CHECK_INTERVAL = 8;

    protected Particle[] pool;
    protected int aliveCount;
    protected int cursor;
    protected int ageFrames;

    protected ParticleEffect(int maxParticles) {
        this.pool = new Particle[maxParticles];
    }

    protected abstract ParticleType createParticle();

    protected abstract boolean shouldSpawn(float dt);

    protected abstract void initParticle(ParticleType p);

    protected void spawn() {
        @SuppressWarnings("unchecked")
        var p = (ParticleType) pool[cursor];
        if (p == null) {
            p = createParticle();
            pool[cursor] = p;
        }
        initParticle(p);
        p.alive = true;
        cursor = (cursor + 1) % pool.length;
        aliveCount++;
    }

    @Override
    public void update(float dt) {
        if (!active) {
            return;
        }

        float dtSec = dt / Time.ONE_SECOND;
        if (shouldSpawn(dtSec)) {
            spawn();
        }
        for (Particle p : pool) {
            if (p != null && p.alive) {
                p.update(dtSec);
            }
        }

        ageFrames++;
        if ((ageFrames & (LOD_CHECK_INTERVAL - 1)) == 0 && Global.player != null) {
            float px = (float) Global.player.x();
            float py = (float) Global.player.y();
            float limitSq = LOD_RADIUS * LOD_RADIUS;
            for (Particle p : pool) {
                if (p != null && p.alive) {
                    float dx = p.pos.x - px;
                    float dy = p.pos.y - py;
                    if (dx * dx + dy * dy > limitSq) {
                        p.alive = false;
                    }
                }
            }
        }

        compact();
    }

    protected void compact() {
        int writeIndex = 0;
        for (Particle p : pool) {
            if (p != null && p.alive) {
                pool[writeIndex] = p;
                writeIndex++;
            }
        }
        for (int i = writeIndex; i < pool.length; i++) {
            pool[i] = null;
        }
        aliveCount = writeIndex;
    }

    @Override
    public void draw() {
        if (!active) {
            return;
        }
        for (Particle p : pool) {
            if (p != null && p.alive) {
                p.draw();
            }
        }
    }

    @Override
    public void setActive(boolean active) {
        this.active = active;
        if (!active) {

            Arrays.fill(pool, null);
            aliveCount = 0;
            cursor = 0;
            ageFrames = 0;
        }
    }
}
