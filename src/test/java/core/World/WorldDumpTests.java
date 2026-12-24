package core.World;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.imageio.ImageIO;

import core.content.blocks.Block;
import core.util.FixedBitset;

import static core.Global.content;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Execution(ExecutionMode.SAME_THREAD)
final class WorldDumpTests {
    @TempDir
    Path tempDir;

    @Test
    void dumpRoundTripPreservesTilesAndSolidMask() throws IOException {
        TemperatureMapDebug.initHeadless();
        World world = TemperatureMapDebug.createHeadlessWorld(32, 25, 0x1234L);
        Block stone = content.blockById("stone");
        world.set(3, 4, stone, false);
        world.set(4, 4, stone, false);

        Path dir = tempDir.resolve("dump");
        WorldDump.dump(world, dir);

        WorldDump.Dump dump = WorldDump.read(dir);
        assertEquals(32, dump.sizeX());
        assertEquals(25, dump.sizeY());
        assertEquals(0x1234L, dump.seed());
        assertEquals(world.tiles.length, dump.tiles().length);
        for (int i = 0; i < world.tiles.length; i++) {
            assertEquals(world.tiles[i], dump.tiles()[i], "tile " + i);
        }
        assertEquals(2, dump.solidCount());
        assertTrue(FixedBitset.isSet(dump.solidMask(), 4 * 32 + 3));
        assertTrue(FixedBitset.isSet(dump.solidMask(), 4 * 32 + 4));
        assertFalse(FixedBitset.isSet(dump.solidMask(), 0));

        Path png = dir.resolve(WorldDump.SOLID_MASK_PNG_FILE);
        assertTrue(Files.isRegularFile(png));
        BufferedImage mask = ImageIO.read(png.toFile());
        assertEquals(32, mask.getWidth());
        assertEquals(25, mask.getHeight());
        // world y=4 -> image row 25-1-4=20; solid white, air black
        assertEquals(0xFFFFFF, mask.getRGB(3, 20) & 0xFFFFFF);
        assertEquals(0x000000, mask.getRGB(5, 20) & 0xFFFFFF);

        World restored = TemperatureMapDebug.createHeadlessWorld(dump);
        assertEquals(32, restored.sizeX);
        assertEquals(25, restored.sizeY);
        assertEquals(0x1234L, restored.meta.seed);
        assertTrue(restored.isBlockType(3, 4, Block.Type.SOLID));
        assertFalse(restored.isBlockType(0, 0, Block.Type.SOLID));

        WorldDump.Dump worldOnly = WorldDump.readWorldOnly(dir);
        assertEquals(32, worldOnly.sizeX());
        assertEquals(25, worldOnly.sizeY());

        Path metaFile = dir.resolve(WorldDump.META_FILE);
        String metaText = Files.readString(metaFile);
        Files.writeString(metaFile, metaText.replace("solidCells=2", "solidCells=1"));
        assertThrows(IOException.class, () -> WorldDump.readWorldOnly(dir));
        Files.writeString(metaFile, metaText.replace("solidCells=2", "solidCells=999999"));
        assertThrows(IOException.class, () -> WorldDump.readMeta(dir));

        Files.delete(metaFile);
        assertThrows(IOException.class, () -> WorldDump.read(dir));
    }

    @Test
    void simulatorRunsFromDumpWithoutWorldGenerator() throws Exception {
        TemperatureMapDebug.initHeadless();
        World world = TemperatureMapDebug.createHeadlessWorld(16, 12, 7L);
        Block stone = content.blockById("stone");
        for (int x = 0; x < 16; x++) {
            world.set(x, 0, stone, false);
        }
        Path dir = tempDir.resolve("dump");
        WorldDump.dump(world, dir);

        TemperatureMapDebug.runVisualization(new TemperatureMapDebug.VisualizeOptions(
                16, 12, 3, 1, 30, null, null,
                TemperatureMapDebug.Scenario.REAL, dir, false, 500f, 10, false));
        float[] temps = TemperatureMap.getTemps();
        for (float t : temps) {
            assertTrue(Float.isFinite(t), "non-finite temperature");
        }
    }
}
