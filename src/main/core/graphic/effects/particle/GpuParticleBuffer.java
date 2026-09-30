package core.graphic.effects.particle;

import java.nio.FloatBuffer;

import org.lwjgl.BufferUtils;

import core.g2d.Mesh;
import core.g2d.Shader;
import core.g2d.VertexFormat;
import core.util.Disposable;

import static org.lwjgl.opengl.GL11.GL_FLOAT;
import static org.lwjgl.opengl.GL11.GL_TRIANGLE_STRIP;
import static org.lwjgl.opengl.GL46.*;

public final class GpuParticleBuffer implements Disposable {
    public static final int QUAD_VERTICES = 4;

    private final int vao;
    private final int quadVbo;
    private final int instanceVbo;

    private final int maxInstances;
    private final int floatStride;

    private static final FloatBuffer QUAD;
    static {
        float[] q = {0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f};
        QUAD = BufferUtils.createFloatBuffer(q.length);
        QUAD.put(q).flip();
    }

    public GpuParticleBuffer(int maxInstances, int floatStride) {
        this.maxInstances = maxInstances;
        this.floatStride = floatStride;

        this.vao = glGenVertexArrays();
        this.quadVbo = glGenBuffers();
        this.instanceVbo = glGenBuffers();

        glBindVertexArray(this.vao);

        glBindBuffer(GL_ARRAY_BUFFER, this.quadVbo);
        glBufferData(GL_ARRAY_BUFFER, QUAD, GL_STATIC_DRAW);
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 0, 0);
        glEnableVertexAttribArray(0);
        glVertexAttribDivisor(0, 0);

        glBindBuffer(GL_ARRAY_BUFFER, this.instanceVbo);
        glBufferData(GL_ARRAY_BUFFER, (long) maxInstances * floatStride * Float.BYTES, GL_DYNAMIC_DRAW);

        glBindVertexArray(0);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
    }

    public void setupInstanceAttribs(VertexFormat instFormat) {
        int stride = instFormat.vertexByteSize();
        glBindVertexArray(vao);
        glBindBuffer(GL_ARRAY_BUFFER, instanceVbo);

        attribFloat(1, 2, stride, 0);
        attribFloat(2, 1, stride, 8);
        attribFloat(3, 1, stride, 12);
        attribFloat(4, 1, stride, 16);
        attribFloat(5, 1, stride, 20);
        attribFloat(6, 1, stride, 24);
        attribFloat(7, 1, stride, 28);

        glBindVertexArray(0);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
    }

    private void attribFloat(int location, int size, int strideBytes, int offsetBytes) {
        glEnableVertexAttribArray(location);
        glVertexAttribPointer(location, size, GL_FLOAT, false, strideBytes, offsetBytes);
        glVertexAttribDivisor(location, 1);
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

    public void draw(Shader shader, int instanceCount) {
        if (instanceCount <= 0) {
            return;
        }
        shader.use();
        glBindVertexArray(vao);
        glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, QUAD_VERTICES, instanceCount);
        glBindVertexArray(0);
        Mesh.resetBindState();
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
        glDeleteVertexArrays(vao);
    }
}
