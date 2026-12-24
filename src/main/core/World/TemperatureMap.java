package core.World;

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
import core.content.entity.LivingEntity;
import core.g2d.GpuTimer;
import core.util.BatchScope;
import core.util.Config;
import core.util.Disposable;
import core.util.FixedBitset;
import core.util.ScopeProfiler;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

import static core.Global.*;
import static core.World.WorldGenerator.WorldGeneratorConstants.*;

// TODO Есть куда стремиться
//  1) Ветер не реализован
//  2) Формула хеттрансфера для сущностей уехала кудат
//  3) Решатель плох для взрывов
//  3) Плохо распространение температур во горизонтали "поток упирается в края пещеры"
public final class TemperatureMap implements Disposable {
    private static final Logger log = LogManager.getLogger("TherMap");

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

    static float[] temps;
    static float[] density;
    static float[] vx;
    static float[] vy;
    static float[] divergence;

    static long[] blockSolid;
    static long[] boundaryMask;

    // capacity in CAPACITY_SCALE units: actual capacity = capProp[idx] * CAPACITY_SCALE
    static short[] capProp;
    static short[] condRawProp;
    // Процент [0..255]
    static byte[] emisProp;
    static byte[] albedoProp;

    static byte[] sunFactorW;

    static boolean useHeadlessBlockCache = false;
    public static @Nullable Int2ObjectOpenHashMap<Block> headlessBlockById;

    private static @Nullable TherMapCpu cpuHost;
    private static @Nullable TherMapGpu gpuHost;

    private static float[] snapTempBuf;
    private static float[] snapRateBuf;
    private static int snapCap = 0;
    private static boolean snapPrimed = false;

    public static final int chunkShift = 5;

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

    static final float SOR_OMEGA = 1.8f;
    public static int SOR_MIN_ITERATIONS = 4;
    public static int SOR_MAX_ITERATIONS = 10;
    static final float FIRST_SOR_OMEGA = SOR_OMEGA;

    static final float BUOYANCY_K = 0.023f;
    public static float PRESSURE_K = 0.7f;
    static final float DAMPING = 0.99f;
    static final float DT = 0.1f;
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
    static final float PREDICT_VELOCITY_MULT = 3.0f;
    static final float CHUNK_SPREAD_TEMP_THRESHOLD = SLEEP_TEMP_THRESHOLD * 1.5f;

    static final float CONDUCTIVITY_SCALE = 0.8f / 170f;
    static final float CAPACITY_SCALE = 1f / 600f;
    static final float MIN_CAPACITY = 0.05f;
    private static final int FALLBACK_CAPACITY_UNITS = Math.round(1f / CAPACITY_SCALE);
    private static final int MIN_CAPACITY_UNITS = Math.round(MIN_CAPACITY / CAPACITY_SCALE);
    static final float COND_SKY = 0.1f;
    static final float COND_GROUND = 0.1f;

    static final float VELOCITY_DIFFUSION = 0.05f;

    static final float GRAVITY_STRENGTH = -0.002f;
    static final float COOLING_SLOPE = 0.005f;

    public static final float PRESSURE_GRAD = 0.5f * DT;

    public static long MAX_FRAME_BUDGET_NANOS = 90_000_000L;

    public static boolean SIMPLIFY_THERMAL = true;
    public static boolean SIMPLIFY_VELOCITY_ADVECTION = true;
    public static boolean SIMPLIFY_TEMPERATURE_ADVECTION = true;
    public static boolean SIMPLIFY_SOR = true;

    // Incremented on the tick thread (render thread in GPU mode, scheduler thread in CPU mode),
    // read by viewport sync from another thread.
    static final AtomicInteger frameCounter = new AtomicInteger();

    static int WORLD_WIDTH, WORLD_HEIGHT;

    static int chunksX, chunksY;
    /** Метки для следующего тика; сюда пишут и воркеры, и внешние потоки. */
    static long[] nextActiveChunks;
    /** Снимок меток, забранный из nextActiveChunks в начале тика (только тик-поток). */
    static long[] capturedChunks;
    static int[] activeChunkIndices;
    static int activeChunkCount;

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

    static int wrapX(int x) {
        int w = WORLD_WIDTH;
        int m = x % w;
        return m < 0 ? m + w : m;
    }

    static int adaptiveIterations(int activeDiameter) {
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

        short[] biomeTemps = new short[WORLD_WIDTH];
        short[] biomeBottoms = new short[WORLD_WIDTH];
        short[] biomeTops = new short[WORLD_WIDTH];
        for (int x = 0; x < WORLD_WIDTH; x++) {
            short surfaceY = world.surfaces[x];
            Biomes biome = world.getBiomes(x);
            biomeTemps[x] = (short) biome.getTemp();
            biomeBottoms[x] = (short) Math.max(0, surfaceY - 5);
            biomeTops[x] = (short) Math.min(WORLD_HEIGHT - 1, surfaceY + 10);
        }

        for (int y = 0; y < WORLD_HEIGHT; y++) {
            for (int x = 0; x < WORLD_WIDTH; x++) {
                boolean solid = world.isBlockType(x, y, Block.Type.SOLID);
                float temp = 20.0f;

                if (y >= biomeBottoms[x] && y <= biomeTops[x]) {
                    temp = biomeTemps[x];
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

    private static TherMapCpu ensureCpuHost() {
        TherMapCpu cpu = cpuHost;
        if (cpu == null) {
            cpu = new TherMapCpu();
            cpuHost = cpu;
        }
        return cpu;
    }

    public static void init() {
        WORLD_WIDTH = world.sizeX;
        WORLD_HEIGHT = world.sizeY;
        int length = WORLD_WIDTH * WORLD_HEIGHT;

        temps = new float[length];

        density = null;
        vx = null;
        vy = null;
        divergence = null;

        blockSolid = FixedBitset.createBitSet(length);
        boundaryMask = FixedBitset.createBitSet(length);

        capProp = new short[length];
        condRawProp = new short[length];
        emisProp = new byte[length];
        albedoProp = new byte[length];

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
        lastTickBackend = TickBackend.SKIPPED;
        cpuHost = null;
        TherMapGpu gpu = gpuHost;
        if (gpu != null) {
            gpu.resetForNewWorld();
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
            try {
                gpuMode = Boolean.TRUE.equals(renderThread.submitAndWait(TemperatureMap::initGpu));
            } catch (Throwable e) {
                log.error("", e);
            }
        }
        boolean useGpuSchedule = gpuMode;
        Application.log.info("TemperatureMap {}", useGpuSchedule
                ? "GPU mode (render thread), TemperatureMapOnCpu=false"
                : "CPU mode" + (onCpu ? " (TemperatureMapOnCpu=true)" : " (GPU unavailable)"));
        if (useGpuSchedule) {
            Application.log.info("TemperatureMap haze {}", HAZE_MODE == 2 ? "medium" : "high");
        } else {
            ensureCpuHost().ensureFallbackBuffers();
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

    public static void updateSurfaceColumn(int x) {
        TherMapGpu gpu = gpuHost;
        if (gpu != null) {
            gpu.queueSurfaceColumn(x);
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

        TherMapGpu gpu = gpuHost;
        if (gpu != null) {
            gpu.queueStaticCell(x, y);
        }
        markAreaActive(x, y, 1);
    }



    // region Кодировки

    private static byte toPercentByte(float percent) {
        return (byte) Math.clamp(Math.round(percent), 0, 255);
    }

    static float fromPercentByte(byte percent) {
        return Byte.toUnsignedInt(percent) / 100f;
    }

    private static byte toNormalizedByte(float value) {
        return (byte) Math.clamp(Math.round(value * 255f), 0, 255);
    }

    static float fromNormalizedByte(byte value) {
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
            return;
        }
        capProp[idx] = capacityUnits(block.thermalCapacity);
        condRawProp[idx] = (short) Math.clamp(Math.round(block.thermalConductivity),
                Short.MIN_VALUE, Short.MAX_VALUE);
        emisProp[idx] = toPercentByte(block.emissivity);
        albedoProp[idx] = toPercentByte(block.albedo);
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
        TherMapGpu host = gpuHost;
        if (host != null) {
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
     * Помечает чанки, пересекающиеся с прямоугольником {@code [startX,endX) x [startY,endY)},
     * расширенным на одну клетку в каждую сторону — ровно тот набор, который выставили бы
     * поблочные вызовы {@code markAreaActive(x, y, 1)} по каждой клетке прямоугольника
     * (отсюда и работали бы вызовы {@link #addTemp}). Мир замкнут по X, поэтому чанк за
     * правым краем заворачивается на левый — как в {@link #markAreaActive}.
     */
    static void markRectActive(int startX, int startY, int endX, int endY) {
        if (chunksX <= 0 || chunksY <= 0 || WORLD_WIDTH <= 0
                || startX >= endX || startY >= endY) {
            return;
        }
        int minCy = Math.clamp((startY - 1) >> chunkShift, 0, chunksY - 1);
        int maxCy = Math.clamp(endY >> chunkShift, 0, chunksY - 1);
        boolean coversWholeRing = (long) (endX - startX) + 2 >= WORLD_WIDTH;
        if (coversWholeRing) {
            for (int cy = minCy; cy <= maxCy; cy++) {
                for (int cx = 0; cx < chunksX; cx++) {
                    markChunkActive(cx, cy);
                }
            }
            return;
        }
        // Интервал по X — как в markAreaActive: колонки заворачиваются по модулю
        // WORLD_WIDTH. Сырой сдвиг вида endX >> chunkShift ошибся бы, когда ширина
        // мира не кратна размеру чанка: клетка у правого края достаёт через шов
        // до колонки 0 (чанк 0), а не до «чанка chunksX».
        int startCol = Math.floorMod(startX - 1, WORLD_WIDTH);
        int endCol = Math.floorMod(endX, WORLD_WIDTH);
        int startCx = startCol >> chunkShift;
        int endCx = endCol >> chunkShift;
        for (int cy = minCy; cy <= maxCy; cy++) {
            if (startCol > endCol) {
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
            TherMapGpu host = gpuHost;
            if (host == null) {
                TherMapCpu cpu = cpuHost;
                if (cpu != null && cpu.hasBackBuffers()) {
                    for (int i = 0; i < activeChunkCount; i++) {
                        cpu.mirrorChunkToBack(activeChunkIndices[i]);
                    }
                }
                activeChunkCount = 0;
            }
            return;
        }

        TherMapCpu cpu = cpuHost;
        if (cpu != null && cpu.hasBackBuffers()) {
            // Выпавшие чанки больше не пишутся в back-буфер, а swap чередовал бы
            // два исторических снимка. Зеркалим их, чтобы оба буфера совпали.
            for (int i = 0; i < activeChunkCount; i++) {
                int packed = activeChunkIndices[i];
                int idx = (packed >> 16) * chunksY + (packed & 0xFFFF);
                if (!FixedBitset.isSet(capturedChunks, idx)) {
                    cpu.mirrorChunkToBack(packed);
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

    public static void update(BatchScope scope) {
        long frameStartNanos = System.nanoTime();

        boolean simplifyThisFrame = simplifyNextFrame;
        if (!simplifyThisFrame) {
            simplifyThisFrame = (avgFrameTimeNs > MAX_FRAME_BUDGET_NANOS);
        }

        int tick = frameCounter.getAndIncrement();
        int currentParity = tick & 1;

        TherMapGpu gpu = gpuHost;
        if (gpu != null) {
            if (!gpu.pollReadbacksBeforeTick()) {
                // Previous viewport readback still in flight behind a deep GPU queue.
                // Skip the whole tick before anything is consumed; the next scheduled
                // tick retries once the fence signals.
                lastTickBackend = TickBackend.SKIPPED;
                return;
            }
        }

        // Single entity pass, after the harvest above in GPU mode: entities read a fresh
        // CPU mirror and their delta is applied exactly once per tick (also on the
        // gpuTick-failure CPU fallthrough below).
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
            lastTickBackend = TickBackend.SKIPPED;
            return;
        }

        if (gpu != null) {
            long prof = ScopeProfiler.begin();
            try {
                gpu.flushTempDirty();
            } finally {
                ScopeProfiler.end("cpu.flushTempDirty", prof);
            }
            if (gpu.tick(frameStartNanos, (tick + 1) & 3)) {
                lastTickBackend = TickBackend.GPU;
                accumFpsBookkeeping(frameStartNanos);
                return;
            }

            long profSync = ScopeProfiler.begin();
            try {
                gpu.syncDensityIfStale();
            } finally {
                ScopeProfiler.end("cpu.syncDensity", profSync);
            }
        }

        ensureCpuHost().update(scope, simplifyThisFrame, currentParity, gpu != null);
        lastTickBackend = TickBackend.CPU;
        accumFpsBookkeeping(frameStartNanos);
    }

    /// Фактический бэкенд последнего завершённого update(): GPU-тик, CPU-тик
    /// (в т.ч. fallback после неудачного GPU-тика) или пропуск (нет активных чанков /
    /// GPU backlog). Дебаггеру и телеметрии нельзя полагаться только на наличие gpuHost.
    public enum TickBackend { GPU, CPU, SKIPPED }

    private static volatile TickBackend lastTickBackend = TickBackend.SKIPPED;

    public static TickBackend lastTickBackend() {
        return lastTickBackend;
    }

    public record SorCellStats(int iterations, float omegaFirst, float omegaRest) {
        public static final SorCellStats NONE = new SorCellStats(0, Float.NaN, Float.NaN);
    }

    public static SorCellStats lastSorStats(int x, int y) {
        TickBackend backend = lastTickBackend;
        if (backend == TickBackend.SKIPPED || boundaryMask == null || WORLD_HEIGHT < 3) {
            return SorCellStats.NONE;
        }
        if (y < 1 || y >= WORLD_HEIGHT - 1) {
            return SorCellStats.NONE;
        }
        int wx = wrapX(x);
        int idx = y * WORLD_WIDTH + wx;
        if (FixedBitset.isSet(boundaryMask, idx)) {
            return SorCellStats.NONE;
        }
        if (backend == TickBackend.GPU) {
            TherMapGpu gpu = gpuHost;
            if (gpu == null || !gpu.lastSorCovers(wx, y)) {
                return SorCellStats.NONE;
            }
            return new SorCellStats(gpu.lastSorIterations(), gpu.lastSorOmegaFirst(), gpu.lastSorOmegaRest());
        }
        TherMapCpu cpu = cpuHost;
        if (cpu == null || !lastActiveChunkContains(wx, y)) {
            return SorCellStats.NONE;
        }
        return new SorCellStats(cpu.lastSorIterations(), cpu.lastSorOmegaFirst(), cpu.lastSorOmegaRest());
    }

    private static boolean lastActiveChunkContains(int x, int y) {
        if (activeChunkIndices == null || activeChunkCount == 0) {
            return false;
        }
        int cx = x >> chunkShift;
        int cy = y >> chunkShift;
        for (int i = 0; i < activeChunkCount; i++) {
            int packed = activeChunkIndices[i];
            if ((packed >> 16) == cx && (packed & 0xFFFF) == cy) {
                return true;
            }
        }
        return false;
    }

    public static TherMapGpu gpuHost() {
        return gpuHost;
    }

    public static void syncViewport(int minX, int minY, int rw, int rh) {
        TherMapGpu gpu = gpuHost;
        if (gpu != null) {
            gpu.syncViewport(minX, minY, rw, rh);
        }
    }

    public static int worldWidth() {
        return WORLD_WIDTH;
    }

    public static int worldHeight() {
        return WORLD_HEIGHT;
    }

    static void blendAvgFrameTime(long frameStartNanos) {
        long frameTime = System.nanoTime() - frameStartNanos;
        avgFrameTimeNs = avgFrameTimeNs * 0.9f + frameTime * 0.1f;
    }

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

    static void ensureCpuMirrorBuffers() {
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


    public static boolean initGpu() {
        if (gameSettings != null && gameSettings.render != null
                && gameSettings.render.effectsQuality != null) {
            HAZE_MODE = gameSettings.render.effectsQuality.hazeMode;
        }
        if (gpuHost != null && gpuHost.isInited()
                && gpuHost.width() == WORLD_WIDTH && gpuHost.height() == WORLD_HEIGHT) {
            return true;
        }
        disposeGpu();
        TherMapGpu host = null;
        try {
            host = new TherMapGpu();
            host.init(WORLD_WIDTH, WORLD_HEIGHT);
            gpuHost = host;
            return true;
        } catch (Throwable e) {
            // Throwable, а не Exception: отказ аллокации внутри init (например
            // OutOfMemoryError из Arena.allocate) — это Error, и он обязан
            // уходить в CPU-фолбэк ниже, а не убивать игру.
            log.error("", e);
            if (host != null) {
                try {
                    host.dispose();
                } catch (Throwable de) {
                    log.error("", de);
                }
            }
            gpuHost = null;
            return false;
        }
    }

    public static void disposeGpu() {
        // Ссылку сбрасываем ДО dispose: Error внутри dispose не должен оставить
        // статике мёртвый хост, который следующие запуски примут за живой.
        TherMapGpu gpu = gpuHost;
        gpuHost = null;
        if (gpu != null) {
            try {
                gpu.dispose();
            } catch (Throwable e) {
                log.error("", e);
            }
        }
        // Runs on the render thread: drop timer queries left over from the old world so
        // their results are not attributed to the next one.
        GpuTimer.reset();
    }


    private static volatile float[] publishedRate;
    private static volatile float[] publishedTemp;
    private static volatile boolean snapshotPublishingEnabled = true;

    private static float[] tempsPrevSnap;

    public static void setSnapshotPublishingEnabled(boolean enabled) {
        snapshotPublishingEnabled = enabled;
    }

    public static boolean isSnapshotPublishingEnabled() {
        return snapshotPublishingEnabled;
    }

    static void publishTempSnapshot() {
        if (!snapshotPublishingEnabled) {
            return;
        }
        int n = temps.length;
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


    private static void updateLivingEntity() {
        entityPool.forEachType(LivingEntity.class, emitter -> {
            if (!emitter.isEmitting()) {
                return;
            }
            int x = emitter.blockX();
            int y = emitter.blockY();
            int radius = emitter.heatRadius();
            markAreaActive(x, y, radius);

            int startX = Math.max(0, x);
            int endX = Math.min(WORLD_WIDTH, x + radius);
            int startY = Math.max(0, y);
            int endY = Math.min(WORLD_HEIGHT, y + radius);
            int inBoundsCount = Math.max(0, endX - startX) * Math.max(0, endY - startY);
            if (inBoundsCount == 0) {
                return;
            }

            float total = 0f;
            for (int cy = startY; cy < endY; cy++) {
                int row = cy * WORLD_WIDTH;
                for (int cx = startX; cx < endX; cx++) {
                    total += temps[row + cx];
                }
            }
            float avgTemp = total / inBoundsCount;

            float exchange = (avgTemp - emitter.getCurrentTemp()) * emitter.heatTransfer();
            emitter.addTemp(exchange);

            float energyPerCell = -exchange / inBoundsCount;
            addTempRect(startX, startY, endX, endY, energyPerCell);
        });
    }


    public static float getTempCell(int x, int y) {
        return temps[pos2index(x, y)];
    }

    public static float getTempCell(int x, int y, int radius) {
        int startX = Math.max(0, x);
        int endX = Math.min(WORLD_WIDTH, x + radius);
        int startY = Math.max(0, y);
        int endY = Math.min(WORLD_HEIGHT, y + radius);
        if (startX >= endX || startY >= endY) {
            return 0f;
        }
        float total = 0f;
        int count = 0;
        for (int cy = startY; cy < endY; cy++) {
            int row = cy * WORLD_WIDTH;
            for (int cx = startX; cx < endX; cx++) {
                total += temps[row + cx];
                count++;
            }
        }
        return count == 0 ? 0f : total / count;
    }

    public static void addTemp(int x, int y, float temp) {
        if (!world.inBounds(x, y)) {
            return;
        }
        int idx = pos2index(x, y);
        temps[idx] += temp;
        TherMapCpu cpu = cpuHost;
        if (cpu != null) {
            cpu.addTempBack(idx, temp);
        }
        TherMapGpu gpu = gpuHost;
        if (gpu != null) {
            gpu.queueTempCell(x, y);
        }
        markAreaActive(x, y, 1);
    }

    /**
     * Прибавляет {@code delta} ко всем клеткам прямоугольника {@code [startX,endX) x [startY,endY)}
     * одним проходом по области — при {@code delta != 0} эквивалент поблочных {@link #addTemp}
     * по температурам, back-буферу, GPU-очереди и помеченным чанкам, но без вызовов на
     * клетку: индекс строки считается один раз, строки обрабатываются непрерывным сложением,
     * back-буфер CPU и GPU-очередь грязных клеток получают цельные row-run'ы, а чанки
     * помечаются один раз на прямоугольник. Координаты за границами мира обрезаются, как
     * {@code addTemp} отбрасывает клетки вне мира. Нулевая прибавка — no-op: температуры не
     * меняются, поэтому будить чанки и заливать GPU незачем. Фронт перечитывается на каждой
     * строке, поэтому swap буферов посреди прямоугольника (вызов не с тик-потока) не разведёт
     * фронт и back-буфер: каждая строка приземлится в оба буфера, как при поблочном addTemp.
     */
    public static void addTempRect(int startX, int startY, int endX, int endY, float delta) {
        if (delta == 0f) {
            return;
        }
        int x0 = Math.max(startX, 0);
        int x1 = Math.min(endX, WORLD_WIDTH);
        int y0 = Math.max(startY, 0);
        int y1 = Math.min(endY, WORLD_HEIGHT);
        if (x0 >= x1 || y0 >= y1) {
            return;
        }
        TherMapCpu cpu = cpuHost;
        TherMapGpu gpu = gpuHost;
        int rowLen = x1 - x0;
        for (int y = y0; y < y1; y++) {
            int rowStart = y * WORLD_WIDTH + x0;
            float[] t = temps;
            for (int i = rowStart, rowEnd = rowStart + rowLen; i < rowEnd; i++) {
                t[i] += delta;
            }
            if (cpu != null) {
                cpu.addTempBackRange(rowStart, rowLen, delta);
            }
            if (gpu != null) {
                gpu.queueTempRun(rowStart, rowLen);
            }
        }
        markRectActive(x0, y0, x1, y1);
    }

    public static void setTemp(int x, int y, float temp) {
        if (!world.inBounds(x, y)) {
            return;
        }
        int idx = pos2index(x, y);
        temps[idx] = temp;
        TherMapCpu cpu = cpuHost;
        if (cpu != null) {
            cpu.setTempBack(idx, temp);
        }
        TherMapGpu gpu = gpuHost;
        if (gpu != null) {
            gpu.queueTempCell(x, y);
        }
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

    public static float[] getTemps() {
        return temps;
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

    // region Ленивые копии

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

    // endregion
}
