package core.World;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import core.Application;
import core.GameSettings;
import core.World.Weather.Sun;
import core.World.WorldGenerator.Biomes;
import core.WorldPart;
import core.content.blocks.Block;
import core.g2d.GpuTimer;
import core.g2d.Shader;
import core.gen.Bindings;
import core.gen.Uniforms;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import core.content.entity.LivingEntity;
import core.math.MathUtil;
import core.util.BatchScope;
import core.util.Config;
import core.util.Disposable;
import core.util.FixedBitset;
import core.util.ScopeProfiler;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import static core.Global.*;
import static core.World.WorldGenerator.WorldGeneratorConstants.*;
import static org.lwjgl.opengl.GL30.glBindBufferBase;
import static org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER;

//todo есть куда стремиться
//а еще есть быстрая гпу версия, но она фризит рендер
//тут надо что то/кто то умное
//todo формула хеттрансфера для сущностей уехала кудат
public final class TemperatureMap implements Disposable {
    private static final Logger log = LogManager.getLogger("TempMap");

    private static final AtomicBoolean SIM_PAUSED = new AtomicBoolean();

    public static void pause() {
        SIM_PAUSED.set(true);
    }

    public static void resume() {
        SIM_PAUSED.set(false);
    }

    public static WorldPart part() {
        return Part.INSTANCE;
    }

    private static final class Part implements WorldPart {
        static final Part INSTANCE = new Part();

        @Override
        public void pause() {
            TemperatureMap.pause();
        }

        @Override
        public void resume() {
            TemperatureMap.resume();
        }
    }

    private static float avgFrameTimeNs = 0f;
    private static int consecutiveGoodFrames = 0;
    private static boolean simplifyNextFrame = false;

    private static float[] temps;
    private static float[] tempsNext;

    private static float[] density;

    private static float[] vx;
    private static float[] vxNext;

    private static float[] vy;
    private static float[] vyNext;

    private static float[] divergence;

    private static long[] blockSolid;
    private static long[] boundaryMask;

    // capacity in CAPACITY_SCALE units: actual capacity = capProp[idx] * CAPACITY_SCALE
    static short[] capProp;
    static short[] condRawProp;
    // Процент [0..255]
    static byte[] emisProp;
    static byte[] albedoProp;

    static byte[] sunFactorW;
    static long[] surfProp;

    static boolean useHeadlessBlockCache = false;
    public static @Nullable Int2ObjectOpenHashMap<Block> headlessBlockById;

    private static @Nullable TempMapGpuHost gpuHost;
    private static boolean gpuStaticDirty = true;

    private static int[] gpuTempDirtyIdx = new int[1024];
    private static int gpuTempDirtyCount = 0;
    private static int[] gpuStaticDirtyIdx = new int[1024];
    private static int gpuStaticDirtyCount = 0;

    private static boolean gpuDensityStale = false;

    private static float[] snapTempBuf;
    private static float[] snapRateBuf;
    private static int snapCap = 0;
    private static boolean snapPrimed = false;

    public static int chunkShift = 5;

    public static float SLEEP_TEMP_THRESHOLD = 0.3f;
    public static float SLEEP_VELOCITY_THRESHOLD = 0.1f;
    public static final float SLEEP_PRESSURE_THRESHOLD = 1f;

    public static boolean USE_GRAVITY = true;
    public static boolean USE_COOLING = true;
    public static boolean USE_RADIATIVE_COOLING = true;
    public static boolean USE_ATMOSPHERIC_COOLING = true;
    public static boolean USE_SOLAR_HEATING = true;
    public static boolean USE_SIMPLE_VELOCITY_ADVECTION = false;
    public static boolean DISABLE_VELOCITY_DIFFUSION = false;
    public static boolean USE_FIXED_BOUNDARY_DIV = true;

    public static float RADIATIVE_COOLING_RATE = 0.0001f;
    public static float ATMOSPHERIC_COOLING_RATE = 0.000001f;
    public static float SOLAR_FLUX = 13000f;

    public static final float SPACE_TEMP = -270.0f;
    public static final float RADIATIVE_T_REF = 313.0f;

    private static final float SOR_OMEGA = 1.8f;
    public static int SOR_MIN_ITERATIONS = 4;
    public static int SOR_MAX_ITERATIONS = 10;
    private static final float FIRST_SOR_OMEGA = SOR_OMEGA;

    private static final float BUOYANCY_K = 0.023f;
    public static float PRESSURE_K = 0.7f;
    private static final float DAMPING = 0.99f;
    private static final float DT = 0.1f;
    public static float HAZE_TAU_SECONDS = 1.0f;
    public static float HAZE_VAR_CLAMP = 10000f;
    public static float HAZE_HOLD_SIGMA = 0.34f;
    public static int HAZE_HOLD_TICKS = 50;

    public static final int HAZE_MODE_MEDIUM = 2,
                            HAZE_MODE_HIGH = 1;

    public static int HAZE_MODE = HAZE_MODE_HIGH;
    public static float HAZE_DELTA_HOLD = 0.34f;
    public static int HAZE_AGE_MAX = 13;
    public static float HAZE_PREV_OFFSET = 300f;
    public static float HAZE_PREV_SCALE = 2f;
    public static float THERMAL_EXPANSION = 0f;
    public static float REF_TEMP = 20f;
    public static float TEMP_SCALE = 100f;

    public static final float VELOCITY_CUTOFF = 0.015f;
    public static float PRESSURE_DECAY = 0.95f;
    private static final float PREDICT_VELOCITY_MULT = 3.0f;
    private static final float CHUNK_SPREAD_TEMP_THRESHOLD = SLEEP_TEMP_THRESHOLD * 1.5f;

    private static final float CONDUCTIVITY_SCALE = 0.8f / 170f;
    private static final float CAPACITY_SCALE = 1f / 600f;
    private static final float MIN_CAPACITY = 0.05f;
    private static final int FALLBACK_CAPACITY_UNITS = Math.round(1f / CAPACITY_SCALE);
    private static final int MIN_CAPACITY_UNITS = Math.round(MIN_CAPACITY / CAPACITY_SCALE);
    private static final float COND_SKY = 0.1f;
    private static final float COND_GROUND = 0.1f;

    private static final float VELOCITY_DIFFUSION = 0.05f;

    private static final float GRAVITY_STRENGTH = -0.002f;
    private static final float COOLING_SLOPE = 0.005f;

    public static final float PRESSURE_GRAD = 0.5f * DT;

    public static long MAX_FRAME_BUDGET_NANOS = 90_000_000L;

    public static boolean SIMPLIFY_THERMAL = true;
    public static boolean SIMPLIFY_VELOCITY_ADVECTION = true;
    public static boolean SIMPLIFY_TEMPERATURE_ADVECTION = true;
    public static boolean SIMPLIFY_SOR = true;

    // Written on the render thread (tick), read on the update thread (syncViewport).
    private static volatile int frameCounter = 0;

    // Last viewport actually queued for GPU readback, with the tick (frameCounter) it was
    // queued on. Ticks run at 10 Hz while frames render at ~60, so between ticks the GPU
    // temps are unchanged and re-reading the same rect is pure stall/copy overhead.
    // Owned by the render thread: syncViewport only submits tasks, mutations happen in
    // syncViewportOnRenderThread (disposeGpu/init reset the tick as plain writes).
    private static int viewportSyncTick = -1;
    private static int viewportSyncX;
    private static int viewportSyncY;
    private static int viewportSyncW;
    private static int viewportSyncH;
    private static int viewportSyncFailures;

    // At tick start, harvest the pending viewport readback before entity heat/flush reads
    // the CPU temps mirror; wait at most this long, else skip the tick (GPU backlog).
    private static final long READBACK_TICK_WAIT_NS = 10_000_000L;

    private static int WORLD_WIDTH, WORLD_HEIGHT;
    private static int chunksX, chunksY;
    /** Метки для следующего тика; сюда пишут и воркеры, и внешние потоки. */
    private static long[] nextActiveChunks;
    /** Снимок меток, забранный из nextActiveChunks в начале тика (только тик-поток). */
    private static long[] capturedChunks;
    private static int[] activeChunkIndices;
    private static volatile int activeChunkCount = 0;

    /** Тики TemperatureMap в секунду (не кадры рендера): частота задаётся периодом планировщика в start(). */
    public static volatile int tickRate = 0;
    private static int accumTicks = 0;
    private static long lastSwapNs = System.nanoTime();
    /** Сброс окна подсчёта на первом тике после start()/паузы; ставит планировщик, потребляет runTick. */
    private static volatile boolean tickWindowResetPending = false;

    public static float temperatureDt = 0f;

    /**
     * Длительность последнего завершённого update(). Её же snapshotDt() использует как
     * знаменатель скорости изменения температуры: публикация происходит дважды за тик
     * (swapTemps в середине и в конце update()), поэтому интервал между публикациями
     * не является периодом тика. Значение читается внутри следующего тика, т.е. это
     * длительность предыдущего тика; до первого тика — 0 (fallback в snapshotDt на DT).
     */
    private static double lastTickDurationSeconds = 0.0;

    private static ScheduledExecutorService scheduler;

    private static int wrapX(int x) {
        int w = WORLD_WIDTH;
        int m = x % w;
        return m < 0 ? m + w : m;
    }

    private static float wrapFloatX(float x) {
        float w = WORLD_WIDTH;
        float m = x % w;
        if (m < 0) {
            m += w;
        }
        return m;
    }

    private static int adaptiveIterations(int activeDiameter) {
        return Math.clamp(activeDiameter >> 6, SOR_MIN_ITERATIONS, SOR_MAX_ITERATIONS);
    }

    public static int pos2index(int x, int y) {
        return y * WORLD_WIDTH + wrapX(x);
    }

    public static boolean isFluidBoundary(int x, int y) {
        x = wrapX(x);
        if (y <= 0 || y >= WORLD_HEIGHT - 1) {
            return true;
        }
        return world.isBlockType(x, y, Block.Type.SOLID);
    }

    public static void generate() {
        if (WORLD_WIDTH == 0) {
            init();
        }

        int maxSurfaceY = 0;
        for (int x = 0; x < WORLD_WIDTH; x++) {
            int sY = world.surfaces[x];
            if (sY > maxSurfaceY) {
                maxSurfaceY = sY;
            }
        }

        int yLowerBound = (int) (world.sizeY / 2);
        double c = 5.0 / yLowerBound;

        for (int x = 0; x < WORLD_WIDTH; x++) {
            int surfaceY = world.surfaces[x];
            Biomes biome = world.getBiomes(x);
            if (biome == null) {
                biome = Biomes.getDefault();
            }
            int biomeTemp = biome.getTemp();
            int biomeBottom = Math.max(0, surfaceY - 5);
            int biomeTop = Math.min(WORLD_HEIGHT - 1, surfaceY + 10);

            for (int y = 0; y < WORLD_HEIGHT; y++) {
                boolean solid = world.isBlockType(x, y, Block.Type.SOLID);
                float temp = 20.0f;

                if (y >= biomeBottom && y <= biomeTop) {
                    temp = (float) biomeTemp;
                } else if (solid) {
                    if (y <= yLowerBound) {
                        temp = (float) (1000 * Math.exp(-c * y) + 12.0);
                    } else {
                        temp = 0.0f;
                    }
                }
                setTemp(x, y, temp);
                if (density != null) {
                    density[pos2index(x, y)] = 1.0f; // TODO почему везде 1?
                }
                refreshPropsCell(x, y, world.getBlock(x, y));
            }
        }
    }

    public static void init() {
        WORLD_WIDTH = world.sizeX;
        WORLD_HEIGHT = world.sizeY;
        int length = WORLD_WIDTH * WORLD_HEIGHT;

        temps = new float[length];
        tempsNext = null;

        density = null;

        vx = null;
        vxNext = null;

        vy = null;
        vyNext = null;

        divergence = null;

        blockSolid = FixedBitset.createBitSet(length);
        boundaryMask = FixedBitset.createBitSet(length);

        capProp = new short[length];
        condRawProp = new short[length];
        emisProp = new byte[length];
        albedoProp = new byte[length];
        surfProp = FixedBitset.createBitSet(length);

        sunFactorW = new byte[WORLD_WIDTH];

        int chunkSize = 1 << chunkShift;
        chunksX = (WORLD_WIDTH + chunkSize - 1) >> chunkShift;
        chunksY = (WORLD_HEIGHT + chunkSize - 1) >> chunkShift;
        int chunkCount = chunksX * chunksY;
        if (chunksX > 0x7FFF || chunksY > 0xFFFF) {
            throw new IllegalStateException("Chunk grid " + chunksX + "x" + chunksY
                    + " does not fit packed chunk coordinates (cx << 16 | cy): reduce chunkShift or world size");
        }

        nextActiveChunks = FixedBitset.createBitSet(chunkCount);
        capturedChunks = FixedBitset.createBitSet(chunkCount);
        activeChunkIndices = new int[chunkCount];
        activeChunkCount = 0;
        snapPrimed = false;
        gpuTempDirtyCount = 0;
        gpuStaticDirtyCount = 0;
        gpuDensityStale = false;
        gpuStaticDirty = true;
        viewportSyncTick = -1;
        viewportSyncFailures = 0;
        if (gpuHost != null) {
            try {
                gpuHost.invalidate();
                // Pending readback slots still reference the previous temps array;
                // cancel them on the render thread instead of harvesting into it.
                TempMapGpuHost host = gpuHost;
                Runnable cancel = () -> {
                    try {
                        if (host == gpuHost && host.isInited()) {
                            host.cancelReadbacks();
                        }
                    } catch (Exception e) {
                        log.error("", e);
                    }
                };
                if (!renderThread.isRenderThread()) {
                    if (!renderThread.schedule(cancel)) {
                        cancel.run();
                    }
                } else {
                    cancel.run();
                }
            } catch (Exception e) {
                log.error("", e);
            }
        }
    }

    public static void start() {
        if (scheduler != null) {
            scheduler.shutdown();
        }
        tickRate = 0;
        tickWindowResetPending = true;

        BatchScope scope = new BatchScope(world.genPool);

        boolean onCpu = Config.getBoolean("TemperatureMapOnCpu", false);
        boolean gpuMode = false;
        if (!onCpu) {
            if (renderThread == null) {
                Application.log.warn("TemperatureMap GPU requested but render thread is null; CPU fallback");
            } else {
                try {
                    gpuMode = Boolean.TRUE.equals(renderThread.submitAndWait(TemperatureMap::initGpu));
                } catch (Exception e) {
                    log.error("", e);
                }
            }
        }
        boolean useGpuSchedule = gpuMode;
        Application.log.info("TemperatureMap {}", useGpuSchedule
                ? "GPU mode (render thread), TemperatureMapOnCpu=false"
                : "CPU mode" + (onCpu ? " (TemperatureMapOnCpu=true)" : " (GPU unavailable)"));
        if (useGpuSchedule) {
            Application.log.info("TemperatureMap haze {}", HAZE_MODE == 2 ? "medium" : "high");
        } else {
            ensureCpuFallbackBuffers();
        }

        scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            private final AtomicInteger threadId = new AtomicInteger(0);

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "TemperatureMap-Update-" + threadId.getAndIncrement());
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((thread, e) -> {
                    log.error("", e);
                });
                return t;
            }
        });

        scheduler.scheduleAtFixedRate(() -> {
            if (SIM_PAUSED.get()) {
                tickRate = 0;
                tickWindowResetPending = true;
                return;
            }
            if (useGpuSchedule) {
                renderThread.schedule(() -> runTick(scope));
            } else {
                runTick(scope);
            }
        }, 0, 100, TimeUnit.MILLISECONDS);
    }

    private static void runTick(BatchScope scope) {
        long tickStartNs = System.nanoTime();
        long profTick = ScopeProfiler.begin();
        if (tickWindowResetPending) {
            tickWindowResetPending = false;
            accumTicks = 0;
            lastSwapNs = tickStartNs;
        }
        try {
            update(scope);
        } catch (Exception e) {
            // A tick exception must not kill the render thread (GPU mode runs ticks as
            // queue tasks) nor silently cancel the fixed-rate schedule (CPU mode).
            log.error("", e);
        }
        long tickEndNs = System.nanoTime();
        lastTickDurationSeconds = (tickEndNs - tickStartNs) / 1_000_000_000.0;
        ScopeProfiler.end("cpu.tickTotal", profTick);
        accumTicks++;
        long elapsedNs = tickEndNs - lastSwapNs;
        if (elapsedNs >= 1_000_000_000L) {
            tickRate = (int) Math.round(accumTicks * 1_000_000_000.0 / elapsedNs);
            lastSwapNs = tickEndNs;
            accumTicks = 0;
        }
    }

    public static void updateBlock(int x, int y, Block block) {
        if (block == null) {
            block = Block.AIR;
        }
        if (useHeadlessBlockCache) {
            if (headlessBlockById == null) {
                headlessBlockById = new Int2ObjectOpenHashMap<>();
            }
            headlessBlockById.put(block.id, block);
        }
        refreshPropsCell(x, y, block);

        queueGpuStaticCell(x, y);
        markAreaActive(x, y, 1);
    }

    static float blockCapacityOf(float thermalCapacity) {
        return thermalCapacity > 0f ? Math.max(thermalCapacity * CAPACITY_SCALE, MIN_CAPACITY) : 1f;
    }

    static Block resolveBlock(int x, int y) {
        if (useHeadlessBlockCache && headlessBlockById != null) {
            int id = Short.toUnsignedInt(world.tiles[world.pos2index(x, y)]);
            Block cached = headlessBlockById.get(id);
            if (cached != null) {
                return cached;
            }
        }
        return world.getBlock(x, y);
    }

    private static void queueGpuTempCell(int x, int y) {
        if (WORLD_WIDTH <= 0 || WORLD_HEIGHT <= 0 || temps == null) {
            return;
        }
        if (!world.inBounds(x, y)) {
            return;
        }
        int idx = pos2index(x, y);
        if (gpuTempDirtyCount >= gpuTempDirtyIdx.length) {
            gpuTempDirtyIdx = java.util.Arrays.copyOf(gpuTempDirtyIdx, gpuTempDirtyIdx.length * 2);
        }
        gpuTempDirtyIdx[gpuTempDirtyCount++] = idx;
    }

    private static void queueGpuStaticCell(int x, int y) {
        if (WORLD_WIDTH <= 0 || WORLD_HEIGHT <= 0) {
            return;
        }
        if (!world.inBounds(x, y)) {
            return;
        }
        int idx = pos2index(x, y);
        if (gpuStaticDirtyCount >= gpuStaticDirtyIdx.length) {
            gpuStaticDirtyIdx = java.util.Arrays.copyOf(gpuStaticDirtyIdx, gpuStaticDirtyIdx.length * 2);
        }
        gpuStaticDirtyIdx[gpuStaticDirtyCount++] = idx;
    }

    // region Кодировки

    private static byte toPercentByte(float percent) {
        return (byte) Math.clamp(Math.round(percent), 0, 255);
    }

    private static float fromPercentByte(byte percent) {
        return Byte.toUnsignedInt(percent) / 100f;
    }

    private static byte toNormalizedByte(float value) {
        return (byte) Math.clamp(Math.round(value * 255f), 0, 255);
    }

    private static float fromNormalizedByte(byte value) {
        return Byte.toUnsignedInt(value) / 255f;
    }

    private static short capacityUnits(float thermalCapacity) {
        if (thermalCapacity > 0f) {
            int units = Math.round(thermalCapacity);
            return (short) Math.clamp(units, MIN_CAPACITY_UNITS, Short.MAX_VALUE);
        }
        return (short) FALLBACK_CAPACITY_UNITS;
    }

    // endregion

    static void refreshPropsCell(int x, int y, Block block) {
        int idx = pos2index(x, y);
        boolean solid = block != null && block.type == Block.Type.SOLID;
        if (solid) {
            FixedBitset.setBit(blockSolid, idx);
        } else {
            FixedBitset.unsetBit(blockSolid, idx);
        }
        if (y <= 0 || y >= WORLD_HEIGHT - 1 || solid) {
            FixedBitset.setBit(boundaryMask, idx);
        } else {
            FixedBitset.unsetBit(boundaryMask, idx);
        }
        if (block == null) {
            capProp[idx] = (short) FALLBACK_CAPACITY_UNITS;
            condRawProp[idx] = 0;
            emisProp[idx] = toPercentByte(100f);
            albedoProp[idx] = toPercentByte(15f);
            FixedBitset.unsetBit(surfProp, idx);
            return;
        }
        capProp[idx] = capacityUnits(block.thermalCapacity);
        condRawProp[idx] = (short) Math.clamp(Math.round(block.thermalConductivity),
                Short.MIN_VALUE, Short.MAX_VALUE);
        emisProp[idx] = toPercentByte(block.emissivity);
        albedoProp[idx] = toPercentByte(block.albedo);
        int surfaceY = world.surfaces[wrapX(x)];
        if (solid && y == surfaceY - 1) {
            FixedBitset.setBit(surfProp, idx);
        } else {
            FixedBitset.unsetBit(surfProp, idx);
        }
    }

    static float faceConductanceRaw(float kA, float capA, float kB, float capB) {
        if (kA <= 0f || kB <= 0f) {
            return 0f;
        }
        float rawK = CONDUCTIVITY_SCALE * (kA + kB) * 0.5f;
        float maxK = 0.25f * Math.min(capA, capB) / DT;
        return Math.min(rawK, maxK);
    }

    static float faceConductance(float condA, float capA, float condB, float capB) {
        if (condA <= 0f || condB <= 0f) {
            return 0f;
        }
        float rawK = (condA + condB) * 0.5f;
        float maxK = 0.25f * Math.min(capA, capB) / DT;
        return Math.min(rawK, maxK);
    }

    static void recomputeSunFactors() {
        float effectiveWidth = WORLD_WIDTH - COPY_SIZE;
        for (int x = 0; x < WORLD_WIDTH; x++) {
            // acos(cos θ) — треугольная волна, поэтому без тригонометрии:
            // 1 - acos(cos θ)/π = 2·|frac(θ/2π) - 0.5|, а θ/2π = deltaX / effectiveWidth.
            double u = (Sun.globalTime - x) / effectiveWidth;
            u -= Math.floor(u);
            sunFactorW[x] = toNormalizedByte((float) Math.abs(1.0 - 2.0 * u));
        }
        TempMapGpuHost host = gpuHost;
        if (host != null && host.isInited()) {
            host.uploadSunFactors(sunFactorW);
        }
    }

    public static void markChunkActive(int cx, int cy) {
        if (chunksX <= 0 || chunksY <= 0) {
            return;
        }
        cx %= chunksX;
        if (cx < 0) {
            cx += chunksX;
        }
        if (cy >= 0 && cy < chunksY) {
            int idx = cx * chunksY + cy;
            // Вызывается параллельно воркерами BatchScope: обычный setBit там теряет соседние биты одного слова.
            // Проверка до атомарной установки отсекает повторные метки уже активного чанка в горячем цикле.
            // Гонка «проверил true, а prepare успел забрать бит» безвредна: чанк и так попадёт в текущий тик,
            // а его собственная симуляция выставит метку заново, если активность сохранится.
            if (!FixedBitset.isSet(nextActiveChunks, idx)) {
                FixedBitset.setBitAtomic(nextActiveChunks, idx);
            }
        }
    }

    public static void markAreaActive(int x, int y, int radiusBlocks) {
        if (chunksX <= 0 || chunksY <= 0 || WORLD_WIDTH <= 0) {
            return;
        }
        int minCy = Math.clamp((y - radiusBlocks) >> chunkShift, 0, chunksY - 1);
        int maxCy = Math.clamp((y + radiusBlocks) >> chunkShift, 0, chunksY - 1);

        int startCol = Math.floorMod(x - radiusBlocks, WORLD_WIDTH);
        int endCol = Math.floorMod(x + radiusBlocks, WORLD_WIDTH);
        int startCx = startCol >> chunkShift;
        int endCx = endCol >> chunkShift;
        boolean coversWholeRing = (long) radiusBlocks * 2 + 1 >= WORLD_WIDTH;
        for (int cy = minCy; cy <= maxCy; cy++) {
            if (coversWholeRing) {
                for (int cx = 0; cx < chunksX; cx++) {
                    markChunkActive(cx, cy);
                }
            } else if (startCol > endCol) {
                // Интервал по X пересекает шов мира: [startCx..chunksX) и [0..endCx].
                for (int cx = startCx; cx < chunksX; cx++) {
                    markChunkActive(cx, cy);
                }
                for (int cx = 0; cx <= endCx; cx++) {
                    markChunkActive(cx, cy);
                }
            } else {
                for (int cx = startCx; cx <= endCx; cx++) {
                    markChunkActive(cx, cy);
                }
            }
        }
    }

    /**
     * Забирает накопленные метки в activeChunkIndices. Слова nextActiveChunks
     * забираются атомарно, поэтому метка из другого потока, пришедшая во время
     * подготовки, не теряется: она либо попадёт в этот тик, либо останется
     * в очищенном слове для следующего.
     */
    private static void prepareActiveChunks() {
        boolean hasNext = false;
        for (int wi = 0; wi < nextActiveChunks.length; wi++) {
            long word = FixedBitset.getAndClearWord(nextActiveChunks, wi);
            capturedChunks[wi] = word;
            if (word != 0L) {
                hasNext = true;
            }
        }

        if (!hasNext) {
            // В CPU-режиме все чанки уснули: следующий тик начнётся только после
            // внешней метки. Back-буфер последнего активного набора остался
            // промежуточным снимком (после thermal, до advection) — зеркалим его,
            // иначе после реактивации swap снова начнёт чередовать два снимка.
            // В GPU-режиме активность живёт в шейдерах, а набор используется лишь
            // как оценка области для SOR, поэтому его сохраняем.
            TempMapGpuHost host = gpuHost;
            if (host == null || !host.isInited()) {
                if (tempsNext != null && vxNext != null && vyNext != null) {
                    for (int i = 0; i < activeChunkCount; i++) {
                        mirrorChunkToBack(activeChunkIndices[i]);
                    }
                }
                activeChunkCount = 0;
            }
            return;
        }

        if (tempsNext != null && vxNext != null && vyNext != null) {
            // Выпавшие чанки больше не пишутся в back-буфер, а swap чередовал бы
            // два исторических снимка. Зеркалим их, чтобы оба буфера совпали.
            for (int i = 0; i < activeChunkCount; i++) {
                int packed = activeChunkIndices[i];
                int idx = (packed >> 16) * chunksY + (packed & 0xFFFF);
                if (!FixedBitset.isSet(capturedChunks, idx)) {
                    mirrorChunkToBack(packed);
                }
            }
        }

        int chunkCount = chunksX * chunksY;
        int count = 0;
        for (int wi = 0; wi < capturedChunks.length; wi++) {
            long word = capturedChunks[wi];
            int base = wi << 6;
            while (word != 0L) {
                int bit = Long.numberOfTrailingZeros(word);
                word &= word - 1;
                int idx = base + bit;
                if (idx < chunkCount) {
                    activeChunkIndices[count++] = ((idx / chunksY) << 16) | (idx % chunksY);
                }
            }
        }
        activeChunkCount = count;
        Arrays.fill(capturedChunks, 0L);
    }

    /** Копирует чанк из текущего буфера в back-буфер, чтобы swap не чередовал старые снимки. */
    private static void mirrorChunkToBack(int packedChunk) {
        int cx = packedChunk >> 16;
        int cy = packedChunk & 0xFFFF;
        int startX = cx << chunkShift;
        int endX = Math.min(WORLD_WIDTH, (cx + 1) << chunkShift);
        int startY = cy << chunkShift;
        int endY = Math.min(WORLD_HEIGHT, (cy + 1) << chunkShift);
        int width = endX - startX;
        if (width <= 0) {
            return;
        }
        for (int y = startY; y < endY; y++) {
            int row = y * WORLD_WIDTH + startX;
            System.arraycopy(temps, row, tempsNext, row, width);
            System.arraycopy(vx, row, vxNext, row, width);
            System.arraycopy(vy, row, vyNext, row, width);
        }
    }

    static float blockCapacity(Block block) {
        float cap = block.thermalCapacity;
        return cap > 0f ? Math.max(cap * CAPACITY_SCALE, MIN_CAPACITY) : 1f;
    }

    static float getFaceConductance(Block blockA, Block blockB) {
        if (blockA.thermalConductivity <= 0f || blockB.thermalConductivity <= 0f) {
            return 0f;
        }
        float rawK = CONDUCTIVITY_SCALE * (blockA.thermalConductivity + blockB.thermalConductivity) * 0.5f;
        float maxK = 0.25f * Math.min(blockCapacity(blockA), blockCapacity(blockB)) / DT;
        return Math.min(rawK, maxK);
    }

    private static float sampleWithCorrection(float[] field, int idx, int x, int y, double rayX, float rayY, boolean useSolidFallback, float fallback) {
        int sampleX = Math.floorMod((int) rayX, WORLD_WIDTH);
        int sampleY = Math.clamp((int) rayY, 0, WORLD_HEIGHT - 1);

        if (FixedBitset.isSet(blockSolid, y * WORLD_WIDTH + wrapX(sampleX))) {
            rayX = x;
        }
        if (FixedBitset.isSet(blockSolid, sampleY * WORLD_WIDTH + x)) {
            rayY = y;
        }

        int finalSampleX = Math.floorMod((int) rayX, WORLD_WIDTH);
        int finalSampleY = Math.clamp((int) rayY, 0, WORLD_HEIGHT - 1);
        if (FixedBitset.isSet(blockSolid, finalSampleY * WORLD_WIDTH + wrapX(finalSampleX))) {
            rayX = x;
            rayY = y;
        }

        int xi = (int) rayX;
        int x0 = Math.floorMod(xi, WORLD_WIDTH);
        int x1 = wrapX(x0 + 1);
        int y0 = Math.clamp((int) rayY, 0, WORLD_HEIGHT - 2);
        int y1 = y0 + 1;
        float s1 = (float) (rayX - xi);
        float s0 = 1 - s1;
        float t1 = rayY - y0;
        float t0 = 1 - t1;

        int i00 = y0 * WORLD_WIDTH + wrapX(x0);
        int i01 = y1 * WORLD_WIDTH + wrapX(x0);
        int i10 = y0 * WORLD_WIDTH + x1;
        int i11 = y1 * WORLD_WIDTH + x1;

        float v00 = (useSolidFallback && FixedBitset.isSet(blockSolid, i00)) ? fallback : field[i00];
        float v01 = (useSolidFallback && FixedBitset.isSet(blockSolid, i01)) ? fallback : field[i01];
        float v10 = (useSolidFallback && FixedBitset.isSet(blockSolid, i10)) ? fallback : field[i10];
        float v11 = (useSolidFallback && FixedBitset.isSet(blockSolid, i11)) ? fallback : field[i11];

        //теоретически фма помогает..
        float inner0 = MathUtil.fma(t0, v00, t1 * v01);
        float inner1 = MathUtil.fma(t0, v10, t1 * v11);
        return MathUtil.fma(s0, inner0, s1 * inner1);
    }

    private static void sorPass(BatchScope scope, int parity, float omega) {
        float oneMinusOmega = 1.0f - omega;
        int shift = chunkShift;

        scope.submit(0, activeChunkCount, (startChunkIdx, endChunkIdx) -> {
            for (int i = startChunkIdx; i < endChunkIdx; i++) {
                int packed = activeChunkIndices[i];
                int cx = packed >> 16;
                int cy = packed & 0xFFFF;
                int startX = cx << shift;
                int endX = Math.min(WORLD_WIDTH, (cx + 1) << shift);
                int startY = Math.max(1, cy << shift);
                int endY = Math.min(WORLD_HEIGHT - 1, (cy + 1) << shift);

                for (int y = startY; y < endY; y++) {
                    int yRow = y * WORLD_WIDTH;

                    for (int x = startX; x < endX; x++) {
                        int wx = wrapX(x);
                        int idx = yRow + wx;
                        if (FixedBitset.isSet(boundaryMask, idx)) {
                            continue;
                        }

                        int stepH = 1;
                        if (((x + y + parity) & 1) != 0) {
                            continue;
                        }

                        int leftX = wrapX(x - stepH);
                        int rightX = wrapX(x + stepH);
                        int idxL = yRow + leftX;
                        int idxR = yRow + rightX;
                        int idxD = Math.max(0, y - stepH) * WORLD_WIDTH + wx;
                        int idxU = Math.min(WORLD_HEIGHT - 1, y + stepH) * WORLD_WIDTH + wx;
                        float pL = FixedBitset.isSet(boundaryMask, idxL) ? density[idx] : density[idxL];
                        float pR = FixedBitset.isSet(boundaryMask, idxR) ? density[idx] : density[idxR];
                        float pD = FixedBitset.isSet(boundaryMask, idxD) ? density[idx] : density[idxD];
                        float pU = (y + stepH >= WORLD_HEIGHT) ? 0f : (FixedBitset.isSet(boundaryMask, idxU) ? density[idx] : density[idxU]);

                        float oldP = density[idx];
                        float divTerm = divergence[idx];
                        float newP = (divTerm + pL + pR + pD + pU) * 0.25f;
                        density[idx] = MathUtil.fma(oneMinusOmega, oldP, omega * newP);
                    }
                }
            }
        });
    }

    public static void update(BatchScope scope) {
        long frameStartNanos = System.nanoTime();

        boolean simplifyThisFrame = simplifyNextFrame;
        if (!simplifyThisFrame) {
            simplifyThisFrame = (avgFrameTimeNs > MAX_FRAME_BUDGET_NANOS);
        }

        int currentParity = frameCounter & 1;
        frameCounter++;

        {
            TempMapGpuHost host = gpuHost;
            if (host != null) {
                gpuTickStartNs = frameStartNanos;
                if (host.isInited()) {
                    long prof = ScopeProfiler.begin();
                    boolean readbacksReady;
                    try {
                        readbacksReady = host.pollReadbacks(READBACK_TICK_WAIT_NS);
                    } finally {
                        ScopeProfiler.end("cpu.pollReadbacks", prof);
                    }
                    if (!readbacksReady) {
                        // Previous viewport readback still in flight behind a deep GPU queue.
                        // Harvesting it after this tick's entity pass/flush would overwrite the
                        // CPU mirror (and mis-base the flush) with a pre-delta snapshot, so skip
                        // the whole tick before anything is consumed; the next scheduled tick
                        // retries once the fence signals.
                        return;
                    }
                }
            }
        }

        // Single entity pass, after the harvest above in GPU mode: entities read a fresh
        // CPU mirror and their delta is applied exactly once per tick (also on the
        // gpuTick()-failure CPU fallthrough below).
        long profEntities = ScopeProfiler.begin();
        try {
            updateLivingEntity();
        } finally {
            ScopeProfiler.end("cpu.entities", profEntities);
        }

        long profChunks = ScopeProfiler.begin();
        try {
            prepareActiveChunks();
        } finally {
            ScopeProfiler.end("cpu.prepareChunks", profChunks);
        }
        if (activeChunkCount == 0) {
            avgFrameTimeNs = 0f;
            consecutiveGoodFrames = 0;
            simplifyNextFrame = false;
            return;
        }

        TempMapGpuHost host = gpuHost;
        if (host != null) {
            if (host.isInited()) {
                long prof = ScopeProfiler.begin();
                try {
                    flushGpuTempDirty(host);
                } finally {
                    ScopeProfiler.end("cpu.flushTempDirty", prof);
                }
            } else {
                gpuTempDirtyCount = 0;
                gpuStaticDirtyCount = 0;
            }
            if (gpuTick()) {
                accumFpsBookkeeping(frameStartNanos);
                return;
            }

            long prof = ScopeProfiler.begin();
            try {
                syncGpuDensityIfStale();
            } finally {
                ScopeProfiler.end("cpu.syncDensity", prof);
            }
        }
        ensureCpuFallbackBuffers();

        // CPU solve: either the fallback after a failed GPU tick or the whole tick in CPU
        // mode. No try/finally: an exception aborts the tick anyway (runTick catches it)
        // and only this sample is lost; cpu.tickTotal still records the attempt.
        String simulateScope = host != null ? "cpu.simulateFallback" : "cpu.simulate";
        long profSimulate = ScopeProfiler.begin();

        int shift = chunkShift;
        int mask = (1 << shift) - 1;
        float grav = USE_GRAVITY ? GRAVITY_STRENGTH : 0f;
        boolean simpleVAdvection = USE_SIMPLE_VELOCITY_ADVECTION;
        boolean noVelDiffusion = DISABLE_VELOCITY_DIFFUSION;

        recomputeSunFactors();

        boolean simplifyThermal = simplifyThisFrame && SIMPLIFY_THERMAL;
        int thermalParity = simplifyThermal ? currentParity : -1;
        scope.submit(0, activeChunkCount, (startChunkIdx, endChunkIdx) -> {
            for (int i = startChunkIdx; i < endChunkIdx; i++) {
                int packed = activeChunkIndices[i];
                int cx = packed >> 16;
                int cy = packed & 0xFFFF;
                int startX = cx << shift;
                int endX = Math.min(WORLD_WIDTH, (cx + 1) << shift);
                int startY = Math.max(0, cy << shift);
                int endY = Math.min(WORLD_HEIGHT, (cy + 1) << shift);

                for (int y = startY; y < endY; y++) {
                    int yRow = y * WORLD_WIDTH;
                    int yRowD = (y - 1) * WORLD_WIDTH;
                    int yRowU = (y + 1) * WORLD_WIDTH;
                    for (int x = startX; x < endX; x++) {
                        int wx = wrapX(x);
                        int idx = yRow + wx;

                        int leftX = wrapX(x - 1);
                        int rightX = wrapX(x + 1);
                        int idxL = yRow + leftX;
                        int idxR = yRow + rightX;

                        boolean cellThermalSimplified = simplifyThermal && ((x + y) & 1) == thermalParity;

                        boolean isSolidA = FixedBitset.isSet(blockSolid, idx);
                        float capA = capProp[idx] * CAPACITY_SCALE;
                        float condA = condRawProp[idx];
                        float tempA = temps[idx];
                        float totalFlux = 0f;

                        if (!cellThermalSimplified) {
                            totalFlux += faceConductanceRaw(condA, capA, condRawProp[idxL], capProp[idxL] * CAPACITY_SCALE) * (temps[idxL] - tempA);
                            totalFlux += faceConductanceRaw(condA, capA, condRawProp[idxR], capProp[idxR] * CAPACITY_SCALE) * (temps[idxR] - tempA);

                            if (y >= 1) {
                                int idxD = (y - 1) * WORLD_WIDTH + wx;
                                totalFlux += faceConductanceRaw(condA, capA, condRawProp[idxD], capProp[idxD] * CAPACITY_SCALE) * (temps[idxD] - tempA);
                            } else {
                                totalFlux -= COND_GROUND * tempA;
                            }
                            if (y + 1 < WORLD_HEIGHT) {
                                int idxU = (y + 1) * WORLD_WIDTH + wx;
                                totalFlux += faceConductanceRaw(condA, capA, condRawProp[idxU], capProp[idxU] * CAPACITY_SCALE) * (temps[idxU] - tempA);
                            } else {
                                totalFlux -= COND_SKY * tempA;
                            }

                            if (USE_COOLING) {
                                float heightFraction = (float) y / (WORLD_HEIGHT - 1);
                                totalFlux -= COOLING_SLOPE * heightFraction * tempA;
                            }
                        }

                        float currentT = cellThermalSimplified ? tempA : MathUtil.fma(totalFlux * DT, 1f / capA, tempA);
                        if (y == WORLD_HEIGHT - 1) {
                            currentT = 0f;
                        }

                        if (USE_ATMOSPHERIC_COOLING && !isSolidA && y >= world.surfaces[wx]) {
                            float heightFraction = (float) y / (WORLD_HEIGHT - 1);
                            float heightFactor = heightFraction * heightFraction;
                            float coolingRate = ATMOSPHERIC_COOLING_RATE / (WORLD_HEIGHT / 1000.0f);
                            float cooling = coolingRate * heightFactor * (currentT - SPACE_TEMP) * DT;
                            currentT = Math.max(currentT - cooling, SPACE_TEMP);
                        }

                        if (FixedBitset.isSet(surfProp, idx)) {
                            Block block = resolveBlock(wx, y);
                            if (block == null) {
                                block = Block.AIR;
                            }

                            if (USE_RADIATIVE_COOLING) {
                                float emissivity = fromPercentByte(emisProp[idx]);
                                float T_kelvin = Math.max(currentT + 270.0f, 1.0f);
                                float T2 = T_kelvin * T_kelvin;
                                float T4 = T2 * T2;
                                float T_ref4 = RADIATIVE_T_REF * RADIATIVE_T_REF * RADIATIVE_T_REF * RADIATIVE_T_REF;
                                float normalized = T4 / T_ref4;
                                float cooling = RADIATIVE_COOLING_RATE * emissivity * normalized * DT;
                                currentT = Math.max(currentT - cooling, SPACE_TEMP);
                            }

                            if (USE_SOLAR_HEATING) {
                                float albedo = fromPercentByte(albedoProp[idx]);
                                float sunFactor = fromNormalizedByte(sunFactorW[x]);
                                float heatGain = SOLAR_FLUX * (1.0f - albedo) * sunFactor * DT;
                                float heatCapacity = Math.max((float)block.thermalCapacity * 1000.0f, 1.0f);
                                currentT += heatGain / heatCapacity;
                            }
                        }
                        tempsNext[idx] = currentT;

                        if (FixedBitset.isSet(boundaryMask, idx)) {
                            vxNext[idx] = 0;
                            vyNext[idx] = 0;
                            if (Math.abs(currentT) > SLEEP_TEMP_THRESHOLD) {
                                int currCx = x >> shift;
                                int currCy = y >> shift;
                                markChunkActive(currCx, currCy);
                                if (Math.abs(currentT) > CHUNK_SPREAD_TEMP_THRESHOLD) {
                                    int prevCx = (currCx - 1 + chunksX) % chunksX;
                                    int nextCx = (currCx + 1) % chunksX;
                                    if ((x & mask) == 0) {
                                        markChunkActive(prevCx, currCy);
                                    }
                                    if ((x & mask) == mask) {
                                        markChunkActive(nextCx, currCy);
                                    }
                                    if ((y & mask) == 0) {
                                        markChunkActive(currCx, currCy - 1);
                                    }
                                    if ((y & mask) == mask) {
                                        markChunkActive(currCx, currCy + 1);
                                    }
                                }
                            }
                            continue;
                        }

                        float nextVx;
                        float nextVy;
                        if (noVelDiffusion) {
                            nextVx = vx[idx] * DAMPING;
                            nextVy = MathUtil.fma(currentT, BUOYANCY_K, vy[idx]) * DAMPING;
                        } else {
                            float vxSum = vx[idx];
                            float vySum = vy[idx];
                            float vCount = 1f;
                            if (!FixedBitset.isSet(boundaryMask, idxL)) {
                                vxSum += vx[idxL] * VELOCITY_DIFFUSION;
                                vySum += vy[idxL] * VELOCITY_DIFFUSION;
                                vCount += VELOCITY_DIFFUSION;
                            }
                            if (!FixedBitset.isSet(boundaryMask, idxR)) {
                                vxSum += vx[idxR] * VELOCITY_DIFFUSION;
                                vySum += vy[idxR] * VELOCITY_DIFFUSION;
                                vCount += VELOCITY_DIFFUSION;
                            }
                            if (y > 0 && !FixedBitset.isSet(boundaryMask, yRowD + wx)) {
                                vxSum += vx[yRowD + wx] * VELOCITY_DIFFUSION;
                                vySum += vy[yRowD + wx] * VELOCITY_DIFFUSION;
                                vCount += VELOCITY_DIFFUSION;
                            }
                            if (y < WORLD_HEIGHT - 1 && !FixedBitset.isSet(boundaryMask, yRowU + wx)) {
                                vxSum += vx[yRowU + wx] * VELOCITY_DIFFUSION;
                                vySum += vy[yRowU + wx] * VELOCITY_DIFFUSION;
                                vCount += VELOCITY_DIFFUSION;
                            }
                            float invVCount = 1.0f / vCount;
                            nextVx = (vxSum * invVCount) * DAMPING;
                            nextVy = MathUtil.fma(currentT, BUOYANCY_K, vySum * invVCount) * DAMPING;
                        }
                        if (USE_GRAVITY) {
                            nextVy += grav;
                        }
                        if (y > 0 && FixedBitset.isSet(blockSolid, yRowD + wx) && nextVy < 0f) {
                            float fallSpeed = Math.abs(nextVy);
                            nextVy = 0f;
                            float splashBoost = fallSpeed * 1.8f;
                            if (Math.abs(nextVx) >= VELOCITY_CUTOFF) {
                                nextVx += Math.copySign(splashBoost, nextVx);
                            }
                        }

                        vxNext[idx] = nextVx;
                        vyNext[idx] = nextVy;

                        boolean isActive = Math.abs(currentT) > SLEEP_TEMP_THRESHOLD
                                || Math.abs(nextVx) > SLEEP_VELOCITY_THRESHOLD
                                || Math.abs(nextVy) > SLEEP_VELOCITY_THRESHOLD
                                || Math.abs(density[idx]) > SLEEP_PRESSURE_THRESHOLD;
                        if (isActive) {
                            int currCx = x >> shift;
                            int currCy = y >> shift;
                            markChunkActive(currCx, currCy);
                            float predTh = SLEEP_VELOCITY_THRESHOLD * PREDICT_VELOCITY_MULT;
                            int prevCx = (currCx - 1 + chunksX) % chunksX;
                            int nextCx = (currCx + 1) % chunksX;
                            if ((x & mask) == 0 && nextVx < -predTh) {
                                markChunkActive(prevCx, currCy);
                            }
                            if ((x & mask) == mask && nextVx > predTh) {
                                markChunkActive(nextCx, currCy);
                            }
                            if ((y & mask) == 0 && nextVy < -predTh) {
                                markChunkActive(currCx, currCy - 1);
                            }
                            if ((y & mask) == mask && nextVy > predTh) {
                                markChunkActive(currCx, currCy + 1);
                            }
                            if (Math.abs(currentT) > CHUNK_SPREAD_TEMP_THRESHOLD) {
                                if ((x & mask) == 0) {
                                    markChunkActive(prevCx, currCy);
                                }
                                if ((x & mask) == mask) {
                                    markChunkActive(nextCx, currCy);
                                }
                                if ((y & mask) == 0) {
                                    markChunkActive(currCx, currCy - 1);
                                }
                                if ((y & mask) == mask) {
                                    markChunkActive(currCx, currCy + 1);
                                }
                            }
                        }
                    }
                }
            }
        });

        swapTemps();
        swapVx();
        swapVy();

        scope.submit(0, activeChunkCount, (startChunkIdx, endChunkIdx) -> {
            for (int i = startChunkIdx; i < endChunkIdx; i++) {
                int packed = activeChunkIndices[i];
                int cx = packed >> 16;
                int cy = packed & 0xFFFF;
                int startX = cx << shift;
                int endX = Math.min(WORLD_WIDTH, (cx + 1) << shift);
                int startY = Math.max(0, cy << shift);
                int endY = Math.min(WORLD_HEIGHT, (cy + 1) << shift);

                int prevCx = (cx - 1 + chunksX) % chunksX;
                int nextCx = (cx + 1) % chunksX;

                for (int y = startY; y < endY; y++) {
                    int idx = y * WORLD_WIDTH + wrapX(startX);
                    if (!FixedBitset.isSet(boundaryMask, idx) &&
                            (Math.abs(temps[idx]) > CHUNK_SPREAD_TEMP_THRESHOLD ||
                                    Math.abs(vx[idx]) > SLEEP_VELOCITY_THRESHOLD ||
                                    Math.abs(vy[idx]) > SLEEP_VELOCITY_THRESHOLD)) {
                        markChunkActive(prevCx, cy);
                        break;
                    }
                }
                int rightX = endX - 1;
                for (int y = startY; y < endY; y++) {
                    int idx = y * WORLD_WIDTH + wrapX(rightX);
                    if (!FixedBitset.isSet(boundaryMask, idx) &&
                            (Math.abs(temps[idx]) > CHUNK_SPREAD_TEMP_THRESHOLD ||
                                    Math.abs(vx[idx]) > SLEEP_VELOCITY_THRESHOLD ||
                                    Math.abs(vy[idx]) > SLEEP_VELOCITY_THRESHOLD)) {
                        markChunkActive(nextCx, cy);
                        break;
                    }
                }
                if (startY > 0) {
                    for (int x = startX; x < endX; x++) {
                        int idx = startY * WORLD_WIDTH + wrapX(x);
                        if (!FixedBitset.isSet(boundaryMask, idx) &&
                                (Math.abs(temps[idx]) > CHUNK_SPREAD_TEMP_THRESHOLD ||
                                        Math.abs(vx[idx]) > SLEEP_VELOCITY_THRESHOLD ||
                                        Math.abs(vy[idx]) > SLEEP_VELOCITY_THRESHOLD)) {
                            markChunkActive(cx, cy - 1);
                            break;
                        }
                    }
                }
                if (endY < WORLD_HEIGHT) {
                    int upY = endY - 1;
                    for (int x = startX; x < endX; x++) {
                        int idx = upY * WORLD_WIDTH + wrapX(x);
                        if (!FixedBitset.isSet(boundaryMask, idx) &&
                                (Math.abs(temps[idx]) > CHUNK_SPREAD_TEMP_THRESHOLD ||
                                        Math.abs(vx[idx]) > SLEEP_VELOCITY_THRESHOLD ||
                                        Math.abs(vy[idx]) > SLEEP_VELOCITY_THRESHOLD)) {
                            markChunkActive(cx, cy + 1);
                            break;
                        }
                    }
                }
            }
        });

        int minCx = chunksX, maxCx = -1, minCy = chunksY, maxCy = -1;
        for (int i = 0; i < activeChunkCount; i++) {
            int packed = activeChunkIndices[i];
            int cx = packed >> 16;
            int cy = packed & 0xFFFF;
            minCx = Math.min(minCx, cx);
            maxCx = Math.max(maxCx, cx);
            minCy = Math.min(minCy, cy);
            maxCy = Math.max(maxCy, cy);
        }

        if (maxCx != -1) {
            int activeDiameter = Math.max((maxCx - minCx + 1) << shift, (maxCy - minCy + 1) << shift);
            int iterations = adaptiveIterations(activeDiameter);

            if (simplifyThisFrame && SIMPLIFY_SOR) {
                iterations = Math.max(SOR_MIN_ITERATIONS, iterations >> 1);
            }

            float divergenceScale = -0.5f * PRESSURE_K / DT;
            scope.submit(0, activeChunkCount, (startChunkIdx, endChunkIdx) -> {
                for (int i = startChunkIdx; i < endChunkIdx; i++) {
                    int packed = activeChunkIndices[i];
                    int cx = packed >> 16;
                    int cy = packed & 0xFFFF;
                    int startX = cx << shift;
                    int endX = Math.min(WORLD_WIDTH, (cx + 1) << shift);
                    int startY = Math.max(1, cy << shift);
                    int endY = Math.min(WORLD_HEIGHT - 1, (cy + 1) << shift);

                    for (int y = startY; y < endY; y++) {
                        int yRow = y * WORLD_WIDTH;

                        for (int x = startX; x < endX; x++) {
                            int wx = wrapX(x);
                            int idx = yRow + wx;
                            if (FixedBitset.isSet(boundaryMask, idx)) {
                                density[idx] = 0;
                                divergence[idx] = 0;
                                continue;
                            }
                            int stepH = 1;
                            int leftX = wrapX(x - stepH);
                            int rightX = wrapX(x + stepH);
                            int idxL = yRow + leftX;
                            int idxR = yRow + rightX;
                            int idxD = Math.max(0, y - stepH) * WORLD_WIDTH + wx;
                            int idxU = Math.min(WORLD_HEIGHT - 1, y + stepH) * WORLD_WIDTH + wx;
                            float dVx, dVy;

                            //чем гуще лес иф елс иф елс иф елс..
                            if (USE_FIXED_BOUNDARY_DIV) {
                                float vxL = FixedBitset.isSet(boundaryMask, idxL) ? 0f : vx[idxL];
                                float vxR = FixedBitset.isSet(boundaryMask, idxR) ? 0f : vx[idxR];
                                dVx = vxR - vxL;
                                float vyD = FixedBitset.isSet(boundaryMask, idxD) ? 0f : vy[idxD];
                                float vyU = (y + stepH >= WORLD_HEIGHT || FixedBitset.isSet(boundaryMask, idxU)) ? 0f : vy[idxU];
                                dVy = vyU - vyD;
                            } else {
                                if (FixedBitset.isSet(boundaryMask, idxR)) {
                                    dVx = FixedBitset.isSet(boundaryMask, idxL) ? 0f : (vx[idx] - vx[idxL]);
                                } else if (FixedBitset.isSet(boundaryMask, idxL)) {
                                    dVx = vx[idxR] - vx[idx];
                                } else {
                                    dVx = vx[idxR] - vx[idxL];
                                }
                                if (y + stepH >= WORLD_HEIGHT || FixedBitset.isSet(boundaryMask, idxU)) {
                                    dVy = FixedBitset.isSet(boundaryMask, idxD) ? 0f : vy[idx] - vy[idxD];
                                } else if (FixedBitset.isSet(boundaryMask, idxD)) {
                                    dVy = vy[idxU] - vy[idx];
                                } else {
                                    dVy = vy[idxU] - vy[idxD];
                                }
                            }

                            float divVal = (divergenceScale * stepH) * (dVx + dVy);
                            if (THERMAL_EXPANSION != 0f) {
                                int surfaceY = (world != null && world.surfaces != null && wx < world.surfaces.length)
                                        ? world.surfaces[wx] : WORLD_HEIGHT;
                                if (y < surfaceY) {
                                    float delta = (temps[idx] - REF_TEMP) / Math.max(TEMP_SCALE, 1f);
                                    divVal += (stepH * THERMAL_EXPANSION) * TEMP_SCALE * (float) Math.tanh(delta);
                                }
                            }
                            divergence[idx] = divVal;
                            density[idx] *= PRESSURE_DECAY;
                            if (Math.abs(density[idx]) < SLEEP_PRESSURE_THRESHOLD) {
                                density[idx] = 0f;
                            }
                        }
                    }
                }
            });

            for (int iter = 0; iter < iterations; iter++) {
                float omega = (iter == 0) ? FIRST_SOR_OMEGA : SOR_OMEGA;
                sorPass(scope, 0, omega);
                sorPass(scope, 1, omega);
            }

            scope.submit(0, activeChunkCount, (startChunkIdx, endChunkIdx) -> {
                for (int i = startChunkIdx; i < endChunkIdx; i++) {
                    int packed = activeChunkIndices[i];
                    int cx = packed >> 16;
                    int cy = packed & 0xFFFF;
                    int startX = cx << shift;
                    int endX = Math.min(WORLD_WIDTH, (cx + 1) << shift);
                    int startY = Math.max(1, cy << shift);
                    int endY = Math.min(WORLD_HEIGHT - 1, (cy + 1) << shift);

                    for (int y = startY; y < endY; y++) {
                        int yRow = y * WORLD_WIDTH;

                        for (int x = startX; x < endX; x++) {
                            int wx = wrapX(x);
                            int idx = yRow + wx;
                            if (FixedBitset.isSet(boundaryMask, idx)) {
                                continue;
                            }

                            int stepH = 1;
                            int leftX = wrapX(x - stepH);
                            int rightX = wrapX(x + stepH);
                            int idxL = yRow + leftX;
                            int idxR = yRow + rightX;
                            int idxD = Math.max(0, y - stepH) * WORLD_WIDTH + wx;
                            int idxU = Math.min(WORLD_HEIGHT - 1, y + stepH) * WORLD_WIDTH + wx;
                            float pL = FixedBitset.isSet(boundaryMask, idxL) ? density[idx] : density[idxL];
                            float pR = FixedBitset.isSet(boundaryMask, idxR) ? density[idx] : density[idxR];
                            float pD = FixedBitset.isSet(boundaryMask, idxD) ? density[idx] : density[idxD];
                            float pU = (y + stepH >= WORLD_HEIGHT) ? 0f : (FixedBitset.isSet(boundaryMask, idxU) ? density[idx] : density[idxU]);

                            float gradP = PRESSURE_GRAD;
                            vx[idx] = MathUtil.fma(-gradP, pR - pL, vx[idx]);
                            vy[idx] = MathUtil.fma(-gradP, pU - pD, vy[idx]);

                            if (!Float.isFinite(density[idx])) {
                                density[idx] = 0f;
                            }

                        }
                    }
                }
            });
        }

        boolean simplifyAdvection = simplifyThisFrame && (SIMPLIFY_TEMPERATURE_ADVECTION || SIMPLIFY_VELOCITY_ADVECTION);
        int advectionParity = simplifyAdvection ? currentParity : -1;
        scope.submit(0, activeChunkCount, (startChunkIdx, endChunkIdx) -> {
            for (int i = startChunkIdx; i < endChunkIdx; i++) {
                int packed = activeChunkIndices[i];
                int cx = packed >> 16;
                int cy = packed & 0xFFFF;
                int startX = cx << shift;
                int endX = Math.min(WORLD_WIDTH, (cx + 1) << shift);
                int startY = Math.max(0, cy << shift);
                int endY = Math.min(WORLD_HEIGHT, (cy + 1) << shift);

                for (int y = startY; y < endY; y++) {
                    int yRow = y * WORLD_WIDTH;
                    for (int x = startX; x < endX; x++) {
                        int wx = wrapX(x);
                        int idx = yRow + wx;

                        if (FixedBitset.isSet(blockSolid, idx) || FixedBitset.isSet(boundaryMask, idx)) {
                            tempsNext[idx] = (y == WORLD_HEIGHT - 1) ? 0f : temps[idx];
                            vxNext[idx] = 0;
                            vyNext[idx] = 0;
                            continue;
                        }

                        float vxHere = vx[idx];
                        float vyHere = vy[idx];
                        if (!Float.isFinite(vxHere) || !Float.isFinite(vyHere)) {
                            vxHere = 0f;
                            vyHere = 0f;
                        }

                        boolean cellAdvectionSimplified = simplifyAdvection && ((x + y) & 1) == advectionParity;

                        float rawRayY = y - vyHere * DT;
                        float rayY = Math.clamp(rawRayY, 0.5f, WORLD_HEIGHT - 1.5f);

                        double rayX = (x - (double) vxHere * DT) % WORLD_WIDTH;
                        if (rayX < 0) {
                            rayX += WORLD_WIDTH;
                        }

                        if (!cellAdvectionSimplified) {
                            tempsNext[idx] = sampleWithCorrection(temps, idx, x, y, rayX, rayY, true, temps[idx]);

                            if (simpleVAdvection) {
                                int srcX = Math.floorMod((int)(rayX + 0.5), WORLD_WIDTH);
                                int srcY = Math.clamp((int)(rayY + 0.5f), 1, WORLD_HEIGHT - 2);
                                int srcIdx = srcY * WORLD_WIDTH + srcX;
                                if (FixedBitset.isSet(blockSolid, srcIdx)) {
                                    vxNext[idx] = 0;
                                    vyNext[idx] = 0;
                                } else {
                                    vxNext[idx] = vx[srcIdx] * DAMPING;
                                    vyNext[idx] = vy[srcIdx] * DAMPING;
                                }
                            } else {
                                vxNext[idx] = sampleWithCorrection(vx, idx, x, y, rayX, rayY, false, 0f);
                                vyNext[idx] = sampleWithCorrection(vy, idx, x, y, rayX, rayY, false, 0f);
                            }
                        } else {
                            if (SIMPLIFY_TEMPERATURE_ADVECTION) {
                                int srcX = Math.floorMod((int)(rayX + 0.5), WORLD_WIDTH);
                                int srcY = Math.clamp((int)(rayY + 0.5f), 0, WORLD_HEIGHT - 1);
                                int srcIdx = srcY * WORLD_WIDTH + srcX;
                                tempsNext[idx] = FixedBitset.isSet(blockSolid, srcIdx) ? temps[idx] : temps[srcIdx];
                            } else {
                                tempsNext[idx] = sampleWithCorrection(temps, idx, x, y, rayX, rayY, true, temps[idx]);
                            }

                            if (SIMPLIFY_VELOCITY_ADVECTION) {
                                int srcX = Math.floorMod((int)(x - vxHere * DT + 0.5f), WORLD_WIDTH);
                                int srcY = Math.clamp((int)(y - vyHere * DT + 0.5f), 1, WORLD_HEIGHT - 2);
                                int srcIdx = srcY * WORLD_WIDTH + srcX;
                                if (FixedBitset.isSet(blockSolid, srcIdx)) {
                                    vxNext[idx] = 0;
                                    vyNext[idx] = 0;
                                } else {
                                    vxNext[idx] = vx[srcIdx] * DAMPING;
                                    vyNext[idx] = vy[srcIdx] * DAMPING;
                                }
                            } else {
                                vxNext[idx] = sampleWithCorrection(vx, idx, x, y, rayX, rayY, false, 0f);
                                vyNext[idx] = sampleWithCorrection(vy, idx, x, y, rayX, rayY, false, 0f);
                            }
                        }
                    }
                }
            }
        });

        swapTemps();
        swapVx();
        swapVy();
        ScopeProfiler.end(simulateScope, profSimulate);

        long frameTime = System.nanoTime() - frameStartNanos;
        avgFrameTimeNs = avgFrameTimeNs * 0.9f + frameTime * 0.1f;

        if (frameTime < MAX_FRAME_BUDGET_NANOS * 0.8f) {
            consecutiveGoodFrames++;
        } else {
            consecutiveGoodFrames = 0;
        }

        if (consecutiveGoodFrames >= 3) {
            simplifyNextFrame = false;
            avgFrameTimeNs *= 0.5f;
            consecutiveGoodFrames = 0;
        } else {
            simplifyNextFrame = avgFrameTimeNs > MAX_FRAME_BUDGET_NANOS;
        }
    }

    static boolean gpuTick() {
        TempMapGpuHost host = gpuHost;
        if (host == null || !host.isInited()) {
            return false;
        }
        long profTick = ScopeProfiler.begin();
        try {
            // Harvest timer queries issued on previous ticks before reusing their slots.
            long profPoll = ScopeProfiler.begin();
            try {
                GpuTimer.prepare();
                GpuTimer.poll();
            } finally {
                ScopeProfiler.end("cpu.pollQueries", profPoll);
            }

            long prof;
            if (gpuStaticDirty) {
                prof = ScopeProfiler.begin();
                try {
                    uploadGpuStatic(host);
                } finally {
                    ScopeProfiler.end("cpu.uploadStatic", prof);
                }
                gpuStaticDirty = false;
                gpuStaticDirtyCount = 0;
            } else if (gpuStaticDirtyCount > 0) {
                prof = ScopeProfiler.begin();
                try {
                    flushGpuStaticCells(host);
                } finally {
                    ScopeProfiler.end("cpu.flushStaticCells", prof);
                }
            }
            if (!host.isResident()) {
                prof = ScopeProfiler.begin();
                try {
                    host.uploadDynamic(temps, vx, vy, density, divergence);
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
                    host.dispatchHazeMedium(host.hazeMedium, HAZE_DELTA_HOLD, HAZE_AGE_MAX, frameCounter & 3, HAZE_PREV_OFFSET, HAZE_PREV_SCALE);
                } finally {
                    GpuTimer.end();
                    ScopeProfiler.end("cpu.hazeMedium", profHaze);
                }
            }

            long profThermal = ScopeProfiler.begin();
            try {
                GpuTimer.begin("gpu.thermal");
                host.dispatchThermalK(host.thermalBuoyancy, DT,
                        new TempMapGpuHost.ThermalConsts(BUOYANCY_K, USE_GRAVITY ? GRAVITY_STRENGTH : 0f,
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
                        COOLING_SLOPE, 1);
            } finally {
                GpuTimer.end();
                ScopeProfiler.end("cpu.thermal", profThermal);
            }

            host.swap();

            runGpuPressureAndAdvection(host);

            host.swap();

            if (HAZE_MODE == HAZE_MODE_HIGH) {
                long profHaze = ScopeProfiler.begin();
                try {
                    GpuTimer.begin("gpu.hazeEma");
                    host.dispatchHazeEma(host.hazeEma, (float) (1.0 - Math.exp(-DT / HAZE_TAU_SECONDS)), HAZE_VAR_CLAMP, HAZE_HOLD_SIGMA, HAZE_HOLD_TICKS);
                } finally {
                    GpuTimer.end();
                    ScopeProfiler.end("cpu.hazeEma", profHaze);
                }
            }

            if (GPU_FULL_READBACK) {
                long profReadback = ScopeProfiler.begin();
                try {
                    ensureCpuMirrorBuffers();
                    host.downloadCurrent(temps, vx, vy);
                    host.cancelReadbacks();
                    viewportSyncTick = -1;
                    gpuDensityStale = true;
                    gpuTempDirtyCount = 0;
                } finally {
                    ScopeProfiler.end("cpu.fullReadback", profReadback);
                }
                long profPublish = ScopeProfiler.begin();
                try {
                    publishTempSnapshotLazy();
                } finally {
                    ScopeProfiler.end("cpu.publishSnapshot", profPublish);
                }
            }
            long frameTime = System.nanoTime() - gpuTickStartNs;
            avgFrameTimeNs = avgFrameTimeNs * 0.9f + frameTime * 0.1f;
            return true;
        } catch (Exception e) {
            log.error("", e);
            return false;
        } finally {
            ScopeProfiler.end("cpu.gpuTick", profTick);
        }
    }

    public static boolean GPU_FULL_READBACK = false;

    public static TempMapGpuHost gpuHost() {
        return gpuHost;
    }

    public static int worldWidth() {
        return WORLD_WIDTH;
    }

    public static int worldHeight() {
        return WORLD_HEIGHT;
    }

    public static void syncViewport(int minX, int minY, int rw, int rh) {
        // syncViewport runs on the update thread in a shared context, while thermal
        // dispatches run on the render thread: commands in different shared contexts are
        // not ordered against each other. Submit the issue/poll to the render thread so
        // copies are stream-ordered after the tick dispatches in one context.
        TempMapGpuHost host = gpuHost;
        if (host == null || !host.isInited() || GPU_FULL_READBACK) {
            return;
        }
        int w = WORLD_WIDTH;
        int h = WORLD_HEIGHT;
        int clampedX = Math.clamp(minX, 0, w - 1);
        int clampedY = Math.clamp(minY, 0, h - 1);
        int clampedW = Math.min(rw, w - clampedX);
        int clampedH = Math.min(rh, h - clampedY);
        if (clampedW <= 0 || clampedH <= 0) {
            return;
        }
        float[] dst = temps;
        int tick = frameCounter;
        int dstOffset = clampedY * w + clampedX;
        renderThread.submit(() -> {
            try {
                syncViewportOnRenderThread(host, clampedX, clampedY, clampedW, clampedH, tick, dst, w, dstOffset);
            } catch (Exception e) {
                log.error("", e);
            }
        });
    }

    private static void syncViewportOnRenderThread(TempMapGpuHost host, int x, int y, int rw, int rh,
                                                   int tick, float[] dst, int stride, int dstOffset) {
        if (host != gpuHost || !host.isInited() || dst != temps) {
            return;
        }
        if (x == viewportSyncX && y == viewportSyncY && rw == viewportSyncW && rh == viewportSyncH
                && tick == viewportSyncTick) {
            long prof = ScopeProfiler.begin();
            try {
                host.pollReadbacks();
            } finally {
                ScopeProfiler.end("cpu.viewportPoll", prof);
            }
            if (host.failedReadbackCount() != viewportSyncFailures) {
                // Harvest failed and was dropped: force a reissue next frame.
                viewportSyncTick = -1;
            }
            return;
        }
        long profReadback = ScopeProfiler.begin();
        boolean queued;
        try {
            queued = host.readbackTempRegion(x, y, rw, rh, dst, stride, dstOffset);
        } finally {
            ScopeProfiler.end("cpu.viewportReadback", profReadback);
        }
        if (queued) {
            viewportSyncTick = tick;
            viewportSyncX = x;
            viewportSyncY = y;
            viewportSyncW = rw;
            viewportSyncH = rh;
            viewportSyncFailures = host.failedReadbackCount();
        }
        // Dropped (all ring slots in flight): leave the cache untouched so the next
        // frame retries instead of polling a snapshot that was never queued.
    }

    private static void flushGpuStaticCells(TempMapGpuHost host) {
        int count = gpuStaticDirtyCount;
        gpuStaticDirtyCount = 0;
        if (count <= 0) {
            return;
        }
        int cells = WORLD_WIDTH * WORLD_HEIGHT;
        int[] idx = gpuStaticDirtyIdx;
        java.util.Arrays.sort(idx, 0, count);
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
        host.uploadStaticCells(idx, uniq, blockSolid, boundaryMask, surfProp,
                condRawProp, capProp, emisProp, albedoProp);
    }

    static void flushGpuTempDirty(TempMapGpuHost host) {
        int count = gpuTempDirtyCount;
        if (count == 0) {
            return;
        }
        gpuTempDirtyCount = 0;
        int[] idx = gpuTempDirtyIdx;
        java.util.Arrays.sort(idx, 0, count);
        int uniq = 0;
        for (int k = 0; k < count; k++) {
            if (k == 0 || idx[k] != idx[k - 1]) {
                idx[uniq++] = idx[k];
            }
        }

        if (uniq > temps.length / 2) {
            host.uploadTemps(temps);
            return;
        }
        host.uploadTempCells(idx, temps, uniq);
    }

    private static long gpuTickStartNs;

    private static void accumFpsBookkeeping(long frameStartNanos) {
        long frameTime = System.nanoTime() - frameStartNanos;
        avgFrameTimeNs = avgFrameTimeNs * 0.9f + frameTime * 0.1f;
        if (frameTime < MAX_FRAME_BUDGET_NANOS * 0.8f) {
            consecutiveGoodFrames++;
        } else {
            consecutiveGoodFrames = 0;
        }
        if (consecutiveGoodFrames >= 3) {
            simplifyNextFrame = false;
            avgFrameTimeNs *= 0.5f;
            consecutiveGoodFrames = 0;
        } else {
            simplifyNextFrame = avgFrameTimeNs > MAX_FRAME_BUDGET_NANOS;
        }
    }

    private static void uploadGpuStatic(TempMapGpuHost host) {
        int[] surfacesY = (world != null && world.surfaces != null) ? world.surfaces : null;
        host.uploadStatic(blockSolid, boundaryMask, condRawProp, capProp, surfProp, surfacesY);
        host.uploadStaticOptics(emisProp, albedoProp);
        host.uploadSunFactors(sunFactorW);
    }

    private static void runGpuPressureAndAdvection(TempMapGpuHost host) {
        TempMapGpuHost.PressureConsts pc = TempMapGpuHost.PressureConsts.current();
        long prof = ScopeProfiler.begin();
        try {
            GpuTimer.begin("gpu.prePressure");
            host.dispatchPrePressureK(host.prePressure, pc);
        } finally {
            GpuTimer.end();
            ScopeProfiler.end("cpu.prePressure", prof);
        }
        int activeDiameter = estimateActiveDiameter();
        int iterations = adaptiveIterations(Math.max(activeDiameter, 64));
        prof = ScopeProfiler.begin();
        try {
            GpuTimer.begin("gpu.sor");
            Shader sor = host.sor;
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.SorShader.Mask, host.maskSsbo);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.SorShader.Density, host.densitySsbo);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, Bindings.SorShader.Div, host.divSsbo);
            sor.use();
            sor.setUniformInt(Uniforms.SorShader.u_worldWidth, host.w);
            sor.setUniformInt(Uniforms.SorShader.u_worldHeight, host.h);
            for (int iter = 0; iter < iterations; iter++) {
                float omega = (iter == 0) ? FIRST_SOR_OMEGA : SOR_OMEGA;
                sor.setUniformFloat(Uniforms.SorShader.u_omega, omega);

                sor.setUniformInt(Uniforms.SorShader.u_offset, 0);
                host.dispatchKernel(host.w);

                sor.setUniformInt(Uniforms.SorShader.u_offset, 1);
                host.dispatchKernel(host.w);
            }
        } finally {
            GpuTimer.end();
            ScopeProfiler.end("cpu.sor", prof);
        }
        prof = ScopeProfiler.begin();
        try {
            GpuTimer.begin("gpu.pressureGradient");
            host.dispatchGradientK(host.pressureGradient, DT, PRESSURE_GRAD);
        } finally {
            GpuTimer.end();
            ScopeProfiler.end("cpu.pressureGradient", prof);
        }
        host.swapVxVy();
        prof = ScopeProfiler.begin();
        try {
            GpuTimer.begin("gpu.advection");
            host.dispatchAdvectionK(host.advection, DT);
        } finally {
            GpuTimer.end();
            ScopeProfiler.end("cpu.advection", prof);
        }
    }

    private static int estimateActiveDiameter() {
        int chunkCount = activeChunkCount;
        if (chunkCount == 0) {
            return 64;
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
        return Math.max((maxCx - minCx + 1) << chunkShift, (maxCy - minCy + 1) << chunkShift);
    }

    private static void ensureCpuMirrorBuffers() {
        int length = WORLD_WIDTH * WORLD_HEIGHT;
        if (vx == null) {
            vx = new float[length];
        }
        if (vy == null) {
            vy = new float[length];
        }
        if (density == null) {
            density = new float[length];
            Arrays.fill(density, 1f);
        }
        if (divergence == null) {
            divergence = new float[length];
        }
    }

    private static void ensureCpuFallbackBuffers() {
        ensureCpuMirrorBuffers();
        // Back-буферы инициализируем копией фронта: чанки, которые ни разу не
        // участвовали в тике, иначе чередовали бы валидный снимок с нулями.
        if (tempsNext == null) {
            tempsNext = temps.clone();
        }
        if (vxNext == null) {
            vxNext = vx.clone();
        }
        if (vyNext == null) {
            vyNext = vy.clone();
        }
    }

    public static boolean initGpu() {
        GameSettings.EffectsQuality quality = gameSettings != null && gameSettings.render != null ? gameSettings.render.effectsQuality : null;
        HAZE_MODE = quality == GameSettings.EffectsQuality.MEDIUM ? 2 : 1;
        if (gpuHost != null && gpuHost.isInited()
                && gpuHost.width() == WORLD_WIDTH && gpuHost.height() == WORLD_HEIGHT) {
            return true;
        }
        disposeGpu();
        TempMapGpuHost host = null;
        try {
            host = new TempMapGpuHost();
            host.init(WORLD_WIDTH, WORLD_HEIGHT);
            gpuHost = host;
            gpuStaticDirty = true;
            gpuTempDirtyCount = 0;
            gpuStaticDirtyCount = 0;
            gpuDensityStale = false;
            return true;
        } catch (Exception e) {
            log.error("", e);
            if (host != null) {
                try {
                    host.dispose();
                } catch (Exception de) {
                    log.error("", de);
                }
            }
            gpuHost = null;
            return false;
        }
    }

    public static void disposeGpu() {
        viewportSyncTick = -1;
        if (gpuHost != null) {
            try {
                gpuHost.dispose();
            } catch (Exception e) {
                log.error("", e);
            }
            gpuHost = null;
        }
        // Runs on the render thread: drop timer queries left over from the old world so
        // their results are not attributed to the next one.
        GpuTimer.reset();
    }

    private static void swapTemps() {
        publishTempSnapshot();
        float[] t = temps;
        temps = tempsNext;
        tempsNext = t;
    }

    private static volatile float[] publishedRate;
    private static volatile float[] publishedTemp;

    private static float[] tempsPrevSnap;

    private static void publishTempSnapshot() {
        int n = temps == null ? 0 : temps.length;
        if (n == 0) {
            return;
        }
        ensureSnapBufs(n);
        if (!snapPrimed) {
            System.arraycopy(temps, 0, snapTempBuf, 0, n);
            java.util.Arrays.fill(snapRateBuf, 0f);
            System.arraycopy(temps, 0, tempsPrevSnap, 0, n);
            snapPrimed = true;
            publishedRate = snapRateBuf;
            publishedTemp = snapTempBuf;
            return;
        }
        float[] oldT = tempsPrevSnap;
        if (oldT == null || oldT.length != n) {
            System.arraycopy(temps, 0, snapTempBuf, 0, n);
            java.util.Arrays.fill(snapRateBuf, 0f);
        } else {
            double dt = snapshotDt();
            float invDt = (float) (1.0 / dt);
            for (int i = 0; i < n; i++) {
                snapRateBuf[i] = (temps[i] - oldT[i]) * invDt;
            }
            System.arraycopy(temps, 0, snapTempBuf, 0, n);
            temperatureDt = (float) dt;
        }
        if (tempsPrevSnap == null || tempsPrevSnap.length != n) {
            tempsPrevSnap = new float[n];
        }
        System.arraycopy(temps, 0, tempsPrevSnap, 0, n);
        publishedRate = snapRateBuf;
        publishedTemp = snapTempBuf;
    }

    private static void publishTempSnapshotLazy() {
        publishTempSnapshot();
    }

    private static void ensureSnapBufs(int n) {
        if (snapCap != n || snapTempBuf == null || snapRateBuf == null) {
            snapTempBuf = new float[n];
            snapRateBuf = new float[n];
            tempsPrevSnap = new float[n];
            snapCap = n;
        }
    }

    private static double snapshotDt() {
        if (lastTickDurationSeconds > 0.0) {
            return lastTickDurationSeconds;
        }
        if (temperatureDt > 0f) {
            return temperatureDt;
        }
        return DT;
    }

    private static void swapVx() {
        float[] t = vx;
        vx = vxNext;
        vxNext = t;
    }

    public static float getTempSnapshotCell(int x, int y) {
        if (y < 0 || y >= WORLD_HEIGHT) {
            return 0f;
        }
        float[] snap = publishedTemp;
        if (snap == null) {
            return 0f;
        }
        return snap[pos2index(x, y)];
    }

    public static float getTempChangeRate(int x, int y) {
        if (y < 0 || y >= WORLD_HEIGHT) {
            return 0f;
        }
        float[] snap = publishedRate;
        if (snap == null) {
            return 0f;
        }
        return snap[pos2index(x, y)];
    }

    private static void swapVy() {
        float[] t = vy;
        vy = vyNext;
        vyNext = t;
    }

    private static void updateLivingEntity() {
        entityPool.forEachType(LivingEntity.class, emitter -> {
            if (!emitter.isEmitting()) {
                return;
            }
            int x = emitter.blockX();
            int y = emitter.blockY();
            int radius = emitter.heatRadius();
            markAreaActive(x, y, radius);

            int inBoundsCount = 0;
            float total = 0f;
            for (int i = 0; i < radius; i++) {
                for (int j = 0; j < radius; j++) {
                    if (world.inBounds(x + i, y + j)) {
                        total += temps[pos2index(x + i, y + j)];
                        inBoundsCount++;
                    }
                }
            }
            if (inBoundsCount == 0) {
                return;
            }
            float avgTemp = total / inBoundsCount;

            float exchange = (avgTemp - emitter.getCurrentTemp()) * emitter.heatTransfer();
            emitter.addTemp(exchange);

            float energyPerCell = -exchange / inBoundsCount;
            for (int i = 0; i < radius; i++) {
                for (int j = 0; j < radius; j++) {
                    if (world.inBounds(x + i, y + j)) {
                        addTemp(x + i, y + j, energyPerCell);
                    }
                }
            }
        });
    }

    private static void syncGpuDensityIfStale() {
        if (!gpuDensityStale) {
            return;
        }
        TempMapGpuHost host = gpuHost;
        if (host == null || !host.isInited()) {
            gpuDensityStale = false;
            return;
        }
        try {
            ensureCpuMirrorBuffers();
            host.downloadDensity(density);
        } catch (Exception e) {
            log.error("", e);
        }
        gpuDensityStale = false;
    }

    public static float getTempCell(int x, int y) {
        return temps[pos2index(x, y)];
    }

    public static float getTempCell(int x, int y, int radius) {
        float total = 0;
        int count = 0;
        for (int i = 0; i < radius; i++) {
            for (int j = 0; j < radius; j++) {
                if (world.inBounds(x + i, y + j)) {
                    total += temps[pos2index(x + i, y + j)];
                    count++;
                }
            }
        }
        return count == 0 ? 0 : total / count;
    }

    public static void addTemp(int x, int y, float temp) {
        if (!world.inBounds(x, y)) {
            return;
        }
        int idx = pos2index(x, y);
        temps[idx] += temp;
        if (tempsNext != null) {
            // Пишем и в back-буфер: иначе значение из фронта выбрасывается при swap.
            tempsNext[idx] += temp;
        }
        queueGpuTempCell(x, y);
        markAreaActive(x, y, 1);
    }

    public static void setTemp(int x, int y, float temp) {
        if (!world.inBounds(x, y)) {
            return;
        }
        int idx = pos2index(x, y);
        temps[idx] = temp;
        if (tempsNext != null) {
            tempsNext[idx] = temp;
        }
        queueGpuTempCell(x, y);
        markAreaActive(x, y, 1);
    }

    public static void stop() {
        if (scheduler != null) {
            scheduler.shutdown();
            try {
                scheduler.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                scheduler = null;
            }
        }
        if (gpuHost != null) {
            try {
                renderThread.submitAndWait(TemperatureMap::disposeGpu);
            } catch (Exception e) {
                log.error("", e);
            }
        }
    }

    @Override
    public void close() {
        stop();
    }

    public record Wind(float force, float angle) {
        public static final Wind CALM = new Wind(0f, 0f);

        public boolean isCalm() {
            return force < 0.001f;
        }
    }

    public static Wind getWind(int x, int y) {
        if (isFluidBoundary(x, y)) {
            return Wind.CALM;
        }
        ensureCpuMirrorBuffers();
        int idx = pos2index(x, y);
        float cvx = vx[idx];
        float cvy = vy[idx];
        float forceSq = cvx * cvx + cvy * cvy;
        if (forceSq < VELOCITY_CUTOFF * VELOCITY_CUTOFF) {
            return Wind.CALM;
        }
        float force = (float) Math.sqrt(forceSq);
        float angle = (float) Math.toDegrees(Math.atan2(cvy, cvx));
        if (angle < 0f) {
            angle += 360f;
        }
        return new Wind(force, angle);
    }

    public static long[] getBlockSolid() {
        return blockSolid;
    }

    public static long[] getBoundaryMask() {
        return boundaryMask;
    }

    public static short[] getCapProp() {
        return capProp;
    }

    public static byte[] getEmisProp() {
        return emisProp;
    }

    public static byte[] getAlbedoProp() {
        return albedoProp;
    }

    public static long[] getSurfProp() {
        return surfProp;
    }

    public static byte[] getSunFactorW() {
        return sunFactorW;
    }

    public static void setUseHeadlessBlockCache(boolean v) {
        useHeadlessBlockCache = v;
        if (v) {
            if (headlessBlockById == null) {
                headlessBlockById = new Int2ObjectOpenHashMap<>();
            }
        } else {
            headlessBlockById = null;
        }
    }

    public static float[] getTemps() {
        return temps;
    }

    public static float[] getDensity() {
        ensureCpuMirrorBuffers();
        return density;
    }

    public static float[] getVx() {
        ensureCpuMirrorBuffers();
        return vx;
    }

    public static float[] getVy() {
        ensureCpuMirrorBuffers();
        return vy;
    }

    public static float[] getDivergence() {
        ensureCpuMirrorBuffers();
        return divergence;
    }
}
