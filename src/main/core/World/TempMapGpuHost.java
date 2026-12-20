package core.World;

import core.Global;
import core.g2d.OpenGL;
import core.g2d.Shader;
import core.gen.Bindings;
import core.gen.Uniforms;
import core.util.Disposable;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.BufferUtils;

import static org.lwjgl.opengl.GL46.*;

public final class TempMapGpuHost implements Disposable {
    private static final Logger log = LogManager.getLogger("TempMapGpuHost");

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

    int w;
    int h;
    private int n;
    private boolean inited;

    private boolean resident;

    public int fullUploads;
    public int fullDownloads;
    public long subUploadBytes;

    int hazeSsbo, hazeHoldSsbo, hazePackSsbo;

    int solidSsbo;
    int maskSsbo;
    int tInSsbo;
    int vxInSsbo;
    int vyInSsbo;
    int tOutSsbo;
    int vxOutSsbo;
    int vyOutSsbo;
    int condSsbo;
    int capSsbo;
    int densitySsbo;
    int divSsbo;
    int surfSsbo;
    int surfacesYSsbo;
    int emisSsbo;
    int albedoSsbo;
    int sunFactorSsbo;
    // Async readback ring. glMapBuffer on a single reused PBO stalls the caller until
    // every queued GPU command ahead of the copies finishes, serializing the whole frame.
    // Slots are filled without waiting, fenced, and harvested into dst on a later call.
    private static final int READBACK_RING_SIZE = 3;

    private static final class ReadbackSlot {
        int pbo;
        long fence;
        long capacityBytes;
        float[] dst;
        int rw;
        int rh;
        int dstStride;
        int dstOffset;
        long bytes;
        // Span mode: PBO holds full-width rows; harvest extracts [srcX0, srcX0+rw) per row.
        boolean spanCopy;
        int srcStride;
        int srcX0;
    }

    private ReadbackSlot[] readbackRing;
    private int readbackNext;
    private int readbackOldest;
    private int readbackPending;
    private int failedReadbacks;

    private FloatBuffer uploadFloatBuf;
    private IntBuffer uploadIntBuf;
    private IntBuffer oneIntBuf;

    Shader thermalBuoyancy, prePressure, sor, pressureGradient, advection, hazeEma, hazeMedium;
    private final ArrayList<Shader> kernels = new ArrayList<>();
    private boolean shadersLoaded;

    public static long bufferBytes(int w, int h) {
        return 4L * w * h;
    }

    public static int groupsX(int w) {
        return (w + LOCAL_X - 1) / LOCAL_X;
    }

    public static int groupsY(int h) {
        return (h + LOCAL_Y - 1) / LOCAL_Y;
    }

    public void init(int w, int h) {
        if (inited) {
            dispose();
        }
        this.w = w;
        this.h = h;
        this.n = w * h;
        long bytes = bufferBytes(w, h);
        long packedBytes = 4L * ((n + 3) >>> 2);
        long bitBytes = 4L * ((n + 31) >>> 5);
        long halfBytes = 4L * ((n + 1) >>> 1);

        solidSsbo = createSsbo("solidSsbo", bitBytes, GL_STATIC_DRAW);
        maskSsbo = createSsbo("maskSsbo", bitBytes, GL_STATIC_DRAW);
        condSsbo = createSsbo("condSsbo", halfBytes, GL_STATIC_DRAW);
        capSsbo = createSsbo("capSsbo", halfBytes, GL_STATIC_DRAW);
        surfSsbo = createSsbo("surfSsbo", bitBytes, GL_STATIC_DRAW);
        surfacesYSsbo = createSsbo("surfacesYSsbo", (long) w * 4L, GL_STATIC_DRAW);
        emisSsbo = createSsbo("emisSsbo", packedBytes, GL_STATIC_DRAW);
        albedoSsbo = createSsbo("albedoSsbo", packedBytes, GL_STATIC_DRAW);
        sunFactorSsbo = createSsbo("sunFactorSsbo", 4L * ((w + 3) >>> 2), GL_STATIC_DRAW);

        tInSsbo = createSsbo("tInSsbo", bytes, GL_DYNAMIC_DRAW);
        hazeSsbo = 0;
        hazeHoldSsbo = 0;
        hazePackSsbo = 0;
        vxInSsbo = createSsbo("vxInSsbo", bytes, GL_DYNAMIC_DRAW);
        vyInSsbo = createSsbo("vyInSsbo", bytes, GL_DYNAMIC_DRAW);
        densitySsbo = createSsbo("densitySsbo", bytes, GL_DYNAMIC_DRAW);
        divSsbo = createSsbo("divSsbo", bytes, GL_DYNAMIC_DRAW);
        tOutSsbo = createSsbo("tOutSsbo", bytes, GL_DYNAMIC_DRAW);
        vxOutSsbo = createSsbo("vxOutSsbo", bytes, GL_DYNAMIC_DRAW);
        vyOutSsbo = createSsbo("vyOutSsbo", bytes, GL_DYNAMIC_DRAW);

        readbackRing = new ReadbackSlot[READBACK_RING_SIZE];
        for (int i = 0; i < readbackRing.length; i++) {
            var slot = new ReadbackSlot();
            slot.pbo = glGenBuffers();
            readbackRing[i] = slot;
        }
        readbackNext = 0;
        readbackOldest = 0;
        readbackPending = 0;
        failedReadbacks = 0;

        uploadFloatBuf = BufferUtils.createFloatBuffer(n);
        uploadIntBuf = BufferUtils.createIntBuffer(n);
        oneIntBuf = BufferUtils.createIntBuffer(1);

        inited = true;
        resident = false;
        fullUploads = 0;
        fullDownloads = 0;
        subUploadBytes = 0;
    }

    private static int createSsbo(String name, long bytes, int usage) {
        int id = OpenGL.createBuffer();
        log.trace("SSBO allocation '{}' {} KiB", name, bytes/1024d);
        if (OpenGL.DSA) {
            glNamedBufferData(id, bytes, usage);
        } else {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, id);
            glBufferData(GL_SHADER_STORAGE_BUFFER, bytes, usage);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        }
        int err = glGetError();
        if (err != GL_NO_ERROR) {
            throw new IllegalStateException("SSBO " + bytes + " bytes GL error 0x" + Integer.toHexString(err));
        }
        return id;
    }

    private void clearHaze() {
        if (hazeSsbo != 0) {
            clearBuffer(hazeSsbo);
        }
        if (hazeHoldSsbo != 0) {
            clearBuffer(hazeHoldSsbo);
        }
        if (hazePackSsbo != 0) {
            clearBuffer(hazePackSsbo);
        }
    }

    public void ensureHazeHigh() {
        requireInited();
        if (hazeSsbo != 0) {
            return;
        }
        hazeSsbo = createSsbo("hazeSsbo", (long) n * 4L, GL_DYNAMIC_DRAW);
        hazeHoldSsbo = createSsbo("hazeHoldSsbo", (long) n * 4L, GL_DYNAMIC_DRAW);
        clearHaze();
    }

    public void ensureHazePack() {
        requireInited();
        if (hazePackSsbo != 0) {
            return;
        }
        int pairsX = (w + 1) / 2;
        hazePackSsbo = createSsbo("hazePackSsbo", (long) pairsX * h * 4L, GL_DYNAMIC_DRAW);
        clearBuffer(hazePackSsbo);
    }

    private static void clearBuffer(int ssbo) {
        if (OpenGL.DSA) {
            glClearNamedBufferData(ssbo, GL_R32UI, GL_RED_INTEGER, GL_UNSIGNED_INT, (ByteBuffer) null);
        } else {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
            glClearBufferData(GL_SHADER_STORAGE_BUFFER, GL_R32UI, GL_RED_INTEGER, GL_UNSIGNED_INT, (ByteBuffer) null);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        }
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

    private static void checkLen(short[] a, int n, String name) {
        if (a == null || a.length != n) {
            throw new IllegalArgumentException(name + " must have length W*H=" + n);
        }
    }

    private static void checkLen(int[] a, int n, String name) {
        if (a == null || a.length != n) {
            throw new IllegalArgumentException(name + " must have length W*H=" + n);
        }
    }

    public void uploadStatic(long[] solidBits, long[] maskBits, short[] cond, short[] cap, long[] surfBits, int @Nullable [] surfacesY) {
        requireInited();
        checkBitsLen(solidBits, n, "solidBits");
        checkBitsLen(maskBits, n, "maskBits");
        checkLen(cond, n, "cond");
        checkLen(cap, n, "cap");
        checkBitsLen(surfBits, n, "surfBits");
        subBits(solidSsbo, solidBits, n);
        subBits(maskSsbo, maskBits, n);
        subShorts(condSsbo, cond);
        subShorts(capSsbo, cap);
        subBits(surfSsbo, surfBits, n);
        if (surfacesY != null && surfacesY.length == w) {
            subInt(surfacesYSsbo, surfacesY);
        } else {
            int[] defaultSurfs = new int[w];
            java.util.Arrays.fill(defaultSurfs, h);
            subInt(surfacesYSsbo, defaultSurfs); // TODO
        }
    }

    public void uploadStaticOptics(byte[] emis, byte[] albedo) {
        requireInited();
        checkLen(emis, n, "emis");
        checkLen(albedo, n, "albedo");
        subBytes(emisSsbo, emis);
        subBytes(albedoSsbo, albedo);
    }

    public void uploadSunFactors(byte[] sunFactor) {
        requireInited();
        if (sunFactor == null || sunFactor.length != w) {
            throw new IllegalArgumentException("sunFactor must have length W=" + w);
        }
        subBytes(sunFactorSsbo, sunFactor);
    }

    public void uploadOpticsWords(int byteWordIdx, int emisWord, int albedoWord) {
        requireInited();
        putIntAt(emisSsbo, byteWordIdx, emisWord);
        putIntAt(albedoSsbo, byteWordIdx, albedoWord);
        subUploadBytes += 2L * 4L;
    }

    public void uploadTemps(float[] temps) {
        requireInited();
        checkLen(temps, n, "temps");
        subFloat(tInSsbo, temps);
    }

    public void uploadDynamic(float[] temps, @Nullable float[] vx, @Nullable float[] vy,
                              @Nullable float[] density, @Nullable float[] divergence) {
        requireInited();
        checkLen(temps, n, "temps");
        if (vx != null) {
            checkLen(vx, n, "vx");
        }
        if (vy != null) {
            checkLen(vy, n, "vy");
        }
        if (density != null) {
            checkLen(density, n, "density");
        }
        if (divergence != null) {
            checkLen(divergence, n, "divergence");
        }
        subFloat(tInSsbo, temps);
        clearHaze();
        if (vx != null) {
            subFloat(vxInSsbo, vx);
        } else {
            fillFloat(vxInSsbo, 0f);
        }
        if (vy != null) {
            subFloat(vyInSsbo, vy);
        } else {
            fillFloat(vyInSsbo, 0f);
        }
        if (density != null) {
            subFloat(densitySsbo, density);
        } else {
            fillFloat(densitySsbo, 1f);
        }
        if (divergence != null) {
            subFloat(divSsbo, divergence);
        } else {
            fillFloat(divSsbo, 0f);
        }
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

    public void uploadStaticCell(int bitWordIdx, int byteWordIdx, int halfWordIdx,
                                 int solidWord, int maskWord, int emisWord, int albedoWord,
                                 int condWord, int capWord, int surfWord) {
        requireInited();
        putIntAt(solidSsbo, bitWordIdx, solidWord);
        putIntAt(maskSsbo, bitWordIdx, maskWord);
        putIntAt(condSsbo, halfWordIdx, condWord);
        putIntAt(capSsbo, halfWordIdx, capWord);
        putIntAt(surfSsbo, bitWordIdx, surfWord);
        putIntAt(emisSsbo, byteWordIdx, emisWord);
        putIntAt(albedoSsbo, byteWordIdx, albedoWord);
        subUploadBytes += 7L * 4L;
    }

    private void putIntAt(int ssbo, int idx, int v) {
        oneIntBuf.clear();
        oneIntBuf.put(v).flip();
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
        glBufferSubData(GL_SHADER_STORAGE_BUFFER, (long) idx * 4L, oneIntBuf);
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

    private void fillFloat(int ssbo, float value) {
        uploadFloatBuf.clear();
        for (int i = 0; i < n; i++) {
            uploadFloatBuf.put(value);
        }
        uploadFloatBuf.flip();
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
        glBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, uploadFloatBuf);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
    }

    private void subFloat(int ssbo, float[] rowMajor) {
        uploadFloatBuf.clear();
        uploadFloatBuf.put(rowMajor).flip();
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
        glBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, uploadFloatBuf);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
    }

    private static void checkBitsLen(long[] bits, int bitCount, String name) {
        if (bits == null || bits.length != (bitCount + 63) >>> 6) {
            throw new IllegalArgumentException(name + " must have length ceil(W*H/64)");
        }
    }

    private void subBits(int ssbo, long[] bits, int bitCount) {
        int words = (bitCount + 31) >>> 5;
        uploadIntBuf.clear();
        for (int i = 0; i < words; i++) {
            uploadIntBuf.put((int) (bits[i >>> 1] >>> ((i & 1) << 5)));
        }
        uploadIntBuf.flip();
        ssboSubData(ssbo, MemorySegment.ofBuffer(uploadIntBuf));
    }

    private void subShorts(int ssbo, short[] rowMajor) {
        int len = rowMajor.length;
        int words = (len + 1) >>> 1;
        uploadIntBuf.clear();
        for (int i = 0; i < words; i++) {
            int base = i << 1;
            int v = rowMajor[base] & 0xFFFF;
            if (base + 1 < len) {
                v |= (rowMajor[base + 1] & 0xFFFF) << 16;
            }
            uploadIntBuf.put(v);
        }
        uploadIntBuf.flip();
        ssboSubData(ssbo, MemorySegment.ofBuffer(uploadFloatBuf));
    }

    private void ssboSubData(int ssbo, MemorySegment ptr) {
        long size = ptr.byteSize();
        long address = ptr.address();
        if (OpenGL.DSA) {
            nglNamedBufferSubData(ssbo, 0L, size, address);
        } else {
            int prev = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
            nglBufferSubData(GL_SHADER_STORAGE_BUFFER, 0L, size, address);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, prev);
        }
    }

    private void subBytes(int ssbo, byte[] rowMajor) {
        int len = rowMajor.length;
        int words = (len + 3) >>> 2;
        uploadIntBuf.clear();
        for (int i = 0; i < words; i++) {
            int base = i << 2;
            int v = rowMajor[base] & 0xFF;
            if (base + 1 < len) v |= (rowMajor[base + 1] & 0xFF) << 8;
            if (base + 2 < len) v |= (rowMajor[base + 2] & 0xFF) << 16;
            if (base + 3 < len) v |= (rowMajor[base + 3] & 0xFF) << 24;
            uploadIntBuf.put(v);
        }
        uploadIntBuf.flip();
        ssboSubData(ssbo, MemorySegment.ofBuffer(uploadIntBuf));
    }

    private void subInt(int ssbo, int[] rowMajor) {
        uploadIntBuf.clear();
        uploadIntBuf.put(rowMajor).flip();
        ssboSubData(ssbo, MemorySegment.ofBuffer(uploadIntBuf));
    }

    public void dispatchThermal(Shader shader, float dt, ThermalConsts c) {
        dispatchThermal(shader, dt, c, COOLING_SLOPE_DEFAULT);
    }

    public void dispatchThermal(Shader shader, float dt, ThermalConsts c, float coolingSlope) {
        dispatchThermal(shader, dt, c, coolingSlope, 1);
    }

    public void dispatchThermal(Shader shader, float dt, ThermalConsts c, float coolingSlope, int solidConduction) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.Solid, solidSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.Mask, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.TIn, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.VxIn, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.VyIn, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.TOut, tOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.VxOut, vxOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.VyOut, vyOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.Conductivity, condSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.Capacity, capSsbo);

        shader.use();
        shader.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_dt, dt);
        shader.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_buoyancyK, c.buoyancyK());
        shader.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_gravityStrength, c.gravityStrength());
        shader.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_damping, c.damping());
        shader.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_velocityDiffusion, c.velocityDiffusion());
        shader.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_velocityCutoff, c.velocityCutoff());
        shader.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_condSky, c.condSky());
        shader.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_condGround, c.condGround());
        shader.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_coreTemp, c.coreTemp());
        shader.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_spaceTemp, c.spaceTemp());
        shader.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_coolingSlope, coolingSlope);
        shader.setUniformInt(Uniforms.ThermalBuoyancyShader.u_worldWidth, w);
        shader.setUniformInt(Uniforms.ThermalBuoyancyShader.u_worldHeight, h);
        shader.setUniformInt(Uniforms.ThermalBuoyancyShader.u_solidConduction, solidConduction);

        dispatchKernel(w);
    }

    private void getFloat(int ssbo, float[] dst) {
        if (OpenGL.DSA) {
            glGetNamedBufferSubData(ssbo, 0L, dst);
        } else {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
            glGetBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, dst);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        }
    }

    public boolean readbackRegionPbo(int ssbo, int x0, int y0, int rw, int rh, float[] dst, int dstStride, int dstOffset) {
        requireInited();
        if (dst == null || rw <= 0 || rh <= 0 || dstStride < rw || dstOffset < 0
                || x0 < 0 || y0 < 0 || rw > w - x0 || rh > h - y0
                || (long) dstOffset + (long) (rh - 1) * dstStride + rw > dst.length) {
            throw new IllegalArgumentException("invalid readback destination");
        }
        pollReadbacks();
        if (readbackPending >= readbackRing.length) {
            return false;
        }
        ReadbackSlot slot = readbackRing[readbackNext];
        long rowBytes = (long) w * 4L;
        long pboRow = (long) rw * 4L;
        // Span copy (one transfer of full-width rows, waste <= 4x) avoids rh separate
        // glCopyBufferSubData calls when the region is a large fraction of the world width;
        // per-row copies win for narrow viewports at the default zoom.
        boolean spanCopy = (long) w <= (long) rw * 4L;
        int srcStride = spanCopy ? w : rw;
        int srcX0 = spanCopy ? x0 : 0;
        long bytes = spanCopy ? rowBytes * rh : pboRow * rh;
        if (slot.capacityBytes < bytes) {
            glBindBuffer(GL_PIXEL_PACK_BUFFER, slot.pbo);
            glBufferData(GL_PIXEL_PACK_BUFFER, bytes, GL_STREAM_READ);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            slot.capacityBytes = bytes;
        }
        glBindBuffer(GL_COPY_READ_BUFFER, ssbo);
        glBindBuffer(GL_COPY_WRITE_BUFFER, slot.pbo);
        if (spanCopy) {
            glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, (long) y0 * rowBytes, 0, bytes);
        } else {
            for (int r = 0; r < rh; r++) {
                long srcOff = (long) (y0 + r) * rowBytes + (long) x0 * 4L;
                long dstOff = (long) r * pboRow;
                glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, srcOff, dstOff, pboRow);
            }
        }
        glBindBuffer(GL_COPY_READ_BUFFER, 0);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);

        slot.fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        slot.dst = dst;
        slot.rw = rw;
        slot.rh = rh;
        slot.dstStride = dstStride;
        slot.dstOffset = dstOffset;
        slot.bytes = bytes;
        slot.spanCopy = spanCopy;
        slot.srcStride = srcStride;
        slot.srcX0 = srcX0;
        if (readbackPending == 0) {
            readbackOldest = readbackNext;
        }
        readbackNext = (readbackNext + 1) % readbackRing.length;
        readbackPending++;
        return true;
    }

    /** Harvests every signaled readback slot (oldest first) without ever blocking. */
    public void pollReadbacks() {
        pollReadbacks(0L);
    }

    /**
     * Harvests signaled slots oldest-first, waiting at most {@code timeoutNs} in total
     * for the head fence (0 = pure poll).
     *
     * @return true if no readback is pending afterwards; false if the head fence timed out.
     */
    public boolean pollReadbacks(long timeoutNs) {
        requireInited();
        long deadline = timeoutNs > 0 ? System.nanoTime() + timeoutNs : 0L;
        while (readbackPending > 0) {
            ReadbackSlot slot = readbackRing[readbackOldest];
            if (slot.fence == 0) {
                // glFenceSync failed at issue time: snapshot cannot be trusted, drop it.
                retireSlot(slot);
                slot.dst = null;
                failedReadbacks++;
                continue;
            }
            long waitNs = 0L;
            if (timeoutNs > 0) {
                waitNs = deadline - System.nanoTime();
            }
            int wait = glClientWaitSync(slot.fence, GL_SYNC_FLUSH_COMMANDS_BIT, Math.max(waitNs, 0L));
            if (wait == GL_TIMEOUT_EXPIRED) {
                return false;
            }
            glDeleteSync(slot.fence);
            retireSlot(slot);
            if (wait == GL_WAIT_FAILED || slot.dst == null) {
                if (wait == GL_WAIT_FAILED) {
                    failedReadbacks++;
                }
                slot.dst = null;
                continue;
            }
            // Fence signaled, so a plain READ map cannot stall on this copy. Note
            // GL_MAP_UNSYNCHRONIZED_BIT may NOT be combined with GL_MAP_READ_BIT (spec).
            glBindBuffer(GL_PIXEL_PACK_BUFFER, slot.pbo);
            ByteBuffer mapped = null;
            try {
                mapped = glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, slot.bytes, GL_MAP_READ_BIT, null);
                if (mapped == null) {
                    failedReadbacks++;
                    slot.capacityBytes = 0;
                } else {
                    FloatBuffer floats = mapped.asFloatBuffer();
                    if (!slot.spanCopy && slot.dstStride == slot.rw) {
                        floats.get(slot.dst, slot.dstOffset, (int) ((long) slot.rw * slot.rh));
                    } else {
                        for (int r = 0; r < slot.rh; r++) {
                            floats.position(r * slot.srcStride + slot.srcX0);
                            floats.get(slot.dst, slot.dstOffset + r * slot.dstStride, slot.rw);
                        }
                    }
                }
            } catch (RuntimeException e) {
                // Counted like other harvest failures so callers reissue instead of
                // polling a snapshot that no longer exists.
                failedReadbacks++;
                slot.capacityBytes = 0;
            } finally {
                if (mapped != null) {
                    glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
                }
                glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
                slot.dst = null;
            }
        }
        return true;
    }

    private void retireSlot(ReadbackSlot slot) {
        slot.fence = 0;
        readbackOldest = (readbackOldest + 1) % readbackRing.length;
        readbackPending--;
    }

    /**
     * Drops every in-flight readback without harvesting (their dst snapshots are discarded).
     * Counted as a dropped readback when anything was pending, so viewport caches keyed on
     * {@link #failedReadbackCount()} reissue instead of polling a cancelled snapshot.
     */
    public void cancelReadbacks() {
        requireInited();
        if (readbackPending > 0) {
            failedReadbacks++;
        }
        for (ReadbackSlot slot : readbackRing) {
            if (slot.fence != 0) {
                glDeleteSync(slot.fence);
                slot.fence = 0;
            }
            slot.dst = null;
        }
        readbackPending = 0;
        readbackOldest = readbackNext;
    }

    /** Number of readbacks dropped without landing in dst (failed fence/map, cancelled) since init. */
    public int failedReadbackCount() {
        return failedReadbacks;
    }

    public boolean readbackTempRegion(int x0, int y0, int rw, int rh, float[] dst, int dstStride, int dstOffset) {
        return readbackRegionPbo(tInSsbo, x0, y0, rw, rh, dst, dstStride, dstOffset);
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

    public void ensureShaders() {
        requireInited();
        if (shadersLoaded) return;

        thermalBuoyancy = loadKernel("thermalBuoyancy");
        prePressure = loadKernel("prePressure");
        sor = loadKernel("sor");
        pressureGradient = loadKernel("pressureGradient");
        advection = loadKernel("advection");
        hazeEma = loadKernel("hazeEma");
        hazeMedium = loadKernel("hazeMedium");
        shadersLoaded = true;
    }

    static Path shaderFile(String name) {
        return Global.assets.assetsDir().resolve("shaders/compute", name + ".glsl");
    }

    private Shader loadKernel(String name) {
        try {
            Path file = shaderFile(name);
            String source = Files.readString(file);
            var kernel = Shader.loadCompute(name, source);
            kernels.add(kernel);
            return kernel;
        } catch (IOException e) {
            throw new RuntimeException("Cannot load compute shader: " + name, e);
        }
    }

    public void dispatchThermalK(Shader k, float dt, ThermalConsts c, float coolingSlope) {
        dispatchThermalK(k, dt, c, coolingSlope, 1);
    }

    public void dispatchThermalK(Shader k, float dt, ThermalConsts c, float coolingSlope, int solidConduction) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.Solid, solidSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.Mask, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.TIn, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.VxIn, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.VyIn, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.TOut, tOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.VxOut, vxOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.VyOut, vyOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.Conductivity, condSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.Capacity, capSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.Surf, surfSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.SurfacesY, surfacesYSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.Emis, emisSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.Albedo, albedoSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.ThermalBuoyancyShader.SunFactor, sunFactorSsbo);
        k.use();
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_dt, dt);
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_buoyancyK, c.buoyancyK());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_gravityStrength, c.gravityStrength());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_damping, c.damping());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_velocityDiffusion, c.velocityDiffusion());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_velocityCutoff, c.velocityCutoff());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_condSky, c.condSky());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_condGround, c.condGround());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_spaceTemp, c.spaceTemp());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_coolingSlope, coolingSlope);
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_condScale, c.condScale());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_capacityScale, c.capacityScale());
        k.setUniformInt(Uniforms.ThermalBuoyancyShader.u_useCooling, c.useCooling());
        k.setUniformInt(Uniforms.ThermalBuoyancyShader.u_useAtmos, c.useAtmos());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_atmosRate, c.atmosRate());
        k.setUniformInt(Uniforms.ThermalBuoyancyShader.u_useRad, c.useRad());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_radRate, c.radRate());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_radTRef4, c.radTRef4());
        k.setUniformInt(Uniforms.ThermalBuoyancyShader.u_useSolar, c.useSolar());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_solarFlux, c.solarFlux());
        k.setUniformInt(Uniforms.ThermalBuoyancyShader.u_noVelDiffusion, c.noVelDiffusion());
        k.setUniformInt(Uniforms.ThermalBuoyancyShader.u_worldWidth, w);
        k.setUniformInt(Uniforms.ThermalBuoyancyShader.u_worldHeight, h);
        dispatchKernel(w);
    }

    public void dispatchHazeEma(Shader k, float alpha, float clampVar, float holdSigma, int holdTicks) {
        requireInited();
        ensureHazeHigh();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HazeEmaShader.TIn, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HazeEmaShader.Haze, hazeSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HazeEmaShader.HazeHold, hazeHoldSsbo);
        k.use();
        k.setUniformFloat(Uniforms.HazeEmaShader.u_alpha, alpha);
        k.setUniformFloat(Uniforms.HazeEmaShader.u_clampVar, clampVar);
        k.setUniformFloat(Uniforms.HazeEmaShader.u_holdSigma, holdSigma);
        k.setUniformInt(Uniforms.HazeEmaShader.u_holdTicks, holdTicks);
        k.setUniformInt(Uniforms.HazeEmaShader.u_worldWidth, w);
        k.setUniformInt(Uniforms.HazeEmaShader.u_worldHeight, h);
        dispatchKernel(w);
    }

    public void dispatchHazeMedium(Shader k, float deltaHold, int ageMax, int tickPhase,
                                   float prevOffset, float prevScale) {
        requireInited();
        ensureHazePack();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HazeMediumShader.TIn, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.HazeMediumShader.HazePack, hazePackSsbo);

        k.use();
        k.setUniformFloat(Uniforms.HazeMediumShader.u_deltaHold, deltaHold);
        k.setUniformInt(Uniforms.HazeMediumShader.u_ageMax, ageMax);
        k.setUniformInt(Uniforms.HazeMediumShader.u_tickPhase, tickPhase);
        k.setUniformFloat(Uniforms.HazeMediumShader.u_prevOffset, prevOffset);
        k.setUniformFloat(Uniforms.HazeMediumShader.u_prevScale, prevScale);
        k.setUniformInt(Uniforms.HazeMediumShader.u_worldWidth, w);
        k.setUniformInt(Uniforms.HazeMediumShader.u_worldHeight, h);

        int pairsX = (w + 1) / 2;
        dispatchKernel(pairsX);
    }

    public void dispatchPrePressureK(Shader k, PressureConsts c) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PrePressureShader.BoundaryMask, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PrePressureShader.VxIn, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PrePressureShader.VyIn, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PrePressureShader.Pressure, densitySsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PrePressureShader.Divergence, divSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PrePressureShader.Temps, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PrePressureShader.SurfacesY, surfacesYSsbo);
        k.use();
        k.setUniformFloat(Uniforms.PrePressureShader.u_pressureDecay, c.pressureDecay());
        k.setUniformFloat(Uniforms.PrePressureShader.u_pressureK, c.pressureK());
        k.setUniformFloat(Uniforms.PrePressureShader.u_dt, c.dt());
        k.setUniformFloat(Uniforms.PrePressureShader.u_thermalExpansion, c.thermalExpansion());
        k.setUniformFloat(Uniforms.PrePressureShader.u_refTemp, c.refTemp());
        k.setUniformFloat(Uniforms.PrePressureShader.u_tempScale, c.tempScale());
        k.setUniformFloat(Uniforms.PrePressureShader.u_densityK, c.densityK());
        k.setUniformFloat(Uniforms.PrePressureShader.u_pressureSleep, c.pressureSleep());
        k.setUniformInt(Uniforms.PrePressureShader.u_worldWidth, w);
        k.setUniformInt(Uniforms.PrePressureShader.u_worldHeight, h);
        dispatchKernel(w);
    }

    public void dispatchGradientK(Shader k, float dt) {
        dispatchGradientK(k, dt, PRESSURE_GRAD_DEFAULT);
    }

    public void dispatchGradientK(Shader k, float dt, float gradP) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PressureGradientShader.Mask, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PressureGradientShader.VxIn, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PressureGradientShader.VyIn, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PressureGradientShader.P, densitySsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PressureGradientShader.VxOut, vxOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PressureGradientShader.VyOut, vyOutSsbo);
        k.use();
        k.setUniformFloat(Uniforms.PressureGradientShader.u_gradP, gradP);
        k.setUniformInt(Uniforms.PressureGradientShader.u_worldWidth, w);
        k.setUniformInt(Uniforms.PressureGradientShader.u_worldHeight, h);
        dispatchKernel(w);
    }

    public void dispatchAdvectionK(Shader k, float dt) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.AdvectionShader.Solid, solidSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.AdvectionShader.Mask, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.AdvectionShader.TIn, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.AdvectionShader.VxIn, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.AdvectionShader.VyIn, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.AdvectionShader.TOut, tOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.AdvectionShader.VxOut, vxOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.AdvectionShader.VyOut, vyOutSsbo);
        k.use();
        k.setUniformFloat(Uniforms.AdvectionShader.u_dt, dt);
        k.setUniformInt(Uniforms.AdvectionShader.u_worldWidth, w);
        k.setUniformInt(Uniforms.AdvectionShader.u_worldHeight, h);
        dispatchKernel(w);
    }

    void dispatchKernel(int w) {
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
                    densitySsbo, divSsbo, surfSsbo, surfacesYSsbo,
                    emisSsbo, albedoSsbo, sunFactorSsbo});
            if (readbackRing != null) {
                for (ReadbackSlot slot : readbackRing) {
                    if (slot == null) {
                        continue;
                    }
                    if (slot.fence != 0) {
                        glDeleteSync(slot.fence);
                        slot.fence = 0;
                    }
                    glDeleteBuffers(slot.pbo);
                }
                readbackRing = null;
                readbackPending = 0;
                readbackNext = 0;
                readbackOldest = 0;
            }
            hazeSsbo = 0;
            hazeHoldSsbo = 0;
            hazePackSsbo = 0;
            for (Shader k : kernels) {
                try {
                    k.close();
                } catch (Exception e) {
                    log.error(e);
                }
            }
            kernels.clear();
            inited = false;
            resident = false;
            shadersLoaded = false;
            thermalBuoyancy = prePressure = sor = pressureGradient = advection = hazeEma = hazeMedium = null;
        }
    }

    @Override
    public void close() {
        dispose();
    }
}
