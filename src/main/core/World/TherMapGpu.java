package core.World;

import core.Global;
import core.g2d.GpuTimer;
import core.g2d.OpenGL;
import core.g2d.Shader;
import core.gen.Bindings;
import core.gen.Uniforms;
import core.util.Disposable;
import core.util.ScopeProfiler;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.function.BiConsumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import static core.Global.*;
import static core.World.TemperatureMap.*;
import static org.lwjgl.opengl.GL46.*;

public final class TherMapGpu implements Disposable {
    private static final Logger log = LogManager.getLogger("TherMapGpu");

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

    private static final VarHandle INT_LE =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN)
                    .withInvokeExactBehavior();

    private record ThermalConsts(float buoyancyK, float gravityStrength, float damping,
                                float velocityDiffusion, float velocityCutoff,
                                float condSky, float condGround,
                                float coreTemp, float spaceTemp,
                                float condScale, float capacityScale,
                                boolean useCooling, boolean useAtmos, float atmosRate,
                                boolean useRad, float radRate, float radTRef4,
                                boolean useSolar, float solarFlux,
                                boolean noVelDiffusion) {
        ThermalConsts(float buoyancyK, float gravityStrength, float damping,
                             float velocityDiffusion, float velocityCutoff,
                             float condSky, float condGround,
                             float coreTemp, float spaceTemp) {
            this(buoyancyK, gravityStrength, damping, velocityDiffusion, velocityCutoff,
                    condSky, condGround, coreTemp, spaceTemp,
                    CONDUCTIVITY_SCALE_DEFAULT, CAPACITY_SCALE_DEFAULT,
                    true, true, 0.000001f / 2f,
                    true, RADIATIVE_RATE_DEFAULT,
                    RADIATIVE_T_REF_DEFAULT * RADIATIVE_T_REF_DEFAULT
                            * RADIATIVE_T_REF_DEFAULT * RADIATIVE_T_REF_DEFAULT,
                    true, SOLAR_FLUX_DEFAULT, false);
        }

        static final ThermalConsts DEFAULTS = new ThermalConsts(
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

    private Arena uploadArena;
    private MemorySegment uploadFloatBuf;
    private MemorySegment uploadIntBuf;

    // Staging-переиспользование для glBufferSubData — полосками фиксированного
    // размера, а не одним буфером на весь мир: одна непрерывная native-аллокация
    // в 4*w*h байт (416160000 байт для мира в 104040000 клеток) на Windows падает с
    // OutOfMemoryError (Unsafe.allocateMemory) задолго до исчерпания heap/VRAM.
    private static final int UPLOAD_SCRATCH_MAX_ELEMENTS = 1 << 20;

    Shader thermalBuoyancy, prePressure, sor, pressureGradient, advection, hazeEma, hazeMedium, copyBuffers;
    private final ArrayList<Shader> kernels = new ArrayList<>();

    // GPU-state, ранее живший в TemperatureMap: очередь точечных обновлений
    // температур/статики, кэш viewport-readback и флаг устаревшей плотности.
    public static boolean GPU_FULL_READBACK = false;

    private boolean staticDirty = true;
    private boolean densityStale = false;
    // Грязные клетки для заливки в tInSsbo — отрезками [startIdx, startIdx+len):
    // упакованы в long (startIdx << 32 | len), чтобы flush сортировал и сливал
    // перекрывающиеся/стыкующиеся отрезки вместо поблочного индекса на клетку.
    private long[] tempDirtyRuns = new long[1024];
    private int tempDirtyCount = 0;
    private int[] staticDirtyIdx = new int[1024];
    private int staticDirtyCount = 0;
    private final Object surfaceDirtyLock = new Object();
    private int[] surfaceDirtyIdx = new int[1024];
    private int surfaceDirtyCount = 0;

    // Переиспользуемые scratch-буферы тика (пишутся только на tick-потоке):
    // регион и прямоугольники дополнения не аллоцируют массивы на каждый тик.
    private final int[] chunkBoundsScratch = new int[4];
    private final int[] regionScratch = new int[4];
    private final long[] complementScratch = new long[4];
    private int activeRegionIterations;

    private int viewportSyncTick = -1;
    private int viewportSyncX;
    private int viewportSyncY;
    private int viewportSyncW;
    private int viewportSyncH;
    private int viewportSyncFailures;

    // Область рендера haze: пишет главный поток (HeatHazePost.updateCpu), читает тик на render thread.
    private final Object hazeRegionLock = new Object();
    private int hazeRegionX;
    private int hazeRegionY;
    private int hazeRegionWidth;
    private int hazeRegionHeight;
    private boolean hazeRegionSet;

    // At tick start, harvest the pending viewport readback before entity heat/flush reads
    // the CPU temps mirror; wait at most this long, else skip the tick (GPU backlog).
    private static final long READBACK_TICK_WAIT_NS = 10_000_000L;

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
        try {
            initInternal(w, h);
        } catch (Throwable t) {
            // Частично созданные SSBO/арена не должны остаться за хостом,
            // вызывающий код уходит в CPU-фолбэк с уже освобождёнными ресурсами.
            try {
                dispose();
            } catch (Throwable disposeError) {
                t.addSuppressed(disposeError);
            }
            throw t;
        }
    }

    private void initInternal(int w, int h) {
        if (inited) {
            dispose();
        }
        this.w = w;
        this.h = h;
        this.n = w * h;
        inited = true;
        resident = false;
        long bytes = bufferBytes(w, h);
        long packedBytes = 4L * ((n + 3) >>> 2);
        long bitBytes = 4L * ((n + 31) >>> 5);
        long halfBytes = 4L * ((n + 1) >>> 1);

        solidSsbo = createSsbo("solidSsbo", bitBytes, GL_STATIC_DRAW);
        maskSsbo = createSsbo("maskSsbo", bitBytes, GL_STATIC_DRAW);
        condSsbo = createSsbo("condSsbo", halfBytes, GL_STATIC_DRAW);
        capSsbo = createSsbo("capSsbo", halfBytes, GL_STATIC_DRAW);
        surfacesYSsbo = createSsbo("surfacesYSsbo", 4L * ((w + 1) >>> 1), GL_STATIC_DRAW);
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
            // Через createBuffer: с DSA PBO аллоцируется/мапится именованными вызовами,
            // а glGenBuffers-имена на Mesa молча не получают storage (size=0, map=INVALID_OPERATION).
            slot.pbo = OpenGL.createBuffer();
            readbackRing[i] = slot;
        }
        readbackNext = 0;
        readbackOldest = 0;
        readbackPending = 0;
        failedReadbacks = 0;

        uploadArena = Arena.ofShared();
        int scratchElements = Math.max(1, Math.min(n, UPLOAD_SCRATCH_MAX_ELEMENTS));
        uploadFloatBuf = uploadArena.allocate(ValueLayout.JAVA_FLOAT, scratchElements);
        uploadIntBuf = uploadArena.allocate(ValueLayout.JAVA_INT, scratchElements);

        thermalBuoyancy = loadKernel("thermalBuoyancy");
        prePressure = loadKernel("prePressure");
        sor = loadKernel("sor");
        pressureGradient = loadKernel("pressureGradient");
        advection = loadKernel("advection");
        copyBuffers = loadKernel("copyBuffers");
        // TODO может грузить конкретный шейдер в зависимости от режима?
        //  Тогда нужно позаботиться о том, чтобы после смены настройки подгружался/отгружался ненужный шейдер
        hazeEma = loadKernel("hazeEma");
        hazeMedium = loadKernel("hazeMedium");

        staticDirty = true;
        densityStale = false;
        tempDirtyCount = 0;
        staticDirtyCount = 0;
        clearSurfaceDirty();
        viewportSyncTick = -1;
        viewportSyncFailures = 0;
    }

    private static int createSsbo(String name, long bytes, int usage) {
        // GL error state is sticky and global: discard errors from earlier unrelated
        // commands so the checks below belong to this allocation.
        for (int i = 0; ; i++) {
            int stale = glGetError();
            if (stale == GL_NO_ERROR) {
                break;
            }
            if (stale == GL_CONTEXT_LOST) {
                throw new IllegalStateException("OpenGL context lost before SSBO '" + name + "' allocation");
            }
            if (i >= 16) {
                throw new IllegalStateException("Too many stale GL errors before SSBO '" + name + "', last 0x" + Integer.toHexString(stale));
            }
        }
        int id = OpenGL.createBuffer();
        int err = glGetError();
        if (err != GL_NO_ERROR) {
            if (id != 0) {
                glDeleteBuffers(id);
            }
            throw new IllegalStateException("SSBO '" + name + "' createBuffer GL error 0x" + Integer.toHexString(err));
        }
        log.trace("SSBO allocation '{}' {} KiB", name, bytes/1024d);
        if (OpenGL.DSA) {
            glNamedBufferData(id, bytes, usage);
        } else {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, id);
            glBufferData(GL_SHADER_STORAGE_BUFFER, bytes, usage);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        }
        err = glGetError();
        if (err != GL_NO_ERROR) {
            glDeleteBuffers(id);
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
            throw new IllegalStateException("TherMapGpu.init(w, h) was not called");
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

    public void uploadStatic(long[] solidBits, long[] maskBits, short[] cond, short[] cap, short[] surfacesY) {
        requireInited();
        checkBitsLen(solidBits, n, "solidBits");
        checkBitsLen(maskBits, n, "maskBits");
        checkLen(cond, n, "cond");
        checkLen(cap, n, "cap");
        if (surfacesY.length != w)
            throw new IllegalArgumentException("surfacesY.length != w");

        subBits(solidSsbo, solidBits, n);
        subBits(maskSsbo, maskBits, n);
        subShorts(condSsbo, cond);
        subShorts(capSsbo, cap);
        subShorts(surfacesYSsbo, surfacesY);
    }

    public void uploadStaticOptics(byte[] emis, byte[] albedo) {
        requireInited();
        checkLen(emis, n, "emis");
        checkLen(albedo, n, "albedo");

        subBytes(emisSsbo, emis);
        subBytes(albedoSsbo, albedo);
    }

    public void uploadSunFactors(byte[] sunFactor) {
        if (!isInited()) {
            return;
        }
        if (sunFactor == null || sunFactor.length != w) {
            throw new IllegalArgumentException("sunFactor must have length W=" + w);
        }
        subBytes(sunFactorSsbo, sunFactor);
    }

    public void uploadTemps(float[] temps) {
        requireInited();
        checkLen(temps, n, "temps");
        subFloat(tInSsbo, temps);
    }

    public void uploadDynamic(float[] temps, float @Nullable [] vx, float @Nullable [] vy,
                              float @Nullable [] density, float @Nullable [] divergence) {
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
        resident = true;
    }

    public boolean isResident() {
        return inited && resident;
    }

    public void invalidate() {
        resident = false;
    }

    private static final int STATIC_UPLOAD_CHUNK_WORDS = 16_384;

    @FunctionalInterface
    private interface WordPacker {
        int pack(int wordIdx);
    }

    private static int bitWord(long[] bits, int wordIdx) {
        return (int) (bits[wordIdx >>> 1] >>> ((wordIdx & 1) << 5));
    }

    private static int shortWord(short[] values, int wordIdx) {
        int base = wordIdx << 1;
        int v = values[base] & 0xFFFF;
        if (base + 1 < values.length) {
            v |= (values[base + 1] & 0xFFFF) << 16;
        }
        return v;
    }

    private static int byteWord(byte[] values, int wordIdx) {
        int base = wordIdx << 2;
        if (base + 3 < values.length) {
            return (int) INT_LE.get(values, base);
        }
        // одна из 1..3 веток реально нужна
        int v = values[base] & 0xFF;
        if (base + 1 < values.length) v |= (values[base + 1] & 0xFF) << 8;
        if (base + 2 < values.length) v |= (values[base + 2] & 0xFF) << 16;
        if (base + 3 < values.length) v |= (values[base + 3] & 0xFF) << 24;
        return v;
    }

    /**
     * Uploads all static properties for sorted, unique dirty cell indices, batching
     * consecutive packed words into ranges and skipping shared words between adjacent cells.
     */
    public void uploadStaticCells(int[] dirtyCells, int count,
                                  long[] solidBits, long[] maskBits,
                                  short[] cond, short[] cap, byte[] emis, byte[] albedo) {
        requireInited();
        if (count <= 0) {
            return;
        }
        uploadWordRuns(solidSsbo, dirtyCells, count, 5, wordIdx -> bitWord(solidBits, wordIdx));
        uploadWordRuns(maskSsbo, dirtyCells, count, 5, wordIdx -> bitWord(maskBits, wordIdx));
        uploadWordRuns(condSsbo, dirtyCells, count, 1, wordIdx -> shortWord(cond, wordIdx));
        uploadWordRuns(capSsbo, dirtyCells, count, 1, wordIdx -> shortWord(cap, wordIdx));
        uploadWordRuns(emisSsbo, dirtyCells, count, 2, wordIdx -> byteWord(emis, wordIdx));
        uploadWordRuns(albedoSsbo, dirtyCells, count, 2, wordIdx -> byteWord(albedo, wordIdx));
    }

    private void uploadWordRuns(int ssbo, int[] dirtyCells, int count, int shift, WordPacker packer) {
        MemorySegment scratch = uploadIntBuf;
        boolean bound = false;
        int runStart = -1;
        int runLength = 0;
        int prevWord = -1;
        int chunkLimit = Math.min(STATIC_UPLOAD_CHUNK_WORDS,
                (int) (uploadIntBuf.byteSize() / Integer.BYTES));
        for (int k = 0; k < count; k++) {
            int wordIdx = dirtyCells[k] >>> shift;
            if (wordIdx == prevWord) {
                continue;
            }
            if (runStart >= 0 && (wordIdx != prevWord + 1 || runLength >= chunkLimit)) {
                if (!OpenGL.DSA && !bound) {
                    glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
                    bound = true;
                }
                uploadWordChunk(ssbo, runStart, scratch, runLength);
                runStart = -1;
                runLength = 0;
            }
            if (runStart < 0) {
                runStart = wordIdx;
            }
            scratch.setAtIndex(ValueLayout.JAVA_INT, runLength++, packer.pack(wordIdx));
            prevWord = wordIdx;
        }
        if (runLength > 0) {
            if (!OpenGL.DSA && !bound) {
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
                bound = true;
            }
            uploadWordChunk(ssbo, runStart, scratch, runLength);
        }
        if (bound) {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        }
    }

    private void uploadWordChunk(int ssbo, int startWord, MemorySegment data, int wordCount) {
        long offset = (long) startWord * 4L;
        long size = (long) wordCount * 4L;
        if (OpenGL.DSA) {
            nglNamedBufferSubData(ssbo, offset, size, data.address());
        } else {
            nglBufferSubData(GL_SHADER_STORAGE_BUFFER, offset, size, data.address());
        }
    }

    public void downloadCurrent(float[] temps, float[] vx, float[] vy) {
        requireInited();
        checkLen(temps, n, "temps");
        checkLen(vx, n, "vx");
        checkLen(vy, n, "vy");
        getFloat(tInSsbo, temps);
        getFloat(vxInSsbo, vx);
        getFloat(vyInSsbo, vy);
    }

    public void downloadDensity(float[] density) {
        requireInited();
        checkLen(density, n, "density");
        getFloat(densitySsbo, density);
    }

    public void downloadDivergence(float[] divergence) {
        requireInited();
        checkLen(divergence, n, "divergence");
        getFloat(divSsbo, divergence);
    }

    private void fillFloat(int ssbo, float value) {
        int capacity = (int) (uploadFloatBuf.byteSize() / Float.BYTES);
        for (int offset = 0; offset < n; offset += capacity) {
            int len = Math.min(capacity, n - offset);
            for (int i = 0; i < len; i++) {
                uploadFloatBuf.setAtIndex(ValueLayout.JAVA_FLOAT, i, value);
            }
            subFloatAt(ssbo, (long) offset * Float.BYTES,
                    uploadFloatBuf.asSlice(0, (long) len * Float.BYTES));
        }
    }

    private void subFloat(int ssbo, float[] rowMajor) {
        int capacity = (int) (uploadFloatBuf.byteSize() / Float.BYTES);
        for (int offset = 0; offset < rowMajor.length; offset += capacity) {
            int len = Math.min(capacity, rowMajor.length - offset);
            MemorySegment.copy(rowMajor, offset, uploadFloatBuf, ValueLayout.JAVA_FLOAT, 0, len);
            subFloatAt(ssbo, (long) offset * Float.BYTES,
                    uploadFloatBuf.asSlice(0, (long) len * Float.BYTES));
        }
    }

    private static void subFloatAt(int ssbo, long offset, MemorySegment data) {
        long size = data.byteSize();
        long address = data.address();
        if (OpenGL.DSA) {
            nglNamedBufferSubData(ssbo, offset, size, address);
        } else {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
            nglBufferSubData(GL_SHADER_STORAGE_BUFFER, offset, size, address);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        }
    }

    private static void checkBitsLen(long[] bits, int bitCount, String name) {
        if (bits == null || bits.length != (bitCount + 63) >>> 6) {
            throw new IllegalArgumentException(name + " must have length ceil(W*H/64)");
        }
    }

    private void subBits(int ssbo, long[] bits, int bitCount) {
        int words = (bitCount + 31) >>> 5;
        int capacity = (int) (uploadIntBuf.byteSize() / Integer.BYTES);
        for (int start = 0; start < words; start += capacity) {
            int len = Math.min(capacity, words - start);
            for (int i = 0; i < len; i++) {
                uploadIntBuf.setAtIndex(ValueLayout.JAVA_INT, i, bitWord(bits, start + i));
            }
            ssboSubData(ssbo, (long) start * Integer.BYTES,
                    uploadIntBuf.asSlice(0, (long) len * Integer.BYTES));
        }
    }

    private void subShorts(int ssbo, short[] rowMajor) {
        int words = (rowMajor.length + 1) >>> 1;
        int capacity = (int) (uploadIntBuf.byteSize() / Integer.BYTES);
        for (int start = 0; start < words; start += capacity) {
            int len = Math.min(capacity, words - start);
            for (int i = 0; i < len; i++) {
                uploadIntBuf.setAtIndex(ValueLayout.JAVA_INT, i, shortWord(rowMajor, start + i));
            }
            ssboSubData(ssbo, (long) start * Integer.BYTES,
                    uploadIntBuf.asSlice(0, (long) len * Integer.BYTES));
        }
    }

    private void ssboSubData(int ssbo, long offset, MemorySegment ptr) {
        long size = ptr.byteSize();
        long address = ptr.address();
        if (OpenGL.DSA) {
            nglNamedBufferSubData(ssbo, offset, size, address);
        } else {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo);
            nglBufferSubData(GL_SHADER_STORAGE_BUFFER, offset, size, address);
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        }
    }

    private void subBytes(int ssbo, byte[] rowMajor) {
        long packedBytes = ((long) rowMajor.length + 3L) & ~3L;
        long capacityBytes = uploadIntBuf.byteSize();
        for (long offset = 0; offset < packedBytes; offset += capacityBytes) {
            int chunkBytes = (int) Math.min(capacityBytes, packedBytes - offset);
            long chunkEnd = offset + chunkBytes;
            int copyBytes = (int) Math.max(0L, Math.min((long) chunkBytes, (long) rowMajor.length - offset));
            if (copyBytes > 0) {
                MemorySegment.copy(rowMajor, (int) offset, uploadIntBuf, ValueLayout.JAVA_BYTE, 0, copyBytes);
            }
            for (long i = Math.max(offset, (long) rowMajor.length); i < chunkEnd; i++) {
                uploadIntBuf.set(ValueLayout.JAVA_BYTE, (int) (i - offset), (byte) 0);
            }
            ssboSubData(ssbo, offset, uploadIntBuf.asSlice(0, chunkBytes));
        }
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
            if (OpenGL.DSA) {
                glNamedBufferData(slot.pbo, bytes, GL_STREAM_READ);
            } else {
                glBindBuffer(GL_PIXEL_PACK_BUFFER, slot.pbo);
                glBufferData(GL_PIXEL_PACK_BUFFER, bytes, GL_STREAM_READ);
                glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            }
            slot.capacityBytes = bytes;
        }
        if (!OpenGL.DSA) {
            glBindBuffer(GL_COPY_READ_BUFFER, ssbo);
            glBindBuffer(GL_COPY_WRITE_BUFFER, slot.pbo);
        }
        if (spanCopy) {
            copyBufferRange(ssbo, slot.pbo, (long) y0 * rowBytes, 0, bytes);
        } else {
            for (int r = 0; r < rh; r++) {
                long srcOff = (long) (y0 + r) * rowBytes + (long) x0 * 4L;
                long dstOff = (long) r * pboRow;
                copyBufferRange(ssbo, slot.pbo, srcOff, dstOff, pboRow);
            }
        }
        if (!OpenGL.DSA) {
            glBindBuffer(GL_COPY_READ_BUFFER, 0);
            glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        }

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

    private static void copyBufferRange(int src, int dst, long srcOffset, long dstOffset, long size) {
        if (OpenGL.DSA) {
            glCopyNamedBufferSubData(src, dst, srcOffset, dstOffset, size);
        } else {
            glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, srcOffset, dstOffset, size);
        }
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
            if (!OpenGL.DSA) {
                glBindBuffer(GL_PIXEL_PACK_BUFFER, slot.pbo);
            }
            ByteBuffer mapped = null;
            try {
                mapped = OpenGL.DSA
                        ? glMapNamedBufferRange(slot.pbo, 0, slot.bytes, GL_MAP_READ_BIT)
                        : glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, slot.bytes, GL_MAP_READ_BIT, null);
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
                    // Харвест температурного зеркала: горячие клетки видимой области
                    // помечают свои чанки активными, как CPU в thermal-стадии по порогу
                    // SLEEP_TEMP_THRESHOLD. Без этого GPU-множество активных чанков —
                    // только внешние метки (сущности/правки), и поднимающийся плюм вне
                    // halo не попадает под проекцию давления: адвекция разрывает его
                    // на отсоединённые пятна.
                    if (slot.dst == temps && slot.dstStride == WORLD_WIDTH && WORLD_WIDTH > 0) {
                        int originX = slot.dstOffset % slot.dstStride;
                        int originY = slot.dstOffset / slot.dstStride;
                        markHotViewportChunks(slot.dst, slot.dstOffset, slot.dstStride,
                                originX, originY, slot.rw, slot.rh,
                                SLEEP_TEMP_THRESHOLD, chunkShift, TemperatureMap::markChunkActive);
                    }
                }
            } catch (RuntimeException e) {
                // Counted like other harvest failures so callers reissue instead of
                // polling a snapshot that no longer exists.
                failedReadbacks++;
                slot.capacityBytes = 0;
            } finally {
                if (mapped != null) {
                    if (OpenGL.DSA) {
                        glUnmapNamedBuffer(slot.pbo);
                    } else {
                        glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
                    }
                }
                if (!OpenGL.DSA) {
                    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
                }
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

    public int pendingReadbacks() {
        return readbackPending;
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

    private void dispatchThermalK(Shader k, float dt, ThermalConsts c, float coolingSlope, int[] region) {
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
        k.setUniformBool(Uniforms.ThermalBuoyancyShader.u_useCooling, c.useCooling());
        k.setUniformBool(Uniforms.ThermalBuoyancyShader.u_useAtmos, c.useAtmos());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_atmosRate, c.atmosRate());
        k.setUniformBool(Uniforms.ThermalBuoyancyShader.u_useRad, c.useRad());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_radRate, c.radRate());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_radTRef4, c.radTRef4());
        k.setUniformBool(Uniforms.ThermalBuoyancyShader.u_useSolar, c.useSolar());
        k.setUniformFloat(Uniforms.ThermalBuoyancyShader.u_solarFlux, c.solarFlux());
        k.setUniformBool(Uniforms.ThermalBuoyancyShader.u_noVelDiffusion, c.noVelDiffusion());
        k.setUniformInt(Uniforms.ThermalBuoyancyShader.u_worldWidth, w);
        k.setUniformInt(Uniforms.ThermalBuoyancyShader.u_worldHeight, h);
        k.setUniformInt(Uniforms.ThermalBuoyancyShader.u_regionX, region[0]);
        k.setUniformInt(Uniforms.ThermalBuoyancyShader.u_regionY, region[1]);
        k.setUniformInt(Uniforms.ThermalBuoyancyShader.u_regionWidth, region[2]);
        k.setUniformInt(Uniforms.ThermalBuoyancyShader.u_regionHeight, region[3]);
        dispatchKernel(region[2], region[3]);
    }

    public void dispatchHazeEma(Shader k, float alpha, float clampVar, float holdSigma, int holdTicks) {
        requireInited();
        HazeCellRegion region = currentHazeCellRegion();
        if (region.isEmpty()) {
            return;
        }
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
        k.setUniformInt(Uniforms.HazeEmaShader.u_regionX, region.x());
        k.setUniformInt(Uniforms.HazeEmaShader.u_regionY, region.y());
        k.setUniformInt(Uniforms.HazeEmaShader.u_regionWidth, region.width());
        k.setUniformInt(Uniforms.HazeEmaShader.u_regionHeight, region.height());
        dispatchKernel(region.width(), region.height());
    }

    public void dispatchHazeMedium(Shader k, float deltaHold, int ageMax, int tickPhase,
                                   float prevOffset, float prevScale) {
        requireInited();
        HazePairRegion region = currentHazePairRegion();
        if (region.isEmpty()) {
            return;
        }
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
        k.setUniformInt(Uniforms.HazeMediumShader.u_regionPairX, region.pairX());
        k.setUniformInt(Uniforms.HazeMediumShader.u_regionPairs, region.pairs());
        k.setUniformInt(Uniforms.HazeMediumShader.u_regionY, region.y());
        k.setUniformInt(Uniforms.HazeMediumShader.u_regionHeight, region.height());
        dispatchKernel(region.pairs(), region.height());
    }

    public void dispatchPrePressureK(Shader k, PressureConsts c, int[] region) {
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
        k.setUniformInt(Uniforms.PrePressureShader.u_regionX, region[0]);
        k.setUniformInt(Uniforms.PrePressureShader.u_regionY, region[1]);
        k.setUniformInt(Uniforms.PrePressureShader.u_regionWidth, region[2]);
        k.setUniformInt(Uniforms.PrePressureShader.u_regionHeight, region[3]);
        dispatchKernel(region[2], region[3]);
    }

    public void dispatchGradientK(Shader k, float gradP, int[] region) {
        requireInited();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PressureGradientShader.Mask, maskSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PressureGradientShader.Vx, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PressureGradientShader.Vy, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.PressureGradientShader.P, densitySsbo);
        k.use();
        k.setUniformFloat(Uniforms.PressureGradientShader.u_gradP, gradP);
        k.setUniformInt(Uniforms.PressureGradientShader.u_worldWidth, w);
        k.setUniformInt(Uniforms.PressureGradientShader.u_worldHeight, h);
        k.setUniformInt(Uniforms.PressureGradientShader.u_regionX, region[0]);
        k.setUniformInt(Uniforms.PressureGradientShader.u_regionY, region[1]);
        k.setUniformInt(Uniforms.PressureGradientShader.u_regionWidth, region[2]);
        k.setUniformInt(Uniforms.PressureGradientShader.u_regionHeight, region[3]);
        dispatchKernel(region[2], region[3]);
    }

    public void dispatchAdvectionK(Shader k, float dt, int[] region) {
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
        k.setUniformInt(Uniforms.AdvectionShader.u_regionX, region[0]);
        k.setUniformInt(Uniforms.AdvectionShader.u_regionY, region[1]);
        k.setUniformInt(Uniforms.AdvectionShader.u_regionWidth, region[2]);
        k.setUniformInt(Uniforms.AdvectionShader.u_regionHeight, region[3]);
        dispatchKernel(region[2], region[3]);
    }

    /**
     * Identity-copy in-&gt;out по дополнению региона: ping-pong проходы (thermal,
     * advection) диспатчатся только по региону, вне его out-буферы обязаны
     * получить входные значения (семантика неактивных чанков в CPU — заморозка).
     */
    private void copyOutsideRegion(int[] region) {
        int rectCount = fillComplementRects(complementScratch, region, w, h);
        if (rectCount == 0) {
            return;
        }
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.CopyBuffersShader.TIn, tInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.CopyBuffersShader.TOut, tOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.CopyBuffersShader.VxIn, vxInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.CopyBuffersShader.VxOut, vxOutSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.CopyBuffersShader.VyIn, vyInSsbo);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.CopyBuffersShader.VyOut, vyOutSsbo);
        copyBuffers.use();
        copyBuffers.setUniformInt(Uniforms.CopyBuffersShader.u_worldWidth, w);
        copyBuffers.setUniformInt(Uniforms.CopyBuffersShader.u_worldHeight, h);
        for (int i = 0; i < rectCount; i++) {
            long packed = complementScratch[i];
            int rectW = (int) (packed >>> 32) & 0xFFFF;
            int rectH = (int) (packed >>> 48) & 0xFFFF;
            copyBuffers.setUniformInt(Uniforms.CopyBuffersShader.u_copyX, (int) packed & 0xFFFF);
            copyBuffers.setUniformInt(Uniforms.CopyBuffersShader.u_copyY, (int) (packed >>> 16) & 0xFFFF);
            copyBuffers.setUniformInt(Uniforms.CopyBuffersShader.u_copyWidth, rectW);
            copyBuffers.setUniformInt(Uniforms.CopyBuffersShader.u_copyHeight, rectH);
            dispatchKernel(rectW, rectH);
        }
    }

    /** Прямоугольник {x,y,w,h} в одном long: четыре uint16 (мировые координаты ≤30000 по лимиту мира, влезают в short). */
    static long packRect(int x, int y, int w, int h) {
        return (x & 0xFFFFL) | ((y & 0xFFFFL) << 16) | ((w & 0xFFFFL) << 32) | ((h & 0xFFFFL) << 48);
    }

    /**
     * Прямоугольники дополнения региона в мире (верхняя/нижняя полосы на всю ширину
     * + левый/правый между ними), упакованные в {@code out} через {@link #packRect};
     * {@code out.length} должен быть ≥4. Координаты обязаны влезать в uint16 —
     * вызывающий следит, чтобы мир больше 65535 по оси был полным регионом (дополнение пусто).
     *
     * @return число прямоугольников
     */
    static int fillComplementRects(long[] out, int[] region, int worldW, int worldH) {
        int x = region[0], y = region[1], rw = region[2], rh = region[3];
        int n = 0;
        if (y > 0) {
            out[n++] = packRect(0, 0, worldW, y);
        }
        if (y + rh < worldH) {
            out[n++] = packRect(0, y + rh, worldW, worldH - (y + rh));
        }
        if (x > 0) {
            out[n++] = packRect(0, y, x, rh);
        }
        if (x + rw < worldW) {
            out[n++] = packRect(x + rw, y, worldW - (x + rw), rh);
        }
        return n;
    }

    void dispatchKernel(int width, int height) {
        glDispatchCompute(groupsX(width), groupsY(height), 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
    }

    // region Haze dispatch window

    /**
     * Прямоугольник клеток, который реально читает heatHaze-шейдер.
     * Мир замкнут по X (как в рендере) и ограничен по Y.
     */
    record HazeCellRegion(int x, int y, int width, int height) {
        static final HazeCellRegion EMPTY = new HazeCellRegion(0, 0, 0, 0);

        boolean isEmpty() {
            return width <= 0 || height <= 0;
        }
    }

    /**
     * Окно пар клеток для hazeMedium. pairsX-координата циклическая,
     * {@code pairs} не превышает общее число пар, поэтому каждая пара пишется один раз.
     */
    record HazePairRegion(int pairX, int y, int pairs, int height) {
        static final HazePairRegion EMPTY = new HazePairRegion(0, 0, 0, 0);

        boolean isEmpty() {
            return pairs <= 0 || height <= 0;
        }
    }

    static HazeCellRegion resolveHazeCellRegion(int regionX, int regionY, int regionWidth, int regionHeight,
                                                int worldWidth, int worldHeight) {
        if (worldWidth <= 0 || worldHeight <= 0 || regionWidth <= 0 || regionHeight <= 0) {
            return HazeCellRegion.EMPTY;
        }
        int y0 = Math.max(regionY, 0);
        long yEnd = Math.min((long) regionY + regionHeight, worldHeight);
        if (y0 >= yEnd) {
            return HazeCellRegion.EMPTY;
        }
        int x;
        int width;
        if (regionWidth >= worldWidth) {
            x = 0;
            width = worldWidth;
        } else {
            x = Math.floorMod(regionX, worldWidth);
            width = regionWidth;
        }
        return new HazeCellRegion(x, y0, width, (int) (yEnd - y0));
    }

    static HazePairRegion resolveHazePairRegion(int regionX, int regionY, int regionWidth, int regionHeight,
                                                int worldWidth, int worldHeight) {
        HazeCellRegion cells = resolveHazeCellRegion(regionX, regionY, regionWidth, regionHeight,
                worldWidth, worldHeight);
        if (cells.isEmpty()) {
            return HazePairRegion.EMPTY;
        }
        int pairsX = (worldWidth + 1) / 2;
        if (cells.width() >= worldWidth) {
            return new HazePairRegion(0, cells.y(), pairsX, cells.height());
        }
        int startPair = cells.x() >> 1;
        int endCell = cells.x() + cells.width() - 1;
        if (endCell >= worldWidth) {
            endCell -= worldWidth;
        }
        int endPair = endCell >> 1;
        int pairs = Math.floorMod(endPair - startPair, pairsX) + 1;
        return new HazePairRegion(startPair, cells.y(), pairs, cells.height());
    }

    /**
     * Задаёт область мира (в клетках), которую рендер heatHaze будет читать в этом кадре.
     * Пустая ширина/высота отключает диспатч. До первого вызова диспатчится весь мир.
     */
    public void setHazeRegion(int originX, int originY, int width, int height) {
        synchronized (hazeRegionLock) {
            hazeRegionX = originX;
            hazeRegionY = originY;
            hazeRegionWidth = width;
            hazeRegionHeight = height;
            hazeRegionSet = true;
        }
    }

    private HazeCellRegion currentHazeCellRegion() {
        int rx, ry, rw, rh;
        synchronized (hazeRegionLock) {
            if (hazeRegionSet) {
                rx = hazeRegionX;
                ry = hazeRegionY;
                rw = hazeRegionWidth;
                rh = hazeRegionHeight;
            } else {
                rx = 0;
                ry = 0;
                rw = w;
                rh = h;
            }
        }
        return resolveHazeCellRegion(rx, ry, rw, rh, w, h);
    }

    private HazePairRegion currentHazePairRegion() {
        int rx, ry, rw, rh;
        synchronized (hazeRegionLock) {
            if (hazeRegionSet) {
                rx = hazeRegionX;
                ry = hazeRegionY;
                rw = hazeRegionWidth;
                rh = hazeRegionHeight;
            } else {
                rx = 0;
                ry = 0;
                rw = w;
                rh = h;
            }
        }
        return resolveHazePairRegion(rx, ry, rw, rh, w, h);
    }

    // endregion

    public int width() {
        return w;
    }

    public int height() {
        return h;
    }

    // region GPU-тик и обмен с CPU-зеркалом

    /**
     * Сбрасывает GPU-состояние при пересоздании мира. Вызывается из
     * {@link TemperatureMap#init()} до повторной инициализации/переиспользования хоста.
     */
    public void resetForNewWorld() {
        tempDirtyCount = 0;
        staticDirtyCount = 0;
        clearSurfaceDirty();
        densityStale = false;
        staticDirty = true;
        viewportSyncTick = -1;
        viewportSyncFailures = 0;
        synchronized (hazeRegionLock) {
            hazeRegionSet = false;
        }
        try {
            invalidate();
            // Pending readback slots still reference the previous temps array;
            // cancel them on the render thread instead of harvesting into it.
            Runnable cancel = () -> {
                try {
                    if (TemperatureMap.gpuHost() == this && isInited()) {
                        cancelReadbacks();
                    }
                } catch (Exception e) {
                    log.error("", e);
                }
            };
            if (renderThread == null || renderThread.isRenderThread()) {
                cancel.run();
            } else if (!renderThread.schedule(cancel)) {
                cancel.run();
            }
        } catch (Exception e) {
            log.error("", e);
        }
    }

    void clearDirtyCounts() {
        tempDirtyCount = 0;
        staticDirtyCount = 0;
        clearSurfaceDirty();
    }

    private void clearSurfaceDirty() {
        synchronized (surfaceDirtyLock) {
            surfaceDirtyCount = 0;
        }
    }

    void queueTempCell(int x, int y) {
        if (WORLD_WIDTH <= 0 || WORLD_HEIGHT <= 0 || temps == null) {
            return;
        }
        if (!world.inBounds(x, y)) {
            return;
        }
        queueTempRun(pos2index(x, y), 1);
    }

    /** Ставит в очередь грязный отрезок индексами {@code [startIdx, startIdx+length)}. */
    void queueTempRun(int startIdx, int length) {
        float[] t = temps;
        if (length <= 0 || startIdx < 0 || t == null || (long) startIdx + length > t.length) {
            return;
        }
        if (tempDirtyCount >= tempDirtyRuns.length) {
            tempDirtyRuns = Arrays.copyOf(tempDirtyRuns, tempDirtyRuns.length * 2);
        }
        tempDirtyRuns[tempDirtyCount++] = packTempRun(startIdx, length);
    }

    static long packTempRun(int startIdx, int length) {
        return ((long) startIdx << 32) | (length & 0xFFFF_FFFFL);
    }

    /**
     * Сортирует отрезки и сливает перекрывающиеся и стыкующиеся на месте.
     *
     * @return число слитых отрезков в {@code runs[0..returnValue)}
     */
    static int mergeTempRuns(long[] runs, int count) {
        if (count <= 0) {
            return 0;
        }
        Arrays.sort(runs, 0, count);
        int write = 0;
        long mergedStart = runs[0] >>> 32;
        long mergedEnd = mergedStart + (runs[0] & 0xFFFF_FFFFL);
        for (int i = 1; i < count; i++) {
            long start = runs[i] >>> 32;
            long end = start + (runs[i] & 0xFFFF_FFFFL);
            if (start <= mergedEnd) {
                mergedEnd = Math.max(mergedEnd, end);
            } else {
                runs[write++] = packTempRun((int) mergedStart, (int) (mergedEnd - mergedStart));
                mergedStart = start;
                mergedEnd = end;
            }
        }
        runs[write++] = packTempRun((int) mergedStart, (int) (mergedEnd - mergedStart));
        return write;
    }

    void queueSurfaceColumn(int x) {
        if (w <= 0 || x < 0 || x >= w) {
            return;
        }
        synchronized (surfaceDirtyLock) {
            if (surfaceDirtyCount >= surfaceDirtyIdx.length) {
                surfaceDirtyIdx = Arrays.copyOf(surfaceDirtyIdx, surfaceDirtyIdx.length * 2);
            }
            surfaceDirtyIdx[surfaceDirtyCount++] = x;
        }
    }

    private boolean hasSurfaceDirty() {
        synchronized (surfaceDirtyLock) {
            return surfaceDirtyCount > 0;
        }
    }

    private void flushSurfaceColumns() {
        int count;
        int[] columns;
        synchronized (surfaceDirtyLock) {
            count = surfaceDirtyCount;
            surfaceDirtyCount = 0;
            if (count <= 0) {
                return;
            }
            columns = Arrays.copyOf(surfaceDirtyIdx, count);
        }
        short[] surfaceY = world != null ? world.surfaces : null;
        if (surfaceY == null || surfaceY.length != w) {
            return;
        }
        Arrays.sort(columns);
        int uniq = 0;
        for (int k = 0; k < count; k++) {
            int col = columns[k];
            if (col < 0 || col >= w) {
                continue;
            }
            if (uniq == 0 || columns[uniq - 1] != col) {
                columns[uniq++] = col;
            }
        }
        if (uniq == 0) {
            return;
        }
        uploadWordRuns(surfacesYSsbo, columns, uniq, 1, wordIdx -> shortWord(surfaceY, wordIdx));
    }

    void queueStaticCell(int x, int y) {
        if (WORLD_WIDTH <= 0 || WORLD_HEIGHT <= 0) {
            return;
        }
        if (!world.inBounds(x, y)) {
            return;
        }
        int idx = pos2index(x, y);
        if (staticDirtyCount >= staticDirtyIdx.length) {
            staticDirtyIdx = Arrays.copyOf(staticDirtyIdx, staticDirtyIdx.length * 2);
        }
        staticDirtyIdx[staticDirtyCount++] = idx;
    }

    void flushStaticCells() {
        int count = staticDirtyCount;
        staticDirtyCount = 0;
        if (count <= 0) {
            return;
        }
        int cells = WORLD_WIDTH * WORLD_HEIGHT;
        int[] idx = staticDirtyIdx;
        Arrays.sort(idx, 0, count);
        int uniq = 0;
        for (int k = 0; k < count; k++) {
            int cell = idx[k];
            if (cell < 0 || cell >= cells) {
                continue;
            }
            if (uniq == 0 || idx[uniq - 1] != cell) {
                idx[uniq++] = cell;
            }
        }
        if (uniq == 0) {
            return;
        }
        uploadStaticCells(idx, uniq, blockSolid, boundaryMask,
                condRawProp, capProp, emisProp, albedoProp);
    }

    void flushTempDirty() {
        if (!isInited()) {
            clearDirtyCounts();
            return;
        }
        int count = tempDirtyCount;
        if (count == 0) {
            return;
        }
        tempDirtyCount = 0;
        float[] t = temps;
        if (t == null) {
            return;
        }
        long[] runs = tempDirtyRuns;
        int merged = mergeTempRuns(runs, count);

        long dirtyCells = 0;
        for (int i = 0; i < merged; i++) {
            dirtyCells += runs[i] & 0xFFFF_FFFFL;
        }
        if (dirtyCells > t.length / 2) {
            uploadTemps(t);
            return;
        }
        int capacity = (int) (uploadFloatBuf.byteSize() / Float.BYTES);
        for (int i = 0; i < merged; i++) {
            long run = runs[i];
            int startIdx = (int) (run >>> 32);
            int len = (int) run;
            for (int done = 0; done < len; done += capacity) {
                int chunk = Math.min(capacity, len - done);
                MemorySegment.copy(t, startIdx + done, uploadFloatBuf, ValueLayout.JAVA_FLOAT, 0, chunk);
                subFloatAt(tInSsbo, (long) (startIdx + done) * Float.BYTES,
                        uploadFloatBuf.asSlice(0, (long) chunk * Float.BYTES));
            }
        }
    }

    private void uploadStaticData() {
        uploadStatic(blockSolid, boundaryMask, condRawProp, capProp, world.surfaces);
        uploadStaticOptics(emisProp, albedoProp);
        uploadSunFactors(sunFactorW);
    }

    /**
     * Проверяет, что readback'и, поставленные на прошлом тике, завершились, и
     * забирает их до того, как тик начнёт читать/писать CPU-зеркало.
     */
    boolean pollReadbacksBeforeTick() {
        if (!isInited()) {
            return true;
        }
        long prof = ScopeProfiler.begin();
        boolean readbacksReady;
        try {
            readbacksReady = pollReadbacks(READBACK_TICK_WAIT_NS);
        } finally {
            ScopeProfiler.end("cpu.pollReadbacks", prof);
        }
        return readbacksReady;
    }

    boolean tick(long gpuTickStartNs, int tickPhase) {
        if (!isInited()) {
            return false;
        }
        long profTick = ScopeProfiler.begin();
        try {
            GpuTimer.prepare();
            GpuTimer.poll();

            long prof;
            if (staticDirty) {
                clearSurfaceDirty();
                prof = ScopeProfiler.begin();
                try {
                    uploadStaticData();
                } finally {
                    ScopeProfiler.end("cpu.uploadStatic", prof);
                }
                staticDirty = false;
                staticDirtyCount = 0;
            } else {
                if (staticDirtyCount > 0) {
                    prof = ScopeProfiler.begin();
                    try {
                        flushStaticCells();
                    } finally {
                        ScopeProfiler.end("cpu.flushStaticCells", prof);
                    }
                }
                if (hasSurfaceDirty()) {
                    prof = ScopeProfiler.begin();
                    try {
                        flushSurfaceColumns();
                    } finally {
                        ScopeProfiler.end("cpu.flushSurfaceColumns", prof);
                    }
                }
            }
            if (!isResident()) {
                prof = ScopeProfiler.begin();
                try {
                    uploadDynamic(temps, vx, vy, density, divergence);
                } finally {
                    ScopeProfiler.end("cpu.uploadDynamic", prof);
                }
            }
            prof = ScopeProfiler.begin();
            try {
                recomputeSunFactors();
            } finally {
                ScopeProfiler.end("cpu.sunFactors", prof);
            }

            if (HAZE_MODE == HAZE_MODE_MEDIUM) {
                long profHaze = ScopeProfiler.begin();
                try {
                    GpuTimer.begin("gpu.hazeMedium");
                    dispatchHazeMedium(hazeMedium, HAZE_DELTA_HOLD, HAZE_AGE_MAX, tickPhase, HAZE_PREV_OFFSET, HAZE_PREV_SCALE);
                } finally {
                    GpuTimer.end();
                    ScopeProfiler.end("cpu.hazeMedium", profHaze);
                }
            }

            int[] activeRegion = computeActiveRegion();

            long profThermal = ScopeProfiler.begin();
            try {
                GpuTimer.begin("gpu.thermal");
                dispatchThermalK(thermalBuoyancy, DT,
                        new ThermalConsts(BUOYANCY_K, USE_GRAVITY ? GRAVITY_STRENGTH : 0f,
                                DAMPING, DISABLE_VELOCITY_DIFFUSION ? 0f : VELOCITY_DIFFUSION,
                                VELOCITY_CUTOFF, COND_SKY, COND_GROUND, 0f, SPACE_TEMP,
                                CONDUCTIVITY_SCALE, CAPACITY_SCALE,
                                USE_COOLING,
                                USE_ATMOSPHERIC_COOLING,
                                ATMOSPHERIC_COOLING_RATE / (WORLD_HEIGHT / 1000.0f),
                                USE_RADIATIVE_COOLING,
                                RADIATIVE_COOLING_RATE,
                                RADIATIVE_T_REF * RADIATIVE_T_REF * RADIATIVE_T_REF * RADIATIVE_T_REF,
                                USE_SOLAR_HEATING,
                                SOLAR_FLUX,
                                DISABLE_VELOCITY_DIFFUSION),
                        COOLING_SLOPE, activeRegion);
                // Синхронизирует оба ping-pong буфера вне региона сразу для thermal и advection.
                copyOutsideRegion(activeRegion);
            } finally {
                GpuTimer.end();
                ScopeProfiler.end("cpu.thermal", profThermal);
            }

            swap();

            runGpuPressureAndAdvection(activeRegion, activeRegionIterations);

            swap();

            if (HAZE_MODE == HAZE_MODE_HIGH) {
                long profHaze = ScopeProfiler.begin();
                try {
                    GpuTimer.begin("gpu.hazeEma");
                    dispatchHazeEma(hazeEma, (float) (1.0 - Math.exp(-DT / HAZE_TAU_SECONDS)), HAZE_VAR_CLAMP, HAZE_HOLD_SIGMA, HAZE_HOLD_TICKS);
                } finally {
                    GpuTimer.end();
                    ScopeProfiler.end("cpu.hazeEma", profHaze);
                }
            }

            if (GPU_FULL_READBACK) {
                long profReadback = ScopeProfiler.begin();
                try {
                    ensureCpuMirrorBuffers();
                    downloadCurrent(temps, vx, vy);
                    cancelReadbacks();
                    viewportSyncTick = -1;
                    densityStale = true;
                    tempDirtyCount = 0;
                    // Full-readback не идёт через viewport-слоты: горячие чанки помечаем
                    // из всего зеркала, иначе SOR-регион в этом режиме остаётся по
                    // внешнему множеству и поднимающийся плюм вне bbox+halo не
                    // проецируется (прямоугольная граница на рендерах).
                    if (temps != null && WORLD_WIDTH > 0 && WORLD_HEIGHT > 0) {
                        markHotViewportChunks(temps, 0, WORLD_WIDTH, 0, 0, w, h,
                                SLEEP_TEMP_THRESHOLD, chunkShift, TemperatureMap::markChunkActive);
                    }
                } finally {
                    ScopeProfiler.end("cpu.fullReadback", profReadback);
                }
                long profPublish = ScopeProfiler.begin();
                try {
                    TemperatureMap.publishTempSnapshot();
                } finally {
                    ScopeProfiler.end("cpu.publishSnapshot", profPublish);
                }
            }
            TemperatureMap.blendAvgFrameTime(gpuTickStartNs);
            return true;
        } catch (Exception e) {
            log.error("", e);
            // Часть диспатчей могла уже выполниться и поменять tIn/tOut/vxIn/vyIn местами.
            // Перезаливать CPU-зеркало целиком безопасно, только если зеркало свежее
            // (GPU_FULL_READBACK: каждый успешный тик скачивает temps/vx/vy в CPU).
            // В обычном игровом режиме зеркало частичное (лишь viewport-регион temps),
            // и такая перезаливка откатила бы здоровое GPU-состояние к устаревшему CPU.
            if (GPU_FULL_READBACK) {
                invalidate();
            }
            return false;
        } finally {
            ScopeProfiler.end("cpu.gpuTick", profTick);
        }
    }

    /**
     * Единый регион диспатча на тик в {@link #regionScratch} (переиспользуемый буфер,
     * без аллокаций): bbox активных чанков + halo, объединённый с прямоугольником
     * видимой области (как в CPU, где все стадии идут только по активным чанкам).
     * Нет активных чанков — весь мир. Вне региона всё заморожено:
     * density/divergence не затухают, ping-pong буферы получают identity-copy —
     * как неактивные чанки в CPU. Число итераций SOR — в {@link #activeRegionIterations}.
     */
    private int[] computeActiveRegion() {
        boolean hasActive = fillActiveChunkBounds();
        int activeDiameter = !hasActive ? 64
                : Math.max((chunkBoundsScratch[2] - chunkBoundsScratch[0] + 1) << chunkShift,
                           (chunkBoundsScratch[3] - chunkBoundsScratch[1] + 1) << chunkShift);
        int iterations = TemperatureMap.adaptiveIterations(Math.max(activeDiameter, 64));
        activeRegionIterations = iterations;
        int[] region = regionScratch;
        if (w > 0xFFFF || h > 0xFFFF) {
            // Упаковка дополнения в uint16 не влезает — недостижимо на аллоцируемых
            // мирах (лимит 30000), но на всякий случай: полный регион, дополнение пусто.
            region[0] = region[1] = 0;
            region[2] = w;
            region[3] = h;
            return region;
        }
        // halo >= 4 чанков (или 2 клеток на итерацию SOR) накрывает распространение
        // за решаемые итерации и миграционный фронт при движении камеры/плюма.
        int halo = Math.max((1 << chunkShift) * 4, iterations * 2);
        if (!hasActive) {
            region[0] = region[1] = 0;
            region[2] = w;
            region[3] = h;
        } else {
            resolveSorRegionInto(region, chunkBoundsScratch[0] << chunkShift, chunkBoundsScratch[1] << chunkShift,
                    (chunkBoundsScratch[2] + 1) << chunkShift, (chunkBoundsScratch[3] + 1) << chunkShift,
                    halo, w, h);
        }
        if (viewportSyncTick >= 0 && viewportSyncW > 0 && viewportSyncH > 0) {
            unionSorRegionInto(region, viewportSyncX, viewportSyncY,
                    viewportSyncW, viewportSyncH, w, h);
        }
        return region;
    }

    int lastSorIterations() {
        return activeRegionIterations;
    }

    float lastSorOmegaFirst() {
        return FIRST_SOR_OMEGA;
    }

    float lastSorOmegaRest() {
        return SOR_OMEGA;
    }

    boolean lastSorCovers(int x, int y) {
        int[] region = regionScratch;
        return x >= region[0] && x < region[0] + region[2]
                && y >= region[1] && y < region[1] + region[3];
    }

    private void runGpuPressureAndAdvection(int[] region, int iterations) {
        PressureConsts pc = PressureConsts.current();
        long prof = ScopeProfiler.begin();
        try {
            GpuTimer.begin("gpu.prePressure");
            dispatchPrePressureK(prePressure, pc, region);
        } finally {
            GpuTimer.end();
            ScopeProfiler.end("cpu.prePressure", prof);
        }
        prof = ScopeProfiler.begin();
        try {
            GpuTimer.begin("gpu.sor");
            Shader sor = this.sor;
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.SorShader.Mask, maskSsbo);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.SorShader.Density, densitySsbo);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.SorShader.Div, divSsbo);
            sor.use();
            sor.setUniformInt(Uniforms.SorShader.u_worldWidth, w);
            sor.setUniformInt(Uniforms.SorShader.u_worldHeight, h);
            sor.setUniformInt(Uniforms.SorShader.u_regionX, region[0]);
            sor.setUniformInt(Uniforms.SorShader.u_regionY, region[1]);
            sor.setUniformInt(Uniforms.SorShader.u_regionWidth, region[2]);
            sor.setUniformInt(Uniforms.SorShader.u_regionHeight, region[3]);
            for (int iter = 0; iter < iterations; iter++) {
                float omega = (iter == 0) ? FIRST_SOR_OMEGA : SOR_OMEGA;
                sor.setUniformFloat(Uniforms.SorShader.u_omega, omega);

                sor.setUniformInt(Uniforms.SorShader.u_offset, 0);
                dispatchKernel(region[2], region[3]);

                sor.setUniformInt(Uniforms.SorShader.u_offset, 1);
                dispatchKernel(region[2], region[3]);
            }
        } finally {
            GpuTimer.end();
            ScopeProfiler.end("cpu.sor", prof);
        }
        prof = ScopeProfiler.begin();
        try {
            GpuTimer.begin("gpu.pressureGradient");
            dispatchGradientK(pressureGradient, PRESSURE_GRAD, region);
        } finally {
            GpuTimer.end();
            ScopeProfiler.end("cpu.pressureGradient", prof);
        }
        prof = ScopeProfiler.begin();
        try {
            GpuTimer.begin("gpu.advection");
            dispatchAdvectionK(advection, DT, region);
        } finally {
            GpuTimer.end();
            ScopeProfiler.end("cpu.advection", prof);
        }
    }

    /** Границы активных чанков в {@link #chunkBoundsScratch}; false — активных нет. */
    private boolean fillActiveChunkBounds() {
        int chunkCount = activeChunkCount;
        if (chunkCount == 0) {
            return false;
        }
        int minCx = chunksX, maxCx = -1, minCy = chunksY, maxCy = -1;
        for (int i = 0; i < chunkCount; i++) {
            int packed = activeChunkIndices[i];
            int cx = packed >> 16;
            int cy = packed & 0xFFFF;

            minCx = Math.min(minCx, cx);
            maxCx = Math.max(maxCx, cx);
            minCy = Math.min(minCy, cy);
            maxCy = Math.max(maxCy, cy);
        }
        chunkBoundsScratch[0] = minCx;
        chunkBoundsScratch[1] = minCy;
        chunkBoundsScratch[2] = maxCx;
        chunkBoundsScratch[3] = maxCy;
        return true;
    }

    /**
     * SOR-регион {x, y, width, height}: активный прямоугольник в клетках
     * {@code [blockMinX,blockMaxX) x [blockMinY,blockMaxY)}, расширенный на halo
     * и обрезанный по миру. Max-координаты могут выходить за мир (последний чанк
     * обрезан) — clamp ниже это учитывает.
     */
    static int[] resolveSorRegion(int blockMinX, int blockMinY, int blockMaxX, int blockMaxY,
                                  int halo, int worldW, int worldH) {
        return resolveSorRegionInto(new int[4], blockMinX, blockMinY, blockMaxX, blockMaxY,
                halo, worldW, worldH);
    }

    /** Как {@link #resolveSorRegion}, но пишет в переданный массив (без аллокации в тике). */
    static int[] resolveSorRegionInto(int[] out, int blockMinX, int blockMinY, int blockMaxX, int blockMaxY,
                                      int halo, int worldW, int worldH) {
        if (worldW <= 0 || worldH <= 0) {
            out[0] = out[1] = out[2] = out[3] = 0;
            return out;
        }
        int x0 = Math.clamp(blockMinX - halo, 0, worldW);
        int y0 = Math.clamp(blockMinY - halo, 0, worldH);
        int x1 = Math.clamp(blockMaxX + halo, 0, worldW);
        int y1 = Math.clamp(blockMaxY + halo, 0, worldH);
        if (x0 >= x1 || y0 >= y1) {
            out[0] = out[1] = 0;
            out[2] = worldW;
            out[3] = worldH;
            return out;
        }
        out[0] = x0;
        out[1] = y0;
        out[2] = x1 - x0;
        out[3] = y1 - y0;
        return out;
    }

    /** SOR-регион, расширенный прямоугольником видимой области (видимое дальнее поле тоже под проекцией). */
    static int[] unionSorRegion(int[] region, int viewX, int viewY, int viewW, int viewH,
                                int worldW, int worldH) {
        return unionSorRegionInto(region.clone(), viewX, viewY, viewW, viewH, worldW, worldH);
    }

    /** Как {@link #unionSorRegion}, но мутирует переданный массив региона на месте. */
    static int[] unionSorRegionInto(int[] region, int viewX, int viewY, int viewW, int viewH,
                                    int worldW, int worldH) {
        int x0 = Math.min(region[0], Math.clamp(viewX, 0, worldW));
        int y0 = Math.min(region[1], Math.clamp(viewY, 0, worldH));
        int x1 = Math.max(region[0] + region[2], Math.clamp(viewX + viewW, 0, worldW));
        int y1 = Math.max(region[1] + region[3], Math.clamp(viewY + viewH, 0, worldH));
        if (x0 >= x1 || y0 >= y1) {
            return region;
        }
        region[0] = x0;
        region[1] = y0;
        region[2] = x1 - x0;
        region[3] = y1 - y0;
        return region;
    }

    /**
     * Помечает чанки, содержащие клетки с |temp| &gt; threshold, в прочитанной области
     * зеркала. Маркер вызывается не чаще раза на чанк при обходе по строкам.
     *
     * @return число вызовов маркера
     */
    static int markHotViewportChunks(float[] dst, int dstOffset, int dstStride,
                                     int originX, int originY, int rw, int rh,
                                     float threshold, int shift,
                                     BiConsumer<Integer, Integer> marker) {
        int marked = 0;
        int lastCx = Integer.MIN_VALUE, lastCy = Integer.MIN_VALUE;
        for (int r = 0; r < rh; r++) {
            int cy = (originY + r) >> shift;
            int rowOff = dstOffset + r * dstStride;
            for (int c = 0; c < rw; c++) {
                float v = dst[rowOff + c];
                if (v > threshold || v < -threshold) {
                    int cx = (originX + c) >> shift;
                    if (cx != lastCx || cy != lastCy) {
                        marker.accept(cx, cy);
                        marked++;
                        lastCx = cx;
                        lastCy = cy;
                    }
                }
            }
        }
        return marked;
    }

    void syncDensityIfStale() {
        if (!densityStale) {
            return;
        }
        if (!isInited()) {
            densityStale = false;
            return;
        }
        try {
            ensureCpuMirrorBuffers();
            downloadDensity(density);
        } catch (Exception e) {
            log.error("", e);
        }
        densityStale = false;
    }

    /**
     * Ставит в очередь readback видимой области. Вызывается с потока обновления,
     * а issue/poll уходят на render thread.
     */
    public void syncViewport(int minX, int minY, int rw, int rh) {
        if (!isInited() || GPU_FULL_READBACK) {
            return;
        }
        int worldW = WORLD_WIDTH;
        int worldH = WORLD_HEIGHT;
        int clampedX = Math.clamp(minX, 0, worldW - 1);
        int clampedY = Math.clamp(minY, 0, worldH - 1);
        int clampedW = Math.min(rw, worldW - clampedX);
        int clampedH = Math.min(rh, worldH - clampedY);
        if (clampedW <= 0 || clampedH <= 0) {
            return;
        }
        float[] dst = temps;
        int tick = frameCounter.get();
        int dstOffset = clampedY * worldW + clampedX;
        if (renderThread == null) {
            return;
        }
        renderThread.submit(() -> {
            try {
                syncViewportOnRenderThread(clampedX, clampedY, clampedW, clampedH, tick, dst, worldW, dstOffset);
            } catch (Exception e) {
                log.error("", e);
            }
        });
    }

    private void syncViewportOnRenderThread(int x, int y, int rw, int rh,
                                            int tick, float[] dst, int stride, int dstOffset) {
        if (TemperatureMap.gpuHost() != this || !isInited() || dst != TemperatureMap.temps) {
            return;
        }
        if (x == viewportSyncX && y == viewportSyncY && rw == viewportSyncW && rh == viewportSyncH
                && tick == viewportSyncTick) {
            long prof = ScopeProfiler.begin();
            try {
                pollReadbacks();
            } finally {
                ScopeProfiler.end("cpu.viewportPoll", prof);
            }
            if (failedReadbackCount() != viewportSyncFailures) {
                // Harvest failed and was dropped: force a reissue next frame.
                viewportSyncTick = -1;
            }
            return;
        }
        long profReadback = ScopeProfiler.begin();
        boolean queued;
        try {
            queued = readbackTempRegion(x, y, rw, rh, dst, stride, dstOffset);
        } finally {
            ScopeProfiler.end("cpu.viewportReadback", profReadback);
        }
        if (queued) {
            viewportSyncTick = tick;
            viewportSyncX = x;
            viewportSyncY = y;
            viewportSyncW = rw;
            viewportSyncH = rh;
            viewportSyncFailures = failedReadbackCount();
        }
        // Dropped (all ring slots in flight): leave the cache untouched so the next
        // frame retries instead of polling a snapshot that was never queued.
    }

    // endregion

    public boolean isInited() {
        return inited;
    }

    public void dispose() {
        if (uploadArena != null) {
            uploadArena.close();
            uploadArena = null;
            uploadFloatBuf = null;
            uploadIntBuf = null;
        }
        if (inited) {
            glDeleteBuffers(new int[]{
                    solidSsbo, maskSsbo, tInSsbo, hazeSsbo, hazeHoldSsbo, hazePackSsbo, vxInSsbo, vyInSsbo,
                    tOutSsbo, vxOutSsbo, vyOutSsbo, condSsbo, capSsbo,
                    densitySsbo, divSsbo, surfacesYSsbo,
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
            thermalBuoyancy = prePressure = sor = pressureGradient = advection = hazeEma = hazeMedium = copyBuffers = null;
        }
    }

    @Override
    public void close() {
        dispose();
    }
}
