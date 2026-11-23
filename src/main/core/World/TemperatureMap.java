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
import core.Time;
import core.World.Weather.Sun;
import core.World.WorldGenerator.Biomes;
import core.WorldPart;
import core.content.blocks.Block;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import core.content.entity.LivingEntity;
import core.math.MathUtil;
import core.util.BatchScope;
import core.util.Config;
import core.util.Disposable;

import static core.Global.*;
import static core.World.WorldGenerator.WorldGeneratorConstants.*;

//todo есть куда стремиться
//а еще есть быстрая гпу версия, но она фризит рендер
//тут надо что то/кто то умное
//todo формула хеттрансфера для сущностей уехала кудат
public final class TemperatureMap implements Disposable {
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

    private static byte[] blockSolid;
    private static byte[] boundaryMask;

    static float[] capProp;
    static float[] condProp;
    static float[] condRawProp;
    static float[] emisProp;
    static float[] albedoProp;
    static float[] sunFactorW;

    static byte[] surfProp;

    static boolean useHeadlessBlockCache = false;
    public static final Int2ObjectOpenHashMap<Block> headlessBlockById = new Int2ObjectOpenHashMap<>();

    public static boolean USE_GPU_THERMAL = false;
    private static TempMapGpuHost gpuHost;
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
    public static int HAZE_MODE = 1;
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

    private static int frameCounter = 0;

    private static int WORLD_WIDTH;
    private static int WORLD_HEIGHT;
    private static int chunksX;
    private static int chunksY;
    private static boolean[] activeChunks;
    private static boolean[] nextActiveChunks;
    private static int[] activeChunkIndices;
    private static volatile int activeChunkCount = 0;

    public static int fps = 0, targetFPS = 10, accumFPS = 0;
    public static float temperatureDt = 0f;

    private static double tickDtSeconds = 0.1;
    private static long lastSwapFPS = System.currentTimeMillis();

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
                density[pos2index(x, y)] = 1.0f;
                refreshPropsCell(x, y, world.getBlock(x, y));
            }
        }

//        int total = 550;
//        long delta = 0;
//        int w = 0;
//        var scope = new BatchScope(world.genPool);
//        for (int i = 0; i < total; i++) {
//            long a = System.nanoTime();
//            if (i % 2 == 0) {
//                Debug.saveTemp("Temp" + w, scope);
//                w++;
//            }
//            update(scope);
//            System.out.println((System.nanoTime() - a) / 1_000_000f);
//            delta += (System.nanoTime() - a);
//        }
//
//        double numb = (double) delta / total / 1_000_000f;
//        System.out.println(numb + " | " + (1000 / numb));
//
//        Debug.saveTemp("Temp", scope);
//        Debug.saveWindForce("Power", scope);
//        Debug.saveWindDirection("Dir", scope);
    }

    public static void init() {
        WORLD_WIDTH = world.sizeX;
        WORLD_HEIGHT = world.sizeY;
        int length = WORLD_WIDTH * WORLD_HEIGHT;

        temps = new float[length];
        tempsNext = new float[length];

        density = new float[length];

        vx = new float[length];
        vxNext = new float[length];

        vy = new float[length];
        vyNext = new float[length];

        divergence = new float[length];

        blockSolid = new byte[length];
        boundaryMask = new byte[length];

        capProp = new float[length];
        condProp = new float[length];
        condRawProp = new float[length];
        emisProp = new float[length];
        albedoProp = new float[length];
        surfProp = new byte[length];

        sunFactorW = new float[WORLD_WIDTH];

        int chunkSize = 1 << chunkShift;
        chunksX = (WORLD_WIDTH + chunkSize - 1) >> chunkShift;
        chunksY = (WORLD_HEIGHT + chunkSize - 1) >> chunkShift;
        int chunkCount = chunksX * chunksY;

        activeChunks = new boolean[chunkCount];
        nextActiveChunks = new boolean[chunkCount];
        activeChunkIndices = new int[chunkCount];
        activeChunkCount = 0;
        snapPrimed = false;
        gpuTempDirtyCount = 0;
        gpuStaticDirtyCount = 0;
        gpuDensityStale = false;
        gpuStaticDirty = true;
        if (gpuHost != null) {
            try {
                gpuHost.invalidate();
            } catch (Exception e) {
                Application.log.error(e);
            }
        }
    }

    public static void start() {
        if (scheduler != null) {
            scheduler.shutdown();
        }

        BatchScope scope = new BatchScope(world.genPool);

        boolean onCpu = Config.getBoolean("TemperatureMapOnCpu", false);
        boolean gpuMode = false;
        if (!onCpu) {
            if (renderThread == null) {
                Application.log.warn("TemperatureMap GPU requested but render thread is null; CPU fallback");
            } else {
                try {
                    gpuMode = Boolean.TRUE.equals(renderThread.submit(TemperatureMap::initGpu)
                            .get(60, TimeUnit.SECONDS));
                } catch (Exception e) {
                    Application.log.error(e);
                }
            }
        }
        boolean useGpuSchedule = gpuMode;
        Application.log.info("TemperatureMap " + (useGpuSchedule
                ? "GPU mode (render thread), TemperatureMapOnCpu=false"
                : "CPU mode" + (onCpu ? " (TemperatureMapOnCpu=true)" : " (GPU unavailable)")));
        if (useGpuSchedule) {
            Application.log.info("TemperatureMap haze " + (HAZE_MODE == 2 ? "medium" : "high"));
        }

        scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            private AtomicInteger threadId = new AtomicInteger(0);

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "TemperatureMap-Update-" + threadId.getAndIncrement());
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((thread, e) -> {
                    Application.log.error(e);
                });
                return t;
            }
        });

        scheduler.scheduleAtFixedRate(() -> {
            if (SIM_PAUSED.get()) {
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
        update(scope);
        tickDtSeconds = (System.nanoTime() - tickStartNs) / 1_000_000_000.0;
        accumFPS++;
        long now = System.currentTimeMillis();
        if (now - lastSwapFPS >= 1000) {
            lastSwapFPS = now;
            fps = accumFPS;
            accumFPS = 0;
        }
    }

    public static void updateBlock(int x, int y, Block block) {
        if (block == null) {
            block = Block.AIR;
        }
        if (useHeadlessBlockCache) {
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
        if (useHeadlessBlockCache) {
            int id = Short.toUnsignedInt(world.tiles[world.pos2index(x, y)]);
            Block cached = headlessBlockById.get(id);
            if (cached != null) {
                return cached;
            }
        }
        return world.getBlock(x, y);
    }

    static void markGpuStaticDirty() {
        gpuStaticDirty = true;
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

    static void refreshPropsCell(int x, int y, Block block) {
        int idx = pos2index(x, y);
        boolean solid = block != null && block.type == Block.Type.SOLID;
        blockSolid[idx] = solid ? (byte) 1 : 0;
        boundaryMask[idx] = (y <= 0 || y >= WORLD_HEIGHT - 1 || solid) ? (byte) 1 : 0;
        if (block == null) {
            capProp[idx] = 1f;
            condProp[idx] = 0f;
            condRawProp[idx] = 0f;
            emisProp[idx] = 1f;
            albedoProp[idx] = 0.15f;
            surfProp[idx] = 0;
            return;
        }
        capProp[idx] = blockCapacityOf(block.thermalCapacity);
        condProp[idx] = CONDUCTIVITY_SCALE * block.thermalConductivity;
        condRawProp[idx] = block.thermalConductivity;
        emisProp[idx] = block.emissivity / 100.0f;
        albedoProp[idx] = block.albedo / 100.0f;
        int surfaceY = world.surfaces[wrapX(x)];
        surfProp[idx] = (solid && y == surfaceY - 1) ? (byte) 1 : 0;
    }

    static float faceConductanceRaw(float kA, float capA, float kB, float capB) {
        float rawK = CONDUCTIVITY_SCALE * (kA + kB) * 0.5f;
        float maxK = 0.25f * Math.min(capA, capB) / DT;
        return Math.min(rawK, maxK);
    }

    static float faceConductance(float condA, float capA, float condB, float capB) {
        float rawK = (condA + condB) * 0.5f;
        float maxK = 0.25f * Math.min(capA, capB) / DT;
        return Math.min(rawK, maxK);
    }

    static void recomputeSunFactors() {
        float effectiveWidth = WORLD_WIDTH - COPY_SIZE;
        float twoPi = 2.0f * (float) Math.PI;
        for (int x = 0; x < WORLD_WIDTH; x++) {
            float deltaX = (float) (Sun.globalTime - x);
            float angle = (deltaX / effectiveWidth) * twoPi;
            float cosAngle = (float) Math.cos(angle);
            float angleFactor = (float) Math.acos(cosAngle) / (float) Math.PI;
            sunFactorW[x] = 1.0f - angleFactor;
        }
        TempMapGpuHost host = gpuHost;
        if (USE_GPU_THERMAL && host != null && host.isInited()) {
            host.uploadSunFactors(sunFactorW);
        }
    }

    static float sunFactorAt(int x) {
        return sunFactorW[wrapX(x)];
    }

    public static void markChunkActive(int cx, int cy) {
        cx = (cx + chunksX) % chunksX;
        if (cy >= 0 && cy < chunksY) {
            nextActiveChunks[cx * chunksY + cy] = true;
        }
    }

    public static void markAreaActive(int x, int y, int radiusBlocks) {
        int minCx = (wrapX(x - radiusBlocks) >> chunkShift);
        int maxCx = (wrapX(x + radiusBlocks) >> chunkShift);
        if (maxCx < minCx) {
            for (int cx = 0; cx < chunksX; cx++) {
                int minCy = Math.clamp((y - radiusBlocks) >> chunkShift, 0, chunksY - 1);
                int maxCy = Math.clamp((y + radiusBlocks) >> chunkShift, 0, chunksY - 1);
                for (int cy = minCy; cy <= maxCy; cy++) {
                    markChunkActive(cx, cy);
                }
            }
        } else {
            int minCy = Math.clamp((y - radiusBlocks) >> chunkShift, 0, chunksY - 1);
            int maxCy = Math.clamp((y + radiusBlocks) >> chunkShift, 0, chunksY - 1);
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cy = minCy; cy <= maxCy; cy++) {
                    markChunkActive(cx, cy);
                }
            }
        }
    }

    private static void prepareActiveChunks() {
        boolean hasNext = false;
        for (boolean b : nextActiveChunks) {
            if (b) {
                hasNext = true;
                break;
            }
        }

        if (hasNext) {
            Arrays.fill(activeChunks, false);
            activeChunkCount = 0;

            for (int cx = 0; cx < chunksX; cx++) {
                for (int cy = 0; cy < chunksY; cy++) {
                    if (nextActiveChunks[cx * chunksY + cy]) {
                        int idx = cx * chunksY + cy;
                        if (!activeChunks[idx]) {
                            activeChunks[idx] = true;
                            activeChunkIndices[activeChunkCount++] = (cx << 16) | cy;
                        }
                    }
                }
            }
            Arrays.fill(nextActiveChunks, false);
        }
    }

    static float blockCapacity(Block block) {
        float cap = block.thermalCapacity;
        return cap > 0f ? Math.max(cap * CAPACITY_SCALE, MIN_CAPACITY) : 1f;
    }

    static float getFaceConductance(Block blockA, Block blockB) {
        float rawK = CONDUCTIVITY_SCALE * (blockA.thermalConductivity + blockB.thermalConductivity) * 0.5f;
        float maxK = 0.25f * Math.min(blockCapacity(blockA), blockCapacity(blockB)) / DT;
        return Math.min(rawK, maxK);
    }

    private static float sampleWithCorrection(float[] field, int idx, int x, int y, double rayX, float rayY, boolean useSolidFallback, float fallback) {
        int sampleX = Math.floorMod((int) rayX, WORLD_WIDTH);
        int sampleY = Math.clamp((int) rayY, 0, WORLD_HEIGHT - 1);

        if (blockSolid[y * WORLD_WIDTH + wrapX(sampleX)] == 1) {
            rayX = x;
        }
        if (blockSolid[sampleY * WORLD_WIDTH + x] == 1) {
            rayY = y;
        }

        int finalSampleX = Math.floorMod((int) rayX, WORLD_WIDTH);
        int finalSampleY = Math.clamp((int) rayY, 0, WORLD_HEIGHT - 1);
        if (blockSolid[finalSampleY * WORLD_WIDTH + wrapX(finalSampleX)] == 1) {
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

        float v00 = (useSolidFallback && blockSolid[i00] == 1) ? fallback : field[i00];
        float v01 = (useSolidFallback && blockSolid[i01] == 1) ? fallback : field[i01];
        float v10 = (useSolidFallback && blockSolid[i10] == 1) ? fallback : field[i10];
        float v11 = (useSolidFallback && blockSolid[i11] == 1) ? fallback : field[i11];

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
                        if (boundaryMask[idx] == 1) {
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
                        float pL = boundaryMask[idxL] == 1 ? density[idx] : density[idxL];
                        float pR = boundaryMask[idxR] == 1 ? density[idx] : density[idxR];
                        float pD = boundaryMask[idxD] == 1 ? density[idx] : density[idxD];
                        float pU = (y + stepH >= WORLD_HEIGHT) ? 0f : (boundaryMask[idxU] == 1 ? density[idx] : density[idxU]);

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

        updateLivingEntity();
        prepareActiveChunks();
        if (activeChunkCount == 0) {
            avgFrameTimeNs = 0f;
            consecutiveGoodFrames = 0;
            simplifyNextFrame = false;
            return;
        }

        if (USE_GPU_THERMAL) {
            gpuTickStartNs = frameStartNanos;
            updateLivingEntityGpuFlush();
            TempMapGpuHost host = gpuHost;
            if (host != null && host.isInited()) {
                flushGpuTempDirty(host);
            } else {
                gpuTempDirtyCount = 0;
                gpuStaticDirtyCount = 0;
            }
            if (gpuTick()) {
                accumFpsBookkeeping(frameStartNanos);
                return;
            }

            syncGpuDensityIfStale();
        }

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

                        boolean isSolidA = blockSolid[idx] == 1;
                        float capA = capProp[idx];
                        float condA = condRawProp[idx];
                        float tempA = temps[idx];
                        float totalFlux = 0f;

                        if (!cellThermalSimplified) {
                            totalFlux += faceConductanceRaw(condA, capA, condRawProp[idxL], capProp[idxL]) * (temps[idxL] - tempA);
                            totalFlux += faceConductanceRaw(condA, capA, condRawProp[idxR], capProp[idxR]) * (temps[idxR] - tempA);

                            if (y >= 1) {
                                int idxD = (y - 1) * WORLD_WIDTH + wx;
                                totalFlux += faceConductanceRaw(condA, capA, condRawProp[idxD], capProp[idxD]) * (temps[idxD] - tempA);
                            } else {
                                totalFlux -= COND_GROUND * tempA;
                            }
                            if (y + 1 < WORLD_HEIGHT) {
                                int idxU = (y + 1) * WORLD_WIDTH + wx;
                                totalFlux += faceConductanceRaw(condA, capA, condRawProp[idxU], capProp[idxU]) * (temps[idxU] - tempA);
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

                        if (surfProp[idx] == 1) {
                            Block block = resolveBlock(wx, y);
                            if (block == null) {
                                block = Block.AIR;
                            }

                            if (USE_RADIATIVE_COOLING) {
                                float emissivity = emisProp[idx];
                                float T_kelvin = Math.max(currentT + 270.0f, 1.0f);
                                float T2 = T_kelvin * T_kelvin;
                                float T4 = T2 * T2;
                                float T_ref4 = RADIATIVE_T_REF * RADIATIVE_T_REF * RADIATIVE_T_REF * RADIATIVE_T_REF;
                                float normalized = T4 / T_ref4;
                                float cooling = RADIATIVE_COOLING_RATE * emissivity * normalized * DT;
                                currentT = Math.max(currentT - cooling, SPACE_TEMP);
                            }

                            if (USE_SOLAR_HEATING) {
                                float albedo = albedoProp[idx];
                                float sunFactor = sunFactorW[x];
                                float heatGain = SOLAR_FLUX * (1.0f - albedo) * sunFactor * DT;
                                float heatCapacity = Math.max((float)block.thermalCapacity * 1000.0f, 1.0f);
                                currentT += heatGain / heatCapacity;
                            }
                        }
                        tempsNext[idx] = currentT;

                        if (boundaryMask[idx] == 1) {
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
                            if (boundaryMask[idxL] == 0) {
                                vxSum += vx[idxL] * VELOCITY_DIFFUSION;
                                vySum += vy[idxL] * VELOCITY_DIFFUSION;
                                vCount += VELOCITY_DIFFUSION;
                            }
                            if (boundaryMask[idxR] == 0) {
                                vxSum += vx[idxR] * VELOCITY_DIFFUSION;
                                vySum += vy[idxR] * VELOCITY_DIFFUSION;
                                vCount += VELOCITY_DIFFUSION;
                            }
                            if (y > 0 && boundaryMask[yRowD + wx] == 0) {
                                vxSum += vx[yRowD + wx] * VELOCITY_DIFFUSION;
                                vySum += vy[yRowD + wx] * VELOCITY_DIFFUSION;
                                vCount += VELOCITY_DIFFUSION;
                            }
                            if (y < WORLD_HEIGHT - 1 && boundaryMask[yRowU + wx] == 0) {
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
                        if (y > 0 && blockSolid[yRowD + wx] == 1 && nextVy < 0f) {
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
                    if (boundaryMask[idx] == 0 &&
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
                    if (boundaryMask[idx] == 0 &&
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
                        if (boundaryMask[idx] == 0 &&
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
                        if (boundaryMask[idx] == 0 &&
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
                            if (boundaryMask[idx] == 1) {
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
                                float vxL = boundaryMask[idxL] == 1 ? 0f : vx[idxL];
                                float vxR = boundaryMask[idxR] == 1 ? 0f : vx[idxR];
                                dVx = vxR - vxL;
                                float vyD = boundaryMask[idxD] == 1 ? 0f : vy[idxD];
                                float vyU = (y + stepH >= WORLD_HEIGHT || boundaryMask[idxU] == 1) ? 0f : vy[idxU];
                                dVy = vyU - vyD;
                            } else {
                                if (boundaryMask[idxR] == 1) {
                                    dVx = boundaryMask[idxL] == 1 ? 0f : (vx[idx] - vx[idxL]);
                                } else if (boundaryMask[idxL] == 1) {
                                    dVx = vx[idxR] - vx[idx];
                                } else {
                                    dVx = vx[idxR] - vx[idxL];
                                }
                                if (y + stepH >= WORLD_HEIGHT || boundaryMask[idxU] == 1) {
                                    dVy = boundaryMask[idxD] == 1 ? 0f : vy[idx] - vy[idxD];
                                } else if (boundaryMask[idxD] == 1) {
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
                            if (boundaryMask[idx] == 1) {
                                continue;
                            }

                            int stepH = 1;
                            int leftX = wrapX(x - stepH);
                            int rightX = wrapX(x + stepH);
                            int idxL = yRow + leftX;
                            int idxR = yRow + rightX;
                            int idxD = Math.max(0, y - stepH) * WORLD_WIDTH + wx;
                            int idxU = Math.min(WORLD_HEIGHT - 1, y + stepH) * WORLD_WIDTH + wx;
                            float pL = boundaryMask[idxL] == 1 ? density[idx] : density[idxL];
                            float pR = boundaryMask[idxR] == 1 ? density[idx] : density[idxR];
                            float pD = boundaryMask[idxD] == 1 ? density[idx] : density[idxD];
                            float pU = (y + stepH >= WORLD_HEIGHT) ? 0f : (boundaryMask[idxU] == 1 ? density[idx] : density[idxU]);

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

                        if (blockSolid[idx] == 1 || boundaryMask[idx] == 1) {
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
                                if (blockSolid[srcIdx] == 1) {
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
                                tempsNext[idx] = blockSolid[srcIdx] == 1 ? temps[idx] : temps[srcIdx];
                            } else {
                                tempsNext[idx] = sampleWithCorrection(temps, idx, x, y, rayX, rayY, true, temps[idx]);
                            }

                            if (SIMPLIFY_VELOCITY_ADVECTION) {
                                int srcX = Math.floorMod((int)(x - vxHere * DT + 0.5f), WORLD_WIDTH);
                                int srcY = Math.clamp((int)(y - vyHere * DT + 0.5f), 1, WORLD_HEIGHT - 2);
                                int srcIdx = srcY * WORLD_WIDTH + srcX;
                                if (blockSolid[srcIdx] == 1) {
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
        try {
            host.ensureShaders();
            if (gpuStaticDirty) {
                uploadGpuStatic(host);
                gpuStaticDirty = false;
                gpuStaticDirtyCount = 0;
            } else if (gpuStaticDirtyCount > 0) {
                flushGpuStaticCells(host);
            }
            if (!host.isResident()) {
                host.uploadDynamic(temps, vx, vy, density, divergence);
            }
            recomputeSunFactors();

            if (HAZE_MODE == 2) {
                host.dispatchHazeMedium(host.kernel("hazeMedium"), HAZE_DELTA_HOLD, HAZE_AGE_MAX, frameCounter & 3, HAZE_PREV_OFFSET, HAZE_PREV_SCALE);
            }

            host.dispatchThermalK(host.kernel("thermalBuoyancy"), DT,
                    new TempMapGpuHost.ThermalConsts(BUOYANCY_K, USE_GRAVITY ? GRAVITY_STRENGTH : 0f,
                            DAMPING, DISABLE_VELOCITY_DIFFUSION ? 0f : VELOCITY_DIFFUSION,
                            VELOCITY_CUTOFF, COND_SKY, COND_GROUND, 0f, SPACE_TEMP,
                            CONDUCTIVITY_SCALE, CAPACITY_SCALE,
                            USE_COOLING ? 1 : 0,
                            USE_ATMOSPHERIC_COOLING ? 1 : 0,
                            ATMOSPHERIC_COOLING_RATE / (WORLD_HEIGHT / 1000.0f),
                            USE_RADIATIVE_COOLING ? 1 : 0,
                            RADIATIVE_COOLING_RATE,
                            RADIATIVE_T_REF * RADIATIVE_T_REF * RADIATIVE_T_REF * RADIATIVE_T_REF,
                            USE_SOLAR_HEATING ? 1 : 0,
                            SOLAR_FLUX,
                            DISABLE_VELOCITY_DIFFUSION ? 1 : 0),
                    COOLING_SLOPE, 1);

            host.swap();

            runGpuPressureAndAdvection(host);

            host.swap();

            if (HAZE_MODE == 1) {
                host.dispatchHazeEma(host.kernel("hazeEma"), (float) (1.0 - Math.exp(-DT / HAZE_TAU_SECONDS)), HAZE_VAR_CLAMP, HAZE_HOLD_SIGMA, HAZE_HOLD_TICKS);
            }

            if (GPU_FULL_READBACK) {
                host.downloadCurrent(temps, vx, vy);
                gpuDensityStale = true;
                gpuTempDirtyCount = 0;
                publishTempSnapshotLazy();
            }
            long frameTime = System.nanoTime() - gpuTickStartNs;
            avgFrameTimeNs = avgFrameTimeNs * 0.9f + frameTime * 0.1f;
            return true;
        } catch (Exception e) {
            Application.log.error(e);
            return false;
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
        if (!USE_GPU_THERMAL || gpuHost == null || !gpuHost.isInited() || GPU_FULL_READBACK) {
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
        gpuHost.readbackTempRegion(clampedX, clampedY, clampedW, clampedH, temps, w, clampedY * w + clampedX);
    }

    private static void flushGpuStaticCells(TempMapGpuHost host) {
        int count = gpuStaticDirtyCount;
        gpuStaticDirtyCount = 0;
        for (int k = 0; k < count; k++) {
            int idx = gpuStaticDirtyIdx[k];
            if (idx < 0 || idx >= blockSolid.length) {
                continue;
            }
            host.uploadStaticCell(idx, blockSolid[idx], boundaryMask[idx],
                    Math.round(condProp[idx] / CONDUCTIVITY_SCALE),
                    Math.round(capProp[idx] / CAPACITY_SCALE), surfProp[idx],
                    emisProp[idx], albedoProp[idx]);
        }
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
            host.uploadDynamic(temps, vx, vy, density, divergence);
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

    private static void copyPlane(float[] dst, float[] src) {
        System.arraycopy(src, 0, dst, 0, src.length);
    }

    private static void uploadGpuStatic(TempMapGpuHost host) {
        int n = WORLD_WIDTH * WORLD_HEIGHT;
        int[] cond = new int[n];
        int[] cap = new int[n];
        int[] surf = new int[n];
        for (int i = 0; i < n; i++) {
            cond[i] = Math.round(condProp[i] / CONDUCTIVITY_SCALE);
            cap[i] = Math.round(capProp[i] / CAPACITY_SCALE);
            surf[i] = surfProp[i];
        }
        int[] surfs = (world != null && world.surfaces != null) ? world.surfaces : null;
        host.uploadStatic(blockSolid, boundaryMask, cond, cap, surf, surfs);
        host.uploadStaticOptics(emisProp, albedoProp);
        host.uploadSunFactors(sunFactorW);
    }

    private static void runGpuPressureAndAdvection(TempMapGpuHost host) {
        TempMapGpuHost.PressureConsts pc = TempMapGpuHost.PressureConsts.current();
        host.dispatchPrePressureK(host.kernel("prePressure"), pc);
        int activeDiameter = estimateActiveDiameter();
        int iterations = adaptiveIterations(Math.max(activeDiameter, 64));
        for (int iter = 0; iter < iterations; iter++) {
            float omega = (iter == 0) ? FIRST_SOR_OMEGA : SOR_OMEGA;
            host.dispatchSorK(host.kernel("sor"), omega, 0);
            host.dispatchSorK(host.kernel("sor"), omega, 1);
        }
        host.dispatchGradientK(host.kernel("pressureGradient"), DT, PRESSURE_GRAD);
        host.swapVxVy();
        host.dispatchAdvectionK(host.kernel("advection"), DT);
    }

    private static int estimateActiveDiameter() {
        if (activeChunkCount == 0) {
            return 64;
        }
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
        return Math.max((maxCx - minCx + 1) << chunkShift, (maxCy - minCy + 1) << chunkShift);
    }

    public static boolean initGpu() {
        GameSettings.EffectsQuality quality = gameSettings != null && gameSettings.render != null ? gameSettings.render.effectsQuality : null;
        HAZE_MODE = quality == GameSettings.EffectsQuality.MEDIUM ? 2 : 1;
        if (gpuHost != null && gpuHost.isInited()
                && gpuHost.width() == WORLD_WIDTH && gpuHost.height() == WORLD_HEIGHT) {
            return true;
        }
        disposeGpu();
        try {
            TempMapGpuHost host = new TempMapGpuHost();
            host.init(WORLD_WIDTH, WORLD_HEIGHT);
            host.ensureShaders();
            gpuHost = host;
            USE_GPU_THERMAL = true;
            gpuStaticDirty = true;
            gpuTempDirtyCount = 0;
            gpuStaticDirtyCount = 0;
            gpuDensityStale = false;
            return true;
        } catch (Exception e) {
            Application.log.error(e);
            gpuHost = null;
            USE_GPU_THERMAL = false;
            return false;
        }
    }

    public static void disposeGpu() {
        USE_GPU_THERMAL = false;
        if (gpuHost != null) {
            try {
                gpuHost.dispose();
            } catch (Exception e) {
                Application.log.error(e);
            }
            gpuHost = null;
        }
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
        if (tickDtSeconds > 0.0) {
            return tickDtSeconds;
        }
        if (temperatureDt > 0f) {
            return temperatureDt;
        }
        return 1.0 / Time.ONE_SECOND;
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

    private static void updateLivingEntityGpuFlush() {
        updateLivingEntity();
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

    public static float getRawPressure(int x, int y) {
        syncGpuDensityIfStale();
        return density[pos2index(x, y)];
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
            host.downloadDensity(density);
        } catch (Exception e) {
            Application.log.error(e);
        }
        gpuDensityStale = false;
    }

    @Deprecated
    public static float getPressure(int x, int y) {
        return getRawPressure(x, y);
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
        temps[pos2index(x, y)] += temp;
        queueGpuTempCell(x, y);
        markAreaActive(x, y, 1);
    }

    public static void setTemp(int x, int y, float temp) {
        if (!world.inBounds(x, y)) {
            return;
        }
        temps[pos2index(x, y)] = temp;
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
        if (renderThread != null && (USE_GPU_THERMAL || gpuHost != null)) {
            try {
                renderThread.submit(TemperatureMap::disposeGpu).get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                Application.log.error(e);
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

    public static byte[] getBlockSolid() {
        return blockSolid;
    }

    public static byte[] getBoundaryMask() {
        return boundaryMask;
    }

    public static float[] getCapProp() {
        return capProp;
    }

    public static float[] getCondProp() {
        return condProp;
    }

    public static float[] getEmisProp() {
        return emisProp;
    }

    public static float[] getAlbedoProp() {
        return albedoProp;
    }

    public static byte[] getSurfProp() {
        return surfProp;
    }

    public static float[] getSunFactorW() {
        return sunFactorW;
    }

    public static void setUseHeadlessBlockCache(boolean v) {
        useHeadlessBlockCache = v;
    }

    public static float[] getTemps() {
        return temps;
    }

    public static float[] getDensity() {
        return density;
    }

    public static float[] getVx() {
        return vx;
    }

    public static float[] getVy() {
        return vy;
    }

    public static float[] getDivergence() {
        return divergence;
    }
}
