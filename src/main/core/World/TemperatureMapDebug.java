package core.World;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.GraphicsEnvironment;
import java.awt.Toolkit;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.FontMetrics;
import java.awt.image.BufferedImage;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.imageio.ImageIO;
import javax.swing.AbstractAction;
import javax.swing.ActionMap;
import javax.swing.InputMap;
import javax.swing.JComponent;
import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;

import core.GameState;
import core.Global;
import core.assets.AssetsManager;
import core.content.blocks.Block;
import core.g2d.Atlas;
import core.g2d.GpuTimer;
import core.util.BatchScope;
import core.util.FixedBitset;
import core.util.ScopeProfiler;

import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.opengl.GL;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

import static core.Global.content;
import static core.Global.world;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL46.GL_RENDERER;
import static org.lwjgl.opengl.GL46.GL_VERSION;
import static org.lwjgl.opengl.GL46.glGetString;
import static org.lwjgl.system.MemoryUtil.NULL;

/// Отдельный headless-дебаггер для TemperatureMap.
///
/// По умолчанию работает в CPU-режиме без OpenGL/GLFW:
///  * поднять контент и фейковый атлас (нужен только для размеров текстур при загрузке блоков);
///  * построить синтетический мир или прочитать дамп реального мира, сохранённый игрой
///    ([WorldDump]) и инициализировать TemperatureMap в CPU-режиме;
///  * прогнать N тиков, каждый `every`-й тик отправить кадр в ffmpeg (mp4), сохранить
///    несколько PNG-снимков и/или показать realtime-окно;
///  * быть общим фикстур-хелпером для JUnit-тестов TemperatureMap.
///
/// С флагом `--gpu` симуляция запускается на GPU-хосте ([TherMapGpu]) через скрытое
/// OpenGL 4.6 окно GLFW на главном потоке (как в PrecisionBenchmark); недоступен GPU —
/// дебаггер честно откатывается в CPU. В realtime-окне и в логе фактический бэкенд
/// помечается `[GPU]`/`[CPU]`.
///
/// Запуск:
///   ./gradlew runTemperatureDebug
///   ./gradlew runTemperatureDebug -PdebugArgs="--scenario real --window"
///   ./gradlew runTemperatureDebug -PdebugArgs="--scenario real --window --gpu"
/// или напрямую java с classpath main.
public final class TemperatureMapDebug {
    private static final Object INIT_LOCK = new Object();
    private static boolean headlessInitialized;

    public static final int DEFAULT_SIZE = 1000;
    public static final int DEFAULT_TICKS = 10000;
    public static final int DEFAULT_EVERY = 3;
    public static final int DEFAULT_FPS = 30;
    public static final Path DEFAULT_OUTPUT = Path.of("tmp", "temperature_world_1000x1000.mp4");
    public static final Path DEFAULT_SNAPSHOT_DIR = Path.of("tmp", "temperature_debug_frames");
    public static final int DEFAULT_EXPLOSION_TICKS = 180;
    public static final Path DEFAULT_EXPLOSION_OUTPUT = Path.of("tmp", "explosion_1000x1000.mp4");
    public static final Path DEFAULT_EXPLOSION_SNAPSHOT_DIR = Path.of("tmp", "explosion_debug_frames");
    public static final Path DEFAULT_REAL_OUTPUT = Path.of("tmp", "temperature_real_world.mp4");
    public static final Path DEFAULT_REAL_SNAPSHOT_DIR = Path.of("tmp", "temperature_real_world_frames");
    public static final int DEFAULT_REAL_TICKS = 1000;
    public static final float DEFAULT_REAL_BOTTOM_TEMP = 900f;
    public static final float DEFAULT_REAL_HEAT_FRACTION = 0.12f;
    public static final int DEFAULT_REALTIME_TICK_RATE = 10;
    private static final long ESTIMATED_SIM_BYTES_PER_CELL = 44L;
    /// Параметры теплового куба, создаваемого ЛКМ в realtime-окне.
    public static final int HEAT_CUBE_RADIUS = 10; // половина стороны квадрата в клетках
    public static final float HEAT_CUBE_TEMPERATURE = 300f; // °C добавляется каждой клетке куба
    /// Параметры холодного куба, создаваемого ПКМ.
    public static final int COLD_CUBE_RADIUS = 10;
    public static final float COLD_CUBE_TEMPERATURE = -150f; // °C добавляется каждой клетке куба
    /// Параметры взрыва, создаваемого СКМ.
    public static final int EXPLOSION_RADIUS = 20;
    public static final float EXPLOSION_TEMPERATURE = 1200f;
    public static final float EXPLOSION_PRESSURE = 3000f;
    /// Интервал повторного создания куба/взрыва при удержании кнопки мыши.
    public static final long HOLD_CUBE_REPEAT_MS = 100;

    private TemperatureMapDebug() {}

    // region Headless bootstrap

    /// Однократно поднимает Global.assets/Global.atlas и загружает контент без GL.
    public static void initHeadless() {
        synchronized (INIT_LOCK) {
            if (headlessInitialized) {
                return;
            }
            try {
                if (Global.assets == null) {
                    // Литерал, а не Constants.appName: Constants тянет Config до AssetsManager.
                    Global.assets = new AssetsManager(true, "Celsius");
                }
                if (Global.atlas == null) {
                    Global.atlas = createFakeAtlas();
                }
                if (Global.gameSettings == null) {
                    Global.gameSettings = new core.GameSettings();
                }
                Global.gameState = GameState.MENU;
                if (Global.content.blocksRegistry == null) {
                    Global.content.loadAll();
                }
                headlessInitialized = true;
            } catch (Exception e) {
                throw new IllegalStateException("Failed to initialize headless content", e);
            }
        }
    }

    /// Создаёт пустой мир и делает его текущим (Global.world), не трогая GL.
    public static World createHeadlessWorld(int sizeX, int sizeY, long seed) {
        initHeadless();
        Global.gameState = GameState.MENU;
        World world = new World(new World.Meta(sizeX, sizeY, seed, "debug", null, 0, 0));
        Global.world = world;
        return world;
    }

    /// Восстанавливает World из дампа, сохранённого игрой, без запуска генератора.
    public static World createHeadlessWorld(WorldDump.Dump dump) {
        initHeadless();
        Global.gameState = GameState.MENU;
        World world = WorldDump.createWorld(dump, "dump");
        Global.world = world;
        return world;
    }

    /// Пересчитывает surfaces[x] = y клетки воздуха сразу над самым верхним твёрдым блоком.
    public static void computeSurfaces(World w) {
        w.recomputeSurfaces();
    }

    /// Инициализирует TemperatureMap под текущий Global.world в CPU-режиме.
    /// Все клетки получают свойства блоков.
    public static void initHeadlessTemperatureMap() {
        initHeadlessTemperatureMap(true, true);
    }

    public static void initHeadlessTemperatureMap(boolean markAllActive) {
        initHeadlessTemperatureMap(markAllActive, false);
    }

    /// @param markAllActive    true — пометить все чанки активными; false — только выставить свойства
    ///                          (активные чанки вызывающий код размечает сам).
    /// @param publishSnapshots нужны ли publishedTemp/publishedRate для рендера heat haze.
    public static void initHeadlessTemperatureMap(boolean markAllActive, boolean publishSnapshots) {
        World w = Global.world;
        if (w == null) {
            throw new IllegalStateException("Global.world is null");
        }
        TemperatureMap.MAX_FRAME_BUDGET_NANOS = Long.MAX_VALUE;
        // В debug-симуляторе temps читаются напрямую; снапшоты/скорости изменения не нужны
        // и для больших миров экономили бы 3 полных float-массива + копии каждый тик.
        TemperatureMap.setSnapshotPublishingEnabled(publishSnapshots);
        TemperatureMap.setUseHeadlessBlockCache(true);
        TemperatureMap.headlessBlockById.clear();
        for (Block b : content.blocksRegistry.values()) {
            TemperatureMap.headlessBlockById.put(b.id, b);
        }

        computeSurfaces(w);
        TemperatureMap.init();

        for (int y = 0; y < w.sizeY; y++) {
            for (int x = 0; x < w.sizeX; x++) {
                TemperatureMap.refreshPropsCell(x, y, w.getBlock(x, y));
            }
        }

        if (markAllActive) {
            int chunksX = (w.sizeX + (1 << TemperatureMap.chunkShift) - 1) >> TemperatureMap.chunkShift;
            int chunksY = (w.sizeY + (1 << TemperatureMap.chunkShift) - 1) >> TemperatureMap.chunkShift;
            for (int cy = 0; cy < chunksY; cy++) {
                for (int cx = 0; cx < chunksX; cx++) {
                    TemperatureMap.markChunkActive(cx, cy);
                }
            }
        }
        // Материализуем CPU-буферы плотности/скоростей (плотность по умолчанию 1, как в generate()).
        TemperatureMap.getDensity();
        TemperatureMap.getVx();
        TemperatureMap.getVy();
    }

    private static Atlas createFakeAtlas() throws Exception {
        Atlas atlas = new Atlas();
        Constructor<Atlas.Region> ctor = Atlas.Region.class.getDeclaredConstructor(
                Atlas.class, String.class,
                short.class, short.class, short.class, short.class,
                int.class, int.class);
        ctor.setAccessible(true);
        // 48px = 1 блок (GuiDrawing.blockSize == 48), всем текстурам отдаём error-регион.
        Atlas.Region error = ctor.newInstance(atlas, "headless-error",
                (short) 0, (short) 0, (short) 48, (short) 48, 48, 48);

        Field errorField = Atlas.class.getDeclaredField("errorRegion");
        errorField.setAccessible(true);
        errorField.set(atlas, error);

        Field regionsField = Atlas.class.getDeclaredField("regions");
        regionsField.setAccessible(true);
        Map<String, Atlas.Region> regions = new HashMap<>();
        regions.put("headless-error", error);
        regionsField.set(atlas, regions);
        return atlas;
    }

    // endregion

    // region Visualization

    public enum Scenario { THERMAL, EXPLOSION, REAL }

    /// @param gpu true — запускать GPU-хост (TherMapGpu) через скрытый GL-контекст;
    ///            false (по умолчанию) — CPU-симуляция без OpenGL. Недоступен GPU
    ///            при gpu=true → откат в CPU, фактический бэкенд виден в логе и окне.
    public record VisualizeOptions(int sizeX, int sizeY, int ticks, int every, int fps,
                                   Path output, Path snapshotDir, Scenario scenario,
                                   Path dumpDir, boolean window, float bottomTemp,
                                   int realtimeTickRate, boolean gpu) {
        public VisualizeOptions(int sizeX, int sizeY, int ticks, int every, int fps,
                                Path output, Path snapshotDir, boolean explosion) {
            this(sizeX, sizeY, ticks, every, fps, output, snapshotDir,
                    explosion ? Scenario.EXPLOSION : Scenario.THERMAL,
                    WorldDump.defaultDir(), false, DEFAULT_REAL_BOTTOM_TEMP,
                    DEFAULT_REALTIME_TICK_RATE, false);
        }

        public VisualizeOptions withGpu(boolean gpu) {
            return new VisualizeOptions(sizeX, sizeY, ticks, every, fps, output, snapshotDir,
                    scenario, dumpDir, window, bottomTemp, realtimeTickRate, gpu);
        }

        public static VisualizeOptions defaults() {
            return new VisualizeOptions(DEFAULT_SIZE, DEFAULT_SIZE, DEFAULT_TICKS, DEFAULT_EVERY,
                    DEFAULT_FPS, DEFAULT_OUTPUT, DEFAULT_SNAPSHOT_DIR, Scenario.THERMAL,
                    WorldDump.defaultDir(), false, DEFAULT_REAL_BOTTOM_TEMP,
                    DEFAULT_REALTIME_TICK_RATE, false);
        }

        public static VisualizeOptions explosionDefaults() {
            return new VisualizeOptions(DEFAULT_SIZE, DEFAULT_SIZE, DEFAULT_EXPLOSION_TICKS, 1,
                    DEFAULT_FPS, DEFAULT_EXPLOSION_OUTPUT, DEFAULT_EXPLOSION_SNAPSHOT_DIR,
                    Scenario.EXPLOSION, WorldDump.defaultDir(), false, DEFAULT_REAL_BOTTOM_TEMP,
                    DEFAULT_REALTIME_TICK_RATE, false);
        }

        public static VisualizeOptions realDefaults() {
            return new VisualizeOptions(DEFAULT_SIZE, DEFAULT_SIZE, DEFAULT_REAL_TICKS, DEFAULT_EVERY,
                    DEFAULT_FPS, DEFAULT_REAL_OUTPUT, DEFAULT_REAL_SNAPSHOT_DIR, Scenario.REAL,
                    WorldDump.defaultDir(), false, DEFAULT_REAL_BOTTOM_TEMP,
                    DEFAULT_REALTIME_TICK_RATE, false);
        }
    }

    /// Метка фактического бэкенда симуляции для лога и realtime-окна.
    static String backendLabel(boolean gpuActive) {
        return gpuActive ? "GPU" : "CPU";
    }

    /// Невязка линейной системы SOR в клетке: R = 4p − (pL+pR+pD+pU) − div,
    /// где соседи-границы подставляются как p самой клетки (как в sorPass),
    /// а сосед сверху за верхним краем мира — 0. В идеале после итераций R→0;
    /// |R| — ошибка решателя именно в этой клетке на текущем тике.
    static float solverResidual(World w, float[] density, float[] divergence, int x, int y) {
        int idx = TemperatureMap.pos2index(x, y);
        float p = density[idx];
        int width = w.sizeX;
        float pL = solverNeighbour(density, TemperatureMap.pos2index(x - 1, y), p);
        float pR = solverNeighbour(density, TemperatureMap.pos2index(x + 1, y), p);
        float pD = solverNeighbour(density, Math.max(0, y - 1) * width + TemperatureMap.wrapX(x), p);
        float pU = y + 1 >= w.sizeY ? 0f
                : solverNeighbour(density, (y + 1) * width + TemperatureMap.wrapX(x), p);
        return 4f * p - (pL + pR + pD + pU) - divergence[idx];
    }

    private static float solverNeighbour(float[] density, int idx, float selfP) {
        return FixedBitset.isSet(TemperatureMap.boundaryMask, idx) ? selfP : density[idx];
    }

    static final int SOLVER_GAUSS_RADIUS = 7;

    record GaussSolve(float value, float residual) {
        static final GaussSolve INVALID = new GaussSolve(Float.NaN, Float.NaN);
    }

    static float solverGaussValue(World w, float[] density, float[] divergence, int x, int y) {
        return solverGaussSolve(w, density, divergence, x, y).value();
    }

    static GaussSolve solverGaussSolve(World w, float[] density, float[] divergence, int x, int y) {
        int width = w.sizeX;
        int height = w.sizeY;
        int cx = TemperatureMap.wrapX(x);
        int cy = y;
        if (cy < 1 || cy > height - 2 || isSolverBoundaryCell(x, y)) {
            return GaussSolve.INVALID;
        }
        int radius = Math.min(SOLVER_GAUSS_RADIUS, Math.min(width, height) / 2 - 1);
        if (radius < 1) {
            return GaussSolve.INVALID;
        }
        int side = radius * 2 + 1;
        int[] ids = new int[side * side];
        Arrays.fill(ids, -1);
        int unknowns = 0;
        for (int oy = -radius; oy <= radius; oy++) {
            int wy = cy + oy;
            if (wy < 1 || wy > height - 2) {
                continue;
            }
            for (int ox = -radius; ox <= radius; ox++) {
                int wx = TemperatureMap.wrapX(cx + ox);
                int idx = wy * width + wx;
                if (FixedBitset.isSet(TemperatureMap.boundaryMask, idx)) {
                    continue;
                }
                ids[(oy + radius) * side + (ox + radius)] = unknowns++;
            }
        }
        int centerId = ids[radius * side + radius];
        if (centerId < 0) {
            return GaussSolve.INVALID;
        }

        double[][] a = new double[unknowns][unknowns + 1];
        int[] dxs = {-1, 1, 0, 0};
        int[] dys = {0, 0, -1, 1};
        for (int oy = -radius; oy <= radius; oy++) {
            int wy = cy + oy;
            if (wy < 1 || wy > height - 2) {
                continue;
            }
            for (int ox = -radius; ox <= radius; ox++) {
                int row = ids[(oy + radius) * side + (ox + radius)];
                if (row < 0) {
                    continue;
                }
                int wx = TemperatureMap.wrapX(cx + ox);
                int idx = wy * width + wx;
                double diag = 4.0;
                double rhs = divergence[idx];
                for (int dir = 0; dir < 4; dir++) {
                    int nx = TemperatureMap.wrapX(wx + dxs[dir]);
                    int ny = wy + dys[dir];
                    if (ny >= height) {
                        continue;
                    }
                    ny = Math.max(0, ny);
                    int nidx = ny * width + nx;
                    if (FixedBitset.isSet(TemperatureMap.boundaryMask, nidx)) {
                        diag -= 1.0;
                        continue;
                    }
                    int nox = ox + dxs[dir];
                    int noy = oy + dys[dir];
                    int col = -1;
                    if (nox >= -radius && nox <= radius && noy >= -radius && noy <= radius) {
                        col = ids[(noy + radius) * side + (nox + radius)];
                    }
                    if (col >= 0) {
                        a[row][col] -= 1.0;
                    } else {
                        rhs += density[nidx];
                    }
                }
                a[row][row] += diag;
                a[row][unknowns] = rhs;
            }
        }

        for (int col = 0; col < unknowns; col++) {
            int pivot = col;
            double best = Math.abs(a[col][col]);
            for (int row = col + 1; row < unknowns; row++) {
                double value = Math.abs(a[row][col]);
                if (value > best) {
                    best = value;
                    pivot = row;
                }
            }
            if (best < 1e-12) {
                return GaussSolve.INVALID;
            }
            if (pivot != col) {
                double[] tmp = a[pivot];
                a[pivot] = a[col];
                a[col] = tmp;
            }
            double pivotValue = a[col][col];
            for (int row = col + 1; row < unknowns; row++) {
                double factor = a[row][col] / pivotValue;
                if (factor == 0.0) {
                    continue;
                }
                a[row][col] = 0.0;
                for (int k = col + 1; k <= unknowns; k++) {
                    a[row][k] -= factor * a[col][k];
                }
            }
        }

        double[] solution = new double[unknowns];
        for (int row = unknowns - 1; row >= 0; row--) {
            double sum = a[row][unknowns];
            for (int k = row + 1; k < unknowns; k++) {
                sum -= a[row][k] * solution[k];
            }
            solution[row] = sum / a[row][row];
        }
        float result = (float) solution[centerId];
        if (!Float.isFinite(result)) {
            return GaussSolve.INVALID;
        }
        double centerP = solution[centerId];
        double neighborSum = 0.0;
        for (int dir = 0; dir < 4; dir++) {
            int nx = TemperatureMap.wrapX(cx + dxs[dir]);
            int ny = cy + dys[dir];
            if (ny >= height) {
                continue;
            }
            ny = Math.max(0, ny);
            int nidx = ny * width + nx;
            if (FixedBitset.isSet(TemperatureMap.boundaryMask, nidx)) {
                neighborSum += centerP;
                continue;
            }
            int col = ids[(radius + dys[dir]) * side + (radius + dxs[dir])];
            if (col >= 0) {
                neighborSum += solution[col];
            } else {
                neighborSum += density[nidx];
            }
        }
        double residual = Math.abs(4.0 * centerP - neighborSum - divergence[cy * width + cx]);
        return new GaussSolve(result, (float) residual);
    }

    static float solverGaussDelta(World w, float[] density, float[] divergence, int x, int y) {
        float gauss = solverGaussValue(w, density, divergence, x, y);
        if (!Float.isFinite(gauss)) {
            return Float.NaN;
        }
        return Math.abs(density[TemperatureMap.pos2index(x, y)] - gauss);
    }

    static boolean isSolverBoundaryCell(int x, int y) {
        return FixedBitset.isSet(TemperatureMap.boundaryMask, TemperatureMap.pos2index(x, y));
    }

    /// Тренд истории |R|: "v" — ошибка убывает (сходится), "^" — растёт, "-" — стабильна/мало данных.
    static final float SOLVER_GREEN_NOISE = TemperatureMap.SLEEP_PRESSURE_THRESHOLD;
    static final float SOLVER_GREEN_REL_MARGIN = 1.10f;

    static boolean solverErrorIsRed(float residual, float error) {
        if (error <= residual) {
            return false;
        }
        return error > Math.max(SOLVER_GREEN_NOISE, residual * SOLVER_GREEN_REL_MARGIN);
    }

    static String solverWorkText(int iterations, float omegaFirst, float omegaRest) {
        if (iterations <= 0) {
            return "SOR: iters=0  w=—";
        }
        float minOmega = omegaFirst;
        float maxOmega = omegaFirst;
        if (iterations > 1 && Float.isFinite(omegaRest)) {
            minOmega = Math.min(minOmega, omegaRest);
            maxOmega = Math.max(maxOmega, omegaRest);
        }
        if (!Float.isFinite(minOmega)) {
            return String.format(Locale.ROOT, "SOR: iters=%d  w=—", iterations);
        }
        if (minOmega == maxOmega) {
            return String.format(Locale.ROOT, "SOR: iters=%d  w=%.3g", iterations, maxOmega);
        }
        return String.format(Locale.ROOT, "SOR: iters=%d  w=%.3g..%.3g", iterations, minOmega, maxOmega);
    }

    static String solverTrendArrow(float[] spark) {
        if (spark == null || spark.length < 4) {
            return "-";
        }
        int q = Math.max(1, spark.length / 4);
        double first = 0;
        for (int i = 0; i < q; i++) {
            first += spark[i];
        }
        first /= q;
        double last = 0;
        for (int i = spark.length - q; i < spark.length; i++) {
            last += spark[i];
        }
        last /= q;
        if (first <= 0) {
            return last > 0 ? "^" : "-";
        }
        double ratio = last / first;
        return ratio < 0.98 ? "v" : ratio > 1.02 ? "^" : "-";
    }

    /// GPU-хост этого дебаггера активен (контекст принадлежит текущему запуску):
    /// отличает наш хост от чужого/протёкшего, созданного в другом контексте.
    private static volatile boolean gpuOwnedByDebug;

    /// Тестовый шов: выполняется на потоке симуляции сразу после успешного GPU-тика.
    /// Позволяет тесту детерминированно уронить следующий GPU-тик и проверить
    /// переключение в CPU посреди прогона. В проде всегда null.
    static volatile Runnable afterGpuTickForTest;

    /// Регион последней выданной PBO-копии (регионный режим): если камера уехала,
    /// копии перевыдаются под новую область, иначе свежеоткрытые клетки навсегда
    /// останутся на сиде/устаревших значениях. Сбрасывается на входе прогона.
    private static volatile int[] lastIssuedRegion;

    /// Входила ли в последнюю выданную копию divergence/density (readout был включён):
    /// включение readout на той же области обязано перевыдать копии с ними.
    private static volatile boolean lastRegionReadout;

    /// Клик, уже взятый из очереди окна в регионном режиме, но ещё не применённый:
    /// ждёт урожая PBO-копий. Живёт между drain-вызовами, сбрасывается на входе прогона.
    private static volatile HeatmapWindow.WorldClick stashedClick;

    /// Урожай приехал в зеркала с момента последнего кадра (любой poll): пауза по нему
    /// перерисовывается, иначе приехавший урожай из drain/ensure никто не покажет.
    private static volatile boolean regionMirrorDirty;

    public static void runVisualization(VisualizeOptions opt) throws IOException, InterruptedException {
        boolean previousSnapshotPublishing = TemperatureMap.isSnapshotPublishingEnabled();
        boolean previousGpuFullReadback = TherMapGpu.GPU_FULL_READBACK;
        long previousFrameBudgetNanos = TemperatureMap.MAX_FRAME_BUDGET_NANOS;
        boolean previousHeadlessCache = TemperatureMap.useHeadlessBlockCache;
        int previousHazeMode = TemperatureMap.HAZE_MODE;
        Int2ObjectOpenHashMap<Block> previousBlockById = TemperatureMap.headlessBlockById == null
                ? null : new Int2ObjectOpenHashMap<>(TemperatureMap.headlessBlockById);
        try {
            runVisualizationInternal(opt);
        } finally {
            TemperatureMap.setSnapshotPublishingEnabled(previousSnapshotPublishing);
            TherMapGpu.GPU_FULL_READBACK = previousGpuFullReadback;
            TemperatureMap.MAX_FRAME_BUDGET_NANOS = previousFrameBudgetNanos;
            TemperatureMap.HAZE_MODE = previousHazeMode;
            TemperatureMap.useHeadlessBlockCache = previousHeadlessCache;
            TemperatureMap.headlessBlockById = previousBlockById;
        }
    }

    /// @param regionMode асинхронный PBO-readback только видимой области окна
    ///                    (вместо синхронного full-readback): только для оконного
    ///                    прогона без полнокадрового видео/PNG, которым нужно всё поле.
    private record GpuSetup(GpuContext context, boolean active, boolean regionMode) {}

    /// Поднимает GPU-хост; никогда не бросает: любая беда (нет контекста, initGpu упал
    /// даже Error'ом, чужой хост) закрывает свой контекст и возвращает inactive-setap.
    /// Поэтому между этим вызовом и loop-try/finally не остаётся бросающих путей,
    /// кроме printf/арифметики в декларации переменных.
    private static GpuSetup openGpuIfRequested(VisualizeOptions opt) {
        if (!opt.gpu()) {
            return new GpuSetup(null, false, false);
        }
        if (TemperatureMap.gpuHost() != null) {
            // Чужой хост из другого контекста переиспользовать нельзя: его GL-объекты
            // мертвы в нашем новом контексте, а dispose вслепую их не починит.
            // (init() при создании мира уже вызвал на нём resetForNewWorld — для
            // самостоятельного запуска дебаггера это безвредно.)
            System.out.printf("TemperatureMapDebug: --gpu запрошен, но GPU-хост уже существует"
                    + " не от этого запуска, откат в CPU-симуляцию%n");
            return new GpuSetup(null, false, false);
        }
        GpuContext ctx = GpuContext.openOrNull();
        boolean inited = false;
        if (ctx != null) {
            try {
                inited = TemperatureMap.initGpu();
            } catch (Throwable t) {
                // initGpu ловит только Exception: Error (OOM/linkage) не должен протекать мимо close() ниже.
                System.out.printf("TemperatureMapDebug: initGpu failed: %s%n", t);
            }
        }
        if (inited) {
            gpuOwnedByDebug = true;
            boolean regionMode = opt.window() && opt.output() == null && opt.snapshotDir() == null;
            // Оконный прогон без полного видео: асинхронный readback видимой области
            // (см. issueRegionReadbacks) вместо синхронного скачивания всего поля
            // каждый тик — иначе glGetBufferSubData душит конвейер (профиль: 92% времени).
            // Видео/PNG-режимам нужно всё поле каждый кадр — там остаётся full-readback.
            TherMapGpu.GPU_FULL_READBACK = !regionMode;
            return new GpuSetup(ctx, true, regionMode);
        }
        System.out.printf("TemperatureMapDebug: --gpu запрошен, но GPU-хост недоступен,"
                + " откат в CPU-симуляцию%n");
        if (ctx != null) {
            ctx.close();
        }
        return new GpuSetup(null, false, false);
    }

    private static void runVisualizationInternal(VisualizeOptions opt) throws IOException, InterruptedException {
        // Сброс на входе: протёкший флаг прошлого запуска не должен влиять на этот.
        gpuOwnedByDebug = false;
        lastIssuedRegion = null;
        lastRegionReadout = false;
        stashedClick = null;
        regionMirrorDirty = false;
        initHeadless();
        if (opt.every() <= 0) {
            throw new IllegalArgumentException("every must be > 0");
        }
        Path out = opt.output() != null ? opt.output().toAbsolutePath() : null;
        Path snapDir = opt.snapshotDir() != null ? opt.snapshotDir().toAbsolutePath() : null;
        if (out != null && out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        if (snapDir != null) {
            Files.createDirectories(snapDir);
        }

        Scenario scenario = java.util.Objects.requireNonNull(opt.scenario(), "scenario");
        World world;
        if (scenario == Scenario.REAL) {
            Path dumpDir = (opt.dumpDir() != null ? opt.dumpDir() : WorldDump.defaultDir()).toAbsolutePath();
            System.out.printf("TemperatureMapDebug: reading world dump from %s%n", dumpDir);
            WorldDump.DumpMeta meta = WorldDump.readMeta(dumpDir);
            checkMemoryForWorld(meta.sizeX(), meta.sizeY(), out != null || snapDir != null);
            WorldDump.Dump dump = WorldDump.readWorldOnly(dumpDir);
            world = createHeadlessWorld(dump);
            System.out.printf("TemperatureMapDebug: dump loaded: %dx%d seed=0x%x solidCells=%d mask=%s%n",
                    dump.sizeX(), dump.sizeY(), dump.seed(), meta.solidCells(),
                    dumpDir.resolve(WorldDump.SOLID_MASK_PNG_FILE));
            initHeadlessTemperatureMap(false, false);
            int heatRows = seedRealWorldBottomHeat(world, opt.bottomTemp());
            markBottomChunksActive(heatRows);
        } else {
            world = createHeadlessWorld(opt.sizeX(), opt.sizeY(), 0xC0FFEEL);
            buildDebugTerrain(world);
            initHeadlessTemperatureMap(true, false);
            if (scenario == Scenario.EXPLOSION) {
                // Спокойный нейтральный фон, чтобы визуализировался именно взрыв, а не общая циркуляция.
                clearFieldsToZero();
                seedExplosion(world);
            } else {
                seedInitialTemperatures(world);
            }
        }

        // GPU-хост поднимаем ПОСЛЕ initHeadlessTemperatureMap/сида и до первого тика:
        // первый GPU-тик сам зальёт seeded CPU-зеркало (resident=false → uploadDynamic).
        // Контекст живёт на текущем (главном) потоке — тики тоже идут здесь, как в
        // PrecisionBenchmark. Недоступен GL/GPU → откат в CPU, как в TemperatureMap.start().
        GpuSetup gpuSetup = openGpuIfRequested(opt);
        GpuContext gpuContext = gpuSetup.context();
        boolean gpuActive = gpuSetup.active();
        boolean gpuRegionMode = gpuSetup.regionMode();
        boolean gpuFellBack = false;
        String backendLabel = backendLabel(gpuActive);

        int sizeX = world.sizeX;
        int sizeY = world.sizeY;
        String scenarioName = switch (scenario) {
            case THERMAL -> "thermal";
            case EXPLOSION -> "explosion";
            case REAL -> "real";
        };
        boolean infinite = opt.ticks() == Integer.MAX_VALUE;
        System.out.printf("TemperatureMapDebug: scenario=%s backend=%s world=%dx%d ticks=%s every=%d frames~%s%n",
                scenarioName, backendLabel, sizeX, sizeY,
                infinite ? "until-closed" : Integer.toString(opt.ticks()),
                opt.every(),
                infinite ? "unlimited" : Integer.toString(opt.ticks() / opt.every() + 1));

        Process ffmpeg = null;
        OutputStream pipe = null;
        HeatmapWindow window = null;
        boolean fullFrames = out != null || snapDir != null;
        // Аллокации кадров — внутри try ниже, чтобы OOM здесь не протекал мимо close() GPU-контекста.
        int[] rgb = null;
        byte[] raw = null;
        int frameCount = 0;
        long startNs = System.nanoTime();
        long lastLogNs = startNs;
        int expectedFrames = infinite ? 0 : opt.ticks() / opt.every() + 1;
        int snapshotEvery = infinite
                ? Math.max(1, opt.fps() / opt.every())
                : Math.max(1, expectedFrames / 8);
        long tickPeriodNs = opt.window() && opt.realtimeTickRate() > 0
                ? 1_000_000_000L / opt.realtimeTickRate()
                : 0L;
        long nextTickTimeNs = System.nanoTime();

        try {
            if (opt.window()) {
                if (GraphicsEnvironment.isHeadless()) {
                    throw new IllegalStateException("--window требует графический дисплей; запусти без --window");
                }
                window = HeatmapWindow.open("TemperatureMap realtime",
                        sizeX, sizeY, backendLabel);
            }
            if (fullFrames) {
                rgb = new int[sizeX * sizeY];
                raw = new byte[sizeX * sizeY * 3];
            }
            if (out != null) {
                ProcessBuilder ffmpegPb = new ProcessBuilder(
                        "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                        "-f", "rawvideo", "-pix_fmt", "rgb24",
                        "-s", sizeX + "x" + sizeY,
                        "-r", String.valueOf(opt.fps()),
                        "-i", "-",
                        "-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2",
                        "-an", "-c:v", "libx264", "-preset", "medium", "-crf", "18",
                        "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                        out.toString());
                ffmpegPb.redirectError(ProcessBuilder.Redirect.INHERIT);
                ffmpeg = ffmpegPb.start();
                pipe = new BufferedOutputStream(ffmpeg.getOutputStream(), 1 << 20);
            }

            try (BatchScope scope = new BatchScope(world.genPool)) {
                for (int tick = 0; tick <= opt.ticks(); tick++) {
                    if (window != null && window.isClosed()) {
                        break;
                    }
                    if (window != null) {
                        drainWorldClicks(window, world);
                        window.updateReadout(world, TemperatureMap.getTemps(), TemperatureMap.getDensity());
                    }
                    if (tick % opt.every() == 0 && (window != null || fullFrames)) {
                        boolean rendered = false;
                        if (fullFrames) {
                            if (scenario == Scenario.EXPLOSION) {
                                renderExplosionFrameRgb(world, TemperatureMap.getTemps(), TemperatureMap.getDensity(),
                                        TemperatureMap.getVx(), TemperatureMap.getVy(), rgb, sizeX, sizeY);
                            } else {
                                renderFrameRgb(world, TemperatureMap.getTemps(), rgb, sizeX, sizeY);
                            }
                            rgbToRaw(rgb, raw);
                            if (pipe != null) {
                                pipe.write(raw);
                            }
                            frameCount++;
                            boolean lastFrame = !infinite && tick + opt.every() > opt.ticks();
                            if (snapDir != null && (frameCount == 1 || lastFrame || frameCount % snapshotEvery == 0)) {
                                saveSnapshot(snapDir, tick, sizeX, sizeY, raw);
                            }
                            rendered = true;
                        }
                        if (window != null) {
                            refreshRegionBeforeRender(window, world);
                            window.updateThermal(world, TemperatureMap.getTemps(), tick);
                            if (!rendered) {
                                frameCount++;
                            }
                        }
                    }
                    if (tick == opt.ticks()) {
                        break;
                    }
                    if (window != null) {
                        boolean pausedNow = false;
                        while (window.isPaused() && !window.isClosed()) {
                            pausedNow = true;
                            if (window.consumeCameraDirty()) {
                                refreshRegionBeforeRender(window, world);
                                window.updateThermal(world, TemperatureMap.getTemps(), tick);
                            } else if (harvestPendingRegion()) {
                                // Урожай приехал уже после кадра с грязной камерой:
                                // без этого пауза показывала бы устаревшую область бессрочно.
                                window.updateThermal(world, TemperatureMap.getTemps(), tick);
                            }
                            drainWorldClicks(window, world);
                            window.updateReadout(world, TemperatureMap.getTemps(), TemperatureMap.getDensity());
                            Thread.sleep(16);
                        }
                        if (pausedNow) {
                            nextTickTimeNs = System.nanoTime();
                        }
                        if (window.isClosed()) {
                            break;
                        }
                    }
                    TemperatureMap.update(scope);
                    scope.awaitAll();
                    if (gpuActive) {
                        TemperatureMap.TickBackend outcome = TemperatureMap.lastTickBackend();
                        boolean downloadFailed = false;
                        if (outcome == TemperatureMap.TickBackend.GPU) {
                            // Full-режим: GPU_FULL_READBACK уже обновил temps/vx/vy внутри тика;
                            // докачиваем density/divergence (без них readout, рендер взрыва и
                            // тренд SORres читали бы состояние на момент сида).
                            // Регионный режим: здесь только ставим асинхронные PBO-копии
                            // видимой области в очередь GPU — без блокировок; урожай соберёт
                            // pollReadbacksBeforeTick в следующем update() / drainWorldClicks.
                            // Падение синхронизации приравниваем к падению тика: тот же CPU-switch.
                            try {
                                TherMapGpu gpu = TemperatureMap.gpuHost();
                                if (gpu != null) {
                                    if (gpuRegionMode && window != null) {
                                        issueRegionReadbacks(gpu, window, world);
                                    } else {
                                        gpu.downloadDensity(TemperatureMap.getDensity());
                                        // Divergence нужен только readout-окну; в видео-прогонах не качаем.
                                        if (window != null) {
                                            gpu.downloadDivergence(TemperatureMap.getDivergence());
                                        }
                                    }
                                }
                            } catch (Throwable t) {
                                downloadFailed = true;
                                System.out.printf("TemperatureMapDebug: GPU mirror sync failed: %s%n", t);
                                outcome = TemperatureMap.TickBackend.CPU;
                            }
                        }
                        switch (outcome) {
                            case GPU -> {
                                Runnable hook = afterGpuTickForTest;
                                if (hook != null) {
                                    hook.run();
                                }
                            }
                            // GPU-тик упал, TemperatureMap.update честно доработал этот тик на CPU.
                            // Дальше не продолжаем вперемешку (resident-состояние GPU уже не совпадает
                            // с CPU-зеркалом): закрываем хост и остаток прогона идём чистым CPU.
                            case CPU -> {
                                gpuFellBack = true;
                                gpuActive = false;
                                gpuOwnedByDebug = false;
                                backendLabel = backendLabel(false);
                                System.out.printf("TemperatureMapDebug: %s;"
                                        + " switching backend to CPU for the rest of the run%n",
                                        downloadFailed
                                                ? "GPU tick succeeded but mirror sync failed"
                                                : "GPU tick failed");
                                if (window != null) {
                                    window.setBackendLabel(backendLabel);
                                }
                                if (gpuRegionMode) {
                                    // Регионный режим держал лишь часть зеркала свежей:
                                    // CPU-продолжение обязано стартовать с полного состояния GPU,
                                    // а не с сида/нулей вне видимой области.
                                    // Каждый буфер пробуем независимо: падение одного не должно
                                    // хоронить остальные. До первого резидентного тика зеркало
                                    // и так авторитетно (сид) — resync не нужен и вреден (пустые SSBO).
                                    TherMapGpu gpu = TemperatureMap.gpuHost();
                                    if (gpu != null && gpu.isResident()) {
                                        try {
                                            gpu.downloadCurrent(TemperatureMap.getTemps(),
                                                    TemperatureMap.getVx(), TemperatureMap.getVy());
                                        } catch (Throwable t) {
                                            System.out.printf(
                                                    "TemperatureMapDebug: resync temps failed: %s%n", t);
                                        }
                                        try {
                                            gpu.downloadDensity(TemperatureMap.getDensity());
                                        } catch (Throwable t) {
                                            System.out.printf(
                                                    "TemperatureMapDebug: resync density failed: %s%n", t);
                                        }
                                        try {
                                            gpu.downloadDivergence(TemperatureMap.getDivergence());
                                        } catch (Throwable t) {
                                            System.out.printf(
                                                    "TemperatureMapDebug: resync divergence failed: %s%n", t);
                                        }
                                    }
                                }
                                TemperatureMap.disposeGpu();
                                if (gpuContext != null) {
                                    gpuContext.close();
                                    gpuContext = null;
                                }
                            }
                            case SKIPPED -> {
                                // Нет активных чанков или GPU backlog: тика не было, метка прежняя.
                            }
                        }
                    }
                    if (window != null
                            && TemperatureMap.lastTickBackend() != TemperatureMap.TickBackend.SKIPPED) {
                        // Ровно один сэмпл невязки SOR за исполненный тик — по нему строится тренд.
                        // SKIPPED-тиками ось времени не засоряем: поля там заморожены.
                        window.sampleSolverError(world);
                    }

                    if (window != null) {
                        window.updateReadout(world, TemperatureMap.getTemps(), TemperatureMap.getDensity());
                        if (window.consumeCameraDirty()) {
                            refreshRegionBeforeRender(window, world);
                            window.updateThermal(world, TemperatureMap.getTemps(), tick + 1);
                        }
                    }
                    if (tickPeriodNs > 0) {
                        nextTickTimeNs += tickPeriodNs;
                        boolean closedDuringWait = false;
                        for (;;) {
                            if (window != null) {
                                if (window.isClosed()) {
                                    closedDuringWait = true;
                                    break;
                                }
                                drainWorldClicks(window, world);
                                window.updateReadout(world, TemperatureMap.getTemps(), TemperatureMap.getDensity());
                                if (window.consumeCameraDirty()) {
                                    refreshRegionBeforeRender(window, world);
                                    window.updateThermal(world, TemperatureMap.getTemps(), tick + 1);
                                }
                            }
                            long waitNs = nextTickTimeNs - System.nanoTime();
                            if (waitNs <= 0) {
                                // Не догоняем пачкой после паузы/подтормаживания.
                                nextTickTimeNs = System.nanoTime();
                                break;
                            }
                            long slice = Math.min(waitNs, 16_000_000L);
                            Thread.sleep(slice / 1_000_000L, (int) (slice % 1_000_000L));
                        }
                        if (closedDuringWait) {
                            break;
                        }
                    }

                    long now = System.nanoTime();
                    if (now - lastLogNs >= 2_000_000_000L || (!infinite && tick + 1 == opt.ticks())) {
                        lastLogNs = now;
                        double elapsed = (now - startNs) / 1e9;
                        double tps = (tick + 1) / Math.max(elapsed, 1e-9);
                        System.out.printf("  tick %d/%s (%.1fs, %.1f tick/s, frames=%d)%n",
                                tick + 1, infinite ? "∞" : Integer.toString(opt.ticks()), elapsed, tps, frameCount);
                    }
                }
            } finally {
                if (pipe != null) {
                    try {
                        pipe.close();
                    } catch (IOException ignored) {
                    }
                }
            }

            if (ffmpeg != null) {
                if (!ffmpeg.waitFor(60, TimeUnit.SECONDS)) {
                    ffmpeg.destroyForcibly();
                    throw new IOException("ffmpeg did not finish in time");
                }
                if (ffmpeg.exitValue() != 0) {
                    throw new IOException("ffmpeg exited with code " + ffmpeg.exitValue());
                }
            }
        } catch (IOException | InterruptedException | RuntimeException | Error e) {
            if (ffmpeg != null) {
                ffmpeg.destroyForcibly();
            }
            throw e;
        } finally {
            try {
                if (window != null) {
                    window.close();
                }
            } finally {
                gpuOwnedByDebug = false;
                if (gpuContext != null) {
                    // disposeGpu внутри close() обязан отработать, пока GL-контекст ещё current.
                    gpuContext.close();
                }
            }
        }

        double elapsed = (System.nanoTime() - startNs) / 1e9;
        System.out.printf("TemperatureMapDebug: done: backend=%s%s %d frames, %.1fs, video=%s, snapshots=%s, window=%s%n",
                backendLabel, gpuFellBack ? " (gpuFallback=1)" : "",
                frameCount, elapsed, out, snapDir, opt.window());
    }

    private static void checkMemoryForWorld(int sizeX, int sizeY, boolean fullFrames) throws IOException {
        long cells = (long) sizeX * sizeY;
        long estimate = cells * ESTIMATED_SIM_BYTES_PER_CELL
                + (fullFrames ? cells * 7L : 0L)
                + 64L * 1024 * 1024;
        long maxHeap = Runtime.getRuntime().maxMemory();
        if (estimate > (long) (maxHeap * 0.85)) {
            long needMb = estimate / (1024 * 1024);
            long heapMb = maxHeap / (1024 * 1024);
            throw new IOException("World " + sizeX + "x" + sizeY + " needs ~" + needMb
                    + " MiB heap, but JVM max is " + heapMb
                    + " MiB. Increase heap (e.g. -Xmx" + ((needMb + 1023) / 1024 + 1)
                    + "g) or use a smaller world dump.");
        }
    }

    private static int seedRealWorldBottomHeat(World w, float bottomTemp) {
        clearFieldsToZero();
        float[] temps = TemperatureMap.getTemps();
        int heatRows = Math.min(w.sizeY, Math.max(1, Math.round(w.sizeY * DEFAULT_REAL_HEAT_FRACTION)));
        for (int y = 0; y < heatRows; y++) {
            float factor = 1f - (float) y / heatRows;
            float temp = bottomTemp * factor;
            int row = y * w.sizeX;
            for (int x = 0; x < w.sizeX; x++) {
                temps[row + x] = temp;
            }
        }
        System.out.printf("TemperatureMapDebug: real bottom heat %.0f°C, bottom %d rows%n",
                bottomTemp, heatRows);
        return heatRows;
    }

    private static void markBottomChunksActive(int heatRows) {
        int chunkSize = 1 << TemperatureMap.chunkShift;
        int maxCy = Math.min(TemperatureMap.chunksY - 1, Math.max(0, heatRows - 1) >> TemperatureMap.chunkShift);
        for (int cy = 0; cy <= maxCy; cy++) {
            for (int cx = 0; cx < TemperatureMap.chunksX; cx++) {
                TemperatureMap.markChunkActive(cx, cy);
            }
        }
    }

    /// pollReadbacks с фиксацией «урожай реально приехал» в regionMirrorDirty:
    /// иначе урожай, собранный попутно в drain/ensure, никто не перерисует на паузе.
    private static boolean pollRegion(TherMapGpu gpu, long timeoutNs) {
        int before = gpu.pendingReadbacks();
        boolean drained = gpu.pollReadbacks(timeoutNs);
        if (drained && before > 0) {
            regionMirrorDirty = true;
        }
        return drained;
    }

    /// Если видимая область уехала от последней выданной (панорама/зум, в т.ч. на паузе,
    /// где пост-тиковых выдач нет) — выдаём копии под новую область и ждём урожай.
    /// Регион запоминаем только после успешного урожая: таймаутpoll'а не должен
    /// превращаться в «область свежая» навсегда. Камера, уехавшая во время poll,
    /// ловится перепроверкой региона после него (иначе потеряется cameraDirty).
    private static void ensureRegionFresh(TherMapGpu gpu, HeatmapWindow window, World world) {
        if (gpu == null || !gpu.isInited() || !gpu.isResident()) {
            // До первого тика tInSsbo пуст: копия оттуда затёрла бы сид нулями.
            return;
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            int[] cur = window.visibleRegion(64);
            if (cur == null) {
                return;
            }
            boolean readoutWanted = window.isReadoutEnabled();
            if (Arrays.equals(cur, lastIssuedRegion) && (!readoutWanted || lastRegionReadout)) {
                pollRegion(gpu, 10_000_000L);
                if (Arrays.equals(window.visibleRegion(64), cur)) {
                    return;
                }
                continue;
            }
            if (!issueRegionReadbacks(gpu, window, world, cur)) {
                return;
            }
            if (!pollRegion(gpu, 10_000_000L)) {
                lastIssuedRegion = null;
                lastRegionReadout = false;
                return;
            }
            // lastRegionReadout не трогаем: его авторитарно ставит issueRegionReadbacks
            // в момент выдачи (readout мог переключиться во время poll).
            lastIssuedRegion = cur;
            if (Arrays.equals(window.visibleRegion(64), cur)) {
                return;
            }
        }
    }

    private static void refreshRegionBeforeRender(HeatmapWindow window, World world) {
        if (gpuOwnedByDebug && !TherMapGpu.GPU_FULL_READBACK) {
            ensureRegionFresh(TemperatureMap.gpuHost(), window, world);
        }
    }

    /// Добирает висящий урожай в регионном режиме; true — зеркало обновилось с прошлого
    /// кадра (сюда же — урожай, собранный попутно в drain/ensure): пауза по этому
    /// перерисовывается, иначе приехавшее некому показать.
    private static boolean harvestPendingRegion() {
        if (!gpuOwnedByDebug || TherMapGpu.GPU_FULL_READBACK) {
            return false;
        }
        TherMapGpu gpu = TemperatureMap.gpuHost();
        if (gpu != null && gpu.isInited() && gpu.pendingReadbacks() > 0) {
            pollRegion(gpu, 10_000_000L);
        }
        boolean dirty = regionMirrorDirty;
        regionMirrorDirty = false;
        return dirty;
    }

    /// Ставит в очередь GPU асинхронные PBO-копии видимой области (+запас на панораму):
    /// temps — всегда (рендер окна), density/divergence — только при включённом readout.
    /// Копии исполнятся в потоке команд после диспатчей этого тика; урожай — в ближайшем
    /// pollReadbacks (старт следующего update() либо drainWorldClicks ниже).
    /// @return выданный регион или null, если копия не встала в очередь.
    private static int[] issueRegionReadbacks(TherMapGpu gpu, HeatmapWindow window, World world) {
        if (!gpu.isResident()) {
            return null;
        }
        int[] r = window.visibleRegion(64);
        if (r == null || !issueRegionReadbacks(gpu, window, world, r)) {
            return null;
        }
        lastIssuedRegion = r;
        return r;
    }

    /// @return true, если temps-копия встала в очередь.
    private static boolean issueRegionReadbacks(TherMapGpu gpu, HeatmapWindow window, World world, int[] r) {
        int stride = world.sizeX;
        int offset = r[1] * stride + r[0];
        boolean ok = gpu.readbackRegionPbo(gpu.tInSsbo, r[0], r[1], r[2], r[3],
                TemperatureMap.getTemps(), stride, offset);
        boolean readout = window.isReadoutEnabled();
        boolean readoutCopiesOk = !readout;
        if (readout) {
            // Кольцо слотов может отказать следующей копии: readout-флаг выставляем
            // только если ВСТАЛИ ВСЕ копии, иначе ensure перевыдаст на следующем кадре.
            boolean densityOk = gpu.readbackRegionPbo(gpu.densitySsbo, r[0], r[1], r[2], r[3],
                    TemperatureMap.getDensity(), stride, offset);
            boolean divergenceOk = gpu.readbackRegionPbo(gpu.divSsbo, r[0], r[1], r[2], r[3],
                    TemperatureMap.getDivergence(), stride, offset);
            readoutCopiesOk = densityOk && divergenceOk;
        }
        lastRegionReadout = ok && readout && readoutCopiesOk;
        return ok;
    }

    private static void drainWorldClicks(HeatmapWindow window, World world) {
        // Регионный режим: клик применяется только после урожая прошлых PBO-копий.
        // Иначе harvest внутри следующего update() перезапишет temps[] поверх применённой
        // дельты куба (addTemp пишет в зеркало до flushTempDirty, очередь хранит индексы,
        // а не дельты) — дельта потеряется. Проверка «есть ли клик» снимком не закрывает
        // гонку с EDT: клик берётся из очереди первым и кладётся в stash, урожай
        // дожидается уже после взятия — очередь копий выдана до клика (выдача только
        // с этого же потока), поэтому урожай корректно предшествует применению.
        TherMapGpu regionGpu = null;
        if (gpuOwnedByDebug && !TherMapGpu.GPU_FULL_READBACK) {
            TherMapGpu gpu = TemperatureMap.gpuHost();
            if (gpu != null && gpu.isInited()) {
                ensureRegionFresh(gpu, window, world);
                regionGpu = gpu;
            }
        }
        while (true) {
            if (stashedClick == null) {
                stashedClick = window.pollClick();
            }
            if (stashedClick == null) {
                break;
            }
            if (regionGpu != null && regionGpu.isInited()
                    && !pollRegion(regionGpu, 10_000_000L)) {
                return;
            }
            HeatmapWindow.WorldClick click = stashedClick;
            stashedClick = null;
            switch (click.action()) {
                case HEAT -> applyHeatCube(world, click.x(), click.y());
                case COLD -> applyColdCube(world, click.x(), click.y());
                case EXPLOSION -> applyExplosion(world, click.x(), click.y());
            }
            window.requestRedraw();
        }
    }

    private static void applyHeatCube(World world, int cx, int cy) {
        applyTemperatureCube(world, cx, cy, HEAT_CUBE_RADIUS, HEAT_CUBE_TEMPERATURE);
        System.out.printf("Heat cube at (%d,%d), radius=%d, +%.0f°C%n",
                cx, cy, HEAT_CUBE_RADIUS, HEAT_CUBE_TEMPERATURE);
    }

    private static void applyColdCube(World world, int cx, int cy) {
        applyTemperatureCube(world, cx, cy, COLD_CUBE_RADIUS, COLD_CUBE_TEMPERATURE);
        System.out.printf("Cold cube at (%d,%d), radius=%d, %.0f°C%n",
                cx, cy, COLD_CUBE_RADIUS, COLD_CUBE_TEMPERATURE);
    }

    private static void applyTemperatureCube(World world, int cx, int cy, int radius, float deltaTemp) {
        int x0 = Math.max(0, cx - radius);
        int x1 = Math.min(world.sizeX - 1, cx + radius);
        int y0 = Math.max(0, cy - radius);
        int y1 = Math.min(world.sizeY - 1, cy + radius);
        TemperatureMap.addTempRect(x0, y0, x1 + 1, y1 + 1, deltaTemp);
        TemperatureMap.markAreaActive(cx, cy, radius + 1);
    }

    private static void applyExplosion(World world, int ex, int ey) {
        TherMapGpu gpu = gpuOwnedByDebug ? TemperatureMap.gpuHost() : null;
        if (gpu != null && gpu.isResident() && !TherMapGpu.GPU_FULL_READBACK) {
            // Регионный режим: зеркала вне видимой области устарели, а uploadDynamic ниже
            // заливает их целиком как авторитетные. Перед прямыми записями в density
            // один раз синхронизируем полные поля (взрыв — редкое ручное действие):
            // сначала flushTempDirty уводит в GPU дельты предыдущих кликов этого же drain,
            // cancelReadbacks гасит висящие PBO-слоты, чтобы их урожай не затёр взрывное
            // состояние после uploadDynamic.
            gpu.flushTempDirty();
            gpu.cancelReadbacks();
            gpu.downloadCurrent(TemperatureMap.getTemps(), TemperatureMap.getVx(), TemperatureMap.getVy());
            gpu.downloadDensity(TemperatureMap.getDensity());
        }
        float radius = EXPLOSION_RADIUS;
        float[] density = TemperatureMap.getDensity();
        int r = EXPLOSION_RADIUS;
        for (int dy = -r; dy <= r; dy++) {
            for (int dx = -r; dx <= r; dx++) {
                int x = ex + dx;
                int y = ey + dy;
                if (!world.inBounds(x, y)) {
                    continue;
                }
                float dist = (float) Math.hypot(dx, dy);
                if (dist >= radius) {
                    continue;
                }
                float fall = 1f - dist / radius;
                float core = fall * fall;
                int idx = TemperatureMap.pos2index(x, y);
                density[idx] += EXPLOSION_PRESSURE * core;
                TemperatureMap.addTemp(x, y, EXPLOSION_TEMPERATURE * core * fall);
            }
        }
        TemperatureMap.markAreaActive(ex, ey, r + 2);
        if (gpu != null) {
            // Температура уехала в GPU через очередь addTemp, а вот давление лежит только
            // в CPU-зеркале: частичной заливки density нет, поэтому заливаем динамику целиком
            // (повторная заливка тех же temps из очереди на следующем тике идемпотентна).
            // Divergence не заливаем (null = нули): CPU-зеркало её не обновляет, а prePressure
            // всё равно пересчитывает её на GPU до SOR. Побочно uploadDynamic сбрасывает haze.
            gpu.uploadDynamic(TemperatureMap.getTemps(), TemperatureMap.getVx(),
                    TemperatureMap.getVy(), TemperatureMap.getDensity(), null);
        }
        System.out.printf("Explosion at (%d,%d), radius=%d, +%.0f°C, +%.0f pressure%n",
                ex, ey, EXPLOSION_RADIUS, EXPLOSION_TEMPERATURE, EXPLOSION_PRESSURE);
    }

    private static void buildDebugTerrain(World w) {
        Block stone = content.blockById("stone");
        Block dirt = content.blockById("dirt");
        Block grass = content.blockById("grass");
        Block sand = content.blockById("sand");
        Block snow = content.blockById("snow");

        int sizeX = w.sizeX;
        int sizeY = w.sizeY;
        double base = sizeY * 0.55;
        double phase = 0.37;
        int minTop = Math.min(160, Math.max(1, sizeY / 4));
        int maxTop = Math.max(minTop + 1, sizeY - Math.min(180, Math.max(1, sizeY / 4)));
        double amp1 = Math.min(55.0, sizeY * 0.055);
        double amp2 = Math.min(25.0, sizeY * 0.025);
        double amp3 = Math.min(10.0, sizeY * 0.01);

        short[] tops = new short[sizeX];
        Block[] surfaces = new Block[sizeX];
        Block[] fillers = new Block[sizeX];
        int worldMaxTop = 0;
        for (int x = 0; x < sizeX; x++) {
            double t = 2.0 * Math.PI * x / sizeX;
            double height = base
                    + amp1 * Math.sin(t + phase)
                    + amp2 * Math.sin(3.0 * t + 1.7)
                    + amp3 * Math.sin(7.0 * t + 0.4);
            int top = (int) Math.clamp(Math.round(height), minTop, maxTop);
            tops[x] = (short) top;
            worldMaxTop = Math.max(worldMaxTop, top);

            float biomeTemp = biomeTempAt(x, sizeX);
            surfaces[x] = biomeTemp < -5f ? snow : biomeTemp > 35f ? sand : grass;
            fillers[x] = biomeTemp > 35f ? sand : biomeTemp < -5f ? snow : dirt;
        }

        for (int y = 0; y < worldMaxTop; y++) {
            for (int x = 0; x < sizeX; x++) {
                int top = tops[x];
                if (y >= top) {
                    continue;
                }
                Block block;
                if (y == top - 1) {
                    block = surfaces[x];
                } else if (y >= top - 7) {
                    block = fillers[x];
                } else {
                    block = stone;
                }
                w.set(x, y, block, false);
            }
        }
    }

    private static float biomeTempAt(int x, int sizeX) {
        double t = 2.0 * Math.PI * x / sizeX;
        return (float) (8.0 + 28.0 * Math.sin(t - 0.7) + 14.0 * Math.sin(2.0 * t + 1.2));
    }

    private static void seedInitialTemperatures(World w) {
        int sizeX = w.sizeX;
        int sizeY = w.sizeY;
        float[] temps = TemperatureMap.getTemps();
        int yLowerBound = sizeY / 2;
        double c = 5.0 / yLowerBound;

        float[] biomeTemps = new float[sizeX];
        short[] biomeBottoms = new short[sizeX];
        short[] biomeTops = new short[sizeX];
        for (int x = 0; x < sizeX; x++) {
            int surfaceY = w.surfaces[x];
            biomeTemps[x] = biomeTempAt(x, sizeX);
            biomeBottoms[x] = (short) Math.max(0, surfaceY - 5);
            biomeTops[x] = (short) Math.min(sizeY - 1, surfaceY + 10);
        }

        for (int y = 0; y < sizeY; y++) {
            for (int x = 0; x < sizeX; x++) {
                boolean solid = w.getBlock(x, y).type == Block.Type.SOLID;
                float temp;
                if (y >= biomeBottoms[x] && y <= biomeTops[x]) {
                    temp = biomeTemps[x];
                } else if (solid) {
                    if (y <= yLowerBound) {
                        temp = (float) (1000.0 * Math.exp(-c * y) + 12.0);
                    } else {
                        temp = 0.0f;
                    }
                } else {
                    temp = 20.0f;
                }
                temps[TemperatureMap.pos2index(x, y)] = temp;
            }
        }
    }

    private static void clearFieldsToZero() {
        java.util.Arrays.fill(TemperatureMap.getTemps(), 0f);
        java.util.Arrays.fill(TemperatureMap.getDensity(), 0f);
        java.util.Arrays.fill(TemperatureMap.getVx(), 0f);
        java.util.Arrays.fill(TemperatureMap.getVy(), 0f);
        java.util.Arrays.fill(TemperatureMap.getDivergence(), 0f);
    }

    private static void seedExplosion(World w) {
        if (w.sizeX < 3 || w.sizeY < 3) {
            return;
        }
        int maxSurface = 0;
        for (int s : w.surfaces) {
            if (s > maxSurface) {
                maxSurface = s;
            }
        }
        int ex = w.sizeX / 2;
        int ey = Math.min(w.sizeY - 1 - Math.max(40, w.sizeY / 12),
                maxSurface + Math.max(60, w.sizeY / 12));
        ex = Math.clamp(ex, 1, w.sizeX - 2);
        ey = Math.clamp(ey, 1, w.sizeY - 2);
        float radius = EXPLOSION_RADIUS;

        float[] temps = TemperatureMap.getTemps();
        float[] density = TemperatureMap.getDensity();
        int rInt = (int) Math.ceil(radius);
        for (int y = Math.max(0, ey - rInt); y <= Math.min(w.sizeY - 1, ey + rInt); y++) {
            for (int x = Math.max(0, ex - rInt); x <= Math.min(w.sizeX - 1, ex + rInt); x++) {
                if (w.getBlock(x, y).type == Block.Type.SOLID) {
                    continue;
                }
                double dx = x - ex;
                double dy = y - ey;
                double dist = Math.hypot(dx, dy);
                if (dist >= radius) {
                    continue;
                }
                double fall = 1.0 - dist / radius;
                double core = fall * fall;
                int idx = TemperatureMap.pos2index(x, y);
                // Резкий прирост давления + горячее ядро взрыва.
                density[idx] += (float) (EXPLOSION_PRESSURE * core);
                temps[idx] = Math.max(temps[idx], (float) (20.0 + EXPLOSION_TEMPERATURE * core * fall));
            }
        }
        TemperatureMap.markAreaActive(ex, ey, rInt + 2);
        System.out.printf("TemperatureMapDebug: explosion seeded at (%d,%d), radius=%.1f%n", ex, ey, radius);
    }

    private static void renderFrameRgb(World w, float[] temps, int[] rgb,
                                       int sizeX, int sizeY) {
        short[] tiles = w.tiles;
        for (int y = 0; y < sizeY; y++) {
            int srcRow = y * sizeX;
            int dstRow = (sizeY - 1 - y) * sizeX;
            for (int x = 0; x < sizeX; x++) {
                int idx = srcRow + x;
                float t = temps[idx];
                int r = t >= 0f ? (int) Math.min(255f, Math.max(0f, t * 2.96020408f)) : 0;
                int b = t < 0f ? (int) Math.min(255f, Math.max(0f, -t * 2.96396746f)) : 0;
                int g = 0;
                if (tiles[idx] != 0) {
                    r = Math.min(255, r + 25);
                    g = Math.min(255, g + 25);
                    b = Math.min(255, b + 25);
                }
                rgb[dstRow + x] = (r << 16) | (g << 8) | b;
            }
        }
    }

    private static void rgbToRaw(int[] rgb, byte[] raw) {
        int k = 0;
        for (int p = 0; p < rgb.length; p++) {
            int c = rgb[p];
            raw[k++] = (byte) (c >>> 16);
            raw[k++] = (byte) (c >>> 8);
            raw[k++] = (byte) c;
        }
    }

    /// Визуализация взрыва: давление (яркая волна), приглушённая температура и ветер.
    private static void renderExplosionFrameRgb(World w, float[] temps, float[] density,
                                                float[] vx, float[] vy,
                                                int[] rgb,
                                                int sizeX, int sizeY) {
        short[] tiles = w.tiles;
        final double logPressureMax = Math.log1p(EXPLOSION_PRESSURE);
        for (int y = 0; y < sizeY; y++) {
            int srcRow = y * sizeX;
            int dstRow = (sizeY - 1 - y) * sizeX;
            for (int x = 0; x < sizeX; x++) {
                int idx = srcRow + x;
                float t = temps[idx];
                float p = density[idx];

                // Приглушённый температурный фон.
                int r = 0, g = 0, b = 0;
                if (t >= 0f) {
                    r = (int) Math.min(90f, t * 0.9f);
                } else {
                    b = (int) Math.min(90f, -t * 0.3f);
                }

                // Давление: положительное — жёлто-белая вспышка, отрицательное — циан.
                float pf = (float) (Math.log1p(Math.abs(p)) / logPressureMax);
                pf = Math.clamp(pf, 0f, 1f);
                float h = Math.min(3f, pf * 3f);
                if (p >= 0f) {
                    r += (int) (255f * Math.min(1f, h));
                    g += (int) (255f * Math.max(0f, Math.min(1f, h - 1f)));
                    b += (int) (255f * Math.max(0f, Math.min(1f, h - 2f)));
                } else {
                    b += (int) (255f * Math.min(1f, h));
                    g += (int) (220f * Math.max(0f, Math.min(1f, h - 1f)));
                    r += (int) (120f * Math.max(0f, Math.min(1f, h - 2f)));
                }

                if (tiles[idx] != 0) {
                    r = Math.min(255, r + 30);
                    g = Math.min(255, g + 28);
                    b = Math.min(255, b + 24);
                }
                rgb[dstRow + x] = (Math.min(255, r) << 16) | (Math.min(255, g) << 8) | Math.min(255, b);
            }
        }

        // Разреженные стрелки ветра, чтобы была видна ударная волна.
        int step = Math.max(12, sizeX / 40);
        for (int wy = step / 2; wy < sizeY; wy += step) {
            for (int wx = step / 2; wx < sizeX; wx += step) {
                int idx = wy * sizeX + wx;
                if (tiles[idx] != 0) {
                    continue;
                }
                float fx = vx[idx];
                float fy = vy[idx];
                float force = (float) Math.hypot(fx, fy);
                if (!(force > 0.05f)) {
                    continue;
                }
                float len = Math.min(16f, force * 0.55f);
                int x0 = wx;
                int y0 = sizeY - 1 - wy;
                int x1 = Math.round(x0 + fx / force * len);
                int y1 = Math.round(y0 - fy / force * len);
                drawBlendedLine(rgb, sizeX, sizeY, x0, y0, x1, y1, 0xB8E4FF);
            }
        }
    }

    private static void drawBlendedLine(int[] rgb, int w, int h, int x0, int y0, int x1, int y1, int color) {
        int dx = Math.abs(x1 - x0);
        int dy = -Math.abs(y1 - y0);
        int sx = x0 < x1 ? 1 : -1;
        int sy = y0 < y1 ? 1 : -1;
        int err = dx + dy;
        int cr = (color >>> 16) & 0xFF;
        int cg = (color >>> 8) & 0xFF;
        int cb = color & 0xFF;
        while (true) {
            if (x0 >= 0 && x0 < w && y0 >= 0 && y0 < h) {
                int pos = y0 * w + x0;
                int old = rgb[pos];
                int r = (((old >>> 16) & 0xFF) + cr) >>> 1;
                int g = (((old >>> 8) & 0xFF) + cg) >>> 1;
                int b = ((old & 0xFF) + cb) >>> 1;
                rgb[pos] = (r << 16) | (g << 8) | b;
            }
            if (x0 == x1 && y0 == y1) {
                break;
            }
            int e2 = err << 1;
            if (e2 >= dy) {
                err += dy;
                x0 += sx;
            }
            if (e2 <= dx) {
                err += dx;
                y0 += sy;
            }
        }
    }

    /// Скрытый OpenGL 4.6 контекст на главном потоке для GPU-хоста дебаггера
    /// (паттерн PrecisionBenchmark): вся симуляция и так идёт на главном потоке,
    /// поэтому отдельный render-thread и игровое Window не нужны.
    private static final class GpuContext implements AutoCloseable {
        private long handle = NULL;
        private GLFWErrorCallback errorCallback;
        private boolean closed;
        private boolean glfwInitialized;
        private boolean capabilitiesCreated;

        /// @return контекст либо null, если GL недоступен (вызывающий откатывается в CPU).
        static GpuContext openOrNull() {
            GpuContext ctx = new GpuContext();
            try {
                ctx.errorCallback = GLFWErrorCallback.createPrint(System.err).set();
                if (!glfwInit()) {
                    throw new IllegalStateException("glfwInit failed (no display?)");
                }
                ctx.glfwInitialized = true;
                glfwDefaultWindowHints();
                glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
                glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4);
                glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 6);
                glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
                glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE);
                ctx.handle = glfwCreateWindow(1, 1, "TemperatureMapDebug GPU", NULL, NULL);
                if (ctx.handle == NULL) {
                    throw new IllegalStateException("cannot create OpenGL 4.6 context");
                }
                glfwMakeContextCurrent(ctx.handle);
                glfwSwapInterval(0);
                // Флаг — ДО вызова: если createCapabilities упадёт уже после установки
                // ThreadLocal-капабилити, close() обязан их очистить.
                ctx.capabilitiesCreated = true;
                GL.createCapabilities();
                System.out.printf("TemperatureMapDebug: GPU context (hidden 1x1): renderer=%s version=%s%n",
                        glGetString(GL_RENDERER), glGetString(GL_VERSION));
                return ctx;
            } catch (Throwable t) {
                System.out.printf("TemperatureMapDebug: GPU context unavailable: %s%n", t);
                ctx.close();
                return null;
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                // Только если этот запуск реально создал окно с контекстом: иначе disposeGpu
                // мог бы снести чужой хост под чужим/отсутствующим контекстом.
                if (handle != NULL) {
                    // Обязан отработать до glfwDestroyWindow, на потоке с current-контекстом.
                    TemperatureMap.disposeGpu();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (handle != NULL) {
                    glfwDestroyWindow(handle);
                    handle = NULL;
                }
            } catch (Throwable ignored) {
            }
            if (capabilitiesCreated) {
                try {
                    // ThreadLocal-капабилити уничтоженного контекста не должны пережить его:
                    // следующий запуск в этой же JVM обязан создать свои.
                    GL.setCapabilities(null);
                } catch (Throwable ignored) {
                }
                capabilitiesCreated = false;
            }
            // Callback освобождаем ДО glfwTerminate и из удержанной ссылки:
            // после terminate glfwSetErrorCallback может уже не работать.
            if (errorCallback != null) {
                try {
                    GLFWErrorCallback callback = glfwSetErrorCallback(null);
                    if (callback != null) {
                        callback.free();
                    }
                } catch (Throwable ignored) {
                    try {
                        errorCallback.free();
                    } catch (Throwable ignoredToo) {
                    }
                }
                errorCallback = null;
            }
            try {
                if (glfwInitialized) {
                    glfwTerminate();
                    glfwInitialized = false;
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class HeatmapWindow implements AutoCloseable {
        enum CubeAction { HEAT, COLD, EXPLOSION }

        record WorldClick(int x, int y, CubeAction action) {}

        private final JFrame frame;
        private final JPanel panel;
        private final int worldW;
        private final int worldH;
        /// Фактический бэкенд симуляции ("GPU"/"CPU") — рисуется в оверлее поверх карты;
        /// может смениться на CPU посреди прогона при падении GPU-тика.
        private volatile String backendLabel;
        private final String baseTitle;
        private final Object stateLock = new Object();
        private final Object imageLock = new Object();
        private final AtomicBoolean paused = new AtomicBoolean();
        private final AtomicBoolean readoutEnabled = new AtomicBoolean();
        private final AtomicBoolean cameraDirty = new AtomicBoolean();
        private final ConcurrentLinkedQueue<WorldClick> clicks = new ConcurrentLinkedQueue<>();
        private volatile boolean closed;
        private volatile int windowTick;
        private volatile int viewW;
        private volatile int viewH;
        private volatile Readout readout = Readout.EMPTY;
        private int hoverX = -1;
        private int hoverY = -1;

        private record Readout(int x, int y, int worldX, int worldY, float temp, float pressure) {
            static final Readout EMPTY = new Readout(-1, -1, -1, -1, 0f, 0f);
        }

        /// Последний сэмпл невязки SOR по клетке под курсором + её история за тики.
        private record SolverSnapshot(int cellX, int cellY, float residual, float absResidual,
                                      float gaussDelta, float gaussResidual, int sorIterations,
                                      float sorOmegaFirst, float sorOmegaRest,
                                      boolean valid, float[] spark, float[] gaussSpark) {
            static final SolverSnapshot EMPTY = new SolverSnapshot(-1, -1, 0f, 0f, Float.NaN, Float.NaN,
                    0, Float.NaN, Float.NaN, false, new float[0], new float[0]);
        }

        private final Object solverLock = new Object();
        private final ArrayDeque<Float> solverHistory = new ArrayDeque<>();
        private final ArrayDeque<Float> gaussHistory = new ArrayDeque<>();
        private int solverCellX = -1;
        private int solverCellY = -1;
        private volatile SolverSnapshot solverSnapshot = SolverSnapshot.EMPTY;

        // F3+D таблица ScopeProfiler как в игре; снимок обновляется не чаще 4 раз/с.
        private volatile List<ScopeProfiler.Entry> profilerRows = List.of();
        private volatile long profilerSnapshotAtNs;
        private int[] profilerColumnWidths;
        private int[] profilerColumnXs;
        private int profilerTotalWidth;
        private boolean f3Held;
        private boolean dHeld;
        private boolean rHeld;
        private boolean pHeld;
        private boolean profilerCleanupDone;
        /// Сериализует EDT-тогглы профайлера с cleanup в close() (sim-поток):
        /// volatile-closed одного мало — тоггл, уже вошедший и прерванный до toggle(),
        /// обязан либо целиком предшествовать cleanup, либо целиком после него.
        private final Object profilerLock = new Object();

        /// Диспетчер F3/D/R вместо InputMap-привязок: видит клавиши с любыми модификаторами
        /// (как justPressed в игровом InputHandler) и не залипает на released с Shift.
        /// Создаётся в конструкторе после присвоения frame (blank final).
        private java.awt.KeyEventDispatcher profilerKeyDispatcher;

        private double zoom;
        private double camX;
        private double camY;
        private boolean panActive;
        private boolean dragging;
        private int pressStartX;
        private int pressStartY;
        private double pressCamX;
        private double pressCamY;
        private CubeAction heldAction;
        private int mouseX;
        private int mouseY;
        private long pressStartNs;
        private long lastRepeatNs;
        private boolean clickEmitted;

        private BufferedImage image;
        private int[] pixelBuffer;
        private int[] colIndex;
        private boolean[] colInside;

        static HeatmapWindow open(String title, int worldW, int worldH, String backendLabel) throws IOException {
            java.util.Objects.requireNonNull(backendLabel, "backendLabel");
            AtomicReference<HeatmapWindow> ref = new AtomicReference<>();
            AtomicReference<Throwable> error = new AtomicReference<>();
            try {
                SwingUtilities.invokeAndWait(() -> {
                    try {
                        ref.set(new HeatmapWindow(title, worldW, worldH, backendLabel));
                    } catch (Throwable t) {
                        error.set(t);
                    }
                });
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while opening window", e);
            } catch (InvocationTargetException e) {
                throw new IOException("Failed to open window", e.getCause());
            }
            if (error.get() != null) {
                throw new IOException("Failed to open window", error.get());
            }
            return ref.get();
        }

        private HeatmapWindow(String title, int worldW, int worldH, String backendLabel) {
            this.worldW = worldW;
            this.worldH = worldH;
            this.baseTitle = title;
            this.backendLabel = java.util.Objects.requireNonNull(backendLabel, "backendLabel");
            Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
            double maxW = Math.max(320, Math.min(1100, screen.getWidth() - 120));
            double maxH = Math.max(240, Math.min(800, screen.getHeight() - 160));
            double fit = Math.min(maxW / worldW, maxH / worldH);
            int panelW = Math.max(1, (int) Math.round(worldW * fit));
            int panelH = Math.max(1, (int) Math.round(worldH * fit));
            // Не даём окну стать уже строки управления (насколько позволяет экран).
            panelW = Math.max(panelW, (int) Math.min(maxW, 640));
            viewW = panelW;
            viewH = panelH;
            this.zoom = Math.min(panelW / (double) worldW, panelH / (double) worldH);
            this.camX = worldW * 0.5;
            this.camY = worldH * 0.5;

            panel = new JPanel() {
                @Override
                protected void paintComponent(Graphics g) {
                    super.paintComponent(g);
                    synchronized (imageLock) {
                        if (image != null) {
                            g.drawImage(image, 0, 0, getWidth(), getHeight(), null);
                        }
                    }
                    String text = "tick " + windowTick + "  [" + backendLabel + "]"
                            + (paused.get() ? "  [PAUSED]" : "");
                    g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 16));
                    drawShadowedText(g, text, 10, 20);
                    g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 13));
                    drawShadowedText(g,
                            "ЛКМ: тепловой куб  |  ПКМ: холодный куб  |  СКМ: взрыв",
                            10, 42);
                    drawShadowedText(g,
                            "Ctrl+ЛКМ: перемещение  |  Колесо: зум  |  Space: пауза  |  Esc: выход",
                            10, 60);
                    drawShadowedText(g,
                            "E: T/P + SORres + Gauss + iters/w  |  F3+D / Ctrl+P: profiler (F3+R сброс)  |  Удержание кнопок — создание",
                            10, 78);
                    Readout r = readout;
                    if (readoutEnabled.get() && r != null && r != Readout.EMPTY
                            && r.x == hoverX && r.y == hoverY) {
                        String readoutText = String.format(Locale.ROOT, "T: %.1f °C   P: %.2f",
                                r.temp, r.pressure);
                        // Вторая строка: невязка SOR именно по клетке под курсором и её тренд за тики.
                        SolverSnapshot snap = solverSnapshot;
                        String solverText = null;
                        String gaussText = null;
                        String gaussResText = null;
                        String workText = null;
                        float[] spark = null;
                        float[] gaussSpark = null;
                        if (snap != null && snap.cellX == r.worldX && snap.cellY == r.worldY) {
                            if (snap.valid) {
                                solverText = String.format(Locale.ROOT, "|SORres|: %.3g %s",
                                        snap.absResidual, solverTrendArrow(snap.spark));
                                if (Float.isFinite(snap.gaussDelta)) {
                                    gaussText = String.format(Locale.ROOT, "err(SOR)=|SOR-Gauss15|: %.3g", snap.gaussDelta);
                                    gaussResText = String.format(Locale.ROOT, "res(Gauss15): %.2g", snap.gaussResidual);
                                } else {
                                    gaussText = "Gauss15: —";
                                }
                                workText = solverWorkText(snap.sorIterations, snap.sorOmegaFirst, snap.sorOmegaRest);
                                spark = snap.spark;
                                gaussSpark = snap.gaussSpark;
                            } else {
                                // Твёрдая клетка: SOR там не живёт — объясняем, а не молча схлопываем бокс.
                                solverText = "SORres: —";
                                gaussText = "Gauss15: —";
                                workText = "SOR: iters=0  w=—";
                            }
                        }
                        g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 13));
                        FontMetrics fm = g.getFontMetrics();
                        int th = fm.getHeight();
                        int sparkCount = spark != null ? Math.min(spark.length, 48) : 0;
                        int sparkW = sparkCount > 1 ? sparkCount * 2 + 2 : 0;
                        int labelW = 0;
                        if (solverText != null) {
                            labelW = Math.max(labelW, fm.stringWidth(solverText));
                        }
                        if (gaussText != null) {
                            labelW = Math.max(labelW, fm.stringWidth(gaussText));
                        }
                        int tw = fm.stringWidth(readoutText);
                        if (gaussResText != null) {
                            tw = Math.max(tw, fm.stringWidth(gaussResText));
                        }
                        if (workText != null) {
                            tw = Math.max(tw, fm.stringWidth(workText));
                        }
                        if (sparkW > 0 && labelW > 0) {
                            tw = Math.max(tw, labelW + 10 + sparkW);
                        }
                        int lines = 1 + (solverText != null ? 1 : 0) + (gaussText != null ? 1 : 0)
                                + (gaussResText != null ? 1 : 0) + (workText != null ? 1 : 0);
                        int boxH = lines * th + (lines - 1) * 2 + 4;
                        int bx = r.x + 16;
                        int by = r.y + 16;
                        if (bx + tw + 8 > getWidth()) {
                            bx = r.x - 16 - tw - 8;
                        }
                        if (by + boxH + 4 > getHeight()) {
                            by = r.y - boxH - 20;
                        }
                        bx = Math.max(4, Math.min(bx, Math.max(4, getWidth() - tw - 8)));
                        by = Math.max(4, Math.min(by, Math.max(4, getHeight() - boxH - 4)));
                        g.setColor(new Color(0, 0, 0, 180));
                        g.fillRect(bx, by, tw + 8, boxH);
                        drawShadowedText(g, readoutText, bx + 4, by + fm.getAscent());
                        if (solverText != null) {
                            int line2Y = by + th + 2 + fm.getAscent();
                            drawShadowedText(g, solverText, bx + 4, line2Y);
                            if (sparkW > 0) {
                                int sparkStart = spark.length - sparkCount;
                                float max = 0f;
                                for (int i = sparkStart; i < spark.length; i++) {
                                    max = Math.max(max, spark[i]);
                                    if (gaussSpark != null && i < gaussSpark.length && Float.isFinite(gaussSpark[i])) {
                                        max = Math.max(max, gaussSpark[i]);
                                    }
                                }
                                int sparkX = bx + 4 + labelW + 10;
                                int blueBaseY = by + 2 * th + 3;
                                int errorBaseY = by + 3 * th + 5;
                                Color sparkBlue = new Color(80, 200, 255);
                                Color sparkGreen = new Color(70, 220, 100);
                                Color sparkRed = new Color(255, 80, 70);
                                for (int i = 0; i < sparkCount; i++) {
                                    int x = sparkX + i * 2;
                                    float v = spark[sparkStart + i];
                                    int bh = max > 0 ? Math.max(1, Math.round(11f * v / max)) : 1;
                                    g.setColor(sparkBlue);
                                    g.fillRect(x, blueBaseY - bh, 1, bh);
                                    if (gaussSpark == null || sparkStart + i >= gaussSpark.length
                                            || !Float.isFinite(gaussSpark[sparkStart + i])) {
                                        continue;
                                    }
                                    float gaussValue = gaussSpark[sparkStart + i];
                                    int gh = gaussValue > 0 && max > 0 ? Math.max(1, Math.round(11f * gaussValue / max)) : 0;
                                    if (gh > 0) {
                                        g.setColor(solverErrorIsRed(v, gaussValue) ? sparkRed : sparkGreen);
                                        g.fillRect(x, errorBaseY - gh, 1, gh);
                                    }
                                }
                            }
                        }
                        if (gaussText != null) {
                            int line3Y = by + 2 * (th + 2) + fm.getAscent();
                            drawShadowedText(g, gaussText, bx + 4, line3Y);
                        }
                        if (gaussResText != null) {
                            int line4Y = by + 3 * (th + 2) + fm.getAscent();
                            drawShadowedText(g, gaussResText, bx + 4, line4Y);
                        }
                        if (workText != null) {
                            int line5Y = by + 4 * (th + 2) + fm.getAscent();
                            drawShadowedText(g, workText, bx + 4, line5Y);
                        }
                    }
                    if (ScopeProfiler.isEnabled()) {
                        drawProfilerTable(g);
                    }
                }

                /// Таблица ScopeProfiler как в игровом F3+D: NAME | MIN | AVG | MAX | CALLS (ns),
                /// группы cpu.*/gpu.* подряд, сортировка по max, dropped-счётчик у шапки,
                /// обрезка по границам групп со строкой "... N more". Панель — правый нижний
                /// угол, шапка внизу, строки растут вверх (как в игре).
                private void drawProfilerTable(Graphics g) {
                    g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
                    FontMetrics fm = g.getFontMetrics();
                    int lineH = fm.getHeight();
                    long now = System.nanoTime();
                    if (now - profilerSnapshotAtNs > 250_000_000L) {
                        profilerRows = ScopeProfiler.groupedSnapshot();
                        profilerSnapshotAtNs = now;
                        // Ширины колонок считаем вместе со снимком (шрифт фиксирован):
                        // перерисовки по движению мыши не должны перемерять все строки.
                        int[] widths = new int[5];
                        String[] header0 = {"NAME", "MIN(ns)", "AVG(ns)", "MAX(ns)", "CALLS"};
                        for (int i = 0; i < header0.length; i++) {
                            widths[i] = fm.stringWidth(header0[i]);
                        }
                        for (var row : profilerRows) {
                            widths[0] = Math.max(widths[0], fm.stringWidth(row.name()));
                            widths[1] = Math.max(widths[1], fm.stringWidth(Long.toString(row.minNs())));
                            widths[2] = Math.max(widths[2], fm.stringWidth(Long.toString(row.avgNs())));
                            widths[3] = Math.max(widths[3], fm.stringWidth(Long.toString(row.maxNs())));
                            widths[4] = Math.max(widths[4], fm.stringWidth(Long.toString(row.calls())));
                        }
                        int pad = fm.stringWidth("   ");
                        int[] xs0 = columnXs(widths, pad);
                        int total = xs0[xs0.length - 1] + widths[widths.length - 1];
                        int maxPanelWidth = getWidth() - 16;
                        if (total > maxPanelWidth) {
                            widths[0] = Math.max(fm.stringWidth("NAME"),
                                    widths[0] - (total - maxPanelWidth));
                            xs0 = columnXs(widths, pad);
                            total = xs0[xs0.length - 1] + widths[widths.length - 1];
                        }
                        profilerColumnWidths = widths;
                        profilerColumnXs = xs0;
                        profilerTotalWidth = total;
                    }
                    List<ScopeProfiler.Entry> rows = profilerRows;
                    String[] header = {"NAME", "MIN(ns)", "AVG(ns)", "MAX(ns)", "CALLS"};
                    int[] widths = profilerColumnWidths;
                    int[] xs = profilerColumnXs;
                    int totalWidth = profilerTotalWidth;
                    if (widths == null || xs == null) {
                        return;
                    }
                    int x0 = Math.max(0, getWidth() - totalWidth - 8);
                    int headerTop = getHeight() - 8 - lineH;
                    if (headerTop < 0) {
                        return;
                    }
                    long dropped = GpuTimer.droppedSamples();
                    int droppedLines = dropped > 0 ? 1 : 0;
                    int capacity = Math.max(0, (headerTop - droppedLines * lineH - 8) / lineH);
                    int visible = rows.size();
                    boolean truncated = rows.size() > capacity;
                    if (truncated) {
                        int maxRows = Math.max(0, capacity - 1);
                        visible = 0;
                        while (visible < maxRows && visible < rows.size()) {
                            String key = ScopeProfiler.groupKey(rows.get(visible).name());
                            int end = visible;
                            while (end < rows.size()
                                    && ScopeProfiler.groupKey(rows.get(end).name()).equals(key)) {
                                end++;
                            }
                            if (end > maxRows) {
                                break;
                            }
                            visible = end;
                        }
                    }
                    drawProfilerRow(g, x0, headerTop, lineH, totalWidth, header, xs, widths, fm);
                    int yTop = headerTop;
                    if (dropped > 0 && yTop - lineH >= 0) {
                        yTop -= lineH;
                        g.setColor(new Color(0, 0, 0, 128));
                        g.fillRect(x0, yTop, totalWidth, lineH);
                        drawShadowedText(g, "dropped GPU queries: " + dropped, x0, yTop + fm.getAscent());
                    }
                    for (int i = 0; i < visible; i++) {
                        var row = rows.get(i);
                        yTop -= lineH;
                        drawProfilerRow(g, x0, yTop, lineH, totalWidth,
                                new String[]{fitProfilerText(row.name(), widths[0], fm),
                                        Long.toString(row.minNs()), Long.toString(row.avgNs()),
                                        Long.toString(row.maxNs()), Long.toString(row.calls())},
                                xs, widths, fm);
                    }
                    int hidden = rows.size() - visible;
                    if (hidden > 0 && yTop - lineH >= 0) {
                        yTop -= lineH;
                        drawProfilerRow(g, x0, yTop, lineH, totalWidth,
                                new String[]{"... " + hidden + " more", "", "", "", ""},
                                xs, widths, fm);
                    }
                }

                private int[] columnXs(int[] widths, int pad) {
                    int[] xs = new int[widths.length];
                    for (int i = 1; i < widths.length; i++) {
                        xs[i] = xs[i - 1] + widths[i - 1] + pad;
                    }
                    return xs;
                }

                private String fitProfilerText(String text, int maxWidth, FontMetrics fm) {
                    if (fm.stringWidth(text) <= maxWidth) {
                        return text;
                    }
                    String ellipsis = "...";
                    int end = text.length();
                    while (end > 0 && fm.stringWidth(text.substring(0, end)) + fm.stringWidth(ellipsis) > maxWidth) {
                        end--;
                    }
                    return text.substring(0, end) + ellipsis;
                }

                private void drawProfilerRow(Graphics g, int x0, int top, int lineH, int totalWidth,
                                             String[] cells, int[] xs, int[] widths, FontMetrics fm) {
                    g.setColor(new Color(0, 0, 0, 128));
                    g.fillRect(x0, top, totalWidth, lineH);
                    for (int i = 0; i < cells.length; i++) {
                        int x = x0 + xs[i];
                        if (i > 0) {
                            x += widths[i] - fm.stringWidth(cells[i]);
                        }
                        drawShadowedText(g, cells[i], x, top + fm.getAscent());
                    }
                }

                private void drawShadowedText(Graphics g, String text, int x, int y) {
                    g.setColor(Color.BLACK);
                    g.drawString(text, x + 1, y + 1);
                    g.setColor(Color.WHITE);
                    g.drawString(text, x, y);
                }
            };
            panel.setPreferredSize(new Dimension(panelW, panelH));
            panel.setBackground(Color.BLACK);
            panel.setFocusable(true);
            panel.addComponentListener(new java.awt.event.ComponentAdapter() {
                @Override
                public void componentResized(java.awt.event.ComponentEvent e) {
                    synchronized (stateLock) {
                        viewW = Math.max(1, panel.getWidth());
                        viewH = Math.max(1, panel.getHeight());
                        hoverX = -1;
                        hoverY = -1;
                        clampCameraLocked();
                    }
                    readout = Readout.EMPTY;
                    cameraDirty.set(true);
                    panel.repaint();
                }
            });
            panel.addMouseWheelListener(e -> zoomAt(e.getX(), e.getY(), e.getPreciseWheelRotation()));
            panel.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseExited(MouseEvent e) {
                    synchronized (stateLock) {
                        hoverX = -1;
                        hoverY = -1;
                    }
                    readout = Readout.EMPTY;
                    panel.repaint();
                }

                @Override
                public void mousePressed(MouseEvent e) {
                    boolean ctrlLeft = SwingUtilities.isLeftMouseButton(e) && e.isControlDown();
                    CubeAction action = ctrlLeft ? null : actionForButton(e);
                    synchronized (stateLock) {
                        panActive = ctrlLeft;
                        dragging = false;
                        pressStartX = e.getX();
                        pressStartY = e.getY();
                        pressCamX = camX;
                        pressCamY = camY;
                        heldAction = action;
                        mouseX = e.getX();
                        mouseY = e.getY();
                        pressStartNs = System.nanoTime();
                        lastRepeatNs = pressStartNs;
                        clickEmitted = false;
                        if (action != null) {
                            WorldClick click = toWorldClickLocked(action, mouseX, mouseY);
                            if (click != null) {
                                clicks.add(click);
                                clickEmitted = true;
                            }
                        }
                    }
                }

                @Override
                public void mouseReleased(MouseEvent e) {
                    synchronized (stateLock) {
                        panActive = false;
                        dragging = false;
                        heldAction = null;
                        clickEmitted = false;
                    }
                }
            });
            panel.addMouseMotionListener(new MouseAdapter() {
                @Override
                public void mouseMoved(MouseEvent e) {
                    synchronized (stateLock) {
                        hoverX = e.getX();
                        hoverY = e.getY();
                    }
                    panel.repaint();
                }

                @Override
                public void mouseDragged(MouseEvent e) {
                    synchronized (stateLock) {
                        hoverX = e.getX();
                        hoverY = e.getY();
                    }
                    boolean movedCamera = false;
                    synchronized (stateLock) {
                        if (panActive) {
                            int dx = e.getX() - pressStartX;
                            int dy = e.getY() - pressStartY;
                            if (!dragging && Math.abs(dx) + Math.abs(dy) < 3) {
                                return;
                            }
                            dragging = true;
                            camX = pressCamX - dx / zoom;
                            camY = pressCamY + dy / zoom;
                            clampCameraLocked();
                            movedCamera = true;
                        } else if (heldAction != null) {
                            mouseX = e.getX();
                            mouseY = e.getY();
                        }
                    }
                    if (movedCamera) {
                        cameraDirty.set(true);
                    }
                }
            });

            frame = new JFrame(title + " [" + backendLabel + "]");
            frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
            frame.addWindowListener(new WindowAdapter() {
                @Override
                public void windowClosing(WindowEvent e) {
                    closed = true;
                }

                @Override
                public void windowClosed(WindowEvent e) {
                    closed = true;
                }
            });
            InputMap inputMap = frame.getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW);
            ActionMap actionMap = frame.getRootPane().getActionMap();
            inputMap.put(KeyStroke.getKeyStroke("SPACE"), "togglePause");
            actionMap.put("togglePause", new AbstractAction() {
                @Override
                public void actionPerformed(ActionEvent e) {
                    paused.set(!paused.get());
                    panel.repaint();
                }
            });
            inputMap.put(KeyStroke.getKeyStroke("ESCAPE"), "closeWindow");
            actionMap.put("closeWindow", new AbstractAction() {
                @Override
                public void actionPerformed(ActionEvent e) {
                    closed = true;
                    frame.dispose();
                }
            });
            // F3+D/F3+R — через KeyEventDispatcher (см. profilerKeyDispatcher):
            // клавиши с модификаторами и released под Shift отслеживаются верно.
            profilerKeyDispatcher = e -> {
                if (closed || !(e.getSource() instanceof java.awt.Component source)
                        || !SwingUtilities.isDescendingFrom(source, frame)) {
                    return false;
                }
                int vk = e.getKeyCode();
                if (e.getID() == KeyEvent.KEY_PRESSED) {
                    if (vk == KeyEvent.VK_F3) {
                        if (!f3Held && rHeld) {
                            resetProfiler();
                        }
                        f3Held = true;
                    } else if (vk == KeyEvent.VK_D) {
                        if (f3Held && !dHeld) {
                            toggleProfiler();
                        }
                        dHeld = true;
                    } else if (vk == KeyEvent.VK_R) {
                        if (f3Held && !rHeld) {
                            resetProfiler();
                        }
                        rHeld = true;
                    } else if (vk == KeyEvent.VK_P && e.isControlDown()) {
                        // Альтернатива F3+D для сред, где F-клавиши не доходят до окна
                        // (Wayland virtual-keyboard -> XWayland): Ctrl+P тогглит тот же профайлер.
                        if (!pHeld) {
                            toggleProfiler();
                        }
                        pHeld = true;
                    }
                } else if (e.getID() == KeyEvent.KEY_RELEASED) {
                    if (vk == KeyEvent.VK_F3) {
                        f3Held = false;
                    } else if (vk == KeyEvent.VK_D) {
                        dHeld = false;
                    } else if (vk == KeyEvent.VK_R) {
                        rHeld = false;
                    } else if (vk == KeyEvent.VK_P) {
                        pHeld = false;
                    }
                }
                return false;
            };
            java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
                    .addKeyEventDispatcher(profilerKeyDispatcher);
            frame.addWindowFocusListener(new WindowAdapter() {
                @Override
                public void windowLostFocus(WindowEvent e) {
                    f3Held = false;
                    dHeld = false;
                    rHeld = false;
                    pHeld = false;
                }
            });
            inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_E, 0), "toggleReadout");
            actionMap.put("toggleReadout", new AbstractAction() {
                @Override
                public void actionPerformed(ActionEvent e) {
                    boolean on = !readoutEnabled.get();
                    readoutEnabled.set(on);
                    if (!on) {
                        readout = Readout.EMPTY;
                        clearSolverHistory();
                    } else {
                        // Пауза: перерисовка по cameraDirty заодно перевыдаст региональные
                        // копии уже с density/divergence под readout.
                        cameraDirty.set(true);
                    }
                    panel.repaint();
                }
            });
            frame.setContentPane(panel);
            frame.pack();
            frame.setLocationRelativeTo(null);
            frame.setVisible(true);
        }

        private static CubeAction actionForButton(MouseEvent e) {
            if (SwingUtilities.isLeftMouseButton(e)) {
                return CubeAction.HEAT;
            }
            if (SwingUtilities.isRightMouseButton(e)) {
                return CubeAction.COLD;
            }
            if (SwingUtilities.isMiddleMouseButton(e)) {
                return CubeAction.EXPLOSION;
            }
            return null;
        }

        private WorldClick toWorldClickLocked(CubeAction action, int sx, int sy) {
            int vw = Math.max(1, viewW);
            int vh = Math.max(1, viewH);
            double wx = camX + (sx + 0.5 - vw * 0.5) / zoom;
            double wy = camY - (sy + 0.5 - vh * 0.5) / zoom;
            int cx = (int) Math.floor(wx);
            int cy = (int) Math.floor(wy);
            if (cx < 0 || cx >= worldW || cy < 0 || cy >= worldH) {
                return null;
            }
            return new WorldClick(cx, cy, action);
        }

        private void zoomAt(int sx, int sy, double wheelRotation) {
            synchronized (stateLock) {
                int vw = Math.max(1, viewW);
                int vh = Math.max(1, viewH);
                double fit = Math.min(vw / (double) worldW, vh / (double) worldH);
                double minZoom = fit;
                double maxZoom = Math.max(64.0, fit * 4.0);
                double oldZoom = zoom;
                double factor = Math.pow(1.15, -wheelRotation);
                double newZoom = Math.clamp(oldZoom * factor, minZoom, maxZoom);
                double wx = camX + (sx + 0.5 - vw * 0.5) / oldZoom;
                double wy = camY - (sy + 0.5 - vh * 0.5) / oldZoom;
                camX = wx - (sx + 0.5 - vw * 0.5) / newZoom;
                camY = wy + (sy + 0.5 - vh * 0.5) / newZoom;
                zoom = newZoom;
                clampCameraLocked();
            }
            cameraDirty.set(true);
        }

        private void clampCameraLocked() {
            double fit = Math.min(viewW / (double) worldW, viewH / (double) worldH);
            zoom = Math.clamp(zoom, fit, Math.max(64.0, fit * 4.0));
            double halfW = viewW / (2.0 * zoom);
            double halfH = viewH / (2.0 * zoom);
            if (halfW * 2.0 >= worldW) {
                camX = worldW * 0.5;
            } else {
                camX = Math.clamp(camX, halfW, worldW - halfW);
            }
            if (halfH * 2.0 >= worldH) {
                camY = worldH * 0.5;
            } else {
                camY = Math.clamp(camY, halfH, worldH - halfH);
            }
        }

        void updateThermal(World world, float[] temps, int tick) {
            if (closed) {
                return;
            }
            // Сбрасываем ДО чтения viewW/viewH/камеры: ввод или resize, пришедший
            // во время рендера, снова выставит флаг и не потеряется.
            cameraDirty.set(false);
            int vw = Math.max(1, viewW);
            int vh = Math.max(1, viewH);
            int len = vw * vh;
            if (pixelBuffer == null || pixelBuffer.length != len) {
                pixelBuffer = new int[len];
            }
            if (colIndex == null || colIndex.length != vw) {
                colIndex = new int[vw];
            }
            if (colInside == null || colInside.length != vw) {
                colInside = new boolean[vw];
            }
            double z;
            double cx;
            double cy;
            synchronized (stateLock) {
                z = zoom;
                cx = camX;
                cy = camY;
            }
            int w = world.sizeX;
            int h = world.sizeY;
            short[] tiles = world.tiles;
            double invZoom = 1.0 / z;
            double halfW = vw * 0.5;
            double halfH = vh * 0.5;
            for (int px = 0; px < vw; px++) {
                int ix = (int) Math.floor(cx + (px + 0.5 - halfW) * invZoom);
                colIndex[px] = ix;
                colInside[px] = ix >= 0 && ix < w;
            }
            int p = 0;
            for (int py = 0; py < vh; py++) {
                double wy = cy - (py + 0.5 - halfH) * invZoom;
                int iy = (int) Math.floor(wy);
                if (iy < 0 || iy >= h) {
                    Arrays.fill(pixelBuffer, p, p + vw, 0);
                    p += vw;
                    continue;
                }
                int rowBase = iy * w;
                for (int px = 0; px < vw; px++) {
                    int color = 0;
                    if (colInside[px]) {
                        int idx = rowBase + colIndex[px];
                        float t = temps[idx];
                        int r = 0;
                        int g = 0;
                        int b = 0;
                        if (t >= 0f) {
                            r = (int) Math.min(255f, Math.max(0f, t * 2.96020408f));
                        } else {
                            b = (int) Math.min(255f, Math.max(0f, -t * 2.96396746f));
                        }
                        if (tiles[idx] != 0) {
                            r = Math.min(255, r + 25);
                            g = Math.min(255, g + 25);
                            b = Math.min(255, b + 25);
                        }
                        color = (r << 16) | (g << 8) | b;
                    }
                    pixelBuffer[p++] = color;
                }
            }
            synchronized (imageLock) {
                if (image == null || image.getWidth() != vw || image.getHeight() != vh) {
                    image = new BufferedImage(vw, vh, BufferedImage.TYPE_INT_RGB);
                }
                image.setRGB(0, 0, vw, vh, pixelBuffer, 0, vw);
            }
            windowTick = tick;
            SwingUtilities.invokeLater(panel::repaint);
        }

        private record Hover(int screenX, int screenY, int worldX, int worldY) {}

        boolean isReadoutEnabled() {
            return readoutEnabled.get();
        }

        /// Видимая область мира в клетках {x0,y0,rw,rh} с запасом margin на панораму
        /// между выдачей readback'а и следующим кадром; null, если область пуста.
        int[] visibleRegion(int margin) {
            synchronized (stateLock) {
                double halfW = viewW / (2.0 * zoom);
                double halfH = viewH / (2.0 * zoom);
                int x0 = Math.clamp((int) Math.floor(camX - halfW) - margin, 0, worldW);
                int x1 = Math.clamp((int) Math.ceil(camX + halfW) + margin, 0, worldW);
                int y0 = Math.clamp((int) Math.floor(camY - halfH) - margin, 0, worldH);
                int y1 = Math.clamp((int) Math.ceil(camY + halfH) + margin, 0, worldH);
                if (x1 <= x0 || y1 <= y0) {
                    return null;
                }
                return new int[]{x0, y0, x1 - x0, y1 - y0};
            }
        }

        private Hover hover() {
            int hx;
            int hy;
            int vw;
            int vh;
            double z;
            double cx;
            double cy;
            synchronized (stateLock) {
                hx = hoverX;
                hy = hoverY;
                vw = Math.max(1, viewW);
                vh = Math.max(1, viewH);
                z = zoom;
                cx = camX;
                cy = camY;
            }
            if (hx < 0 || hy < 0 || hx >= vw || hy >= vh) {
                return null;
            }
            int wx = (int) Math.floor(cx + (hx + 0.5 - vw * 0.5) / z);
            int wy = (int) Math.floor(cy - (hy + 0.5 - vh * 0.5) / z);
            if (wx < 0 || wx >= worldW || wy < 0 || wy >= worldH) {
                return null;
            }
            return new Hover(hx, hy, wx, wy);
        }

        void updateReadout(World world, float[] temps, float[] pressure) {
            if (closed || !readoutEnabled.get()) {
                clearReadout();
                return;
            }
            Hover h = hover();
            if (h == null) {
                clearReadout();
                return;
            }
            int idx = h.worldY() * world.sizeX + h.worldX();
            float t = temps[idx];
            float p = pressure != null ? pressure[idx] : 0f;
            Readout next = new Readout(h.screenX(), h.screenY(), h.worldX(), h.worldY(), t, p);
            if (!next.equals(readout)) {
                readout = next;
                SwingUtilities.invokeLater(panel::repaint);
            }
        }

        /// Один сэмпл невязки SOR за тик по клетке под курсором; история сбрасывается
        /// при смене клетки. Вызывать только из главного потока после update().
        void sampleSolverError(World world) {
            if (closed || !readoutEnabled.get()) {
                return;
            }
            Hover h = hover();
            if (h == null) {
                clearSolverHistory();
                return;
            }
            boolean valid = !isSolverBoundaryCell(h.worldX(), h.worldY());
            float[] density = TemperatureMap.getDensity();
            float[] divergence = TemperatureMap.getDivergence();
            float residual = valid ? solverResidual(world, density, divergence, h.worldX(), h.worldY()) : 0f;
            GaussSolve gaussSolve = valid
                    ? solverGaussSolve(world, density, divergence, h.worldX(), h.worldY())
                    : GaussSolve.INVALID;
            float gaussDelta = Float.isFinite(gaussSolve.value())
                    ? Math.abs(density[TemperatureMap.pos2index(h.worldX(), h.worldY())] - gaussSolve.value())
                    : Float.NaN;
            TemperatureMap.SorCellStats sorStats = valid
                    ? TemperatureMap.lastSorStats(h.worldX(), h.worldY())
                    : TemperatureMap.SorCellStats.NONE;
            synchronized (solverLock) {
                if (h.worldX() != solverCellX || h.worldY() != solverCellY) {
                    solverHistory.clear();
                    gaussHistory.clear();
                    solverCellX = h.worldX();
                    solverCellY = h.worldY();
                }
                solverHistory.addLast(Math.abs(residual));
                gaussHistory.addLast(gaussDelta);
                while (solverHistory.size() > 48) {
                    solverHistory.removeFirst();
                }
                while (gaussHistory.size() > 48) {
                    gaussHistory.removeFirst();
                }
                float[] spark = new float[solverHistory.size()];
                int i = 0;
                for (Float v : solverHistory) {
                    spark[i++] = v;
                }
                float[] gaussSpark = new float[gaussHistory.size()];
                i = 0;
                for (Float v : gaussHistory) {
                    gaussSpark[i++] = v;
                }
                solverSnapshot = new SolverSnapshot(h.worldX(), h.worldY(), residual,
                        Math.abs(residual), gaussDelta, gaussSolve.residual(),
                        sorStats.iterations(), sorStats.omegaFirst(), sorStats.omegaRest(),
                        valid, spark, gaussSpark);
            }
            SwingUtilities.invokeLater(panel::repaint);
        }

        private void clearSolverHistory() {
            synchronized (solverLock) {
                solverHistory.clear();
                gaussHistory.clear();
                solverCellX = -1;
                solverCellY = -1;
                solverSnapshot = SolverSnapshot.EMPTY;
            }
        }

        private void clearReadout() {
            boolean hadReadout = !Readout.EMPTY.equals(readout);
            readout = Readout.EMPTY;
            clearSolverHistory();
            if (hadReadout) {
                SwingUtilities.invokeLater(panel::repaint);
            }
        }

        WorldClick pollClick() {
            WorldClick pressed = clicks.poll();
            if (pressed != null) {
                return pressed;
            }
            synchronized (stateLock) {
                if (heldAction == null || panActive) {
                    return null;
                }
                long now = System.nanoTime();
                long intervalNs = HOLD_CUBE_REPEAT_MS * 1_000_000L;
                if (now - lastRepeatNs < intervalNs) {
                    return null;
                }
                lastRepeatNs = now;
                clickEmitted = true;
                return toWorldClickLocked(heldAction, mouseX, mouseY);
            }
        }

        /// Смена фактического бэкенда посреди прогона (GPU-тик упал → CPU):
        /// обновляет и оверлей, и заголовок окна.
        void setBackendLabel(String label) {
            java.util.Objects.requireNonNull(label, "label");
            backendLabel = label;
            SwingUtilities.invokeLater(() -> {
                if (!closed) {
                    frame.setTitle(baseTitle + " [" + label + "]");
                    panel.repaint();
                }
            });
        }

        void requestRedraw() {
            cameraDirty.set(true);
        }

        boolean consumeCameraDirty() {
            return cameraDirty.getAndSet(false);
        }

        boolean isPaused() {
            return paused.get();
        }

        boolean isClosed() {
            return closed;
        }

        /// F3+D как в игре: включение сбрасывает dropped-счётчик GPU-запросов,
        /// выключение сохраняет дамп в tmp/dumps/profile_<дата>.txt.
        private void toggleProfiler() {
            synchronized (profilerLock) {
                if (closed) {
                    return;
                }
                boolean wasEnabled = ScopeProfiler.isEnabled();
                ScopeProfiler.toggle();
                if (ScopeProfiler.isEnabled()) {
                    GpuTimer.resetDropped();
                    profilerRows = List.of();
                    profilerSnapshotAtNs = 0;
                } else if (wasEnabled) {
                    saveProfilerDump();
                }
                panel.repaint();
            }
        }

        private void resetProfiler() {
            synchronized (profilerLock) {
                if (closed || !ScopeProfiler.isEnabled()) {
                    return;
                }
                ScopeProfiler.reset();
                GpuTimer.resetDropped();
                profilerRows = List.of();
                profilerSnapshotAtNs = 0;
                panel.repaint();
            }
        }

        private void saveProfilerDump() {
            Path workingDir = (Global.assets != null)
                    ? Global.assets.workingDir()
                    : Path.of(System.getProperty("user.dir")).toAbsolutePath();
            Path path = workingDir.resolve("tmp").resolve("dumps")
                    .resolve("profile_" + LocalDate.now().format(DateTimeFormatter.ofPattern("dd_MM_yyyy")) + ".txt");
            try {
                Files.createDirectories(path.getParent());
                Files.writeString(path, ScopeProfiler.formatDump(GpuTimer.droppedSamples()),
                        StandardCharsets.UTF_8);
                System.out.printf("Saved profiler dump to %s%n", path);
            } catch (IOException e) {
                System.out.printf("Failed to save profiler dump to %s: %s%n", path, e);
            }
        }

        @Override
        public void close() {
            // closed — ДО cleanup: иначе EDT-тоггл, уже вошедший в диспетчер до снятия,
            // может пере-включить профайлер во время сохранения дампа (гонка с sim-потоком).
            // Сам cleanup — один раз и независимо от closed: ESC/X выставляют closed напрямую
            // в слушателях окна, минуя этот метод, а finally симуляции зовёт close() уже
            // с closed=true — ранний return съедал отключение профайлера и дамп.
            boolean wasClosed = closed;
            closed = true;
            synchronized (profilerLock) {
                if (!profilerCleanupDone) {
                    profilerCleanupDone = true;
                    java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
                            .removeKeyEventDispatcher(profilerKeyDispatcher);
                    if (ScopeProfiler.isEnabled()) {
                        ScopeProfiler.setEnabled(false);
                        saveProfilerDump();
                    }
                }
            }
            if (!wasClosed) {
                SwingUtilities.invokeLater(frame::dispose);
            }
        }
    }

    private static void saveSnapshot(Path dir, int tick, int w, int h, byte[] raw) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        int k = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int r = raw[k++] & 0xFF;
                int g = raw[k++] & 0xFF;
                int b = raw[k++] & 0xFF;
                img.setRGB(x, y, (r << 16) | (g << 8) | b);
            }
        }
        Path file = dir.resolve(String.format("frame_%05d.png", tick));
        ImageIO.write(img, "png", file.toFile());
    }

    // endregion

    public static void main(String[] args) throws Exception {
        VisualizeOptions opt = parseArgs(args);
        if (opt != null) {
            runVisualization(opt);
        }
    }

    /// Парсинг CLI в опции запуска; null — напечатан --help. Вынесен из main ради тестов.
    static VisualizeOptions parseArgs(String[] args) {
        String scenarioArg = "thermal";
        int sizeArg = -1;
        int ticksArg = -1;
        int everyArg = -1;
        int fpsArg = -1;
        Path outputArg = null;
        Path snapshotsArg = null;
        Path dumpArg = null;
        boolean windowArg = false;
        boolean gpuArg = false;
        boolean noVideoArg = false;
        float bottomTempArg = DEFAULT_REAL_BOTTOM_TEMP;
        int tickRateArg = DEFAULT_REALTIME_TICK_RATE;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            String val = i + 1 < args.length ? args[i + 1] : null;
            switch (a) {
                case "--help", "-h" -> {
                    System.out.println("""
                            TemperatureMapDebug options:
                              --scenario thermal|explosion|real  (default thermal)
                              --size N                          world size for synthetic scenarios
                              --ticks N                         simulation ticks (with --window default: run until window closed)
                              --every N                         render every N ticks
                              --fps N                           output video fps
                              --output PATH                     mp4 output (--no-video to disable)
                              --snapshots DIR                   PNG snapshots (default off with --window)
                              --dump DIR                        real-world dump dir (default tmp/world_dump)
                              --window                          realtime Swing window: LMB heat cube, RMB cold cube, MMB explosion, Ctrl+LMB pan, wheel zoom, E readout (T/P + |SORres| trend + |SOR-Gauss15| 15x15 local solve + SOR iters/w under cursor), F3+D / Ctrl+P profiler table (F3+R reset), SPACE pause, ESC close
                              --gpu                             GPU host (TherMapGpu) via hidden OpenGL 4.6 context; falls back to CPU if unavailable. Window/log show the actual backend
                              --bottom-temp C                   bottom heat for scenario real (default 900)
                              --tick-rate N                     realtime simulation ticks/sec with --window (default 10)
                              --no-video                        disable mp4 output
                            """);
                    return null;
                }
                case "--scenario" -> scenarioArg = requiredValue(args, ++i, a);
                case "--size" -> sizeArg = positiveInt(requiredValue(args, ++i, a), a);
                case "--ticks" -> ticksArg = positiveInt(requiredValue(args, ++i, a), a);
                case "--every" -> everyArg = positiveInt(requiredValue(args, ++i, a), a);
                case "--fps" -> fpsArg = positiveInt(requiredValue(args, ++i, a), a);
                case "--output" -> outputArg = Path.of(requiredValue(args, ++i, a));
                case "--snapshots" -> snapshotsArg = Path.of(requiredValue(args, ++i, a));
                case "--dump" -> dumpArg = Path.of(requiredValue(args, ++i, a));
                case "--window" -> windowArg = true;
                case "--gpu" -> gpuArg = true;
                case "--bottom-temp" -> bottomTempArg = parseFloat(requiredValue(args, ++i, a), a);
                case "--tick-rate" -> tickRateArg = positiveInt(requiredValue(args, ++i, a), a);
                case "--no-video" -> noVideoArg = true;
                default -> throw new IllegalArgumentException("Unknown argument: " + a + (val != null ? " " + val : ""));
            }
        }
        if (!Float.isFinite(bottomTempArg) || bottomTempArg < -273.15f || bottomTempArg > 5000f) {
            throw new IllegalArgumentException("--bottom-temp must be a finite temperature in [-273.15, 5000]: "
                    + bottomTempArg);
        }
        if (tickRateArg <= 0) {
            throw new IllegalArgumentException("--tick-rate must be > 0: " + tickRateArg);
        }

        Scenario scenario;
        switch (scenarioArg) {
            case "thermal" -> scenario = Scenario.THERMAL;
            case "explosion" -> scenario = Scenario.EXPLOSION;
            case "real" -> scenario = Scenario.REAL;
            default -> throw new IllegalArgumentException("Unknown scenario: " + scenarioArg
                    + " (expected thermal|explosion|real)");
        }

        int sizeX = sizeArg > 0 ? sizeArg : DEFAULT_SIZE;
        int ticks;
        if (ticksArg > 0) {
            ticks = ticksArg;
        } else if (windowArg) {
            // В realtime-окне без --ticks симулятор работает до закрытия окна.
            ticks = Integer.MAX_VALUE;
        } else {
            ticks = scenario == Scenario.EXPLOSION ? DEFAULT_EXPLOSION_TICKS
                    : scenario == Scenario.REAL ? DEFAULT_REAL_TICKS : DEFAULT_TICKS;
        }
        int every = everyArg > 0 ? everyArg
                : scenario == Scenario.EXPLOSION ? 1 : windowArg ? 1 : DEFAULT_EVERY;
        int fps = fpsArg > 0 ? fpsArg : DEFAULT_FPS;
        Path output;
        if (noVideoArg) {
            output = null;
        } else if (outputArg != null) {
            output = outputArg;
        } else if (windowArg) {
            // В realtime-окне видео по умолчанию не пишем; можно передать --output явно.
            output = null;
        } else if (scenario == Scenario.EXPLOSION) {
            output = DEFAULT_EXPLOSION_OUTPUT;
        } else if (scenario == Scenario.REAL) {
            output = DEFAULT_REAL_OUTPUT;
        } else {
            output = DEFAULT_OUTPUT;
        }
        Path snapshots;
        if (snapshotsArg != null) {
            snapshots = snapshotsArg;
        } else if (windowArg) {
            snapshots = null;
        } else if (scenario == Scenario.EXPLOSION) {
            snapshots = DEFAULT_EXPLOSION_SNAPSHOT_DIR;
        } else if (scenario == Scenario.REAL) {
            snapshots = DEFAULT_REAL_SNAPSHOT_DIR;
        } else {
            snapshots = DEFAULT_SNAPSHOT_DIR;
        }
        Path dumpDir = dumpArg != null ? dumpArg : WorldDump.defaultDir();

        return new VisualizeOptions(sizeX, sizeX, ticks, every, fps, output, snapshots,
                scenario, dumpDir, windowArg, bottomTempArg, tickRateArg, gpuArg);
    }

    private static String requiredValue(String[] args, int index, String option) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for argument: " + option);
        }
        return args[index];
    }

    private static int positiveInt(String value, String option) {
        int parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(option + " expects an integer, got: " + value, e);
        }
        if (parsed <= 0) {
            throw new IllegalArgumentException(option + " must be > 0, got: " + parsed);
        }
        return parsed;
    }

    private static float parseFloat(String value, String option) {
        float parsed;
        try {
            parsed = Float.parseFloat(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(option + " expects a number, got: " + value, e);
        }
        if (!Float.isFinite(parsed)) {
            throw new IllegalArgumentException(option + " must be finite, got: " + value);
        }
        return parsed;
    }
}
