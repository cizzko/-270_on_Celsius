package core.g2d;

import core.Application;
import core.Global;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.lwjgl.opengl.*;

import java.lang.foreign.MemorySegment;
import java.nio.IntBuffer;
import java.util.List;

import static org.lwjgl.opengl.ARBBindlessTexture.*;
import static org.lwjgl.opengl.GL46C.*;

public final class OpenGL {
    private OpenGL() {}

    public static void saveHandle(int glHandle) {
        if (!GL_ARB_bindless_texture) {
            return;
        }
        runOnRenderThread(() -> fetchTextureHandle(glHandle));
    }

    public static void deleteHandle(int glHandle) {
        if (!GL_ARB_bindless_texture) {
            return;
        }
        runOnRenderThread(() -> {
            if (glHandle < 0 || glHandle >= BindlessBinding.handlesByTex.length) {
                return;
            }
            long texHandle = BindlessBinding.handlesByTex[glHandle];
            BindlessBinding.handlesByTex[glHandle] = 0;
            if (texHandle != 0 && glIsTextureHandleResidentARB(texHandle)) {
                glMakeTextureHandleNonResidentARB(texHandle);
            }
        });
    }

    private static void runOnRenderThread(Runnable task) {
        var rt = Global.renderThread;
        if (rt == null || rt.isRenderThread()) {
            runQuietly(task);
            return;
        }
        if (rt.getState() == Thread.State.TERMINATED) {
            Application.log.error("[OpenGL] render thread terminated, skipping handle task");
            return;
        }
        if (!rt.isAlive()) {
            // Not started yet (Window.init window, sole starter is the calling main thread): run inline.
            runQuietly(task);
            return;
        }
        try {
            rt.submitAndWait(task);
        } catch (Exception e) {
            Application.log.error("[OpenGL] render-thread handle task failed", e);
        }
    }

    private static void runQuietly(Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            Application.log.error("[OpenGL] render-thread handle task failed", e);
        }
    }

    private static void fetchTextureHandle(int glHandle) {
        if (glHandle <= 0 || glHandle >= BindlessBinding.handlesByTex.length) {
            Application.log.error("[OpenGL] saveHandle: invalid texture id {}", glHandle);
            return;
        }
        if (!glIsTexture(glHandle)) {
            Application.log.error("[OpenGL] saveHandle: texture {} does not exist", glHandle);
            return;
        }
        long texHandle = glGetTextureHandleARB(glHandle);
        if (texHandle == 0) {
            Application.log.error("[OpenGL] saveHandle: glGetTextureHandleARB({}) returned 0, glError=0x{}",
                    glHandle, Integer.toHexString(glGetError()));
            return;
        }
        BindlessBinding.handlesByTex[glHandle] = texHandle;
        glMakeTextureHandleResidentARB(texHandle);
    }

    public static int createVertexArrays() {
        if (DSA)
            return glCreateVertexArrays();
        return glGenVertexArrays();
    }

    public static int createBuffer() {
        if (DSA)
            return glCreateBuffers();
        return glGenBuffers();
    }

    public static void setBufferData(int array, int target, MemorySegment segment, int usage) {
        long byteSize = segment.byteSize();
        long nativeAddress = segment.address();
        if (DSA) {
            nglNamedBufferData(array, byteSize, nativeAddress, usage);
        } else {
            int tempVao = ensureElementArrayBinding(target);
            int prev = glGetInteger(bufferBindingQuery(target));
            glBindBuffer(target, array);
            nglBufferData(target, byteSize, nativeAddress, usage);
            glBindBuffer(target, prev);
            releaseTempVao(tempVao);
        }
    }

    public static void setBufferData(int array, int target, IntBuffer buffer, int usage) {
        if (DSA) {
            glNamedBufferData(array, buffer, usage);
        } else {
            int tempVao = ensureElementArrayBinding(target);
            int prev = glGetInteger(bufferBindingQuery(target));
            glBindBuffer(target, array);
            glBufferData(target, buffer, usage);
            glBindBuffer(target, prev);
            releaseTempVao(tempVao);
        }
    }

    public static void setBufferData(int array, int target, long byteSize, int usage) {
        if (DSA) {
            glNamedBufferData(array, byteSize, usage);
        } else {
            int tempVao = ensureElementArrayBinding(target);
            int prev = glGetInteger(bufferBindingQuery(target));
            glBindBuffer(target, array);
            glBufferData(target, byteSize, usage);
            glBindBuffer(target, prev);
            releaseTempVao(tempVao);
        }
    }

    public static void bufferSubData(int vbo, int target, long byteOffset, long byteSize, MemorySegment segment) {
        MemorySegment slice = segment.asSlice(byteOffset, byteSize);
        long nativeAddress = slice.address();
        if (DSA) {
            nglNamedBufferSubData(vbo, byteOffset, byteSize, nativeAddress);
        } else {
            int tempVao = ensureElementArrayBinding(target);
            int prev = glGetInteger(bufferBindingQuery(target));
            glBindBuffer(target, vbo);
            nglBufferSubData(target, byteOffset, byteSize, nativeAddress);
            glBindBuffer(target, prev);
            releaseTempVao(tempVao);
        }
    }

    private static int bufferBindingQuery(int target) {
        return switch (target) {
            case GL_ARRAY_BUFFER -> GL_ARRAY_BUFFER_BINDING;
            case GL_ELEMENT_ARRAY_BUFFER -> GL_ELEMENT_ARRAY_BUFFER_BINDING;
            case GL_UNIFORM_BUFFER -> GL_UNIFORM_BUFFER_BINDING;
            case GL_SHADER_STORAGE_BUFFER -> GL_SHADER_STORAGE_BUFFER_BINDING;
            case GL_PIXEL_PACK_BUFFER -> GL_PIXEL_PACK_BUFFER_BINDING;
            case GL_PIXEL_UNPACK_BUFFER -> GL_PIXEL_UNPACK_BUFFER_BINDING;
            case GL_COPY_READ_BUFFER -> GL_COPY_READ_BUFFER_BINDING;
            case GL_COPY_WRITE_BUFFER -> GL_COPY_WRITE_BUFFER_BINDING;
            case GL_DRAW_INDIRECT_BUFFER -> GL_DRAW_INDIRECT_BUFFER_BINDING;
            case GL_DISPATCH_INDIRECT_BUFFER -> GL_DISPATCH_INDIRECT_BUFFER_BINDING;
            case GL_ATOMIC_COUNTER_BUFFER -> GL_ATOMIC_COUNTER_BUFFER_BINDING;
            case GL_TRANSFORM_FEEDBACK_BUFFER -> GL_TRANSFORM_FEEDBACK_BUFFER_BINDING;
            case GL_TEXTURE_BUFFER -> GL_TEXTURE_BUFFER_BINDING;
            case GL_QUERY_BUFFER -> GL_QUERY_BUFFER_BINDING;
            case GL_PARAMETER_BUFFER -> GL_PARAMETER_BUFFER_BINDING;
            default -> throw new IllegalArgumentException("Unsupported buffer target: 0x" + Integer.toHexString(target));
        };
    }

    private static int ensureElementArrayBinding(int target) {
        if (target != GL_ELEMENT_ARRAY_BUFFER || glGetInteger(GL_VERTEX_ARRAY_BINDING) != 0) {
            return 0;
        }
        int vao = glGenVertexArrays();
        glBindVertexArray(vao);
        return vao;
    }

    private static void releaseTempVao(int vao) {
        if (vao != 0) {
            glBindVertexArray(0);
            glDeleteVertexArrays(vao);
        }
    }

    public static int createFramebuffers() {
        if (DSA)
            return glCreateFramebuffers();
        return glGenFramebuffers();
    }

    public static void framebufferTexture2D(int fbo, int attachment, int texture) {
        if (DSA) {
            glNamedFramebufferTexture(fbo, attachment, texture, 0);
            return;
        }
        int prev = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
        glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, attachment, GL_TEXTURE_2D, texture, 0);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, prev);
    }

    public static int createTextures(int target) {
        if (DSA) return glCreateTextures(target);
        return glGenTextures();
    }

    public static void bindTexture(int target, int id) {
        if (DSA)
            return;
        glBindTexture(target, id);
    }

    public static void textureParameteri(int target, int id, int pname, int param) {
        if (DSA)
            glTextureParameteri(id, pname, param);
        else
            glTexParameteri(target, pname, param);
    }

    public static void texStorage2D(int target, int id, int levels, int internalformat, int width, int height) {
        if (DSA) {
            glTextureStorage2D(id, levels, internalformat, width, height);
        } else {
            glTexStorage2D(target, levels, internalformat, width, height);
        }
    }

    public static void texSubImage2D(int target, int id, int level, int xoffset, int yoffset,
                                     int width, int height, int format, int type, MemorySegment pixels) {
        long nativeAddress = pixels.address();
        if (DSA) {
            nglTextureSubImage2D(id, level, xoffset, yoffset, width, height, format, type, nativeAddress);
        } else {
            nglTexSubImage2D(target, level, xoffset, yoffset, width, height, format, type, nativeAddress);
        }
    }

    public static void bindBuffer(int target, int id) {
        glBindBuffer(target, id);
    }

    public static void UniformMatrix3fv(int shaderId, int loc, boolean transpose, float[] res) {
        if (DSA) {
            glProgramUniformMatrix3fv(shaderId, loc, transpose, res);
        } else {
            glUniformMatrix3fv(loc, transpose, res);
        }
    }

    public static void Uniform2f(int shaderId, int loc, float x, float y) {
        if (DSA) {
            glProgramUniform2f(shaderId, loc, x, y);
        } else {
            glUniform2f(loc, x, y);
        }
    }

    public static void Uniform1f(int shaderId, int loc, float v) {
        if (DSA) {
            glProgramUniform1f(shaderId, loc, v);
        } else {
            glUniform1f(loc, v);
        }
    }

    public static void Uniform1i(int shaderId, int loc, int i) {
        if (DSA) {
            glProgramUniform1i(shaderId, loc, i);
        } else {
            glUniform1i(loc, i);
        }
    }

    public static void bindVertexArray(int vao) {
        if (DSA)
            return;
        glBindVertexArray(vao);
    }

    private static final class BindlessBinding {
        private static final long[] handlesByTex = new long[Texture.MAX_ID];
    }

    static final int MAJOR_VERSION;
    static final int MINOR_VERSION;
    static final int VER;
    static final boolean IS_CORE_PROFILE;
    static final boolean CAN_USE_EXPLICIT_UNIFORM_LOCATIONS, CAN_USE_EXPLICIT_OUT_LOCATIONS;

    static final boolean GL_ARB_bindless_texture;
    public static final boolean DSA;

    static {
        int[] iptr = new int[1];
        glGetIntegerv(GL_MAJOR_VERSION, iptr);
        MAJOR_VERSION = iptr[0];
        glGetIntegerv(GL_MINOR_VERSION, iptr);
        MINOR_VERSION = iptr[0];

        glGetIntegerv(GL_CONTEXT_PROFILE_MASK, iptr);
        IS_CORE_PROFILE = (iptr[0] & GL_CONTEXT_CORE_PROFILE_BIT) != 0;

        VER = ((MAJOR_VERSION * 100) + (MINOR_VERSION * 10));
        var caps = GL.getCapabilities();
        var GL_ARB_explicit_uniform_location = caps.GL_ARB_explicit_uniform_location;
        var GL_ARB_separate_shader_objects = caps.GL_ARB_separate_shader_objects;

        var render = Global.gameSettings.render;

        // Некоторые драйверы врут.
        // Версии декларируемые ими зачастую не соответствуют возможностям
        // или реализация содержит множество багов. Поэтому автоматическое включение
        // многих флагов приведет в среднем только пессимизации и ужасным глюкам
        //    Конечно, должен быть способ по железу отсеять совсем старьё...

        GL_ARB_bindless_texture            = render.bindlessTextures && caps.GL_ARB_bindless_texture;
        DSA                                = render.dsa && (VER >= 450 || caps.GL_ARB_direct_state_access);

        CAN_USE_EXPLICIT_UNIFORM_LOCATIONS = VER >= 420 || GL_ARB_explicit_uniform_location;
        CAN_USE_EXPLICIT_OUT_LOCATIONS     = VER >= 420 || GL_ARB_separate_shader_objects;

        Application.log.trace("[OpenGL] GL_ARB_bindless_texture: {}", GL_ARB_bindless_texture);
        Application.log.trace("[OpenGL] CAN_USE_EXPLICIT_UNIFORM_LOCATIONS: {}", CAN_USE_EXPLICIT_UNIFORM_LOCATIONS);
        Application.log.trace("[OpenGL] DSA: {}", DSA);
    }

    public static void bindTexture(int shaderId, int loc, short texId, int unit) {
        int id = Short.toUnsignedInt(texId);
        if (GL_ARB_bindless_texture) {
            if (DSA) glProgramUniformHandleui64ARB(shaderId, loc, BindlessBinding.handlesByTex[id]);
            else     glUniformHandleui64ARB(loc, BindlessBinding.handlesByTex[id]);
        } else {
            if (DSA) glBindTextureUnit(unit, id);
            else {
                glActiveTexture(GL_TEXTURE0 + unit);
                GL11.glBindTexture(GL_TEXTURE_2D, id);
            }
            Uniform1i(shaderId, loc, unit);
        }
    }

    public static List<String> computeInjectedText() {
        var baseList = new ObjectArrayList<String>(4);
        String versionStr = "#version " + VER + (IS_CORE_PROFILE ? " core" : "");
        baseList.add(versionStr);

        var caps = GL.getCapabilities();

        if (VER < 420 && caps.GL_ARB_explicit_uniform_location)
            baseList.add("#extension GL_ARB_explicit_uniform_location : require");
        if (VER < 420 && caps.GL_ARB_separate_shader_objects)
            baseList.add("#extension GL_ARB_separate_shader_objects : require");
        if (caps.GL_ARB_bindless_texture)
            baseList.add("#extension GL_ARB_bindless_texture : require");
        return baseList;
    }
}
