package core.g2d;

import java.util.Arrays;

import core.Global;

import static core.g2d.OpenGL.DSA;
import static org.lwjgl.opengl.GL15.GL_ARRAY_BUFFER;
import static org.lwjgl.opengl.GL46C.*;

public final class VertexFormat {
    private final VertexAttribute[] attributes;
    private final int[] offsets;
    private final int[] streamByteSizes;
    private final int byteSize;

    int vao;
    int refCount = 1;

    public static VertexFormat of(VertexAttribute... vertexAttributes) {
        return new VertexFormat(vertexAttributes);
    }

    public VertexFormat(VertexAttribute... attributes) {
        this.attributes = attributes;
        this.offsets = new int[attributes.length];

        int maxStream = 0;
        for (VertexAttribute attr : attributes) {
            maxStream = Math.max(maxStream, attr.stream);
        }
        this.streamByteSizes = new int[maxStream + 1];
        for (int i = 0; i < attributes.length; i++) {
            VertexAttribute attr = attributes[i];
            offsets[i] = streamByteSizes[attr.stream];
            streamByteSizes[attr.stream] += attr.byteSize();
        }
        this.byteSize = streamByteSizes[0];
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VertexFormat that)) return false;
        return byteSize == that.byteSize
               && Arrays.equals(offsets, that.offsets)
               && Arrays.equals(attributes, that.attributes)
               && Arrays.equals(streamByteSizes, that.streamByteSizes);
    }

    @Override
    public int hashCode() {
        int h = 5381;
        h += (h << 5) + h + Arrays.hashCode(attributes);
        h += (h << 5) + h + Arrays.hashCode(offsets);
        h += (h << 5) + h + Arrays.hashCode(streamByteSizes);
        h += (h << 5) + h + byteSize;
        return h;
    }

    @Override
    public String toString() {
        return "VertexFormat{vao=" + vao + ", " +
               "attributes=" + Arrays.toString(attributes) +
               ", streams=" + Arrays.toString(streamByteSizes) +
               ", byteSize=" + byteSize +
               '}';
    }

    public int vertexByteSize() { return byteSize; }
    public int vertexByteSize(int stream) { return streamByteSizes[stream]; }

    public void setup(int... vbos) {
        if (vbos.length < streamByteSizes.length) {
            throw new IllegalArgumentException(
                    "Expected " + streamByteSizes.length + " vertex buffers, got " + vbos.length);
        }
        int vaoId = getVAO();
        if (DSA) {
            for (int i = 0; i < attributes.length; i++) {
                VertexAttribute attr = attributes[i];
                glVertexArrayVertexBuffer(vaoId, i, vbos[attr.stream], 0, streamByteSizes[attr.stream]);
            }
        } else {
            glBindVertexArray(vaoId);
            for (int i = 0; i < attributes.length; i++) {
                VertexAttribute attr = attributes[i];
                glBindBuffer(GL_ARRAY_BUFFER, vbos[attr.stream]);
                attr.enable(i, streamByteSizes[attr.stream], offsets[i]);
            }
            glBindVertexArray(0);
            glBindBuffer(GL_ARRAY_BUFFER, 0);
        }
    }

    public void bind() {
        glBindVertexArray(getVAO());
    }

    void enableAttributes() {
        if (DSA) {
            for (int i = 0; i < attributes.length; i++) {
                VertexAttribute attr = attributes[i];
                attr.enable(vao, i, streamByteSizes[attr.stream], offsets[i]);
            }
        } else { // требует заблаговременного бинда vao
            for (int i = 0; i < attributes.length; i++) {
                VertexAttribute attr = attributes[i];
                attr.enable(i, streamByteSizes[attr.stream], offsets[i]);
            }
        }
    }

    void bindVBO(int vbo) {
        ensureSingleStream();
        if (DSA) {
            for (int i = 0; i < attributes.length; i++) {
                glVertexArrayVertexBuffer(vao, i, vbo, 0, byteSize);
            }
        } else { // требует заблаговременного бинда vao
            glBindBuffer(GL_ARRAY_BUFFER, vbo);
        }
    }

    private void ensureSingleStream() {
        if (streamByteSizes.length != 1) {
            throw new IllegalStateException(
                    "VertexFormat has " + streamByteSizes.length + " streams; use setup(vbos...) instead");
        }
    }

    void bindEBO(int ebo) {
        if (DSA) {
            glVertexArrayElementBuffer(vao, ebo);
        } else { // требует заблаговременного бинда vao
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ebo);
        }
    }

    int getVAO() {
        int vaoId = vao;
        if (vaoId == 0) {
            Global.renderThread.ensureThisThread();
            vao = vaoId = OpenGL.createVertexArrays();

            OpenGL.bindVertexArray(vaoId);
            enableAttributes();
            if (Render.queue.ebo != null) {
                bindEBO(Render.queue.ebo.id);
            }
            // знаю свой код и поэтому не делаю это
            // OpenGL.bindVertexArray(0);
        }
        return vaoId;
    }
}
