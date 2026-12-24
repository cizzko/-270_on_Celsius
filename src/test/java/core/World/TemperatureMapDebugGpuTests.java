package core.World;

import java.awt.GraphicsEnvironment;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import core.Global;
import core.content.blocks.Block;
import core.util.BatchScope;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/// Флаг --gpu / VisualizeOptions.gpu: по умолчанию CPU, повторные GPU-прогоны
/// в одной JVM и откат по исключению не должны протекать GL-состоянием и флагами.
@Execution(ExecutionMode.SAME_THREAD)
@ResourceLock(value = "System.out", mode = ResourceAccessMode.READ_WRITE)
final class TemperatureMapDebugGpuTests {

    @Test
    void optionsDefaultToCpuBackend() {
        assertFalse(TemperatureMapDebug.VisualizeOptions.defaults().gpu());
        assertFalse(TemperatureMapDebug.VisualizeOptions.explosionDefaults().gpu());
        assertFalse(TemperatureMapDebug.VisualizeOptions.realDefaults().gpu());
        assertFalse(new TemperatureMapDebug.VisualizeOptions(
                16, 12, 3, 1, 30, null, null, false).gpu());

        assertEquals("CPU", TemperatureMapDebug.backendLabel(false));
        assertEquals("GPU", TemperatureMapDebug.backendLabel(true));
    }

    @Test
    void withGpuOnlyFlipsBackend() {
        var original = new TemperatureMapDebug.VisualizeOptions(
                16, 12, 3, 1, 30, null, null, TemperatureMapDebug.Scenario.REAL,
                java.nio.file.Path.of("dump-x"), true, 500f, 7, false);
        var gpu = original.withGpu(true);
        assertTrue(gpu.gpu());
        // Все остальные компоненты обязаны сохраниться (record equality — целиком).
        assertEquals(original.withGpu(false), original);
        assertEquals(original.sizeX(), gpu.sizeX());
        assertEquals(original.sizeY(), gpu.sizeY());
        assertEquals(original.ticks(), gpu.ticks());
        assertEquals(original.every(), gpu.every());
        assertEquals(original.fps(), gpu.fps());
        assertEquals(original.output(), gpu.output());
        assertEquals(original.snapshotDir(), gpu.snapshotDir());
        assertEquals(original.scenario(), gpu.scenario());
        assertEquals(original.dumpDir(), gpu.dumpDir());
        assertEquals(original.window(), gpu.window());
        assertEquals(original.bottomTemp(), gpu.bottomTemp());
        assertEquals(original.realtimeTickRate(), gpu.realtimeTickRate());
    }

    @Test
    void parseArgsWiresGpuAndWindowFlags() {
        var defaults = TemperatureMapDebug.parseArgs(new String[0]);
        assertFalse(defaults.gpu());
        assertFalse(defaults.window());
        assertEquals(TemperatureMapDebug.Scenario.THERMAL, defaults.scenario());
        assertEquals(TemperatureMapDebug.DEFAULT_TICKS, defaults.ticks());
        assertEquals(TemperatureMapDebug.DEFAULT_EVERY, defaults.every());

        var gpuWindow = TemperatureMapDebug.parseArgs(new String[]{"--window", "--gpu"});
        assertTrue(gpuWindow.gpu());
        assertTrue(gpuWindow.window());
        // С --window и без --ticks прогон идёт до закрытия окна.
        assertEquals(Integer.MAX_VALUE, gpuWindow.ticks());

        var gpuOnly = TemperatureMapDebug.parseArgs(new String[]{"--gpu", "--ticks", "7"});
        assertTrue(gpuOnly.gpu());
        assertFalse(gpuOnly.window());
        assertEquals(7, gpuOnly.ticks());

        var explosionGpu = TemperatureMapDebug.parseArgs(
                new String[]{"--scenario", "explosion", "--gpu"});
        assertTrue(explosionGpu.gpu());
        assertEquals(TemperatureMapDebug.Scenario.EXPLOSION, explosionGpu.scenario());
        assertEquals(TemperatureMapDebug.DEFAULT_EXPLOSION_TICKS, explosionGpu.ticks());
        assertEquals(1, explosionGpu.every());
    }

    @Test
    void parseArgsRejectsUnknownAndMalformed() {
        assertThrows(IllegalArgumentException.class,
                () -> TemperatureMapDebug.parseArgs(new String[]{"--bogus"}));
        assertThrows(IllegalArgumentException.class,
                () -> TemperatureMapDebug.parseArgs(new String[]{"--gpu=true"}));
        assertThrows(IllegalArgumentException.class,
                () -> TemperatureMapDebug.parseArgs(new String[]{"--size"}));
        assertThrows(IllegalArgumentException.class,
                () -> TemperatureMapDebug.parseArgs(new String[]{"--scenario", "nope"}));
        // Значение, похожее на флаг, честно пытается распарситься как число.
        assertThrows(IllegalArgumentException.class,
                () -> TemperatureMapDebug.parseArgs(new String[]{"--ticks", "--gpu"}));
    }

    @Test
    void parseArgsHelpListsGpu() throws Exception {
        var result = new java.util.concurrent.atomic.AtomicReference<TemperatureMapDebug.VisualizeOptions>();
        String out = captureStdout(() -> result.set(
                TemperatureMapDebug.parseArgs(new String[]{"--help"})));
        assertTrue(out.contains("--gpu"), out);
        assertTrue(out.contains("F3+D"), out);
        assertNull(result.get());

        String aliasOut = captureStdout(() -> result.set(
                TemperatureMapDebug.parseArgs(new String[]{"-h"})));
        assertTrue(aliasOut.contains("--gpu"), aliasOut);
        assertNull(result.get());
    }

    @Test
    void gpuRunsTwiceInOneJvmAndCleansUpAfterEach() throws Exception {
        StateBefore before = StateBefore.capture();
        // GPU(реальный, если есть дисплей) → CPU → GPU: второй GPU-прогон ловит
        // регрессии glfwInit/createCapabilities после terminate/destroy первого.
        String first = runGpuThermalCaptured();
        assertCleanGpuState(before);
        assertBackendInLog(first);

        String cpu = captureStdout(() -> TemperatureMapDebug.runVisualization(
                thermalOptions(false)));
        assertTrue(cpu.contains("backend=CPU"), cpu);
        assertCleanGpuState(before);

        String second = runGpuThermalCaptured();
        assertCleanGpuState(before);
        assertBackendInLog(second);
    }

    /// Сид детерминирован (мир 0xC0FFEE): baseline с ticks=0 даёт seeded-максимум
    /// давления, после тиков максимум обязан упасть, а разброс — измениться.
    /// Именно это ловит удаление per-tick downloadDensity, а не порог из воздуха.
    @Test
    void gpuExplosionRunEvolvesDensityMirror() throws Exception {
        StateBefore before = StateBefore.capture();
        captureStdout(() -> TemperatureMapDebug.runVisualization(explosionOptions(0)));
        float[] seeded = TemperatureMap.getDensity().clone();
        float seededMax = maxAbs(seeded);
        int seededSpread = countAbove(seeded, 1f);
        assertCleanGpuState(before);

        String out = captureStdout(() -> TemperatureMapDebug.runVisualization(explosionOptions(10)));
        float[] temps = TemperatureMap.getTemps();
        float[] density = TemperatureMap.getDensity();
        for (int i = 0; i < temps.length; i++) {
            assertTrue(Float.isFinite(temps[i]), "non-finite temperature after gpu run");
            assertTrue(Float.isFinite(density[i]), "non-finite density after gpu run");
        }
        float maxDensity = maxAbs(density);
        int spread = countAbove(density, 1f);
        assertTrue(seededMax > 1f, "seed itself has no pressure: " + seededMax);
        assertTrue(maxDensity < seededMax,
                "explosion pressure did not evolve: seeded=" + seededMax + " after=" + maxDensity);
        assertTrue(maxDensity > 0.1f, "explosion pressure vanished: " + maxDensity);
        assertTrue(spread != seededSpread,
                "explosion pressure spread unchanged: seeded=" + seededSpread + " after=" + spread);
        assertBackendInLog(out);
        assertCleanGpuState(before);
    }

    private static TemperatureMapDebug.VisualizeOptions explosionOptions(int ticks) {
        return new TemperatureMapDebug.VisualizeOptions(
                64, 64, ticks, 1, 30, null, null,
                TemperatureMapDebug.Scenario.EXPLOSION, null, false, 900f, 10, true);
    }

    private static float maxAbs(float[] a) {
        float m = 0f;
        for (float v : a) {
            m = Math.max(m, Math.abs(v));
        }
        return m;
    }

    private static int countAbove(float[] a, float threshold) {
        int n = 0;
        for (float v : a) {
            if (Math.abs(v) > threshold) {
                n++;
            }
        }
        return n;
    }

    /// Детерминированный headless-кейс: --window без дисплея бросает уже после
    /// поднятия флага snapshot-публикации; wrapper обязан всё восстановить.
    @Test
    void exceptionDuringRunRestoresMutatedFlags() throws Exception {
        assumeTrue(GraphicsEnvironment.isHeadless());
        StateBefore before = StateBefore.capture();
        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> TemperatureMapDebug.runVisualization(
                        new TemperatureMapDebug.VisualizeOptions(
                                32, 32, 3, 1, 30, null, null,
                                TemperatureMapDebug.Scenario.THERMAL, null, true, 900f, 10, true)));
        // Именно отказ --window, а не случайное падение раньше (иначе тест вакуумен).
        assertTrue(thrown.getMessage().contains("--window"), thrown.getMessage());
        assertCleanGpuState(before);
    }

    /// Update-слой в любом окружении: неинициализированный GPU-хост не должен
    /// ломать тик — update() обязан честно доработать его на CPU (TickBackend.CPU).
    @Test
    void uninitializedGpuHostFallsThroughToCpuTick() throws Exception {
        World w = TemperatureMapDebug.createHeadlessWorld(32, 32, 3L);
        boolean snapshotBefore = TemperatureMap.isSnapshotPublishingEnabled();
        TemperatureMapDebug.initHeadlessTemperatureMap();
        java.lang.reflect.Field gpuHostField = TemperatureMap.class.getDeclaredField("gpuHost");
        gpuHostField.setAccessible(true);
        Object previous = gpuHostField.get(null);
        try {
            gpuHostField.set(null, new TherMapGpu());
            try (BatchScope scope = new BatchScope(w.genPool)) {
                TemperatureMap.update(scope);
                scope.awaitAll();
            }
            assertEquals(TemperatureMap.TickBackend.CPU, TemperatureMap.lastTickBackend());
            for (float t : TemperatureMap.getTemps()) {
                assertTrue(Float.isFinite(t), "non-finite temperature after CPU fallthrough");
            }
        } finally {
            TemperatureMap.disposeGpu();
            gpuHostField.set(null, previous);
            TemperatureMap.setSnapshotPublishingEnabled(snapshotBefore);
        }
    }

    /// Loop-слой (нужен дисплей): шов после GPU-тика роняет следующий тик —
    /// прогон обязан переключиться в CPU, переметить окно/лог и закрыть контекст,
    /// а следующий обычный GPU-прогон в той же JVM — снова заработать.
    @Test
    void gpuTickFailureSwitchesBackendToCpu() throws Exception {
        assumeTrue(hasGlDisplay());
        StateBefore before = StateBefore.capture();
        try {
            TemperatureMapDebug.afterGpuTickForTest = () -> {
                TemperatureMapDebug.afterGpuTickForTest = null;
                try {
                    java.lang.reflect.Field inited = TherMapGpu.class.getDeclaredField("inited");
                    inited.setAccessible(true);
                    inited.set(TemperatureMap.gpuHost(), false);
                } catch (ReflectiveOperationException e) {
                    throw new RuntimeException(e);
                }
            };
            String out = captureStdout(() -> TemperatureMapDebug.runVisualization(
                    thermalOptions(true)));
            assertTrue(out.contains("switching backend to CPU"), out);
            assertTrue(out.contains("backend=CPU (gpuFallback=1)"), out);
            assertCleanGpuState(before);

            String out2 = runGpuThermalCaptured();
            assertBackendInLog(out2);
            assertCleanGpuState(before);
        } finally {
            TemperatureMapDebug.afterGpuTickForTest = null;
        }
    }

    /// Оконный GPU-прогон без видео/PNG идёт в региональном PBO-режиме:
    /// окно открывается, тики исполняются на GPU, состояние после прогона чистое.
    @Test
    void gpuWindowRegionReadbackCompletes() throws Exception {
        assumeTrue(hasGlDisplay());
        StateBefore before = StateBefore.capture();
        String out = captureStdout(() -> TemperatureMapDebug.runVisualization(
                new TemperatureMapDebug.VisualizeOptions(
                        64, 64, 15, 1, 30, null, null,
                        TemperatureMapDebug.Scenario.THERMAL, null, true, 900f, 10, true)));
        assertBackendInLog(out);
        // Внутренняя клетка (32,2): сид — ровно 1000*exp(-2*5/32)+12 (твёрдая ветка
        // seedInitialTemperatures). Ушла от сида она только если региональный
        // PBO-readback реально доехал из GPU в CPU-зеркало (строка y=0 для этого
        // не подходит: граничные клетки GPU-ядра не обновляют вообще).
        float seeded = (float) (1000.0 * Math.exp(-2 * 5.0 / 32) + 12.0);
        float cellTemp = TemperatureMap.getTemps()[TemperatureMap.pos2index(32, 2)];
        assertTrue(Float.isFinite(cellTemp), "non-finite cell temp: " + cellTemp);
        // Проводимость тянет клетку к более горячему соседу снизу: строго выше сида
        // (нулевой урожай из пустого SSBO дал бы 0, сид без урожая — ровно seeded).
        assertTrue(cellTemp > seeded + 1f,
                "seeded temp never harvested from GPU region: seeded=" + seeded + " actual=" + cellTemp);
        assertCleanGpuState(before);
    }

    @Test
    void solverResidualMatchesSorEquation() {
        World w = TemperatureMapDebug.createHeadlessWorld(16, 16, 7L);
        Block stone = Global.content.blockById("stone");
        w.set(8, 8, stone, false);
        TemperatureMapDebug.initHeadlessTemperatureMap();

        float[] density = TemperatureMap.getDensity();
        float[] divergence = TemperatureMap.getDivergence();
        java.util.Arrays.fill(density, 2f);
        java.util.Arrays.fill(divergence, 0f);

        // Равномерное давление и нулевой RHS — клетка в точном решении Пуассона.
        assertEquals(0f, TemperatureMapDebug.solverResidual(w, density, divergence, 4, 4), 1e-6);
        assertFalse(TemperatureMapDebug.isSolverBoundaryCell(4, 4));
        assertTrue(TemperatureMapDebug.isSolverBoundaryCell(8, 8));

        // R = 4p − Σpсос − div: RHS сдвигает невязку, горячий сосед — ещё сильнее.
        divergence[TemperatureMap.pos2index(4, 4)] = 1.5f;
        assertEquals(-1.5f, TemperatureMapDebug.solverResidual(w, density, divergence, 4, 4), 1e-6);
        density[TemperatureMap.pos2index(5, 4)] = 6f;
        assertEquals(-5.5f, TemperatureMapDebug.solverResidual(w, density, divergence, 4, 4), 1e-6);

        // Левый сосед клетки x=0 заворачивается в x=W−1 (wrapX в решателе).
        density[TemperatureMap.pos2index(15, 4)] = 6f;
        assertEquals(-4f, TemperatureMapDebug.solverResidual(w, density, divergence, 0, 4), 1e-6);

        // И наоборот: правый сосед x=W−1 заворачивается в x=0; divergence там 0.
        density[TemperatureMap.pos2index(15, 4)] = 2f;
        density[TemperatureMap.pos2index(0, 4)] = 6f;
        assertEquals(-4f, TemperatureMapDebug.solverResidual(w, density, divergence, 15, 4), 1e-6);

        // Граничный сосед подставляется как p самой клетки: значение density в камне
        // на невязку соседа слева от него не влияет (solverNeighbour true-ветка).
        int stoneIdx = TemperatureMap.pos2index(8, 8);
        density[stoneIdx] = 99f;
        float[] uniformDiv = new float[density.length];
        assertEquals(0f, TemperatureMapDebug.solverResidual(w, density, uniformDiv, 7, 8), 1e-6);
    }

    @Test
    void solverGaussDeltaMatchesDirectSolve() {
        World w = TemperatureMapDebug.createHeadlessWorld(16, 16, 7L);
        TemperatureMapDebug.initHeadlessTemperatureMap();
        float[] density = TemperatureMap.getDensity();
        float[] divergence = TemperatureMap.getDivergence();
        int width = w.sizeX;
        int height = w.sizeY;

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                density[TemperatureMap.pos2index(x, y)] = x * 3f + y * 2f;
            }
        }
        for (int y = 1; y < height - 1; y++) {
            for (int x = 0; x < width; x++) {
                int idx = TemperatureMap.pos2index(x, y);
                float p = density[idx];
                float pL = TemperatureMapDebug.isSolverBoundaryCell(x - 1, y) ? p : density[TemperatureMap.pos2index(x - 1, y)];
                float pR = TemperatureMapDebug.isSolverBoundaryCell(x + 1, y) ? p : density[TemperatureMap.pos2index(x + 1, y)];
                float pD = TemperatureMapDebug.isSolverBoundaryCell(x, y - 1) ? p : density[TemperatureMap.pos2index(x, y - 1)];
                float pU = y + 1 >= height ? 0f
                        : (TemperatureMapDebug.isSolverBoundaryCell(x, y + 1) ? p : density[TemperatureMap.pos2index(x, y + 1)]);
                divergence[idx] = 4f * p - (pL + pR + pD + pU);
            }
        }

        float exact = 3f * 4 + 2f * 4;
        TemperatureMapDebug.GaussSolve solve = TemperatureMapDebug.solverGaussSolve(w, density, divergence, 4, 4);
        assertEquals(exact, solve.value(), 1e-4f);
        assertEquals(0f, solve.residual(), 1e-3f);
        assertEquals(exact, TemperatureMapDebug.solverGaussValue(w, density, divergence, 4, 4), 1e-4f);
        assertEquals(0f, TemperatureMapDebug.solverGaussDelta(w, density, divergence, 4, 4), 1e-4f);

        density[TemperatureMap.pos2index(4, 4)] = exact + 3f;
        assertEquals(exact, TemperatureMapDebug.solverGaussValue(w, density, divergence, 4, 4), 1e-4f);
        assertEquals(3f, TemperatureMapDebug.solverGaussDelta(w, density, divergence, 4, 4), 1e-4f);
    }

    @Test
    void solverGaussInvalidForBoundaryCell() {
        World w = TemperatureMapDebug.createHeadlessWorld(16, 16, 7L);
        Block stone = Global.content.blockById("stone");
        w.set(8, 8, stone, false);
        TemperatureMapDebug.initHeadlessTemperatureMap();
        float[] density = TemperatureMap.getDensity();
        float[] divergence = TemperatureMap.getDivergence();
        Arrays.fill(density, 2f);
        Arrays.fill(divergence, 0f);

        assertTrue(Float.isNaN(TemperatureMapDebug.solverGaussValue(w, density, divergence, 8, 8)));
        assertTrue(Float.isNaN(TemperatureMapDebug.solverGaussDelta(w, density, divergence, 8, 8)));
        assertTrue(Float.isNaN(TemperatureMapDebug.solverGaussValue(w, density, divergence, 4, 0)));
        assertEquals(2f, TemperatureMapDebug.solverGaussValue(w, density, divergence, 4, 4), 1e-5f);
        assertEquals(0f, TemperatureMapDebug.solverGaussDelta(w, density, divergence, 4, 4), 1e-5f);
    }

    @Test
    void sorStatsReportPerCellIterationsAndOmega() {
        World w = TemperatureMapDebug.createHeadlessWorld(64, 64, 3L);
        TemperatureMapDebug.initHeadlessTemperatureMap(false);
        TemperatureMap.markChunkActive(0, 0);
        try (BatchScope scope = new BatchScope(w.genPool)) {
            TemperatureMap.update(scope);
            scope.awaitAll();
        }
        assertEquals(TemperatureMap.TickBackend.CPU, TemperatureMap.lastTickBackend());

        TemperatureMap.SorCellStats active = TemperatureMap.lastSorStats(16, 16);
        assertEquals(4, active.iterations());
        assertEquals(1.8f, active.omegaFirst(), 1e-6f);
        assertEquals(1.8f, active.omegaRest(), 1e-6f);

        TemperatureMap.SorCellStats inactive = TemperatureMap.lastSorStats(48, 48);
        assertEquals(0, inactive.iterations());
        assertTrue(Float.isNaN(inactive.omegaFirst()));
        assertEquals(0, TemperatureMap.lastSorStats(16, 0).iterations());
        assertEquals(0, TemperatureMap.lastSorStats(16, 63).iterations());
    }

    @Test
    void solverErrorColorClampsNoiseToGreen() {
        assertFalse(TemperatureMapDebug.solverErrorIsRed(0.033f, 0.0731f));
        assertFalse(TemperatureMapDebug.solverErrorIsRed(2f, 2.1f));
        assertTrue(TemperatureMapDebug.solverErrorIsRed(4.22f, 6.98f));
        assertTrue(TemperatureMapDebug.solverErrorIsRed(2f, 2.5f));
    }

    @Test
    void solverWorkTextFormatsIterationsAndOmega() {
        assertEquals("SOR: iters=0  w=—", TemperatureMapDebug.solverWorkText(0, Float.NaN, Float.NaN));
        assertEquals("SOR: iters=4  w=1.80", TemperatureMapDebug.solverWorkText(4, 1.8f, 1.8f));
        assertEquals("SOR: iters=4  w=1.80..1.90", TemperatureMapDebug.solverWorkText(4, 1.8f, 1.9f));
    }

    @Test
    void solverTrendArrowDirections() {
        assertEquals("-", TemperatureMapDebug.solverTrendArrow(null));
        assertEquals("-", TemperatureMapDebug.solverTrendArrow(new float[]{1, 1}));
        assertEquals("-", TemperatureMapDebug.solverTrendArrow(new float[]{2, 2, 2, 2}));
        assertEquals("v", TemperatureMapDebug.solverTrendArrow(new float[]{8, 4, 2, 1}));
        assertEquals("^", TemperatureMapDebug.solverTrendArrow(new float[]{1, 2, 4, 8}));
        // Квартальные средние при len>=8, пороги 0.98/1.02 и ветка first<=0.
        assertEquals("v", TemperatureMapDebug.solverTrendArrow(new float[]{8, 8, 4, 4, 2, 2, 1, 1}));
        assertEquals("^", TemperatureMapDebug.solverTrendArrow(new float[]{1, 1, 2, 2, 4, 4, 8, 8}));
        assertEquals("-", TemperatureMapDebug.solverTrendArrow(
                new float[]{100, 100, 100, 100, 101, 101, 101, 101}));
        assertEquals("^", TemperatureMapDebug.solverTrendArrow(new float[]{0, 0, 0, 0, 0, 0, 0, 1}));
        assertEquals("-", TemperatureMapDebug.solverTrendArrow(new float[]{0, 0, 0, 0, 0, 0, 0, 0}));
    }

    // region helpers

    private static TemperatureMapDebug.VisualizeOptions thermalOptions(boolean gpu) {
        return new TemperatureMapDebug.VisualizeOptions(
                32, 32, 3, 1, 30, null, null,
                TemperatureMapDebug.Scenario.THERMAL, null, false, 900f, 10, gpu);
    }

    private String runGpuThermalCaptured() throws Exception {
        return captureStdout(() -> TemperatureMapDebug.runVisualization(thermalOptions(true)));
    }

    /// Снимок всех статиков, которые runVisualization мутирует и восстанавливает.
    /// Карта блоков — именно копия: init чистит её in place, ссылка ничего бы не доказала.
    private record StateBefore(boolean snapshot, boolean readback, long budget, int hazeMode,
                               boolean headlessCache, Int2ObjectOpenHashMap<Block> blockById) {
        static StateBefore capture() {
            return new StateBefore(
                    TemperatureMap.isSnapshotPublishingEnabled(),
                    TherMapGpu.GPU_FULL_READBACK,
                    TemperatureMap.MAX_FRAME_BUDGET_NANOS,
                    TemperatureMap.HAZE_MODE,
                    TemperatureMap.useHeadlessBlockCache,
                    TemperatureMap.headlessBlockById == null ? null
                            : new Int2ObjectOpenHashMap<>(TemperatureMap.headlessBlockById));
        }
    }

    private static boolean hasGlDisplay() {
        String os = System.getProperty("os.name", "");
        return !os.contains("Mac")
                && !GraphicsEnvironment.isHeadless()
                && (System.getenv("DISPLAY") != null || System.getenv("WAYLAND_DISPLAY") != null);
    }

    /// Строгий режим (sysprop temperatureDebug.gpuStrict / CELSIUS_GPU_STRICT=1,
    /// не macOS): GPU обязан реально инициализироваться и отработать тики без fallback.
    /// Иначе: либо backend=GPU без fallback и с последним тиком на GPU,
    /// либо честный CPU с явной строкой недоступности. Удаление GPU-блока
    /// или всех тиков (SKIPPED) тест при этом краснеет в обоих режимах.
    private static void assertBackendInLog(String out) {
        boolean strict = Boolean.getBoolean("temperatureDebug.gpuStrict")
                || "1".equals(System.getenv("CELSIUS_GPU_STRICT"));
        boolean mac = System.getProperty("os.name", "").contains("Mac");
        boolean gpuOk = out.contains("backend=GPU") && !out.contains("gpuFallback=1");
        if (strict && !mac) {
            assertTrue(gpuOk, out);
            assertEquals(TemperatureMap.TickBackend.GPU, TemperatureMap.lastTickBackend());
            return;
        }
        boolean cpuFallbackOk = out.contains("backend=CPU")
                && (out.contains("GPU context unavailable")
                        || out.contains("GPU-хост недоступен")
                        || out.contains("GPU-хост уже существует"));
        assertTrue(gpuOk || cpuFallbackOk, out);
        if (gpuOk) {
            assertEquals(TemperatureMap.TickBackend.GPU, TemperatureMap.lastTickBackend());
        }
    }

    private static void assertCleanGpuState(StateBefore before) {
        assertNull(TemperatureMap.gpuHost());
        assertEquals(before.snapshot(), TemperatureMap.isSnapshotPublishingEnabled());
        assertEquals(before.readback(), TherMapGpu.GPU_FULL_READBACK);
        assertEquals(before.budget(), TemperatureMap.MAX_FRAME_BUDGET_NANOS);
        assertEquals(before.hazeMode(), TemperatureMap.HAZE_MODE);
        assertEquals(before.headlessCache(), TemperatureMap.useHeadlessBlockCache);
        assertEquals(before.blockById(), TemperatureMap.headlessBlockById);
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static String captureStdout(ThrowingRunnable r) throws Exception {
        PrintStream original = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
        try {
            r.run();
            System.out.flush();
        } finally {
            System.setOut(original);
        }
        return buf.toString(StandardCharsets.UTF_8);
    }

    // endregion
}
