package core.graphic.effects.particle;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.nio.FloatBuffer;

import core.g2d.OpenGL;
import core.g2d.VertexFormat;
import core.util.Disposable;

import static org.lwjgl.opengl.GL11.GL_TRIANGLE_STRIP;
import static org.lwjgl.opengl.GL46.*;

public final class GpuParticleBuffer implements Disposable {
    public static final int QUAD_VERTICES = 4;

    private final int quadVbo;
    private final int instanceVbo;

    private final int maxInstances;
    private final int floatStride;
    private VertexFormat format;

    public GpuParticleBuffer(int maxInstances, int floatStride) {
        this.maxInstances = maxInstances;
        this.floatStride = floatStride;

        this.quadVbo = OpenGL.createBuffer();
        this.instanceVbo = OpenGL.createBuffer();

        OpenGL.bindBuffer(GL_ARRAY_BUFFER, quadVbo);
        try (var larena = Arena.ofConfined()) {
            var quad = larena.allocateFrom(ValueLayout.JAVA_FLOAT,
                    0f, 0f,
                    1f, 0f,
                    0f, 1f,
                    1f, 1f);
            glBufferData(GL_ARRAY_BUFFER, quad.asByteBuffer(), GL_STATIC_DRAW);
        }

        OpenGL.bindBuffer(GL_ARRAY_BUFFER, instanceVbo);
        glBufferData(GL_ARRAY_BUFFER, (long) maxInstances * floatStride * Float.BYTES, GL_DYNAMIC_DRAW);
        OpenGL.bindBuffer(GL_ARRAY_BUFFER, 0);
    }

    public void setupInstanceAttribs(VertexFormat format) {
        int expectedInstanceBytes = floatStride * Float.BYTES;
        if (format.vertexByteSize(1) != expectedInstanceBytes) {
            throw new IllegalArgumentException(
                    "Instance stream stride mismatch: format=" + format.vertexByteSize(1) +
                    ", buffer=" + expectedInstanceBytes);
        }
        this.format = format;
    }

    public void uploadInstances(FloatBuffer data, int count) {
        if (count <= 0) {
            return;
        }
        int floats = Math.min(Math.min(count, maxInstances) * floatStride, data.remaining());
        if (floats <= 0) {
            return;
        }
        int savedPos = data.position();
        int savedLimit = data.limit();
        data.position(0).limit(floats);
        glBindBuffer(GL_ARRAY_BUFFER, instanceVbo);
        glBufferSubData(GL_ARRAY_BUFFER, 0, data);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
        data.position(savedPos).limit(savedLimit);
    }

    public void draw(int instanceCount) {
        if (instanceCount <= 0 || format == null) {
            return;
        }
        format.setup(quadVbo, instanceVbo);
        format.bind();
        glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, QUAD_VERTICES, instanceCount);
        glBindVertexArray(0);
    }

    public int maxInstances() {
        return maxInstances;
    }

    public int floatStride() {
        return floatStride;
    }

    @Override
    public void close() {
        glDeleteBuffers(quadVbo);
        glDeleteBuffers(instanceVbo);
    }
}
