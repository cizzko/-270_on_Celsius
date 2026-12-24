package core.World;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import core.GameState;
import core.Global;
import core.content.blocks.Block;
import core.graphic.ShadowMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@Execution(ExecutionMode.SAME_THREAD) // TemperatureMap/ShadowMap хранят состояние в статических полях
final class WorldSurfaceTests {
    private static final int SIZE = 128;
    private static final int COLUMN = 60;

    private static Block stone;

    @BeforeAll
    static void setUp() {
        TemperatureMapDebug.initHeadless();
        stone = Global.content.blockById("stone");
    }

    @AfterEach
    void cleanup() {
        Global.gameState = GameState.MENU;
    }

    private static World newPlayingWorld() {
        World world = TemperatureMapDebug.createHeadlessWorld(SIZE, SIZE, 1);
        TemperatureMapDebug.initHeadlessTemperatureMap();
        ShadowMap.init();
        Global.gameState = GameState.PLAYING;
        return world;
    }

    @Test
    void incrementalSurfaceUpdatesTrackColumnTop() {
        World world = newPlayingWorld();
        assertEquals(0, world.surfaces[COLUMN]);

        world.set(COLUMN, 10, stone, false);
        assertEquals(11, world.surfaces[COLUMN]);

        world.set(COLUMN, 5, stone, false);
        assertEquals(11, world.surfaces[COLUMN], "блок ниже поверхности не меняет surfaces");

        world.set(COLUMN, 20, stone, false);
        assertEquals(21, world.surfaces[COLUMN]);

        world.destroy(COLUMN, 10);
        assertEquals(21, world.surfaces[COLUMN], "разрушение блока ниже поверхности не меняет surfaces");

        world.destroy(COLUMN, 20);
        assertEquals(6, world.surfaces[COLUMN], "после снятия верхнего блока поверхность падает до следующего");

        world.destroy(COLUMN, 5);
        assertEquals(0, world.surfaces[COLUMN]);

        world.set(COLUMN, 7, stone, false);
        assertEquals(8, world.surfaces[COLUMN]);
    }

    @Test
    void nonSolidMultiblockOverwriteLowersSurface() {
        Block workbench = Global.content.blockById("workbenchSmall");
        assertNotNull(workbench);
        byte oldTileX = workbench.tileCountX;
        byte oldTileY = workbench.tileCountY;
        workbench.tileCountX = 3;
        workbench.tileCountY = 2;
        try {
            World world = newPlayingWorld();
            world.set(COLUMN + 1, 10, stone, false);
            assertEquals(11, world.surfaces[COLUMN + 1]);

            world.set(COLUMN, 10, workbench, false);
            assertEquals(0, world.surfaces[COLUMN + 1], "WALKABLE-мультиблок затёр solid в соседней колонке");

            short[] incremental = world.surfaces.clone();
            world.recomputeSurfaces();
            for (int x = 0; x < world.sizeX; x++) {
                assertEquals(incremental[x], world.surfaces[x], "колонка " + x);
            }
        } finally {
            workbench.tileCountX = oldTileX;
            workbench.tileCountY = oldTileY;
        }
    }

    @Test
    void recomputeSurfacesMatchesIncrementalAfterEdits() {
        World world = newPlayingWorld();
        world.set(COLUMN, 10, stone, false);
        world.set(COLUMN, 20, stone, false);
        world.set(COLUMN + 1, 15, stone, false);
        world.destroy(COLUMN, 20);

        short[] incremental = world.surfaces.clone();
        world.recomputeSurfaces();

        for (int x = 0; x < world.sizeX; x++) {
            assertEquals(incremental[x], world.surfaces[x], "колонка " + x);
        }
    }
}
