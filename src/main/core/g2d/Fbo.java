package core.g2d;

import core.Global;
import core.util.Disposable;

import static org.lwjgl.opengl.GL46.*;

public final class Fbo implements Disposable {

    private final int fboId;
    private int colorTex;
    private int width, height;

    public Fbo(int width, int height) {
        fboId = OpenGL.createFramebuffers();
        resize(width, height);
    }

    public int colorTex() {
        return colorTex;
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    public void resize(int w, int h) {
        Global.renderThread.ensureThisThread();
        if (colorTex != 0 && w == width && h == height) {
            return;
        }
        if (colorTex != 0) {
            OpenGL.deleteHandle(colorTex);
            glDeleteTextures(colorTex);
        }
        width = w;
        height = h;

        colorTex = OpenGL.createTextures(GL_TEXTURE_2D);
        OpenGL.bindTexture(GL_TEXTURE_2D, colorTex);
        OpenGL.textureParameteri(GL_TEXTURE_2D, colorTex, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        OpenGL.textureParameteri(GL_TEXTURE_2D, colorTex, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        OpenGL.textureParameteri(GL_TEXTURE_2D, colorTex, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        OpenGL.textureParameteri(GL_TEXTURE_2D, colorTex, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        OpenGL.texStorage2D(GL_TEXTURE_2D, colorTex, 1, GL_RGBA8, w, h);
        OpenGL.bindTexture(GL_TEXTURE_2D, 0);
        OpenGL.saveHandle(colorTex);

        OpenGL.framebufferTexture2D(fboId, GL_COLOR_ATTACHMENT0, colorTex);
    }

    public void bind() {
        glBindFramebuffer(GL_FRAMEBUFFER, fboId);
        glViewport(0, 0, width, height);
        glColorMask(true, true, true, true);
        glDisable(GL_SCISSOR_TEST);
        glClearColor(206f / 255f, 246f / 255f, 1.0f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT);
    }

    public void unbind() {
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
    }

    @Override
    public void close() {
        Global.renderThread.ensureThisThread();
        if (colorTex != 0) {
            OpenGL.deleteHandle(colorTex);
            glDeleteTextures(colorTex);
            colorTex = 0;
        }
        glDeleteFramebuffers(fboId);
    }
}
