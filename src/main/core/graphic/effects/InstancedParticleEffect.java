package core.graphic.effects;

import java.nio.FloatBuffer;

import org.lwjgl.BufferUtils;

import core.Application;
import core.Global;
import core.Time;
import core.g2d.VertexAttribute;
import core.g2d.VertexFormat;
import core.graphic.effects.particle.GpuInstancedShader;
import core.graphic.effects.particle.Particle;
import core.graphic.effects.particle.ParticleType;

import static core.Global.camera;
import static org.lwjgl.opengl.GL46.GL_BLEND;
import static org.lwjgl.opengl.GL46.GL_ONE_MINUS_SRC_ALPHA;
import static org.lwjgl.opengl.GL46.GL_SRC_ALPHA;
import static org.lwjgl.opengl.GL46.glBlendFunc;
import static org.lwjgl.opengl.GL46.glDisable;
import static org.lwjgl.opengl.GL46.glEnable;
import static org.lwjgl.opengl.GL46.glIsEnabled;

public abstract class InstancedParticleEffect extends ParticleEffect {

    private final FloatBuffer cpuData;
    private final FloatBuffer gpuData;
    private final float[] gpuScratch;
    private float[] publishedData = new float[0];
    private volatile int publishedCount;
    private volatile ParticleType type;
    private volatile boolean gpuFailed;
    private boolean gpuFailedLogged;
    private float elapsed;

    protected InstancedParticleEffect(int maxParticles) {
        super(maxParticles);
        int capacity = maxParticles * ParticleType.SPHERE_FLOATS;
        this.cpuData = BufferUtils.createFloatBuffer(capacity);
        this.gpuData = BufferUtils.createFloatBuffer(capacity);
        this.gpuScratch = new float[capacity];
    }

    protected abstract ParticleType createType();

    private static VertexFormat instanceFormat() {
        VertexAttribute.Type f = VertexAttribute.Type.FLOAT;
        return VertexFormat.of(
                VertexAttribute.create(2, f, VertexAttribute.Format.DIRECT_FLOAT),
                VertexAttribute.create(1, f, VertexAttribute.Format.DIRECT_FLOAT),
                VertexAttribute.create(1, f, VertexAttribute.Format.DIRECT_FLOAT),
                VertexAttribute.create(1, f, VertexAttribute.Format.DIRECT_FLOAT),
                VertexAttribute.create(1, f, VertexAttribute.Format.DIRECT_FLOAT),
                VertexAttribute.create(1, f, VertexAttribute.Format.DIRECT_FLOAT),
                VertexAttribute.create(1, f, VertexAttribute.Format.DIRECT_FLOAT));
    }

    @Override
    public void update(float dt) {
        elapsed += dt / Time.ONE_SECOND;
        if (!active) {
            return;
        }
        if (gpuFailed) {
            setActive(false);
            return;
        }
        super.update(dt);
        collectInstances();
    }

    private void collectInstances() {
        int n = 0;
        cpuData.clear();
        for (Particle p : pool) {
            if (p != null && p.alive) {
                p.writeToInstance(cpuData, n);
                n++;
            }
        }
        int floats = n * ParticleType.SPHERE_FLOATS;
        cpuData.limit(floats);
        cpuData.position(0);
        if (publishedData.length < floats) {
            publishedData = new float[floats];
        }
        cpuData.get(0, publishedData, 0, floats);
        publishedCount = n;
    }

    @Override
    public void draw() {
        int n = publishedCount;
        if (n <= 0) {
            return;
        }
        ParticleType t = type;
        if (t == null) {
            if (!Global.renderThread.isRenderThread()) {
                return;
            }
            synchronized (this) {
                t = type;
                if (t == null) {
                    t = createType();
                    t.buffer.setupInstanceAttribs(instanceFormat());
                    type = t;
                }
            }
        }
        try {
            int floats = n * ParticleType.SPHERE_FLOATS;
            gpuData.clear();
            System.arraycopy(publishedData, 0, gpuScratch, 0, floats);
            gpuData.put(gpuScratch, 0, floats);
            gpuData.limit(floats);
            gpuData.position(0);
            t.buffer.uploadInstances(gpuData, n);

            GpuInstancedShader sh = t.shader;
            sh.use();
            sh.setLogicalRatio(camera.projectionScale.x, camera.projectionScale.y);
            sh.setCameraPos((float) camera.position.x, (float) camera.position.y);
            sh.setTime(elapsed);

            boolean blendOn = glIsEnabled(GL_BLEND);
            glEnable(GL_BLEND);
            glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
            t.buffer.draw(sh.shader(), n);
            if (!blendOn) {
                glDisable(GL_BLEND);
            }
        } catch (Exception e) {
            failGpu("Particle draw failed: " + getClass().getSimpleName(), e);
        }
    }

    private void failGpu(String message, Throwable t) {
        gpuFailed = true;
        if (gpuFailedLogged) {
            return;
        }
        gpuFailedLogged = true;
        Application.log.error(message, t);
    }
}
