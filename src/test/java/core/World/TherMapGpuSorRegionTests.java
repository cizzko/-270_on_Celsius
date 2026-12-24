package core.World;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Регион GPU-SOR: активные чанки + halo, обрезанные по миру. Чистая геометрия —
/// сам диспатч покрывается прогоном TemperatureMapDebug --gpu (шейдер компилируется
/// и исполняется на настоящем GL-контексте там, не в unit-тестах).
final class TherMapGpuSorRegionTests {

    @Test
    void interiorRegionExpandsByHalo() {
        assertArrayEquals(new int[]{192, 192, 576, 576},
                TherMapGpu.resolveSorRegion(320, 320, 640, 640, 128, 2400, 2400));
    }

    @Test
    void regionClampsAtLeftTopEdges() {
        assertArrayEquals(new int[]{0, 0, 192, 192},
                TherMapGpu.resolveSorRegion(0, 0, 64, 64, 128, 2400, 2400));
    }

    @Test
    void regionClampsAtRightBottomEdgesWithOvershootingBlockMax() {
        // blockMax за пределами мира: последний чанк может быть обрезан миром
        assertArrayEquals(new int[]{2176, 2176, 224, 224},
                TherMapGpu.resolveSorRegion(2304, 2304, 2432, 2432, 128, 2400, 2400));
    }

    @Test
    void wholeWorldRegionStaysFullWorld() {
        assertArrayEquals(new int[]{0, 0, 2400, 2400},
                TherMapGpu.resolveSorRegion(0, 0, 2400, 2400, 128, 2400, 2400));
    }

    @Test
    void unionWithViewportExtendsRegionAndClamps() {
        int[] region = {192, 192, 576, 576};
        // viewport внутри региона — без изменений
        assertArrayEquals(region, TherMapGpu.unionSorRegion(region, 300, 300, 100, 100, 2400, 2400));
        // viewport шире региона — объединение по обеим осям
        assertArrayEquals(new int[]{100, 150, 900, 700},
                TherMapGpu.unionSorRegion(region, 100, 150, 900, 700, 2400, 2400));
        // viewport частично за правым/нижним краем — обрезка по миру
        assertArrayEquals(new int[]{192, 192, 2208, 2208},
                TherMapGpu.unionSorRegion(region, 2300, 2300, 500, 500, 2400, 2400));
    }

    @Test
    void hotCellsMarkTheirChunksOncePerChunk() {
        int worldW = 100;
        float[] dst = new float[worldW * 100];
        // горячие клетки: (1,1) и (5,40) в чанке (0,0)/(0,1) при shift=5, (99,99) в чанке (3,3),
        // холодная клетка (50,50) = -0.1 ниже порога не маркирует
        dst[1 * worldW + 1] = 5f;
        dst[40 * worldW + 5] = -3f;
        dst[99 * worldW + 99] = 500f;
        dst[50 * worldW + 50] = -0.1f;
        dst[2 * worldW + 2] = 4f; // тот же чанк, что (1,1)

        Set<Integer> marked = new HashSet<>();
        int calls = TherMapGpu.markHotViewportChunks(dst, 0, worldW, 0, 0, worldW, 100,
                0.3f, 5, (cx, cy) -> marked.add((cx << 16) | cy));

        assertEquals(3, calls);
        assertTrue(marked.contains((0 << 16) | 0));
        assertTrue(marked.contains((0 << 16) | 1));
        assertTrue(marked.contains((3 << 16) | 3));
        assertEquals(3, marked.size());
    }

    @Test
    void complementRectsCoverOutsideRegionWithoutOverlap() {
        // регион 100..900 x 100..200 в мире 1000x800, упаковано в long[] (4x uint16)
        long[] rects = new long[4];
        int n = TherMapGpu.fillComplementRects(rects, new int[]{100, 100, 800, 100}, 1000, 800);
        assertEquals(4, n);
        assertEquals(TherMapGpu.packRect(0, 0, 1000, 100), rects[0]);       // низ
        assertEquals(TherMapGpu.packRect(0, 200, 1000, 600), rects[1]);     // верх
        assertEquals(TherMapGpu.packRect(0, 100, 100, 100), rects[2]);      // левый средний
        assertEquals(TherMapGpu.packRect(900, 100, 100, 100), rects[3]);    // правый средний

        // регион во весь мир — дополнение пусто
        assertEquals(0, TherMapGpu.fillComplementRects(rects, new int[]{0, 0, 1000, 800}, 1000, 800));
        // регион в левом нижнем углу — только верхняя полоса и правая средняя
        int cornerN = TherMapGpu.fillComplementRects(rects, new int[]{0, 0, 200, 200}, 1000, 800);
        assertEquals(2, cornerN);
        assertEquals(TherMapGpu.packRect(0, 200, 1000, 600), rects[0]);
        assertEquals(TherMapGpu.packRect(200, 0, 800, 200), rects[1]);

        // packRect: поля не перетекают друг в друга на максимальных мировых координатах
        long packed = TherMapGpu.packRect(30000, 29999, 30000, 1);
        assertEquals(30000, (int) packed & 0xFFFF);
        assertEquals(29999, (int) (packed >>> 16) & 0xFFFF);
        assertEquals(30000, (int) (packed >>> 32) & 0xFFFF);
        assertEquals(1, (int) (packed >>> 48) & 0xFFFF);
    }

    @Test
    void zeroHaloPassesBoundsThroughAndEmptyFallsBackToFullWorld() {
        assertArrayEquals(new int[]{320, 320, 320, 320},
                TherMapGpu.resolveSorRegion(320, 320, 640, 640, 0, 2400, 2400));
        assertArrayEquals(new int[]{0, 0, 2400, 2400},
                TherMapGpu.resolveSorRegion(640, 640, 320, 320, 0, 2400, 2400));
    }
}
