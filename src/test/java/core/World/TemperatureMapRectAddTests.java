package core.World;

import java.lang.reflect.Field;
import java.util.Arrays;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import core.util.FixedBitset;

import static org.junit.jupiter.api.Assertions.*;

/// {@link TemperatureMap#addTempRect} обязан давать ровно тот же результат, что и
/// поблочные вызовы {@code addTemp} по каждой клетке прямоугольника: те же температуры,
/// тот же набор помеченных активных чанков (включая заворот по X на шве мира),
/// тот же back-буфер CPU и грязные отрезки GPU вместо поблочной очереди.
@Execution(ExecutionMode.SAME_THREAD) // TemperatureMap хранит состояние в статических полях
final class TemperatureMapRectAddTests {
    // Не кратно размеру чанка (32 при chunkShift=5): правый край мира обязан
    // доставать через шов до чанка 0, и это на 96x96 случайно не проверялось.
    private static final int SIZE = 100;

    @BeforeAll
    static void setUp() {
        TemperatureMapDebug.initHeadless();
    }

    private static void freshWorld(long seed) {
        TemperatureMapDebug.createHeadlessWorld(SIZE, SIZE, seed);
        TemperatureMapDebug.initHeadlessTemperatureMap(false, false);
    }

    private static void resetState(float fill) {
        Arrays.fill(TemperatureMap.getTemps(), fill);
        Arrays.fill(TemperatureMap.nextActiveChunks, 0L);
    }

    private static boolean[] chunkMask() {
        boolean[] mask = new boolean[TemperatureMap.chunksX * TemperatureMap.chunksY];
        for (int i = 0; i < mask.length; i++) {
            mask[i] = FixedBitset.isSet(TemperatureMap.nextActiveChunks, i);
        }
        return mask;
    }

    private static void assertRectEqualsPerCellAddTemp(int x0, int y0, int x1, int y1, float delta) {
        resetState(10f);
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                TemperatureMap.addTemp(x, y, delta);
            }
        }
        float[] expectedTemps = TemperatureMap.getTemps().clone();
        boolean[] expectedChunks = chunkMask();

        resetState(10f);
        TemperatureMap.addTempRect(x0, y0, x1, y1, delta);

        assertArrayEquals(expectedTemps, TemperatureMap.getTemps(), 0f,
                () -> "temps differ for rect [" + x0 + "," + y0 + ")..[" + x1 + "," + y1 + ")");
        assertArrayEquals(expectedChunks, chunkMask(),
                () -> "active chunks differ for rect [" + x0 + "," + y0 + ")..[" + x1 + "," + y1 + ")");
    }

    @Test
    void interiorRectMatchesPerCell() {
        freshWorld(11);
        assertRectEqualsPerCellAddTemp(10, 10, 25, 30, 2.5f);
    }

    @Test
    void edgeRectsMatchPerCellIncludingWorldSeam() {
        freshWorld(12);
        // левый/верхний углы: markAreaActive(x,y,1) заворачивает чанки через шов по X
        assertRectEqualsPerCellAddTemp(0, 0, 1, 1, -3f);
        assertRectEqualsPerCellAddTemp(0, 40, 3, 50, 1.25f);
        // правый/нижний край: +1 клетка у разных клеток уходит за край мира
        assertRectEqualsPerCellAddTemp(90, 90, SIZE, SIZE, 4f);
        // одна клетка у правого края при ширине, не кратной чанку: +1 через шов — чанк 0
        assertRectEqualsPerCellAddTemp(SIZE - 1, 40, SIZE, 41, -2f);
        // пересечение границы чанка (chunkShift=5, чанк 32) по обеим осям
        assertRectEqualsPerCellAddTemp(31, 31, 33, 65, -0.5f);
    }

    @Test
    void fullWidthAndFullWorldRectsMatchPerCell() {
        freshWorld(13);
        assertRectEqualsPerCellAddTemp(0, 32, SIZE, 33, 7f);
        assertRectEqualsPerCellAddTemp(0, 0, SIZE, SIZE, 0.75f);
    }

    @Test
    void rectIsClampedToWorldBounds() {
        freshWorld(14);
        assertRectEqualsPerCellAddTemp(0, 0, SIZE, 40, 5f);
        // тот же прямоугольник, но с вылетом за границы: результат обязан совпасть с обрезанным
        float[] expected = TemperatureMap.getTemps().clone();
        boolean[] expectedChunks = chunkMask();

        resetState(10f);
        TemperatureMap.addTempRect(-10, -5, SIZE + 100, 40, 5f);

        assertArrayEquals(expected, TemperatureMap.getTemps(), 0f);
        assertArrayEquals(expectedChunks, chunkMask());
    }

    @Test
    void zeroDeltaAndEmptyRectAreNoOps() {
        freshWorld(15);
        resetState(10f);

        TemperatureMap.addTempRect(10, 10, 20, 20, 0f);
        TemperatureMap.addTempRect(20, 20, 10, 30, 5f);
        TemperatureMap.addTempRect(10, 10, 10, 20, 5f);
        // полностью вне мира
        TemperatureMap.addTempRect(SIZE + 10, SIZE + 10, SIZE + 20, SIZE + 20, 5f);

        float[] expected = new float[SIZE * SIZE];
        Arrays.fill(expected, 10f);
        assertArrayEquals(expected, TemperatureMap.getTemps(), 0f);
        for (boolean marked : chunkMask()) {
            assertFalse(marked, "no-op rects must not mark chunks");
        }
    }

    @Test
    void rectAddMirrorsToCpuBackBuffer() throws Exception {
        freshWorld(16);
        resetState(10f);

        Field cpuField = TemperatureMap.class.getDeclaredField("cpuHost");
        cpuField.setAccessible(true);
        TherMapCpu cpu = new TherMapCpu();
        cpu.ensureFallbackBuffers();
        cpuField.set(null, cpu);
        try {
            TemperatureMap.addTempRect(5, 5, 8, 7, 2f);

            Field backField = TherMapCpu.class.getDeclaredField("tempsNext");
            backField.setAccessible(true);
            float[] back = (float[]) backField.get(cpu);

            assertEquals(12f, back[TemperatureMap.pos2index(6, 6)], 0f, "inside rect");
            assertEquals(10f, back[TemperatureMap.pos2index(4, 6)], 0f, "left of rect");
            assertEquals(10f, back[TemperatureMap.pos2index(6, 7)], 0f, "below rect (endY exclusive)");
            assertEquals(12f, TemperatureMap.getTemps()[TemperatureMap.pos2index(6, 6)], 0f, "front buffer");
        } finally {
            cpuField.set(null, null);
        }
    }

    @Test
    void tempDirtyRunsMergeOverlappingAdjacentAndContained() {
        long[] runs = {
                TherMapGpu.packTempRun(20, 5),
                TherMapGpu.packTempRun(0, 3),
                TherMapGpu.packTempRun(22, 1), // целиком внутри [20,25)
                TherMapGpu.packTempRun(3, 2),  // стыкуется с [0,3)
                TherMapGpu.packTempRun(5, 1),  // стыкуется с [0,5)
        };

        int merged = TherMapGpu.mergeTempRuns(runs, runs.length);

        assertEquals(2, merged);
        assertEquals(TherMapGpu.packTempRun(0, 6), runs[0]);
        assertEquals(TherMapGpu.packTempRun(20, 5), runs[1]);
        assertEquals(0, TherMapGpu.mergeTempRuns(new long[0], 0));
    }

    private static long[] queuedMergedRuns(TherMapGpu gpu) throws Exception {
        Field runsField = TherMapGpu.class.getDeclaredField("tempDirtyRuns");
        runsField.setAccessible(true);
        Field countField = TherMapGpu.class.getDeclaredField("tempDirtyCount");
        countField.setAccessible(true);
        long[] copy = Arrays.copyOf((long[]) runsField.get(gpu), countField.getInt(gpu));
        int merged = TherMapGpu.mergeTempRuns(copy, copy.length);
        return Arrays.copyOf(copy, merged);
    }

    private static void assertSameGpuRunsAsPerCell(int x0, int y0, int x1, int y1, float delta) throws Exception {
        Field gpuField = TemperatureMap.class.getDeclaredField("gpuHost");
        gpuField.setAccessible(true);
        TherMapGpu perCellGpu = new TherMapGpu();
        try {
            resetState(10f);
            gpuField.set(null, perCellGpu);
            for (int y = y0; y < y1; y++) {
                for (int x = x0; x < x1; x++) {
                    TemperatureMap.addTemp(x, y, delta);
                }
            }
            long[] expected = queuedMergedRuns(perCellGpu);

            TherMapGpu rectGpu = new TherMapGpu();
            resetState(10f);
            gpuField.set(null, rectGpu);
            TemperatureMap.addTempRect(x0, y0, x1, y1, delta);

            assertArrayEquals(expected, queuedMergedRuns(rectGpu),
                    () -> "GPU dirty runs differ for rect [" + x0 + "," + y0 + ")..[" + x1 + "," + y1 + ")");
        } finally {
            gpuField.set(null, null);
        }
    }

    @Test
    void rectAddQueuesSameGpuRunsAsPerCell() throws Exception {
        freshWorld(18);
        assertSameGpuRunsAsPerCell(10, 10, 25, 30, 2.5f);
        assertSameGpuRunsAsPerCell(90, 40, SIZE, 55, -1f);
    }

    @Test
    void queueTempRunAndCellAppendPackedRuns() throws Exception {
        freshWorld(17);
        TherMapGpu gpu = new TherMapGpu();
        gpu.queueTempRun(7, 3);
        gpu.queueTempCell(1, 1);

        Field runsField = TherMapGpu.class.getDeclaredField("tempDirtyRuns");
        runsField.setAccessible(true);
        long[] runs = (long[]) runsField.get(gpu);
        Field countField = TherMapGpu.class.getDeclaredField("tempDirtyCount");
        countField.setAccessible(true);

        assertEquals(2, countField.getInt(gpu));
        assertEquals(TherMapGpu.packTempRun(7, 3), runs[0]);
        assertEquals(TherMapGpu.packTempRun(TemperatureMap.pos2index(1, 1), 1), runs[1]);
    }
}
