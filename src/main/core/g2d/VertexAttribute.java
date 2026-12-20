package core.g2d;

import static org.lwjgl.opengl.GL46C.*;

public final class VertexAttribute {
    public final int size;
    public final Type type;
    public final int divisor;
    public final Format format;
    public final int stream;

    VertexAttribute(int size, Type type, int divisor, Format format) {
        this(size, type, divisor, format, 0);
    }

    VertexAttribute(int size, Type type, int divisor, Format format, int stream) {
        this.size = size;
        this.type = type;
        this.divisor = divisor;
        this.format = format;
        this.stream = stream;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof VertexAttribute that)) return false;
        return size == that.size
               && divisor == that.divisor
               && stream == that.stream
               && type == that.type
               && format == that.format;
    }

    @Override
    public int hashCode() {
        int h = 5381;
        h += (h << 5) + h + size;
        h += (h << 5) + h + divisor;
        h += (h << 5) + h + stream;
        h += (h << 5) + h + type.hashCode();
        h += (h << 5) + h + format.hashCode();
        return h;
    }

    @Override
    public String toString() {
        return "VertexAttribute{" +
               "size=" + size +
               ", type=" + type +
               ", divisor=" + divisor +
               ", format=" + format +
               ", stream=" + stream +
               '}';
    }

    public static VertexAttribute create(int size, Type type, int divisor, Format format) {
        return new VertexAttribute(size, type, divisor, format);
    }

    public static VertexAttribute create(int size, Type type, int divisor, Format format, int stream) {
        return new VertexAttribute(size, type, divisor, format, stream);
    }

    public int byteSize() {
        return size * type.byteSize;
    }

    public void enable(int vao, int index, int vertexByteSize, int offset) {
        glEnableVertexArrayAttrib(vao, index);

        format.enable(vao, index, size, type.glType, vertexByteSize, offset);
        glVertexArrayAttribBinding(vao, index, index);
        glVertexArrayBindingDivisor(vao, index, divisor);
    }

    public void enable(int index, int vertexByteSize, int offset) {
        glEnableVertexAttribArray(index);
        format.enable(index, size, type.glType, vertexByteSize, offset);
        glVertexAttribDivisor(index, divisor);
    }

    public enum Format {
        DIRECT_FLOAT {
            @Override
            void enable(int vao, int index, int size, int glType, int vertexByteSize, int offset) {
                glVertexArrayAttribFormat(vao, index, size, glType, false, offset);
            }

            @Override
            void enable(int index, int size, int glType, int vertexByteSize, int offset) {
                glVertexAttribPointer(index, size, glType, false, vertexByteSize, offset);
            }
        },
        INTEGRAL {
            @Override
            void enable(int vao, int index, int size, int glType, int vertexByteSize, int offset) {
                glVertexArrayAttribIFormat(vao, index, size, glType, offset);
            }

            @Override
            void enable(int index, int size, int glType, int vertexByteSize, int offset) {
                glVertexAttribIPointer(index, size, glType, vertexByteSize, offset);
            }
        },
        NORMALIZED {
            @Override
            void enable(int vao, int index, int size, int glType, int vertexByteSize, int offset) {
                glVertexArrayAttribFormat(vao, index, size, glType, true, offset);
            }

            @Override
            void enable(int index, int size, int glType, int vertexByteSize, int offset) {
                glVertexAttribPointer(index, size, glType, true, vertexByteSize, offset);
            }
        };

        abstract void enable(int index, int size, int glType, int vertexByteSize, int offset);

        abstract void enable(int vao, int index, int size, int glType, int vertexByteSize, int offset);
    }

    public enum Type {
        FLOAT(Float.BYTES, GL_FLOAT),
        UNSIGNED_BYTE(Byte.BYTES, GL_UNSIGNED_BYTE),
        BYTE(Byte.BYTES, GL_BYTE),
        UNSIGNED_SHORT(Short.BYTES, GL_UNSIGNED_SHORT),
        SHORT(Short.BYTES, GL_SHORT),
        UNSIGNED_INT(Integer.BYTES, GL_UNSIGNED_INT),
        INT(Integer.BYTES, GL_INT);

        public final int byteSize;
        public final int glType;

        Type(int byteSize, int glType) {
            this.byteSize = byteSize;
            this.glType = glType;
        }
    }
}
