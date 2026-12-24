package core.World;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class TherMapGpuHazeRegionTests {
    @Test
    void cellRegionClampsYAndWrapsX() {
        TherMapGpu.HazeCellRegion region = TherMapGpu.resolveHazeCellRegion(-3, -2, 10, 8, 16, 10);
        assertEquals(new TherMapGpu.HazeCellRegion(13, 0, 10, 6), region);

        assertTrue(TherMapGpu.resolveHazeCellRegion(0, 10, 4, 4, 16, 10).isEmpty());
        assertTrue(TherMapGpu.resolveHazeCellRegion(0, 0, 0, 4, 16, 10).isEmpty());
    }

    @Test
    void cellRegionCoversWholeWorldWhenViewportIsWider() {
        TherMapGpu.HazeCellRegion region = TherMapGpu.resolveHazeCellRegion(5, 1, 40, 3, 16, 10);
        assertEquals(new TherMapGpu.HazeCellRegion(0, 1, 16, 3), region);
    }

    @Test
    void cellRegionMappingIsUniqueAndMatchesVisibleCells() {
        for (int worldW = 1; worldW <= 24; worldW++) {
            for (int width = 1; width <= worldW + 3; width++) {
                for (int origin = -worldW - 2; origin <= worldW + 2; origin++) {
                    TherMapGpu.HazeCellRegion region =
                            TherMapGpu.resolveHazeCellRegion(origin, 0, width, 1, worldW, 10);
                    Set<Integer> mapped = new HashSet<>();
                    for (int lx = 0; lx < region.width(); lx++) {
                        int x = Math.floorMod(region.x() + lx, worldW);
                        assertTrue(mapped.add(x), "duplicate mapped x for worldW=" + worldW);
                    }
                    Set<Integer> visible = new HashSet<>();
                    for (int i = 0; i < width; i++) {
                        visible.add(Math.floorMod(origin + i, worldW));
                    }
                    if (width < worldW) {
                        assertEquals(visible, mapped);
                    } else {
                        assertEquals(worldW, mapped.size());
                    }
                }
            }
        }
    }

    @Test
    void pairRegionCoversEveryVisibleCellWithoutDuplicatePairs() {
        for (int worldW = 1; worldW <= 24; worldW++) {
            int pairsX = (worldW + 1) / 2;
            for (int width = 1; width <= worldW + 3; width++) {
                for (int origin = -worldW - 2; origin <= worldW + 2; origin++) {
                    TherMapGpu.HazePairRegion region =
                            TherMapGpu.resolveHazePairRegion(origin, 0, width, 1, worldW, 10);
                    assertFalse(region.isEmpty());
                    assertTrue(region.pairs() >= 1 && region.pairs() <= pairsX,
                            "pairs out of range: " + region + " worldW=" + worldW);

                    Set<Integer> pairs = new HashSet<>();
                    for (int i = 0; i < region.pairs(); i++) {
                        int pairX = Math.floorMod(region.pairX() + i, pairsX);
                        assertTrue(pairs.add(pairX), "duplicate pair for worldW=" + worldW + " region=" + region);
                    }

                    Set<Integer> expectedPairs = new HashSet<>();
                    for (int i = 0; i < width; i++) {
                        int cellX = Math.floorMod(origin + i, worldW);
                        expectedPairs.add(cellX >> 1);
                    }
                    assertTrue(pairs.containsAll(expectedPairs),
                            "pair window misses cells: worldW=" + worldW + " origin=" + origin
                                    + " width=" + width + " region=" + region);
                }
            }
        }
    }

    @Test
    void pairRegionClampsYLikeCellRegion() {
        TherMapGpu.HazePairRegion region = TherMapGpu.resolveHazePairRegion(3, 8, 5, 10, 16, 10);
        assertEquals(new TherMapGpu.HazePairRegion(1, 8, 3, 2), region);
        assertTrue(TherMapGpu.resolveHazePairRegion(0, 12, 5, 4, 16, 10).isEmpty());
    }
}
