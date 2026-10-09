package core.graphic.effects;

import java.util.ArrayList;
import java.util.concurrent.ThreadLocalRandom;

import core.Global;
import core.Time;
import core.World.World;
import core.content.blocks.Block;
import core.g2d.Shaders;
import core.graphic.GuiDrawing;
import core.graphic.TexturePalette;
import core.graphic.TexturePalette.EdgePoint;
import core.graphic.effects.particle.GpuInstancedShader;
import core.graphic.effects.particle.GpuParticleBuffer;
import core.graphic.effects.particle.Particle;
import core.graphic.effects.particle.ParticleType;
import core.graphic.effects.particle.SuctionParticle;
import core.math.AABB;
import core.math.TmpShapes;

public final class SuctionEffect extends InstancedParticleEffect {

    public static final float RAMP_UP_DURATION = 1.2f;
    public static final float RAMP_DOWN_DURATION = 1.0f;
    public static final float STREAM_RATE = 400f;
    public static final int POOL_SIZE = 2048;
    public static final int MAX_SPAWN_PER_FRAME = 32;
    public static final float PARTICLE_SIZE_MIN = 0.10f;
    public static final float PARTICLE_SIZE_MAX = 0.12f;
    private static final float CANDIDATE_REBUILD_DRIFT = 4f;

    private float targetX, targetY;
    private final AABB targetArea = new AABB();
    private boolean targetAreaMode;
    private final ArrayList<Candidate> candidates = new ArrayList<>(512);
    private boolean candidatesValid;
    private float candidatesMinX, candidatesMinY, candidatesMaxX, candidatesMaxY;
    private float ramp;
    private float spawnAccum;
    private boolean sucking;
    private boolean stopping;

    public SuctionEffect() {
        super(POOL_SIZE);
    }

    public void start(float x, float y) {
        setTarget(x, y);
        ramp = 0f;
        spawnAccum = 0f;
        candidatesValid = false;
        sucking = true;
        stopping = false;
        cursor = 0;
        for (Particle p : pool) {
            if (p != null) {
                p.alive = false;
            }
        }
        aliveCount = 0;
        setActive(true);
    }

    public void setTarget(float x, float y) {
        targetX = x;
        targetY = y;
        targetAreaMode = false;
    }

    public void setTargetArea(AABB area) {
        targetArea.minX = area.minX;
        targetArea.minY = area.minY;
        targetArea.maxX = area.maxX;
        targetArea.maxY = area.maxY;
        targetX = (float) area.centerX();
        targetY = (float) area.centerY();
        targetAreaMode = true;
    }

    public void stop() {
        stopping = true;
    }

    public void stopImmediate() {
        sucking = false;
        stopping = false;
        ramp = 0f;
        spawnAccum = 0f;
        setActive(false);
    }

    public boolean sucking() {
        return sucking;
    }

    public boolean stopping() {
        return stopping;
    }

    public float power() {
        return ramp;
    }

    public float shakeFactor() {
        float base = ramp;
        if (aliveCount > 0 && ramp <= 0.2f) {
            float tail = Math.min(1f, aliveCount / 20f) * 0.15f;
            base = Math.max(base, tail);
        }
        return base;
    }

    public boolean active() {
        return active;
    }

    public int aliveCount() {
        return aliveCount;
    }

    @Override
    protected Particle createParticle() {
        return new SuctionParticle();
    }

    @Override
    protected ParticleType createType() {
        return new ParticleType("suction", new GpuParticleBuffer(POOL_SIZE, ParticleType.SPHERE_FLOATS), new GpuInstancedShader(Shaders.particleQuad), POOL_SIZE);
    }

    @Override
    protected boolean shouldSpawn(float dtSec) {
        return false;
    }

    @Override
    protected void initParticle(Particle p) {
    }

    @Override
    protected void compact() {
        int writeIndex = 0;
        for (int i = 0; i < pool.length; i++) {
            Particle p = pool[i];
            if (p != null && p.alive) {
                if (writeIndex != i) {
                    Particle dead = pool[writeIndex];
                    pool[writeIndex] = p;
                    pool[i] = dead;
                }
                writeIndex++;
            }
        }
        aliveCount = writeIndex;
        cursor = writeIndex;
    }

    private SuctionParticle obtainParticle() {
        int len = pool.length;
        if (aliveCount >= len) {
            return null;
        }
        int idx = Math.max(cursor, aliveCount);
        SuctionParticle sp = (SuctionParticle) pool[idx];
        if (sp == null) {
            sp = (SuctionParticle) createParticle();
            pool[idx] = sp;
        }
        cursor = idx + 1;
        if (cursor >= len) {
            cursor = 0;
        }
        return sp;
    }

    @Override
    public void update(float dt) {
        if (!active) {
            return;
        }
        float dtSec = dt / Time.ONE_SECOND;

        if (sucking) {
            if (!stopping) {
                ramp = Math.min(1f, ramp + dtSec / RAMP_UP_DURATION);
            } else {
                ramp = Math.max(0f, ramp - dtSec / RAMP_DOWN_DURATION);
                if (ramp == 0f) {
                    sucking = false;
                    stopping = false;
                }
            }

            if (ramp > 0f) {
                spawnAccum += dtSec * STREAM_RATE * (0.5f - 0.5f * (float) Math.cos(ramp * Math.PI));

                int toSpawn = Math.min((int) spawnAccum, MAX_SPAWN_PER_FRAME);
                if (toSpawn > 0) {
                    spawnAccum -= toSpawn;
                    spawnFromBlockEdges(toSpawn);
                }
            }
        }
        super.update(dt);

        if (!sucking && aliveCount == 0) {
            setActive(false);
        }
    }

    private static final int FACE_LEFT = 0;
    private static final int FACE_RIGHT = 1;
    private static final int FACE_DOWN = 2;
    private static final int FACE_UP = 3;

    private record Candidate(int blockX, int blockY, int face, TexturePalette.TextureEdges edges, int fallbackColor) {}

    private void spawnFromCandidate(Candidate cand, ThreadLocalRandom rnd) {
        TexturePalette.TextureEdges edges = cand.edges();
        EdgePoint pt = null;
        if (edges != null) {
            pt = switch (cand.face()) {
                case FACE_LEFT -> edges.randomLeft(rnd);
                case FACE_RIGHT -> edges.randomRight(rnd);
                case FACE_DOWN -> edges.randomDown(rnd);
                default -> edges.randomUp(rnd);
            };
        }
        float spawnX;
        float spawnY;
        int color;
        if (pt != null) {
            float jitter = (rnd.nextFloat() - 0.5f) / GuiDrawing.blockSize;
            spawnX = cand.blockX() + pt.relX();
            spawnY = cand.blockY() + pt.relY();
            color = pt.color();
            if (cand.face() == FACE_LEFT || cand.face() == FACE_RIGHT) {
                spawnY += jitter;
            } else {
                spawnX += jitter;
            }
        } else {
            color = cand.fallbackColor();
            switch (cand.face()) {
                case FACE_LEFT -> {
                    spawnX = cand.blockX();
                    spawnY = cand.blockY() + rnd.nextFloat();
                }
                case FACE_RIGHT -> {
                    spawnX = cand.blockX() + 1f;
                    spawnY = cand.blockY() + rnd.nextFloat();
                }
                case FACE_DOWN -> {
                    spawnX = cand.blockX() + rnd.nextFloat();
                    spawnY = cand.blockY();
                }
                default -> {
                    spawnX = cand.blockX() + rnd.nextFloat();
                    spawnY = cand.blockY() + 1f;
                }
            }
        }
        spawnParticle(spawnX, spawnY, color);
    }

    private void spawnFromBlockEdges(int maxSpawn) {
        World world = Global.world;
        if (world == null || maxSpawn <= 0) {
            return;
        }

        AABB camBounds = TmpShapes.aabb1;
        Global.camera.boundsTo(camBounds);
        camBounds.expand(1);

        int minX = (int) Math.floor(camBounds.minX);
        int maxX = (int) Math.ceil(camBounds.maxX);
        int minY = (int) Math.floor(camBounds.minY);
        int maxY = (int) Math.ceil(camBounds.maxY);

        if (!candidatesValid
                || Math.abs(minX - candidatesMinX) > CANDIDATE_REBUILD_DRIFT
                || Math.abs(maxX - candidatesMaxX) > CANDIDATE_REBUILD_DRIFT
                || Math.abs(minY - candidatesMinY) > CANDIDATE_REBUILD_DRIFT
                || Math.abs(maxY - candidatesMaxY) > CANDIDATE_REBUILD_DRIFT) {
            collectCandidates(world, minX, maxX, minY, maxY);
            candidatesMinX = minX;
            candidatesMaxX = maxX;
            candidatesMinY = minY;
            candidatesMaxY = maxY;
            candidatesValid = true;
        }

        ThreadLocalRandom rnd = ThreadLocalRandom.current();

        if (candidates.isEmpty()) {
            for (int i = 0; i < maxSpawn; i++) {
                spawnFallback();
            }
            return;
        }

        int limit = candidates.size();
        for (int i = 0; i < limit; i++) {
            int j = i + rnd.nextInt(limit - i);
            Candidate tmp = candidates.get(i);
            candidates.set(i, candidates.get(j));
            candidates.set(j, tmp);
        }

        int spawned = 0;
        for (int i = 0; i < limit && spawned < maxSpawn; i++) {
            spawnFromCandidate(candidates.get(i), rnd);
            spawned++;
        }
    }

    private void collectCandidates(World world, int minX, int maxX, int minY, int maxY) {
        candidates.clear();

        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                Block block = world.getBlock(x, y);
                if (block == null || block == Block.AIR || block.type == Block.Type.GAS) {
                    continue;
                }

                TexturePalette.TextureEdges edges = (block.texture != null) ? TexturePalette.edges(block.texture) : null;
                int fallbackColor = (block.texture != null) ? TexturePalette.get(block.texture) : TexturePalette.DEFAULT_COLOR;

                if (isAir(world, x - 1, y)) {
                    candidates.add(new Candidate(x, y, FACE_LEFT, edges, fallbackColor));
                }
                if (isAir(world, x + 1, y)) {
                    candidates.add(new Candidate(x, y, FACE_RIGHT, edges, fallbackColor));
                }
                if (isAir(world, x, y - 1)) {
                    candidates.add(new Candidate(x, y, FACE_DOWN, edges, fallbackColor));
                }
                if (isAir(world, x, y + 1)) {
                    candidates.add(new Candidate(x, y, FACE_UP, edges, fallbackColor));
                }
            }
        }
    }

    private static boolean isAir(World world, int x, int y) {
        Block b = world.getBlock(x, y);
        return b == null || b == Block.AIR || b.type == Block.Type.GAS;
    }

    private void spawnParticle(float spawnX, float spawnY, int color) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        float size = PARTICLE_SIZE_MIN + rnd.nextFloat() * (PARTICLE_SIZE_MAX - PARTICLE_SIZE_MIN);

        float destX = targetX;
        float destY = targetY;
        if (targetAreaMode) {
            destX = (float) (targetArea.minX + rnd.nextDouble() * targetArea.width());
            destY = (float) (targetArea.minY + rnd.nextDouble() * targetArea.height());
        }
        float toX = destX - spawnX;
        float toY = destY - spawnY;

        SuctionParticle sp = obtainParticle();
        if (sp != null) {
            sp.init(spawnX, spawnY, destX, destY, (2f + 4f * ramp) * (float) Math.sqrt(toX * toX + toY * toY), size, color);
            sp.alive = true;
        }
    }

    private void spawnFallback() {
        float ang = (float) (ThreadLocalRandom.current().nextDouble() * Math.PI * 2);
        float rad = 2f + (float) (ThreadLocalRandom.current().nextDouble() * 5f);
        float bx = targetX + (float) Math.cos(ang) * rad;
        float by = targetY + (float) Math.sin(ang) * rad;

        World world = Global.world;
        int color = TexturePalette.DEFAULT_COLOR;
        if (world != null) {
            Block b = world.getBlock((int) bx, (int) by);
            if (b != null && b != Block.AIR) {
                color = TexturePalette.get(b.texture);
            }
        }

        spawnParticle(bx, by, color);
    }

    @Override
    public void setActive(boolean active) {
        super.setActive(active);
        if (!active) {
            sucking = false;
            stopping = false;
            ramp = 0f;
            spawnAccum = 0f;
            candidatesValid = false;
            candidates.clear();
        }
    }
}
