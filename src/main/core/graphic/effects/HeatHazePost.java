package core.graphic.effects;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.FloatBuffer;

import core.Global;
import core.gen.Bindings;
import core.gen.Uniforms;
import org.lwjgl.BufferUtils;
import org.lwjgl.system.MemoryStack;
import core.PlayGameScene;
import core.Time;
import core.World.TempMapGpuHost;
import core.World.TemperatureMap;
import core.content.blocks.Block;
import core.g2d.Fbo;
import core.g2d.GpuTimer;
import core.g2d.Mesh;
import core.g2d.OpenGL;
import core.g2d.Shader;
import core.g2d.Shaders;
import core.math.Rectangle;
import core.util.Disposable;
import core.util.ScopeProfiler;

import static core.Global.camera;
import static core.Global.gameScene;
import static core.Global.input;
import static core.Global.player;
import static core.Global.world;
import static org.lwjgl.opengl.GL46.*;

public final class HeatHazePost implements Disposable {
    public static float RATE_LOW = 0.25f;
    public static float RATE_HIGH = 20f;
    public static final float HEMPM_FLOOR_TEMP = 600f;
    public static final float HEMPM_TEMP_RAMP = 600f;
    public static final float VIS_CUT = 0.15f;
    public static float SIGMA_LOW = 0.05f;
    public static float SIGMA_HIGH = 2.0f;
    public static float DELTA_LOW = 0.05f;
    public static float DELTA_HIGH = 2.0f;
    public static final int AGE_MAX = 13;
    public static final float HOLD_MIN = 0.25f;
    public static boolean enabled = true;
    public static boolean maskOverlay = false;

    private static final int MAX_MASK_CELLS = 1024;
    private static final int MAX_BLOCK_CELLS = 200_000;
    private static final int MASK_DRIFT_PAD = 1;
    private static final float HOLD_TAU_SECONDS = 0.6f;

    private final Rectangle region = new Rectangle();

    private Fbo fbo;
    private int fullscreenVao, fullscreenVbo;
    private int quadFbW, quadFbH;
    private int blockVao, blockVbo;
    private float[] blockVertices;
    private int blockVertCount;
    private FloatBuffer blockUploadBuf;
    private int rateTex = -1;
    private int regionW, regionH;
    private int texCapW, texCapH;
    private int minX, minY;
    private float[] rateData;
    private float[] holdData;
    private Arena rateArena;
    private MemorySegment rateBytes;

    private float elapsed;

    private float boundsX, boundsY, boundsW, boundsH;
    private int maskLoX, maskLoY;

    private volatile boolean active;

    public boolean active() {
        if (!enabled || world == null) {
            return false;
        }
        return active;
    }

    public void reset() {
        active = false;
        boundsX = 0f;
        boundsY = 0f;
        boundsW = 0f;
        boundsH = 0f;
    }

    public void bind() {
        int vw = input.viewportWidth();
        int vh = input.viewportHeight();
        if (vw <= 0 || vh <= 0) {
            return;
        }
        if (fbo == null) {
            fbo = new Fbo(vw, vh);
        } else if (fbo.width() != vw || fbo.height() != vh) {
            fbo.resize(vw, vh);
        }
        fbo.bind();
    }

    public void unbind() {
        if (fbo == null) {
            return;
        }
        fbo.unbind();
        glViewport(input.viewportX(), input.viewportY(), input.viewportWidth(), input.viewportHeight());
    }

    public void draw() {
        if (fbo == null || input.fbWidth() <= 0 || input.fbHeight() <= 0) {
            return;
        }
        TempMapGpuHost host = TemperatureMap.gpuHost();
        boolean useGpu = host != null && host.isInited();
        if (!useGpu && rateTex == -1) {
            return;
        }

        updateFullscreenQuad();

        if (!useGpu) {
            long profBlocks = ScopeProfiler.begin();
            try {
                buildBlockQuads();
                if (blockVertCount > 0) {
                    ensureBlockBuffers();
                    uploadBlockQuads();
                }
            } finally {
                ScopeProfiler.end("cpu.heatHaze.blocks", profBlocks);
            }
        }

        boolean blendWasEnabled = glIsEnabled(GL_BLEND);
        glDisable(GL_BLEND);

        Shader shader = Shaders.heatHaze;
        long profSetup = ScopeProfiler.begin();
        try {
            shader.use();
            shader.setUniformTexture2d(Uniforms.HeatHazeShader.u_scene, (short) fbo.colorTex(), 0);
            shader.setUniformVec2f(Uniforms.HeatHazeShader.u_camera_origin, boundsX, boundsY);
            shader.setUniformVec2f(Uniforms.HeatHazeShader.u_camera_size, boundsW, boundsH);
            shader.setUniformFloat(Uniforms.HeatHazeShader.u_time, elapsed);
            shader.setUniformFloat(Uniforms.HeatHazeShader.u_visCut, VIS_CUT);
            shader.setUniformFloat(Uniforms.HeatHazeShader.u_zoom, camera.zoom());
            shader.setUniformFloat(Uniforms.HeatHazeShader.u_effectScale, Global.gameSettings.render.effectsQuality.hazeScale);
            shader.setUniformInt(Uniforms.HeatHazeShader.u_hazeMode, TemperatureMap.HAZE_MODE);
            shader.setUniformFloat(Uniforms.HeatHazeShader.u_sigmaLow, SIGMA_LOW);
            shader.setUniformFloat(Uniforms.HeatHazeShader.u_sigmaHigh, SIGMA_HIGH);
            shader.setUniformFloat(Uniforms.HeatHazeShader.u_deltaLow, DELTA_LOW);
            shader.setUniformFloat(Uniforms.HeatHazeShader.u_deltaHigh, DELTA_HIGH);
            shader.setUniformInt(Uniforms.HeatHazeShader.u_ageMax, AGE_MAX);
            shader.setUniformFloat(Uniforms.HeatHazeShader.u_holdMin, HOLD_MIN);
            shader.setUniformFloat(Uniforms.HeatHazeShader.u_prevOffset, TemperatureMap.HAZE_PREV_OFFSET);
            shader.setUniformFloat(Uniforms.HeatHazeShader.u_prevScale, TemperatureMap.HAZE_PREV_SCALE);

            TemperatureMap.HAZE_HOLD_SIGMA = SIGMA_LOW + VIS_CUT * (SIGMA_HIGH - SIGMA_LOW);
            TemperatureMap.HAZE_DELTA_HOLD = DELTA_LOW + VIS_CUT * (DELTA_HIGH - DELTA_LOW);
        } finally {
            ScopeProfiler.end("cpu.heatHaze.setup", profSetup);
        }

        if (useGpu) {
            shader.setUniformFloat(Uniforms.HeatHazeShader.u_useGpuHaze, 1f);
            shader.setUniformInt(Uniforms.HeatHazeShader.u_worldWidth, TemperatureMap.worldWidth());
            shader.setUniformInt(Uniforms.HeatHazeShader.u_worldHeight, TemperatureMap.worldHeight());
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HeatHazeShader.Solid, host.solidSsbo());
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HeatHazeShader.TIn, host.tInSsbo());
            if (TemperatureMap.HAZE_MODE == TemperatureMap.HAZE_MODE_MEDIUM) {
                host.ensureHazePack();
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HeatHazeShader.Haze, host.hazePackSsbo());
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HeatHazeShader.HazeHold, 0);
            } else {
                host.ensureHazeHigh();
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HeatHazeShader.Haze, host.hazeSsbo());
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HeatHazeShader.HazeHold, host.hazeHoldSsbo());
            }
        } else {
            shader.setUniformFloat(Uniforms.HeatHazeShader.u_useGpuHaze, 0f);
            shader.setUniformTexture2d(Uniforms.HeatHazeShader.u_tempRate, (short) rateTex, 1);
            shader.setUniformVec2f(Uniforms.HeatHazeShader.u_mask_origin, (float) maskLoX, (float) maskLoY);
            shader.setUniformVec2f(Uniforms.HeatHazeShader.u_mask_cells, (float) texCapW, (float) texCapH);
            shader.setUniformVec2f(Uniforms.HeatHazeShader.u_region_cells, (float) regionW, (float) regionH);
        }

        glBindVertexArray(fullscreenVao);
        try {
            glViewport(0, 0, input.fbWidth(), input.fbHeight());
            GpuTimer.begin("gpu.heatHaze");
            try {
                if (useGpu) {
                    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
                } else {
                    shader.setUniformFloat(Uniforms.HeatHazeShader.u_maskOverlay, 0f);
                    shader.setUniformFloat(Uniforms.HeatHazeShader.u_flat, 1f);
                    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
                    if (blockVertCount > 0) {
                        glBindVertexArray(blockVao);
                        shader.setUniformFloat(Uniforms.HeatHazeShader.u_flat, 0f);
                        glDrawArrays(GL_TRIANGLES, 0, blockVertCount);
                    }

                    if (maskOverlay && blockVertCount > 0) {
                        boolean oBlend = glIsEnabled(GL_BLEND);
                        glEnable(GL_BLEND);
                        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA,
                                            GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                        shader.setUniformFloat(Uniforms.HeatHazeShader.u_maskOverlay, 1f);
                        shader.setUniformFloat(Uniforms.HeatHazeShader.u_flat, 0f);
                        glBindVertexArray(blockVao);
                        glDrawArrays(GL_TRIANGLES, 0, blockVertCount);
                        if (!oBlend) {
                            glDisable(GL_BLEND);
                        }
                    }
                }
            } finally {
                GpuTimer.end();
            }
        } finally {
            if (useGpu) {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HeatHazeShader.Solid, 0);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HeatHazeShader.TIn, 0);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HeatHazeShader.Haze, 0);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HeatHazeShader.HazeHold, 0);
            }
            glViewport(input.viewportX(), input.viewportY(), input.viewportWidth(), input.viewportHeight());
        }
        glBindVertexArray(0);

        if (blendWasEnabled) {
            glEnable(GL_BLEND);
        }
    }

    private void ensureBlockBuffers() {
        if (blockVao != 0) {
            return;
        }
        blockVao = glGenVertexArrays();
        blockVbo = glGenBuffers();
        glBindVertexArray(blockVao);
        glBindBuffer(GL_ARRAY_BUFFER, blockVbo);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 2, GL_FLOAT, false, 5 * Float.BYTES, 0L);
        glEnableVertexAttribArray(1);
        glVertexAttribPointer(1, 2, GL_FLOAT, false, 5 * Float.BYTES, 2L * Float.BYTES);
        glEnableVertexAttribArray(2);
        glVertexAttribPointer(2, 1, GL_FLOAT, false, 5 * Float.BYTES, 4L * Float.BYTES);
        glBindVertexArray(0);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
    }

    private void buildBlockQuads() {
        blockVertCount = 0;
        if (regionW <= 0 || regionH <= 0 || rateData == null) {
            return;
        }
        float camX = camera.position.xf();
        float camY = camera.position.yf();
        float sx = camera.projectionScale.x;
        float sy = camera.projectionScale.y;
        float wx = boundsX, wy = boundsY, ww = boundsW, wh = boundsH;
        if (ww <= 0f || wh <= 0f) {
            return;
        }

        int cells = regionW * regionH;
        int stride = cells > MAX_BLOCK_CELLS ? Math.max(1, (int) Math.ceil(Math.sqrt((double) cells / MAX_BLOCK_CELLS))) : 1;
        int capacity = ((int) Math.min(cells, (long) MAX_BLOCK_CELLS)
                + (stride > 1 ? regionW + regionH : 0)) * 30;
        if (blockVertices == null || blockVertices.length < capacity) {
            blockVertices = new float[capacity];
        }
        float[] v = blockVertices;
        int p = 0;
        for (int j = 0; j < regionH; j += stride) {
            int by = minY + j;
            float vy0 = (by - wy) / wh;
            float vy1 = (by + 1 - wy) / wh;
            float ny0 = (by - camY) * sy;
            float ny1 = (by + 1 - camY) * sy;
            for (int i = 0; i < regionW; i += stride) {
                float intensity = rateData[j * regionW + i];
                if (intensity <= VIS_CUT) {
                    continue;
                }
                if (p + 5 > v.length) {
                    break;
                }
                int bx = minX + i;
                float u0 = (bx - wx) / ww;
                float u1 = (bx + 1 - wx) / ww;
                float nx0 = (bx - camX) * sx;
                float nx1 = (bx + 1 - camX) * sx;
                v[p++] = nx0; v[p++] = ny0; v[p++] = u0; v[p++] = vy0; v[p++] = intensity;
                v[p++] = nx1; v[p++] = ny0; v[p++] = u1; v[p++] = vy0; v[p++] = intensity;
                v[p++] = nx0; v[p++] = ny1; v[p++] = u0; v[p++] = vy1; v[p++] = intensity;
                v[p++] = nx1; v[p++] = ny0; v[p++] = u1; v[p++] = vy0; v[p++] = intensity;
                v[p++] = nx1; v[p++] = ny1; v[p++] = u1; v[p++] = vy1; v[p++] = intensity;
                v[p++] = nx0; v[p++] = ny1; v[p++] = u0; v[p++] = vy1; v[p++] = intensity;
            }
        }
        blockVertCount = p / 5;
    }

    private void uploadBlockQuads() {
        if (blockVertCount == 0 || blockVertices == null) {
            return;
        }
        int floats = blockVertCount * 5;
        if (blockUploadBuf == null || blockUploadBuf.capacity() < floats) {
            blockUploadBuf = BufferUtils.createFloatBuffer(floats);
        }
        var buf = blockUploadBuf;
        buf.clear().put(blockVertices, 0, floats).flip();

        glBindBuffer(GL_ARRAY_BUFFER, blockVbo);
        glBufferData(GL_ARRAY_BUFFER, buf, GL_DYNAMIC_DRAW);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
    }

    private void updateFullscreenQuad() {
        int fbW = input.fbWidth();
        int fbH = input.fbHeight();
        int vx = input.viewportX();
        int vy = input.viewportY();
        int vw = input.viewportWidth();
        int vh = input.viewportHeight();
        if (fullscreenVao != 0 && quadFbW == fbW && quadFbH == fbH) {
            return;
        }

        if (fullscreenVao == 0) {
            fullscreenVao = glGenVertexArrays();
            fullscreenVbo = glGenBuffers();
            glBindVertexArray(fullscreenVao);
            glBindBuffer(GL_ARRAY_BUFFER, fullscreenVbo);
            glEnableVertexAttribArray(0);
            glVertexAttribPointer(0, 2, GL_FLOAT, false, 4 * Float.BYTES, 0L);
            glEnableVertexAttribArray(1);
            glVertexAttribPointer(1, 2, GL_FLOAT, false, 4 * Float.BYTES, 2L * Float.BYTES);
            glBindVertexArray(0);
            glBindBuffer(GL_ARRAY_BUFFER, 0);
        }
        quadFbW = fbW;
        quadFbH = fbH;

        float ndcX0 = (vx / (float) fbW) * 2f - 1f;
        float ndcY0 = (vy / (float) fbH) * 2f - 1f;
        float ndcX1 = ((vx + vw) / (float) fbW) * 2f - 1f;
        float ndcY1 = ((vy + vh) / (float) fbH) * 2f - 1f;
        float[] verts = {
                ndcX0, ndcY0, 0f, 0f,
                ndcX1, ndcY0, 1f, 0f,
                ndcX0, ndcY1, 0f, 1f,
                ndcX1, ndcY1, 1f, 1f,
        };

        glBindBuffer(GL_ARRAY_BUFFER, fullscreenVbo);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var buf = stack.mallocFloat(verts.length);
            buf.put(verts).flip();
            glBufferData(GL_ARRAY_BUFFER, buf, GL_DYNAMIC_DRAW);
        }
        glBindBuffer(GL_ARRAY_BUFFER, 0);
    }

    public void updateCpu(float dt) {
        if (!enabled || !(gameScene instanceof PlayGameScene)) {
            active = false;
            return;
        }
        elapsed += dt / Time.ONE_SECOND;
        active = false;
        if (player == null || world == null) {
            return;
        }

        camera.boundsTo(region);

        int loX = (int) Math.floor(region.x);
        int loY = (int) Math.floor(region.y);
        int needW = (int) Math.ceil(region.x + region.width) - loX;
        int needH = (int) Math.ceil(region.y + region.height) - loY;
        if (needW <= 0 || needH <= 0) {
            return;
        }

        int w = Math.min(needW, MAX_MASK_CELLS);
        int h = Math.min(needH, MAX_MASK_CELLS);
        regionW = w;
        regionH = h;

        boundsX = region.x;
        boundsY = region.y;
        boundsW = region.width;
        boundsH = region.height;
        maskLoX = loX;
        maskLoY = loY;

        TempMapGpuHost host = TemperatureMap.gpuHost();
        if (host != null && host.isInited()) {
            active = true;
            return;
        }

        long profCompute = ScopeProfiler.begin();
        try {
            if (rateData == null || rateData.length < w * h) {
                rateData = new float[w * h];
            }
            if (holdData == null || holdData.length < w * h) {
                holdData = new float[w * h];
            }

            float holdDecay = (float) Math.exp(-(dt / Time.ONE_SECOND) / HOLD_TAU_SECONDS);

            boolean any = false;
            int idx = 0;

            for (int j = 0; j < h; j++) {
                int by = loY + j;
                for (int i = 0; i < w; i++) {
                    int bx = loX + i;
                    float intensity = 0f;
                    if (world.inBounds(bx, by)) {
                        Block.Type cellType = world.getBlockType(bx, by);
                        if (cellType == Block.Type.GAS || cellType == Block.Type.WALKABLE) {
                            float rate = Math.abs(TemperatureMap.getTempChangeRate(bx, by));
                            float cellTemp = TemperatureMap.getTempSnapshotCell(bx, by);

                            intensity = Math.max(rate <= RATE_LOW ? 0f : Math.min((rate - RATE_LOW) / (RATE_HIGH - RATE_LOW), 1f), cellTemp <= HEMPM_FLOOR_TEMP ? 0f : Math.min((cellTemp - HEMPM_FLOOR_TEMP) / HEMPM_TEMP_RAMP, 1f));
                        }
                    }
                    float held = holdData[idx] * holdDecay;
                    holdData[idx] = Math.max(intensity, held);
                    rateData[idx] = holdData[idx];

                    if (rateData[idx] > VIS_CUT) {
                        any = true;
                    }
                    idx++;
                }
            }
            active = any;
        } finally {
            ScopeProfiler.end("cpu.heatHaze.compute", profCompute);
        }

        if (!active) {
            return;
        }

        minX = loX;
        minY = loY;
    }

    public void updateGpu() {
        if (!active) {
            return;
        }
        TempMapGpuHost host = TemperatureMap.gpuHost();
        if (host != null && host.isInited()) {
            return;
        }
        long profUpload = ScopeProfiler.begin();
        try {
            ensureRateTexture(regionW, regionH);
            uploadRate();
        } finally {
            ScopeProfiler.end("cpu.heatHaze.upload", profUpload);
        }
    }

    private void ensureRateTexture(int w, int h) {
        regionW = w;
        regionH = h;
        int targetW = texCapW == 0 ? Math.min(w + MASK_DRIFT_PAD, MAX_MASK_CELLS) : w;
        int targetH = texCapH == 0 ? Math.min(h + MASK_DRIFT_PAD, MAX_MASK_CELLS) : h;
        if (texCapW < targetW || texCapH < targetH) {
            texCapW = Math.max(texCapW, targetW);
            texCapH = Math.max(texCapH, targetH);
            int size = texCapW * texCapH;
            if (rateBytes == null || rateBytes.byteSize() < size) {
                if (rateArena != null) {
                    rateArena.close();
                }
                rateArena = Arena.ofShared();
                rateBytes = rateArena.allocate(size);
            }
            if (rateTex != -1) {
                OpenGL.deleteHandle(rateTex);
                glDeleteTextures(rateTex);
            }
            rateTex = OpenGL.createTextures(GL_TEXTURE_2D);
            OpenGL.bindTexture(GL_TEXTURE_2D, rateTex);
            OpenGL.textureParameteri(GL_TEXTURE_2D, rateTex, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            OpenGL.textureParameteri(GL_TEXTURE_2D, rateTex, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            OpenGL.textureParameteri(GL_TEXTURE_2D, rateTex, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            OpenGL.textureParameteri(GL_TEXTURE_2D, rateTex, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            OpenGL.textureParameteri(GL_TEXTURE_2D, rateTex, GL_TEXTURE_BASE_LEVEL, 0);
            OpenGL.textureParameteri(GL_TEXTURE_2D, rateTex, GL_TEXTURE_MAX_LEVEL, 0);
            OpenGL.texStorage2D(GL_TEXTURE_2D, rateTex, 1, GL_R8, texCapW, texCapH);
            OpenGL.bindTexture(GL_TEXTURE_2D, 0);
            OpenGL.saveHandle(rateTex);
        }
    }

    private void uploadRate() {
        int size = regionW * regionH;
        for (int i = 0; i < size; i++) {
            float v = rateData[i];
            rateBytes.setAtIndex(ValueLayout.JAVA_BYTE, i, v >= 1f ? (byte) 255 : (byte) (v * 255f + 0.5f));
        }

        OpenGL.bindTexture(GL_TEXTURE_2D, rateTex);
        // Строки упакованы плотно (1 байт на пиксель): при regionW % 4 != 0 дефолтное
        // выравнивание 4 заставило бы драйвер ждать padding и читать за границей среза.
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        OpenGL.texSubImage2D(GL_TEXTURE_2D, rateTex, 0, 0, 0, regionW, regionH, GL_RED, GL_UNSIGNED_BYTE, rateBytes.asSlice(0, size));
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        OpenGL.bindTexture(GL_TEXTURE_2D, 0);
    }

    @Override
    public void close() {
        if (fbo != null) {
            fbo.close();
            fbo = null;
        }
        if (rateTex != -1) {
            OpenGL.deleteHandle(rateTex);
            glDeleteTextures(rateTex);
            rateTex = -1;
            texCapW = 0;
            texCapH = 0;
        }
        if (fullscreenVao != 0) {
            glDeleteVertexArrays(fullscreenVao);
            fullscreenVao = 0;
        }
        if (fullscreenVbo != 0) {
            glDeleteBuffers(fullscreenVbo);
            fullscreenVbo = 0;
        }
        if (blockVao != 0) {
            glDeleteVertexArrays(blockVao);
            blockVao = 0;
        }
        if (blockVbo != 0) {
            glDeleteBuffers(blockVbo);
            blockVbo = 0;
        }
        blockVertices = null;
        blockUploadBuf = null;
        blockVertCount = 0;
        if (rateArena != null) {
            rateArena.close();
            rateArena = null;
            rateBytes = null;
        }
    }
}
