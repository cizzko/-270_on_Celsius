package core.World;

import core.Application;
import core.Global;
import core.g2d.Shader;
import core.util.Disposable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import org.lwjgl.BufferUtils;

import static org.lwjgl.opengl.GL46.*;

public final class TempMapGpuHost implements Disposable {
    public static boolean USE_GPU_THERMAL = false;

    public static final int B_SOLID = 0;
    public static final int B_MASK = 1;
    public static final int B_T_IN = 2;
    public static final int B_VX_IN = 3;
    public static final int B_VY_IN = 4;
    public static final int B_T_OUT = 7;
    public static final int B_VX_OUT = 8;
    public static final int B_VY_OUT = 9;
    public static final int B_COND = 10;
    public static final int B_HAZE = 11;
    public static final int B_HAZE_HOLD = 21;
    public static final int B_CAP = 12;

    public static final int B_PRESSURE = 5;
    public static final int B_DIV = 6;
    public static final int B_TEMPS14 = 14;
    public static final int B_STATICP = 15;
    public static final int B_DENSITY20 = 20;

    public static final int B_SURF = 13;

    public static final int B_SURFACES_Y = 16;
    public static final int B_EMIS = 17;
    public static final int B_ALBEDO = 18;
    public static final int B_SUN_FACTOR = 19;

    public static final int LOCAL_X = 16;
    public static final int LOCAL_Y = 16;

    public static final float BUOYANCY_K = 0.023f;
    public static final float DAMPING = 0.99f;
    public static final float COND_SKY = 0.1f;
    public static final float COND_GROUND = 0.1f;
    public static final float SPACE_TEMP = -270f;

    public static final float CORE_TEMP = 0f;
    public static final float DT_DEFAULT = 0.1f;
    public static final float GRAVITY_DEFAULT = -0.002f;
    public static final float VELOCITY_DIFFUSION_DEFAULT = 0.05f;
    public static final float VELOCITY_CUTOFF_DEFAULT = 0.015f;
    public static final float COOLING_SLOPE_DEFAULT = 0.005f;
    public static final float PRESSURE_K_DEFAULT = 0.7f;
    public static final float PRESSURE_DECAY_DEFAULT = 0.95f;
    public static final float CONDUCTIVITY_SCALE_DEFAULT = 0.8f / 170f;
    public static final float CAPACITY_SCALE_DEFAULT = 1f / 600f;
    public static final float RADIATIVE_T_REF_DEFAULT = 313f;
    public static final float RADIATIVE_RATE_DEFAULT = 0.0001f;
    public static final float SOLAR_FLUX_DEFAULT = 13000f;
    public static final float PRESSURE_GRAD_DEFAULT = 0.5f * DT_DEFAULT;

    public record ThermalConsts(float buoyancyK, float gravityStrength, float damping,
                                float velocityDiffusion, float velocityCutoff,
                                float condSky, float condGround,
                                float coreTemp, float spaceTemp,
                                float condScale, float capacityScale,
                                int useCooling, int useAtmos, float atmosRate,
                                int useRad, float radRate, float radTRef4,
                                int useSolar, float solarFlux,
                                int noVelDiffusion) {
        public ThermalConsts(float buoyancyK, float gravityStrength, float damping,
                             float velocityDiffusion, float velocityCutoff,
                             float condSky, float condGround,
                             float coreTemp, float spaceTemp) {
            this(buoyancyK, gravityStrength, damping, velocityDiffusion, velocityCutoff,
                    condSky, condGround, coreTemp, spaceTemp,
                    CONDUCTIVITY_SCALE_DEFAULT, CAPACITY_SCALE_DEFAULT,
                    1, 1, 0.000001f / 2f,
                    1, RADIATIVE_RATE_DEFAULT,
                    RADIATIVE_T_REF_DEFAULT * RADIATIVE_T_REF_DEFAULT
                            * RADIATIVE_T_REF_DEFAULT * RADIATIVE_T_REF_DEFAULT,
                    1, SOLAR_FLUX_DEFAULT, 0);
        }

        public static final ThermalConsts DEFAULTS = new ThermalConsts(
                BUOYANCY_K, GRAVITY_DEFAULT, DAMPING,
                VELOCITY_DIFFUSION_DEFAULT, VELOCITY_CUTOFF_DEFAULT,
                COND_SKY, COND_GROUND, CORE_TEMP, SPACE_TEMP);
    }

    public record PressureConsts(float pressureK, float pressureDecay, float dt,
                                 float thermalExpansion, float densityK,
                                 float refTemp, float tempScale, float pressureSleep) {
        public static final PressureConsts PARITY = new PressureConsts(
                PRESSURE_K_DEFAULT, PRESSURE_DECAY_DEFAULT, DT_DEFAULT,
                0f, 0f, 20f, 1f, 1f);

        public static PressureConsts current() {
            return new PressureConsts(
                    PRESSURE_K_DEFAULT, PRESSURE_DECAY_DEFAULT, DT_DEFAULT,
                    TemperatureMap.THERMAL_EXPANSION, 0f,
                    TemperatureMap.REF_TEMP, TemperatureMap.TEMP_SCALE, 1f);
        }
    }

    private int w;
    private int h;
    private int n;
    private boolean inited;

    private boolean resident;

    public int fullUploads;
    public int fullDownloads;
    public long subUploadBytes;

    private int solidSsbo;
    private int maskSsbo;
    private int tInSsbo;
    private int hazeSsbo;
    private int hazeHoldSsbo;
    private int hazePackSsbo;
    private int vxInSsbo;
    private int vyInSsbo;
    private int tOutSsbo;
    private int vxOutSsbo;
    private int vyOutSsbo;
    private int condSsbo;
    private int capSsbo;
    private int densitySsbo;
    private int divSsbo;
    private int staticPSsbo;
    private int surfSsbo;
    private int surfacesYSsbo;
    private int emisSsbo;
    private int albedoSsbo;
    private int sunFactorSsbo;
    private int readPbo;
    private FloatBuffer uploadFloatBuf;
    private IntBuffer uploadIntBuf;
    private FloatBuffer readFloatBuf;
    private FloatBuffer oneFloatBuf;
    private IntBuffer oneIntBuf;

    private final Map<String, Shader> shaders = new HashMap<>();

    public static int bufferBytes(int w, int h) {
        return w * h * 4;
    }

    public static int groupsX(int w) {
        return (w + LOCAL_X - 1) / LOCAL_X;
    }

    public static int groupsY(int h) {
        return (h + LOCAL_Y - 1) / LOCAL_Y;
    }

    @Deprecated
    public static void transposeFloatColToRow(float[] srcCol, float[] dstRow, int w, int h) {
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                dstRow[y * w + x] = srcCol[x * h + y];
            }
        }
    }

    @Deprecated
    public static void transposeFloatRowToCol(float[] srcRow, float[] dstCol, int w, int h) {
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                dstCol[x * h + y] = srcRow[y * w + x];
            }
        }
    }

    @Deprecated
    public static void transposeIntColToRow(int[] srcCol, int[] dstRow, int w, int h) {
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                dstRow[y * w + x] = srcCol[x * h + y];
            }
        }
    }

    @Deprecated
    public static void transposeIntRowToCol(int[] srcRow, int[] dstCol, int w, int h) {
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                dstCol[x * h + y] = srcRow[y * w + x];
            }
        }
    }

    @Deprecated
    public static void transposeByteColToIntRow(byte[] srcCol, int[] dstRow, int w, int h) {
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                dstRow[y * w + x] = srcCol[x * h + y];
            }
        }
    }

    public static void byteRowToIntRow(byte[] src, int[] dst, int n) {
        for (int i = 0; i < n; i++) {
            dst[i] = src[i];
        }
    }

    public void init(int w, int h) {
        if (inited) {
            dispose();
        }
        this.w = w;
        this.h = h;
        this.n = w * h;
        long bytes = (long) bufferBytes(w, h);

        solidSsbo = createSsbo(bytes, GL_STATIC_DRAW);
        maskSsbo = createSsbo(bytes, GL_STATIC_DRAW);
        condSsbo = createSsbo(bytes, GL_STATIC_DRAW);
        capSsbo = createSsbo(bytes, GL_STATIC_DRAW);
        staticPSsbo = createSsbo(bytes, GL_STATIC_DRAW);
        surfSsbo = createSsbo(bytes, GL_STATIC_DRAW);
        surfacesYSsbo = createSsbo((long) w * 4, GL_STATIC_DRAW);
        emisSsbo = createSsbo(bytes, GL_STATIC_DRAW);
        albedoSsbo = createSsbo(bytes, GL_STATIC_DRAW);
        sunFactorSsbo = createSsbo((long) w * 4, GL_STATIC_DRAW);

        tInSsbo = createSsbo(bytes, GL_DYNAMIC_DRAW);
        hazeSsbo = 0;
        hazeHoldSsbo = 0;
        hazePackSsbo = 0;
        vxInSsbo = createSsbo(bytes, GL_DYNAMIC_DRAW);
        vyInSsbo = createSsbo(bytes, GL_DYNAMIC_DRAW);
        densitySsbo = createSsbo(bytes, GL_DYNAMIC_DRAW);
        divSsbo = createSsbo(bytes, GL_DYNAMIC_DRAW);
        tOutSsbo = createSsbo(bytes, GL_DYNAMIC_DRAW);
        vxOutSsbo = createSsbo(bytes, GL_DYNAMIC_DRAW);
        vyOutSsbo = createSsbo(bytes, GL_DYNAMIC_DRAW);

        readPbo = glGenBuffers();
        glBindBuffer(GL_PIXEL_PACK_BUFFER, readPbo);
        glBufferData(GL_PIXEL_PACK_BUFFER, bytes, GL_STREAM_READ);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);

        uploadFloatBuf = BufferUtils.createFloatBuffer(n);
        uploadIntBuf = BufferUtils.createIntBuffer(n);
        readFloatBuf = BufferUtils.createFloatBuffer(n);
        oneFloatBuf = BufferUtils.createFloatBuffer(1);
        oneIntBuf = BufferUtils.createIntBuffer(1);

        inited = true;
        resident = false;
        fullUploads = 0;
        fullDownloads = 0;
        subUploadBytes = 0;
    }

    private static int createSsbo(long bytes, int usage) {
        int id = glGenBuffers();
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, id);
        glBufferData(GL_SHADER_STORAGE_BUFFER, bytes, usage);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        return id;
    }

    private void clearHaze() {
        if (hazeSsbo != 0) {
            clearUint(hazeSsbo);
        }
        if (hazeHoldSsbo != 0) {
            clearUint(hazeHoldSsbo);
        }
        if (hazePackSsbo != 0) {
            clearUint(hazePackSsbo);
        }
    }

    public void ensureHazeHigh() {
        requireInited();
        if (hazeSsbo != 0) {
            return;
        }
        hazeSsbo = createSsbo((long) n * 4L, GL_DYNAMIC_DRAW);
        hazeHoldSsbo = createSsbo((long) n * 4L, GL_DYNAMIC_DRAW);
        clearHaze();
    }

    public void ensureHazePack() {
        requireInited();
        if (hazePackSsbo != 0) {
            return;
        }
        int pairsX = (w + 1) / 2;
        hazePackSsbo = createSsbo((long) pairsX * h * 4L, GL_DYNAMIC_DRAW);
        clearUint(hazePackSsbo);
    }

    private static void clearUint(int buffer) {
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffer);
        glClearBufferData(GL_SHADER_STORAGE_BUFFER, GL_R32UI, GL_RED_INTEGER, GL_UNSIGNED_INT, (ByteBuffer) null);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
    }

    private void requireInited() {
        if (!inited) {
            throw new IllegalStateException("TempMapGpuHost.init(w, h) was not called");
        }
    }

    private static void checkLen(float[] a, int n, String name) {
        if (a == null || a.length != n) {
            throw new IllegalArgumentException(name + " must have length W*H=" + n);
        }
    }

    private static void checkLen(byte[] a, int n, String name) {
        if (a == null || a.length != n) {
            throw new IllegalArgumentException(name + " must have length W*H=" + n);
        }
    }

    private static void checkLen(int[] a, int n, String name) {
        if (a == null || a.length != n) {
            throw new IllegalArgumentException(name + " must have length W*H=" + n);
        }
    }

    public void uploadStatic(byte[] solid, byte[] mask, int[] cond, int[] cap, int[] surf) {
        uploadStatic(solid, mask, cond, cap, surf, null);
    }

    public void uploadStatic(byte[] solid, byte[] mask, int[] cond, int[] cap, int[] surf, int[] surfacesY) {
        requireInited();
        checkLen(solid, n, "solid");
        checkLen(mask, n, "mask");
        checkLen(cond, n, "cond");
        checkLen(cap, n, "cap");
        checkLen(surf, n, "surf");
        int[] irow = new int[n];
        byteRowToIntRow(solid, irow, n);
        subInt(solidSsbo, irow);
        byteRowToIntRow(mask, irow, n);
        subInt(maskSsbo, irow);
        subInt(condSsbo, cond);
        subInt(capSsbo, cap);
        subInt(surfSsbo, surf);
        for (int i = 0; i < n; i++) {
            irow[i] = 0;
        }
        subFloat(staticPSsbo, new float[n]);
        if (surfacesY != null && surfacesY.length == w) {
            subInt(surfacesYSsbo, surfacesY);
        } else {
            int[] defaultSurfs = new int[w];
            java.util.Arrays.fill(defaultSurfs, h);
            subInt(surfacesYSsbo, defaultSurfs);
        }
    }

    public void uploadOptics(float[] emis, float[] albedo, float[] sunFactor) {
        uploadStaticOptics(emis, albedo);
        uploadSunFactors(sunFactor);
    }

    public void uploadStaticOptics(float[] emis, float[] albedo) {
        requireInited();
        checkLen(emis, n, "emis");
        checkLen(albedo, n, "albedo");
        subFloat(emisSsbo, emis);
        subFloat(albedoSsbo, albedo);
    }

    public void uploadSunFactors(float[] sunFactor) {
        requireInited();
        if (sunFactor == null || sunFactor.length != w) {
            throw new IllegalArgumentException("sunFactor must have length W=" + w);
        }
        subFloat(sunFactorSsbo, sunFactor);
    }

    public void uploadOpticsCell(int idx, float emis, float albedo) {
        requireInited();
        putFloatAt(emisSsbo, idx, emis);
        putFloatAt(albedoSsbo, idx, albedo);
        subUploadBytes += 2L * 4L;
    }

    public void uploadDynamic(float[] temps, float[] vx, float[] vy, float[] density, float[] divergence) {
        requireInited();
        checkLen(temps, n, "temps");
        checkLen(vx, n, "vx");
        checkLen(vy, n, "vy");
        checkLen(density, n, "density");
        checkLen(divergence, n, "divergence");
        subFloat(tInSsbo, temps);
        clearHaze();
        subFloat(vxInSsbo, vx);
        subFloat(vyInSsbo, vy);
        subFloat(densitySsbo, density);
        subFloat(divSsbo, divergence);
        fullUploads++;
        resident = true;
    }

    public boolean isResident() {
        return inited && resident;
    }

    public void invalidate() {
        resident = false;
    }

    public void uploadTempCells(int[] dirtyIdx, float[] curTemps, int count) {
        requireInited();
        if (count <= 0) {
            return;
        }
        int runStart = dirtyIdx[0];
        int runEnd = runStart;
        for (int k = 1; k <= count; k++) {
            int id = (k < count) ? dirtyIdx[k] : -2;
            if (id == runEnd + 1) {
                runEnd = id;
                continue;
            }
            int len = runEnd - runStart + 1;
            uploadFloatBuf.clear();
            for (int i = runStart; i <= runEnd; i++) {
                uploadFloatBuf.put(curTemps[i]);
            }
            uploadFloatBuf.flip();
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, tInSsbo);
            glBufferSubData(GL_SHADER_STORAGE_BUFFER, (long) runStart * 4L, uploadFloatBuf);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
            subUploadBytes += (long) len * 4L;
            runStart = id;
            runEnd = id;
        }
    }

    public void uploadStaticCell(int idx, int solid, int mask, int cond, int cap, int surf) {
        uploadStaticCell(idx, solid, mask, cond, cap, surf, 1f, 0.15f);
    }

    public void uploadStaticCell(int idx, int solid, int mask, int cond, int cap, int surf,
                                 float emis, float albedo) {
        requireInited();
        putIntAt(solidSsbo, idx, solid);
        putIntAt(maskSsbo, idx, mask);
        putIntAt(condSsbo, idx, cond);
        putIntAt(capSsbo, idx, cap);
        putIntAt(surfSsbo, idx, surf);
        putFloatAt(emisSsbo, idx, emis);
        putFloatAt(albedoSsbo, idx, albedo);
        subUploadBytes += 7L * 4L;
    }

    private void putIntAt(int ssbo, int idx, int v) {
        oneIntBuf.clear();
        oneIntBuf.put(v).flip();
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
        glBufferSubData(GL_SHADER_STORAGE_BUFFER, (long) idx * 4L, oneIntBuf);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
    }

    private void putFloatAt(int ssbo, int idx, float v) {
        oneFloatBuf.clear();
        oneFloatBuf.put(v).flip();
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
        glBufferSubData(GL_SHADER_STORAGE_BUFFER, (long) idx * 4L, oneFloatBuf);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
    }

    public void downloadCurrent(float[] temps, float[] vx, float[] vy) {
        requireInited();
        checkLen(temps, n, "temps");
        checkLen(vx, n, "vx");
        checkLen(vy, n, "vy");
        getFloat(tInSsbo, temps);
        getFloat(vxInSsbo, vx);
        getFloat(vyInSsbo, vy);
        fullDownloads++;
    }

    public void downloadDensity(float[] density) {
        requireInited();
        checkLen(density, n, "density");
        getFloat(densitySsbo, density);
        fullDownloads++;
    }

    public void uploadFromCpu(float[] temps, float[] vx, float[] vy, float[] density,
                              byte[] solid, byte[] mask, int[] cond, int[] cap) {
        requireInited();
        float[] row = new float[n];
        transposeFloatColToRow(temps, row, w, h);
        subFloat(tInSsbo, row);
        transposeFloatColToRow(vx, row, w, h);
        subFloat(vxInSsbo, row);
        transposeFloatColToRow(vy, row, w, h);
        subFloat(vyInSsbo, row);
        transposeFloatColToRow(density, row, w, h);
        subFloat(densitySsbo, row);

        int[] irow = new int[n];
        transposeByteColToIntRow(solid, irow, w, h);
        subInt(solidSsbo, irow);
        transposeByteColToIntRow(mask, irow, w, h);
        subInt(maskSsbo, irow);
        transposeIntColToRow(cond, irow, w, h);
        subInt(condSsbo, irow);
        transposeIntColToRow(cap, irow, w, h);
        subInt(capSsbo, irow);
    }

    private void subFloat(int ssbo, float[] rowMajor) {
        uploadFloatBuf.clear();
        uploadFloatBuf.put(rowMajor).flip();
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
        glBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, uploadFloatBuf);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
    }

    private void subInt(int ssbo, int[] rowMajor) {
        uploadIntBuf.clear();
        uploadIntBuf.put(rowMajor).flip();
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
        glBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, uploadIntBuf);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
    }

    public void dispatchThermal(Shader shader, float dt, ThermalConsts c) {
        dispatchThermal(shader, dt, c, COOLING_SLOPE_DEFAULT);
    }

    public void dispatchThermal(Shader shader, float dt, ThermalConsts c, float coolingSlope) {
        dispatchThermal(shader, dt, c, coolingSlope, 1);
    }

    public void dispatchThermal(Shader shader, float dt, ThermalConsts c, float coolingSlope, int solidConduction) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_SOLID, solidSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_MASK, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_T_IN, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_IN, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_IN, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_T_OUT, tOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_OUT, vxOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_OUT, vyOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_COND, condSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_CAP, capSsbo);

        shader.use();
        shader.setUniformFloat("u_dt", dt);
        shader.setUniformFloat("u_buoyancyK", c.buoyancyK());
        shader.setUniformFloat("u_gravityStrength", c.gravityStrength());
        shader.setUniformFloat("u_damping", c.damping());
        shader.setUniformFloat("u_velocityDiffusion", c.velocityDiffusion());
        shader.setUniformFloat("u_velocityCutoff", c.velocityCutoff());
        shader.setUniformFloat("u_condSky", c.condSky());
        shader.setUniformFloat("u_condGround", c.condGround());
        shader.setUniformFloat("u_coreTemp", c.coreTemp());
        shader.setUniformFloat("u_spaceTemp", c.spaceTemp());
        shader.setUniformFloat("u_coolingSlope", coolingSlope);
        shader.setUniformInt("u_worldWidth", w);
        shader.setUniformInt("u_worldHeight", h);
        shader.setUniformInt("u_solidConduction", solidConduction);

        glDispatchCompute(groupsX(w), groupsY(h), 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public void dispatchPrePressure(Shader shader, PressureConsts c) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_MASK, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_IN, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_IN, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_PRESSURE, densitySsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_DIV, divSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_TEMPS14, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_DENSITY20, densitySsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_SURFACES_Y, surfacesYSsbo);

        shader.use();
        shader.setUniformFloat("u_pressureDecay", c.pressureDecay());
        shader.setUniformFloat("u_pressureK", c.pressureK());
        shader.setUniformFloat("u_dt", c.dt());
        shader.setUniformFloat("u_thermalExpansion", c.thermalExpansion());
        shader.setUniformFloat("u_refTemp", c.refTemp());
        shader.setUniformFloat("u_tempScale", c.tempScale());
        shader.setUniformFloat("u_densityK", c.densityK());
        shader.setUniformFloat("u_pressureSleep", c.pressureSleep());
        shader.setUniformInt("u_worldWidth", w);
        shader.setUniformInt("u_worldHeight", h);

        glDispatchCompute(groupsX(w), groupsY(h), 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public void dispatchSor(Shader shader, float omega, int offset) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_MASK, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_PRESSURE, densitySsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_DIV, divSsbo);

        shader.use();
        shader.setUniformFloat("u_omega", omega);
        shader.setUniformInt("u_offset", offset);
        shader.setUniformInt("u_worldWidth", w);
        shader.setUniformInt("u_worldHeight", h);

        glDispatchCompute(groupsX(w), groupsY(h), 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public void dispatchGradient(Shader shader, float dt) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_MASK, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_IN, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_IN, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_PRESSURE, densitySsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_STATICP, staticPSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_OUT, vxOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_OUT, vyOutSsbo);

        shader.use();
        shader.setUniformFloat("u_dt", dt);
        shader.setUniformInt("u_worldWidth", w);
        shader.setUniformInt("u_worldHeight", h);

        glDispatchCompute(groupsX(w), groupsY(h), 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public void dispatchAdvection(Shader shader, float dt) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_SOLID, solidSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_MASK, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_T_IN, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_IN, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_IN, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_T_OUT, tOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_OUT, vxOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_OUT, vyOutSsbo);

        shader.use();
        shader.setUniformFloat("u_dt", dt);
        shader.setUniformInt("u_worldWidth", w);
        shader.setUniformInt("u_worldHeight", h);

        glDispatchCompute(groupsX(w), groupsY(h), 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public void downloadDirect(float[] temps, float[] vx, float[] vy) {
        requireInited();
        checkLen(temps, n, "temps");
        checkLen(vx, n, "vx");
        checkLen(vy, n, "vy");
        getFloat(tOutSsbo, temps);
        getFloat(vxOutSsbo, vx);
        getFloat(vyOutSsbo, vy);
        fullDownloads++;
    }

    public void downloadPressure(float[] density, float[] divergence) {
        requireInited();
        checkLen(density, n, "density");
        checkLen(divergence, n, "divergence");
        getFloat(densitySsbo, density);
        getFloat(divSsbo, divergence);
        fullDownloads++;
    }

    public void downloadToCpu(float[] temps, float[] vx, float[] vy) {
        requireInited();
        checkLen(temps, n, "temps");
        checkLen(vx, n, "vx");
        checkLen(vy, n, "vy");
        float[] row = getFloatAlloc(tOutSsbo);
        transposeFloatRowToCol(row, temps, w, h);
        row = getFloatAlloc(vxOutSsbo);
        transposeFloatRowToCol(row, vx, w, h);
        row = getFloatAlloc(vyOutSsbo);
        transposeFloatRowToCol(row, vy, w, h);
    }

    private void getFloat(int ssbo, float[] dst) {
        readFloatBuf.clear();
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
        glGetBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, readFloatBuf);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        readFloatBuf.position(0);
        readFloatBuf.get(dst);
    }

    private float[] getFloatAlloc(int ssbo) {
        float[] row = new float[n];
        getFloat(ssbo, row);
        return row;
    }

    public void readbackRegionPbo(int ssbo, int x0, int y0, int rw, int rh, float[] dst) {
        readbackRegionPbo(ssbo, x0, y0, rw, rh, dst, rw, 0);
    }

    public void readbackRegionPbo(int ssbo, int x0, int y0, int rw, int rh, float[] dst, int dstStride, int dstOffset) {
        requireInited();
        if (dst == null || rw <= 0 || rh <= 0 || dstStride < rw || dstOffset < 0
                || (long) dstOffset + (long) (rh - 1) * dstStride + rw > dst.length) {
            throw new IllegalArgumentException("invalid readback destination");
        }
        long rowBytes = (long) w * 4L;
        long pboRow = (long) rw * 4L;
        glBindBuffer(GL_COPY_READ_BUFFER, ssbo);
        glBindBuffer(GL_COPY_WRITE_BUFFER, readPbo);
        for (int r = 0; r < rh; r++) {
            long srcOff = (long) (y0 + r) * rowBytes + (long) x0 * 4L;
            long dstOff = (long) r * pboRow;
            glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, srcOff, dstOff, pboRow);
        }
        glBindBuffer(GL_COPY_READ_BUFFER, 0);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);

        glBindBuffer(GL_PIXEL_PACK_BUFFER, readPbo);
        ByteBuffer mapped = glMapBuffer(GL_PIXEL_PACK_BUFFER, GL_READ_ONLY, (long) rh * pboRow, null);
        if (mapped == null) {
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            throw new IllegalStateException("PBO map failed");
        }
        FloatBuffer floats = mapped.asFloatBuffer();
        for (int r = 0; r < rh; r++) {
            floats.position(r * rw);
            floats.get(dst, dstOffset + r * dstStride, rw);
        }
        glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    }

    public void readbackTempRegion(int x0, int y0, int rw, int rh, float[] dst) {
        readbackRegionPbo(tInSsbo, x0, y0, rw, rh, dst);
    }

    public void readbackTempRegion(int x0, int y0, int rw, int rh, float[] dst, int dstStride, int dstOffset) {
        readbackRegionPbo(tInSsbo, x0, y0, rw, rh, dst, dstStride, dstOffset);
    }

    public void swap() {
        requireInited();
        int t = tInSsbo;
        tInSsbo = tOutSsbo;
        tOutSsbo = t;
        int x = vxInSsbo;
        vxInSsbo = vxOutSsbo;
        vxOutSsbo = x;
        int y = vyInSsbo;
        vyInSsbo = vyOutSsbo;
        vyOutSsbo = y;
    }

    public void swapVxVy() {
        requireInited();
        int x = vxInSsbo;
        vxInSsbo = vxOutSsbo;
        vxOutSsbo = x;
        int y = vyInSsbo;
        vyInSsbo = vyOutSsbo;
        vyOutSsbo = y;
    }

    public int solidSsbo() {
        return solidSsbo;
    }

    public int tInSsbo() {
        return tInSsbo;
    }

    public int hazeSsbo() {
        return hazeSsbo;
    }

    public int hazeHoldSsbo() {
        return hazeHoldSsbo;
    }

    public int hazePackSsbo() {
        return hazePackSsbo;
    }

    public int vxInSsbo() {
        return vxInSsbo;
    }

    public int vyInSsbo() {
        return vyInSsbo;
    }

    public int densitySsbo() {
        return densitySsbo;
    }

    public static Shader loadShader(String name) {
        try {
            Path file = shaderFile(name);
            String source = Files.readString(file);
            return Shader.loadCompute(name, source);
        } catch (IOException e) {
            throw new RuntimeException("Cannot load compute shader: " + name, e);
        }
    }

    static Path shaderFile(String name) {
        try {
            if (Global.assets != null) {
                return Global.assets.assetsDir().resolve("shaders").resolve(name + ".glsl");
            }
        } catch (Exception e) {
            Application.log.error(e);
        }
        Path cwd = Path.of("src/assets/shaders", name + ".glsl");
        if (Files.isRegularFile(cwd)) {
            return cwd;
        }
        return Path.of("src/main/resources/shaders", name + ".glsl");
    }

    public static Shader loadThermalShader() {
        return loadShader("thermalBuoyancy");
    }

    public void ensureShaders() {
        requireInited();
        kernel("thermalBuoyancy");
        kernel("prePressure");
        kernel("sor");
        kernel("pressureGradient");
        kernel("advection");
        kernel("hazeEma");
        kernel("hazeMedium");
    }

    public Shader getShader(String name) {
        requireInited();
        Shader s = shaders.get(name);
        if (s == null) {
            s = loadShader(name);
            shaders.put(name, s);
        }
        return s;
    }

    public static final class ComputeKernel implements AutoCloseable {
        public final int program;
        private final java.util.Map<String, Integer> locations = new java.util.HashMap<>();

        ComputeKernel(int program) {
            this.program = program;
        }

        public void use() {
            glUseProgram(program);
        }

        public void uniformFloat(String name, float v) {
            glUniform1f(loc(name), v);
        }

        public void uniformInt(String name, int v) {
            glUniform1i(loc(name), v);
        }

        private int loc(String name) {
            Integer l = locations.get(name);
            if (l == null) {
                l = glGetUniformLocation(program, name);
                locations.put(name, l);
            }
            return l;
        }

        @Override
        public void close() {
            glDeleteProgram(program);
        }
    }

    private final Map<String, ComputeKernel> kernels = new HashMap<>();

    public ComputeKernel kernel(String name) {
        requireInited();
        ComputeKernel k = kernels.get(name);
        if (k == null) {
            k = loadKernel(name);
            kernels.put(name, k);
        }
        return k;
    }

    static ComputeKernel loadKernel(String name) {
        try {
            String source = Files.readString(shaderFile(name));
            int sh = glCreateShader(GL_COMPUTE_SHADER);
            glShaderSource(sh, source);
            glCompileShader(sh);
            if (glGetShaderi(sh, GL_COMPILE_STATUS) != GL_TRUE) {
                throw new IllegalArgumentException("compute compile '" + name + "': " + glGetShaderInfoLog(sh));
            }
            int prog = glCreateProgram();
            glAttachShader(prog, sh);
            glLinkProgram(prog);
            glDeleteShader(sh);
            if (glGetProgrami(prog, GL_LINK_STATUS) != GL_TRUE) {
                throw new IllegalArgumentException("compute link '" + name + "': " + glGetProgramInfoLog(prog));
            }
            return new ComputeKernel(prog);
        } catch (IOException e) {
            throw new RuntimeException("Cannot load compute shader: " + name, e);
        }
    }

    public void dispatchThermalK(ComputeKernel k, float dt, ThermalConsts c, float coolingSlope) {
        dispatchThermalK(k, dt, c, coolingSlope, 1);
    }

    public void dispatchThermalK(ComputeKernel k, float dt, ThermalConsts c, float coolingSlope, int solidConduction) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_SOLID, solidSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_MASK, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_T_IN, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_IN, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_IN, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_T_OUT, tOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_OUT, vxOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_OUT, vyOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_COND, condSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_CAP, capSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_SURF, surfSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_SURFACES_Y, surfacesYSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_EMIS, emisSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_ALBEDO, albedoSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_SUN_FACTOR, sunFactorSsbo);
        k.use();
        k.uniformFloat("u_dt", dt);
        k.uniformFloat("u_buoyancyK", c.buoyancyK());
        k.uniformFloat("u_gravityStrength", c.gravityStrength());
        k.uniformFloat("u_damping", c.damping());
        k.uniformFloat("u_velocityDiffusion", c.velocityDiffusion());
        k.uniformFloat("u_velocityCutoff", c.velocityCutoff());
        k.uniformFloat("u_condSky", c.condSky());
        k.uniformFloat("u_condGround", c.condGround());
        k.uniformFloat("u_spaceTemp", c.spaceTemp());
        k.uniformFloat("u_coolingSlope", coolingSlope);
        k.uniformFloat("u_condScale", c.condScale());
        k.uniformFloat("u_capacityScale", c.capacityScale());
        k.uniformInt("u_useCooling", c.useCooling());
        k.uniformInt("u_useAtmos", c.useAtmos());
        k.uniformFloat("u_atmosRate", c.atmosRate());
        k.uniformInt("u_useRad", c.useRad());
        k.uniformFloat("u_radRate", c.radRate());
        k.uniformFloat("u_radTRef4", c.radTRef4());
        k.uniformInt("u_useSolar", c.useSolar());
        k.uniformFloat("u_solarFlux", c.solarFlux());
        k.uniformInt("u_noVelDiffusion", c.noVelDiffusion());
        k.uniformInt("u_worldWidth", w);
        k.uniformInt("u_worldHeight", h);
        glDispatchCompute(groupsX(w), groupsY(h), 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public void dispatchHazeEma(ComputeKernel k, float alpha, float clampVar, float holdSigma, int holdTicks) {
        requireInited();
        ensureHazeHigh();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_T_IN, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_HAZE, hazeSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_HAZE_HOLD, hazeHoldSsbo);
        k.use();
        k.uniformFloat("u_alpha", alpha);
        k.uniformFloat("u_clampVar", clampVar);
        k.uniformFloat("u_holdSigma", holdSigma);
        k.uniformInt("u_holdTicks", holdTicks);
        k.uniformInt("u_worldWidth", w);
        k.uniformInt("u_worldHeight", h);
        glDispatchCompute(groupsX(w), groupsY(h), 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public void dispatchHazeMedium(ComputeKernel k, float deltaHold, int ageMax, int tickPhase,
                                   float prevOffset, float prevScale) {
        requireInited();
        ensureHazePack();
        int pairsX = (w + 1) / 2;
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_T_IN, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_HAZE, hazePackSsbo);
        k.use();
        k.uniformFloat("u_deltaHold", deltaHold);
        k.uniformInt("u_ageMax", ageMax);
        k.uniformInt("u_tickPhase", tickPhase);
        k.uniformFloat("u_prevOffset", prevOffset);
        k.uniformFloat("u_prevScale", prevScale);
        k.uniformInt("u_worldWidth", w);
        k.uniformInt("u_worldHeight", h);
        glDispatchCompute(groupsX(pairsX), groupsY(h), 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public void dispatchPrePressureK(ComputeKernel k, PressureConsts c) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_MASK, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_IN, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_IN, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_PRESSURE, densitySsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_DIV, divSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_TEMPS14, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_DENSITY20, densitySsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_SURFACES_Y, surfacesYSsbo);
        k.use();
        k.uniformFloat("u_pressureDecay", c.pressureDecay());
        k.uniformFloat("u_pressureK", c.pressureK());
        k.uniformFloat("u_dt", c.dt());
        k.uniformFloat("u_thermalExpansion", c.thermalExpansion());
        k.uniformFloat("u_refTemp", c.refTemp());
        k.uniformFloat("u_tempScale", c.tempScale());
        k.uniformFloat("u_densityK", c.densityK());
        k.uniformFloat("u_pressureSleep", c.pressureSleep());
        k.uniformInt("u_worldWidth", w);
        k.uniformInt("u_worldHeight", h);
        glDispatchCompute(groupsX(w), groupsY(h), 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public void dispatchSorK(ComputeKernel k, float omega, int offset) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_MASK, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_PRESSURE, densitySsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_DIV, divSsbo);
        k.use();
        k.uniformFloat("u_omega", omega);
        k.uniformInt("u_offset", offset);
        k.uniformInt("u_worldWidth", w);
        k.uniformInt("u_worldHeight", h);
        glDispatchCompute(groupsX(w), groupsY(h), 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public void dispatchGradientK(ComputeKernel k, float dt) {
        dispatchGradientK(k, dt, PRESSURE_GRAD_DEFAULT);
    }

    public void dispatchGradientK(ComputeKernel k, float dt, float gradP) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_MASK, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_IN, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_IN, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_PRESSURE, densitySsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_STATICP, staticPSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_OUT, vxOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_OUT, vyOutSsbo);
        k.use();
        k.uniformFloat("u_gradP", gradP);
        k.uniformInt("u_worldWidth", w);
        k.uniformInt("u_worldHeight", h);
        glDispatchCompute(groupsX(w), groupsY(h), 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public void dispatchAdvectionK(ComputeKernel k, float dt) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_SOLID, solidSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_MASK, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_T_IN, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_IN, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_IN, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_T_OUT, tOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VX_OUT, vxOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, B_VY_OUT, vyOutSsbo);
        k.use();
        k.uniformFloat("u_dt", dt);
        k.uniformInt("u_worldWidth", w);
        k.uniformInt("u_worldHeight", h);
        glDispatchCompute(groupsX(w), groupsY(h), 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public int width() {
        return w;
    }

    public int height() {
        return h;
    }

    public boolean isInited() {
        return inited;
    }

    public void dispose() {
        if (inited) {
            glDeleteBuffers(new int[]{
                    solidSsbo, maskSsbo, tInSsbo, hazeSsbo, hazeHoldSsbo, hazePackSsbo, vxInSsbo, vyInSsbo,
                    tOutSsbo, vxOutSsbo, vyOutSsbo, condSsbo, capSsbo,
                    densitySsbo, divSsbo, staticPSsbo, surfSsbo, surfacesYSsbo,
                    emisSsbo, albedoSsbo, sunFactorSsbo});
            glDeleteBuffers(readPbo);
            hazeSsbo = 0;
            hazeHoldSsbo = 0;
            hazePackSsbo = 0;
            for (ComputeKernel k : kernels.values()) {
                try {
                    k.close();
                } catch (Exception e) {
                    Application.log.error(e);
                }
            }
            kernels.clear();
            for (Shader s : shaders.values()) {
                try {
                    s.close();
                } catch (Exception e) {
                    Application.log.error(e);
                }
            }
            shaders.clear();
            inited = false;
            resident = false;
        }
    }

    @Override
    public void close() {
        dispose();
    }
}
