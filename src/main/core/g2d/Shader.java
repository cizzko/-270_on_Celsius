package core.g2d;

import core.gen.UniformRelocations;
import core.math.MathUtil;
import core.util.Disposable;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.nio.IntBuffer;
import java.util.HashMap;
import java.util.Map;

import org.lwjgl.system.MemoryStack;

import static core.g2d.OpenGL.CAN_USE_EXPLICIT_UNIFORM_LOCATIONS;
import static org.lwjgl.opengl.GL11C.glFlush;
import static org.lwjgl.opengl.GL46.*;

public final class Shader implements Disposable {
    public static final int MAX_ID = 1 << 8;

    public static final String META_EXT    = ".meta.json";
    public static final String VERT_EXT    = ".vert";
    public static final String FRAG_EXT    = ".frag";
    public static final String COMPUTE_EXT = ".glsl";

    private static final Logger log = LogManager.getLogger("Shader");

    final int glHandle;
    final byte id;
    final String shaderName;

    final VertexFormat vertexFormat;
    final Map<String, Uniform> uniforms;
    final int tapeSize;

    static final byte HAS_u_texture       = 1 << 0;
    static final byte HAS_u_logical_ratio = 1 << 1;
    static final byte HAS_u_camera_pos    = 1 << 2;
    final byte defaultCompatibilitySet;

    final short[] uniformRelocationTable;

    Shader(int glHandle, byte id, String shaderName, VertexFormat vertexFormat) {
        this.glHandle = glHandle;
        this.id = id;
        this.shaderName = shaderName;
        this.vertexFormat = vertexFormat;

        var uniformMap = new HashMap<String, Uniform>();
        int uniformCount = glGetProgrami(glHandle, GL_ACTIVE_UNIFORMS);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer sizeBuf = stack.mallocInt(1);
            IntBuffer typeBuf = stack.mallocInt(1);
            for (int i = 0; i < uniformCount; i++) {
                String name = glGetActiveUniformName(glHandle, i);
                sizeBuf.clear();
                typeBuf.clear();
                glGetActiveUniform(glHandle, i, sizeBuf, typeBuf);
                int glType = typeBuf.get(0);
                Uniform.Type type = switch (glType) {
                    case GL_FLOAT -> Uniform.Type.FLOAT;
                    case GL_INT, GL_BOOL, GL_UNSIGNED_INT -> Uniform.Type.INT;
                    case GL_FLOAT_VEC2 -> Uniform.Type.VEC2F;
                    case GL_FLOAT_MAT3 -> Uniform.Type.MATRIX3F;
                    case GL_SAMPLER_2D -> Uniform.Type.TEXTURE2D;
                    default -> {
                        log.warn("Shader '{}': unknown GL uniform type 0x{} for '{}', assuming FLOAT",
                                shaderName, Integer.toHexString(glType), name);
                        // TODO лучше падать с исключением
                        yield Uniform.Type.FLOAT;
                    }
                };
                var uniform = new Uniform(type);
                int location = glGetUniformLocation(glHandle, name);
                uniform.location = MathUtil.toShortExact(location);
                uniformMap.put(name, uniform);
            }
        }
        this.uniforms = Map.copyOf(uniformMap);

        this.uniformRelocationTable = CAN_USE_EXPLICIT_UNIFORM_LOCATIONS ? null : UniformRelocations.computeTable(this);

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

        defaultCompatibilitySet = (byte)(
                (uniforms.containsKey("u_texture") ? HAS_u_texture : 0) |
                (uniforms.containsKey("u_logical_ratio") ? HAS_u_logical_ratio : 0) |
                (uniforms.containsKey("u_camera_pos") ? HAS_u_camera_pos : 0));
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
        return uniformRelocationTable[location];
    }

    public static Shader load(String name,
                              core.g2d.GLSLPreprocessor.PipelineResult pipelineResult,
                              VertexFormat vertexFormat) {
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
        var shader = new Shader(program, (byte)program, name, vertexFormat);
        ResourceCache.shadersById[program] = shader;

        glFlush();
        return shader;
    }

    private static int compileShader(int type, String source) {
        int id = glCreateShader(type);
        if (id == 0) {
            throw new ShaderCompilationException("glCreateShader(0x" + Integer.toHexString(type) + ") failed");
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
            throw new ShaderCompilationException("Failed to compile " + typeStr + " shader:\n" + log);
        }
        return id;
    }

    public static Shader loadCompute(String name, String computeSource) {
        computeSource = GLSLPreprocessor.processComputeUniformLocations(name, computeSource);
        if (log.isTraceEnabled()) {
            log.trace("['{}'] Compute shader", name);
            System.out.println(computeSource);
        }

        int computeShader = compileShader(GL_COMPUTE_SHADER, computeSource);

        int program = glCreateProgram();
        glAttachShader(program, computeShader);
        glLinkProgram(program);

        int status = glGetProgrami(program, GL_LINK_STATUS);
        if (status != GL_TRUE) {
            String log = glGetProgramInfoLog(program);
            throw new ShaderCompilationException("Failed to link compute shader '" + name + "':\n" + log);
        }
        glDeleteShader(computeShader);

        Shader shader = new Shader(program, (byte) program, name, null);
        ResourceCache.shadersById[program] = shader;

        glFlush();
        return shader;
    }

    public static final class ShaderCompilationException extends RuntimeException {
        public ShaderCompilationException(String message) {
            super(message);
        }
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

        public Type type()      { return type; }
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

    public void setUniformFloat(int location, float value) { OpenGL.Uniform1f(glHandle, location, value); }
    public void setUniformInt(int location, int value) { OpenGL.Uniform1i(glHandle, location, value); }

    /// GLSL bool-униформа грузится через glUniform1i (glUniform1b в OpenGL нет).
    public void setUniformBool(int location, boolean value) { OpenGL.Uniform1i(glHandle, location, value ? 1 : 0); }
    public void setUniformVec2f(int location, float x, float y) { OpenGL.Uniform2f(glHandle, location, x, y); }
    public void setUniformTexture2d(int location, short texId, int bindSlot) { OpenGL.bindTexture(glHandle, location, texId, bindSlot); }
}
