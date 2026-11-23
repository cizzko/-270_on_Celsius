package core.g2d;

import core.gen.UniformRelocations;
import core.math.MathUtil;
import core.util.Disposable;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.IntBuffer;
import java.util.Map;

import org.lwjgl.system.MemoryStack;

import static core.g2d.OpenGL.CAN_USE_EXPLICIT_UNIFORM_LOCATIONS;
import static org.lwjgl.opengl.GL11C.glFlush;
import static org.lwjgl.opengl.GL46.*;

public final class Shader implements Disposable {
    public static final int MAX_ID = 1 << 8;

    public static final String META_EXT = ".meta.json";
    public static final String VERT_EXT = ".vert";
    public static final String FRAG_EXT = ".frag";

    private static final Logger log = LogManager.getLogger("Shader");

    final int glHandle;
    final byte id;
    final String shaderName;

    final VertexFormat vertexFormat;
    final Map<String, Uniform> uniforms;
    final int tapeSize;
    final short[] relocationTable;

    Shader(int glHandle, byte id, String shaderName, VertexFormat vertexFormat, Map<String, Uniform> uniforms) {
        this.glHandle = glHandle;
        this.id = id;
        this.shaderName = shaderName;
        this.vertexFormat = vertexFormat;
        this.uniforms = Map.copyOf(uniforms);

        int uniformCount = glGetProgrami(glHandle, GL_ACTIVE_UNIFORMS);

        for (int i = 0; i < uniformCount; i++) {
            String name = glGetActiveUniformName(glHandle, i);
            var uni = uniforms.get(name);
            if (uni == null) {
                throw new IllegalArgumentException("No uniform with name: '" + name + "' present in meta.json");
            }
            int location = glGetUniformLocation(glHandle, name);
            uni.location = MathUtil.toShortExact(location);
        }

        this.relocationTable = CAN_USE_EXPLICIT_UNIFORM_LOCATIONS
                ? null
                : UniformRelocations.computeTable(this);

        int size = 0;
        for (var value : uniforms.values()) {
            size ++;
            switch (value.type()) {
                case TEXTURE2D, FLOAT, INT -> size++;
                case VEC2F -> size += 2;
                case MATRIX3F -> size += 9;
            }
        }
        tapeSize = size;
    }

    public byte id() { return id; }

    public VertexFormat vertexFormat() { return vertexFormat; }

    public Map<String, Uniform> uniforms() {
        return uniforms;
    }

    public String name() {
        return shaderName;
    }

    int relocate(/* unsigned short */ int location) {
        if (CAN_USE_EXPLICIT_UNIFORM_LOCATIONS) {
            return location;
        }
        return Short.toUnsignedInt(relocationTable[location]);
    }

    public static Shader load(String name,
                              core.g2d.GLSLPreprocessor.PipelineResult pipelineResult,
                              VertexFormat vertexFormat, Map<String, Uniform> uniforms) {
        if (log.isTraceEnabled()) {
            log.trace("['{}'] Vertex shader", name);
            System.out.println(pipelineResult.modifiedVertexSource());
            log.trace("['{}'] Fragment shader", name);
            System.out.println(pipelineResult.modifiedFragmentSource());
        }

        int vertexShader = compileShader(GL_VERTEX_SHADER, pipelineResult.modifiedVertexSource());
        int fragmentShader = compileShader(GL_FRAGMENT_SHADER, pipelineResult.modifiedFragmentSource());

        int program = glCreateProgram();
        glAttachShader(program, vertexShader);
        glAttachShader(program, fragmentShader);
        glLinkProgram(program);

        int status = glGetProgrami(program, GL_LINK_STATUS);
        if (status != GL_TRUE) {
            String log = glGetProgramInfoLog(program);
            throw new IllegalArgumentException("Failed to link shader:\n" + log);
        }

        glDeleteShader(vertexShader);
        glDeleteShader(fragmentShader);

        vertexFormat = ResourceCache.intern(vertexFormat);
        var shader = new Shader(program, (byte)program, name, vertexFormat, uniforms);
        ResourceCache.shadersById[program] = shader;

        glFlush();
        return shader;
    }

    private static int compileShader(int type, String source) {
        int id = glCreateShader(type);
        if (id == 0) {
            log.error("Failed to compile shader program:");
            System.err.println(source);
            System.exit(1);
            return 0; // error
        }
        glShaderSource(id, source);
        glCompileShader(id);

        int status = glGetShaderi(id, GL_COMPILE_STATUS);
        if (status != GL_TRUE) {
            String log = glGetShaderInfoLog(id);
            glDeleteShader(id);

            String typeStr = switch (type) {
                case GL_VERTEX_SHADER -> "vertex";
                case GL_FRAGMENT_SHADER -> "fragment";
                case GL_COMPUTE_SHADER -> "compute";
                default -> "unnamed(0x" + Integer.toHexString(type) + ")";
            };
            throw new IllegalArgumentException("Failed to compile " + typeStr + " shader:\n" + log);
        }
        return id;
    }

    public static Shader loadCompute(String name, String computeSource) {
        int computeShader = compileShader(GL_COMPUTE_SHADER, computeSource);

        int program = glCreateProgram();
        glAttachShader(program, computeShader);
        glLinkProgram(program);

        int status = glGetProgrami(program, GL_LINK_STATUS);
        if (status != GL_TRUE) {
            String log = glGetProgramInfoLog(program);
            throw new IllegalArgumentException("Failed to link compute shader '" + name + "':\n" + log);
        }
        glDeleteShader(computeShader);

        Map<String, Uniform> uniformMap = new java.util.HashMap<>();
        int uniformCount = glGetProgrami(program, GL_ACTIVE_UNIFORMS);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer sizeBuf = stack.mallocInt(1);
            IntBuffer typeBuf = stack.mallocInt(1);
            for (int i = 0; i < uniformCount; i++) {
                String uname = glGetActiveUniformName(program, i);
                sizeBuf.clear();
                typeBuf.clear();
                glGetActiveUniform(program, i, sizeBuf, typeBuf);
                int glType = typeBuf.get(0);
                Uniform.Type type = switch (glType) {
                    case GL_FLOAT -> Uniform.Type.FLOAT;
                    case GL_INT, GL_BOOL, GL_UNSIGNED_INT -> Uniform.Type.INT;
                    case GL_FLOAT_VEC2 -> Uniform.Type.VEC2F;
                    case GL_FLOAT_MAT3 -> Uniform.Type.MATRIX3F;
                    case GL_SAMPLER_2D -> Uniform.Type.TEXTURE2D;
                    default -> {
                        log.warn("Compute shader '{}': unknown GL uniform type 0x{} for '{}', assuming FLOAT",
                        name, Integer.toHexString(glType), uname);

                        yield Uniform.Type.FLOAT;
                    }
                };
                Uniform u = new Uniform(type);
                int location = glGetUniformLocation(program, uname);

                u.location = MathUtil.toShortExact(location);
                uniformMap.put(uname, u);
            }
        }

        Shader shader = new Shader(program, (byte) program, name, null, uniformMap);
        ResourceCache.shadersById[program] = shader;

        glFlush();
        return shader;
    }

    public void use() {
        glUseProgram(id);
    }

    @Override
    public String toString() {
        return "Shader{" +
                "name='" + shaderName +
                "', id=" + id +
                ", vertexFormat=" + vertexFormat +
                ", uniforms=" + uniforms +
                '}';
    }

    @Override
    public void close() {
        ResourceCache.shadersById[id] = null;
        ResourceCache.dispose(vertexFormat);
        glDeleteProgram(id);
    }

    public static final class Uniform {

        private final Type type;

        private short location;

        public Uniform(Type type) {
            this.type = type;
        }

        public Type type()    { return type; }
        public short location() { return location; }

        @Override
        public String toString() {
            return "Uniform{" +
                   "type=" + type +
                   ", location=" + location +
                   '}';
        }

        public enum Type {
            TEXTURE2D,
            VEC2F,
            FLOAT,
            INT,
            MATRIX3F
        }
    }

    public void setUniformFloat(String name, float value) {
        var u = uniforms.get(name);
        if (u == null) return;
        glUniform1f(u.location, value);
    }

    public void setUniformInt(String name, int value) {
        var u = uniforms.get(name);
        if (u == null) return;
        glUniform1i(u.location, value);
    }

    public void setUniformVec2f(String name, float x, float y) {
        var u = uniforms.get(name);
        if (u == null) return;
        glUniform2f(u.location, x, y);
    }

    public void setUniformMat3(String name,
                               float m00, float m01, float m02,
                               float m10, float m11, float m12,
                               float m20, float m21, float m22) {
        var u = uniforms.get(name);
        if (u == null) return;
        glUniformMatrix3fv((int) u.location, false, new float[]{m00,m01,m02,m10,m11,m12,m20,m21,m22});
    }

    public void setUniformTexture2d(String name, short texId, int bindSlot) {
        var u = uniforms.get(name);
        if (u == null) return;
        OpenGL.bindTexture(glHandle, u.location, texId, bindSlot);
    }
}
