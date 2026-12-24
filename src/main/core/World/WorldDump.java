package core.World;

import java.awt.image.BufferedImage;
import java.awt.image.IndexColorModel;
import java.awt.image.WritableRaster;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import javax.imageio.ImageIO;

import core.content.blocks.Block;
import core.util.FixedBitset;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import static core.Global.assets;
import static core.Global.content;

/// Снимок реального мира для headless-симулятора TemperatureMap.
///
/// Игра генерирует мир настоящим [core.World.WorldGenerator.WorldGeneratorTMP] и
/// складывает в каталог дампа:
///  * `world.bin.gz` — размеры, seed и массив tile id (short) мира;
///  * `solid_mask.bin.gz` — битовая маска солидов (`Block.Type.SOLID`);
///  * `solid_mask.png` — та же маска картинкой (белый = solid, чёрный = остальное);
///  * `meta.txt` — человекочитаемая сводка.
///
/// Симулятор читает только этот дамп и не запускает генератор/GL.
public final class WorldDump {
    private static final Logger log = LogManager.getLogger("WorldDump");

    private static final int WORLD_MAGIC = 0x574C4431; // WLD1
    private static final int MASK_MAGIC = 0x4D534B31; // MSK1
    public static final int FORMAT_VERSION = 2;
    private static final AtomicLong GENERATION = new AtomicLong(System.nanoTime());

    public static final String WORLD_FILE = "world.bin.gz";
    public static final String SOLID_MASK_BIN_FILE = "solid_mask.bin.gz";
    public static final String SOLID_MASK_PNG_FILE = "solid_mask.png";
    public static final String META_FILE = "meta.txt";
    public static final Path DEFAULT_DIR = Path.of("tmp", "world_dump");
    private static final Object WRITE_LOCK = new Object();

    public record DumpMeta(int sizeX, int sizeY, long seed, int solidCells, long generation) {}

    public record Dump(int sizeX, int sizeY, long seed, short[] tiles, long[] solidMask) {
        /// -1, если дамп прочитан без маски ([readWorldOnly]).
        public int solidCount() {
            if (solidMask == null) {
                return -1;
            }
            int count = 0;
            for (long word : solidMask) {
                count += Long.bitCount(word);
            }
            return count;
        }
    }

    /// Создаёт World без копирования tiles (массив передаётся во владение миру).
    public static World createWorld(Dump dump, String name) {
        World.Tmp tmp = new World.Tmp();
        tmp.sizeX = dump.sizeX;
        tmp.sizeY = dump.sizeY;
        tmp.tiles = dump.tiles;
        tmp.hp = new byte[dump.tiles.length];
        tmp.surfaces = new short[dump.sizeX];
        tmp.meta = new World.Meta(dump.sizeX, dump.sizeY, dump.seed, name, null, 0, 0);
        tmp.data = new Int2ObjectOpenHashMap<>();
        tmp.entity = new Int2ObjectOpenHashMap<>();
        return new World(tmp);
    }

    private WorldDump() {}

    public static Path defaultDir() {
        Path base = assets != null
                ? assets.workingDir()
                : Path.of(System.getProperty("user.dir")).toAbsolutePath();
        return base.resolve(DEFAULT_DIR);
    }

    /// Запускает дамп в фоне, чтобы генерация/игра не ждали I/O.
    /// Массив tiles копируется синхронно: после startGame живой мир может меняться.
    public static void dumpAsync(World world) {
        Path dir = defaultDir();
        short[] tilesSnapshot = world.tiles.clone();
        int sizeX = world.sizeX;
        int sizeY = world.sizeY;
        long seed = world.meta.seed;
        Thread thread = new Thread(() -> {
            try {
                dumpTiles(tilesSnapshot, sizeX, sizeY, seed, dir);
            } catch (Exception e) {
                log.error("Failed to dump world for simulator to {}", dir, e);
            }
        }, "WorldDumpSaver");
        thread.start();
    }

    public static void dump(World world, Path dir) throws IOException {
        dumpTiles(world.tiles, world.sizeX, world.sizeY, world.meta.seed, dir);
    }

    private static void dumpTiles(short[] tiles, int sizeX, int sizeY, long seed, Path dir) throws IOException {
        synchronized (WRITE_LOCK) {
            Files.createDirectories(dir);
            int cellCount = sizeX * sizeY;
            Path metaFile = dir.resolve(META_FILE);
            // meta.txt — commit-маркер: пока его нет, читатель не примет недописанный набор файлов.
            Files.deleteIfExists(metaFile);

            long[] solidMask = FixedBitset.createBitSet(cellCount);
            int solidCount = 0;
            for (int i = 0; i < cellCount; i++) {
                if (content.isBlockType(tiles[i], Block.Type.SOLID)) {
                    FixedBitset.setBit(solidMask, i);
                    solidCount++;
                }
            }

            long generation = GENERATION.incrementAndGet();
            writeWorld(dir.resolve(WORLD_FILE), sizeX, sizeY, seed, tiles, generation);
            writeSolidMaskBin(dir.resolve(SOLID_MASK_BIN_FILE), solidMask, generation);
            writeSolidMaskPng(dir.resolve(SOLID_MASK_PNG_FILE), sizeX, sizeY, solidMask);

            Path metaTmp = Files.createTempFile(dir, META_FILE + ".", ".tmp");
            Files.writeString(metaTmp,
                    "format=" + FORMAT_VERSION + "\n"
                            + "sizeX=" + sizeX + "\n"
                            + "sizeY=" + sizeY + "\n"
                            + "seed=" + seed + "\n"
                            + "solidCells=" + solidCount + "\n"
                            + "generation=" + generation + "\n");
            moveReplacing(metaTmp, metaFile);
            log.info("World dump saved to {} ({}x{}, solid cells {})", dir, sizeX, sizeY, solidCount);
        }
    }

    /// Читает дамп, созданный [WorldDump#dump(World, Path)].
    public static Dump read(Path dir) throws IOException {
        DumpMeta before = readMeta(dir);
        Path worldFile = dir.resolve(WORLD_FILE);
        if (!Files.isRegularFile(worldFile)) {
            throw new IOException("World dump not found: " + worldFile
                    + " (сначала сгенерируй мир в игре; генератор сохранит дамп в "
                    + defaultDir() + ")");
        }
        WorldFile worldFileData = readWorld(worldFile);
        Dump world = worldFileData.dump();
        validateMeta(before, world, worldFileData.generation(), dir);
        int cellCount = world.sizeX * world.sizeY;
        long[] mask = readSolidMaskBin(dir.resolve(SOLID_MASK_BIN_FILE),
                (cellCount + Long.SIZE - 1) / Long.SIZE, cellCount, before.generation());
        DumpMeta after = readMeta(dir);
        if (!before.equals(after)) {
            throw new IOException("World dump changed while reading: " + dir + " (retry)");
        }
        int solids = 0;
        for (int i = 0; i < cellCount; i++) {
            boolean tileSolid = content.isBlockType(world.tiles[i], Block.Type.SOLID);
            if (tileSolid != FixedBitset.isSet(mask, i)) {
                throw new IOException("Solid mask does not match world tiles in " + dir
                        + " at cell " + i);
            }
            if (tileSolid) {
                solids++;
            }
        }
        if (solids != before.solidCells()) {
            throw new IOException("World dump solid count mismatch in " + dir
                    + ": meta=" + before.solidCells() + ", tiles=" + solids);
        }
        return new Dump(world.sizeX, world.sizeY, world.seed, world.tiles, mask);
    }

    public static DumpMeta readMeta(Path dir) throws IOException {
        Path metaFile = dir.resolve(META_FILE);
        if (!Files.isRegularFile(metaFile)) {
            throw new IOException("Incomplete world dump: missing " + metaFile
                    + " (dump may still be writing or was interrupted)");
        }
        int format = -1;
        int sizeX = -1;
        int sizeY = -1;
        long seed = 0L;
        boolean seedSeen = false;
        long generation = 0L;
        boolean generationSeen = false;
        int solidCells = -1;
        for (String line : Files.readAllLines(metaFile)) {
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = line.substring(0, eq);
            String value = line.substring(eq + 1);
            try {
                switch (key) {
                    case "format" -> format = Integer.parseInt(value);
                    case "sizeX" -> sizeX = Integer.parseInt(value);
                    case "sizeY" -> sizeY = Integer.parseInt(value);
                    case "seed" -> {
                        seed = Long.parseLong(value);
                        seedSeen = true;
                    }
                    case "solidCells" -> solidCells = Integer.parseInt(value);
                    case "generation" -> {
                        generation = Long.parseLong(value);
                        generationSeen = true;
                    }
                    default -> {
                    }
                }
            } catch (NumberFormatException e) {
                throw new IOException("Corrupt world dump meta in " + metaFile, e);
            }
        }
        if (format != FORMAT_VERSION || sizeX <= 0 || sizeY <= 0 || !seedSeen || !generationSeen
                || solidCells < 0 || (long) solidCells > (long) sizeX * sizeY) {
            throw new IOException("Incomplete/corrupt world dump meta in " + metaFile
                    + " (format=" + format + " " + sizeX + "x" + sizeY
                    + " seed=" + seed + " solidCells=" + solidCells + " generation=" + generation + ")");
        }
        return new DumpMeta(sizeX, sizeY, seed, solidCells, generation);
    }

    private static void validateMeta(DumpMeta meta, Dump world, long worldGeneration, Path dir) throws IOException {
        if (meta.generation() != worldGeneration
                || meta.sizeX() != world.sizeX || meta.sizeY() != world.sizeY || meta.seed() != world.seed) {
            throw new IOException("World dump meta does not match world.bin.gz in " + dir
                    + " (meta " + meta.sizeX() + "x" + meta.sizeY() + " seed=" + meta.seed()
                    + " gen=" + meta.generation()
                    + ", world " + world.sizeX + "x" + world.sizeY + " seed=" + world.seed
                    + " gen=" + worldGeneration + ")");
        }
    }

    /// Читает только tiles/метаданные, без маски солидов (для симулятора).
    public static Dump readWorldOnly(Path dir) throws IOException {
        DumpMeta before = readMeta(dir);
        Path worldFile = dir.resolve(WORLD_FILE);
        if (!Files.isRegularFile(worldFile)) {
            throw new IOException("World dump not found: " + worldFile
                    + " (сначала сгенерируй мир в игре; генератор сохранит дамп в "
                    + defaultDir() + ")");
        }
        WorldFile wf = readWorld(worldFile);
        Dump world = wf.dump();
        validateMeta(before, world, wf.generation(), dir);
        int solids = 0;
        for (short tile : world.tiles) {
            if (content.isBlockType(tile, Block.Type.SOLID)) {
                solids++;
            }
        }
        if (solids != before.solidCells()) {
            throw new IOException("World dump solid count mismatch in " + dir
                    + ": meta=" + before.solidCells() + ", tiles=" + solids);
        }
        DumpMeta after = readMeta(dir);
        if (!before.equals(after)) {
            throw new IOException("World dump changed while reading: " + dir + " (retry)");
        }
        return world;
    }

    private record WorldFile(Dump dump, long generation) {}

    private static void writeWorld(Path file, int sizeX, int sizeY, long seed, short[] tiles,
                                   long generation) throws IOException {
        Path tmp = Files.createTempFile(file.getParent(), file.getFileName() + ".", ".tmp");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                new GZIPOutputStream(Files.newOutputStream(tmp)), 1 << 16))) {
            out.writeInt(WORLD_MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.writeLong(generation);
            out.writeInt(sizeX);
            out.writeInt(sizeY);
            out.writeLong(seed);
            out.writeInt(tiles.length);
            byte[] chunk = new byte[1 << 16];
            int off = 0;
            for (short tile : tiles) {
                chunk[off++] = (byte) (tile >>> 8);
                chunk[off++] = (byte) tile;
                if (off == chunk.length) {
                    out.write(chunk, 0, off);
                    off = 0;
                }
            }
            if (off > 0) {
                out.write(chunk, 0, off);
            }
        }
        moveReplacing(tmp, file);
    }

    private static WorldFile readWorld(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                new GZIPInputStream(Files.newInputStream(file)), 1 << 16))) {
            int magic = in.readInt();
            if (magic != WORLD_MAGIC) {
                throw new IOException("Invalid world dump magic in " + file + ": 0x" + Integer.toHexString(magic));
            }
            int version = in.readInt();
            if (version != FORMAT_VERSION) {
                throw new IOException("Unsupported world dump version " + version + " in " + file
                        + " (expected " + FORMAT_VERSION + ")");
            }
            long generation = in.readLong();
            int sizeX = in.readInt();
            int sizeY = in.readInt();
            long seed = in.readLong();
            int tileCount = in.readInt();
            long expected = (long) sizeX * sizeY;
            if (sizeX <= 0 || sizeY <= 0 || tileCount != expected) {
                throw new IOException("Invalid world dump dimensions in " + file + ": "
                        + sizeX + "x" + sizeY + ", tiles=" + tileCount);
            }
            short[] tiles = new short[tileCount];
            byte[] chunk = new byte[1 << 16];
            int idx = 0;
            while (idx < tileCount) {
                int take = Math.min(chunk.length, (tileCount - idx) * 2);
                in.readFully(chunk, 0, take);
                for (int k = 0; k < take; k += 2) {
                    tiles[idx++] = (short) (((chunk[k] & 0xFF) << 8) | (chunk[k + 1] & 0xFF));
                }
            }
            return new WorldFile(new Dump(sizeX, sizeY, seed, tiles, null), generation);
        }
    }

    private static void writeSolidMaskBin(Path file, long[] mask, long generation) throws IOException {
        Path tmp = Files.createTempFile(file.getParent(), file.getFileName() + ".", ".tmp");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                new GZIPOutputStream(Files.newOutputStream(tmp)), 1 << 14))) {
            out.writeInt(MASK_MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.writeLong(generation);
            out.writeInt(mask.length);
            for (long word : mask) {
                out.writeLong(word);
            }
        }
        moveReplacing(tmp, file);
    }

    private static long[] readSolidMaskBin(Path file, int expectedWords, int cellCount,
                                          long expectedGeneration) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("Solid mask dump not found: " + file);
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                new GZIPInputStream(Files.newInputStream(file)), 1 << 14))) {
            int magic = in.readInt();
            if (magic != MASK_MAGIC) {
                throw new IOException("Invalid solid mask magic in " + file);
            }
            int version = in.readInt();
            if (version != FORMAT_VERSION) {
                throw new IOException("Unsupported solid mask version " + version + " in " + file);
            }
            long generation = in.readLong();
            if (generation != expectedGeneration) {
                throw new IOException("World dump generation mismatch in " + file + ": "
                        + generation + " (expected " + expectedGeneration + ")");
            }
            int words = in.readInt();
            if (words != expectedWords) {
                throw new IOException("Solid mask length mismatch in " + file + ": " + words
                        + " (expected " + expectedWords + " for " + cellCount + " cells)");
            }
            long[] mask = new long[words];
            for (int i = 0; i < words; i++) {
                mask[i] = in.readLong();
            }
            // Хвостовые биты за пределами размера мира не должны быть выставлены.
            if (cellCount % Long.SIZE != 0) {
                long unusedMask = -1L << (cellCount % Long.SIZE);
                if ((mask[words - 1] & unusedMask) != 0) {
                    throw new IOException("Solid mask has bits outside world cell range in " + file);
                }
            }
            return mask;
        }
    }

    private static void writeSolidMaskPng(Path file, int w, int h, long[] mask) throws IOException {
        IndexColorModel colors = new IndexColorModel(1, 2,
                new byte[]{0, (byte) 255},
                new byte[]{0, (byte) 255},
                new byte[]{0, (byte) 255});
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_BINARY, colors);
        WritableRaster raster = image.getRaster();
        for (int py = 0; py < h; py++) {
            int wy = h - 1 - py;
            int row = wy * w;
            for (int x = 0; x < w; x++) {
                raster.setSample(x, py, 0, FixedBitset.isSet(mask, row + x) ? 1 : 0);
            }
        }
        Path tmp = Files.createTempFile(file.getParent(), file.getFileName() + ".", ".tmp");
        if (!ImageIO.write(image, "png", tmp.toFile())) {
            throw new IOException("No PNG writer available for " + tmp);
        }
        moveReplacing(tmp, file);
    }

    private static void moveReplacing(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
