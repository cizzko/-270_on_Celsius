package core.World;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;

import core.GameState;
import core.Global;
import core.assets.AssetsManager;
import core.content.blocks.Block;
import core.g2d.Atlas;
import core.util.BatchScope;

import static core.Global.content;
import static core.Global.world;

/// Отдельный headless-дебаггер для TemperatureMap.
///
/// Умеет без OpenGL/GLFW:
///  * поднять контент и фейковый атлас (нужен только для размеров текстур при загрузке блоков);
///  * построить синтетический мир и инициализировать TemperatureMap в CPU-режиме;
///  * прогнать N тиков, каждый `every`-й тик отправить кадр в ffmpeg (mp4) и сохранить
///    несколько PNG-снимков для проверки глазами;
///  * быть общим фикстур-хелпером для JUnit-тестов TemperatureMap.
///
/// Запуск:
///   ./gradlew runTemperatureDebug
/// или напрямую java с classpath main.
public final class TemperatureMapDebug {
    private static final Object INIT_LOCK = new Object();
    private static boolean headlessInitialized;

    public static final int DEFAULT_SIZE = 1000;
    public static final int DEFAULT_TICKS = 2000;
    public static final int DEFAULT_EVERY = 3;
    public static final int DEFAULT_FPS = 30;
    public static final Path DEFAULT_OUTPUT = Path.of("tmp", "temperature_world_1000x1000.mp4");
    public static final Path DEFAULT_SNAPSHOT_DIR = Path.of("tmp", "temperature_debug_frames");
    public static final int DEFAULT_EXPLOSION_TICKS = 180;
    public static final Path DEFAULT_EXPLOSION_OUTPUT = Path.of("tmp", "explosion_1000x1000.mp4");
    public static final Path DEFAULT_EXPLOSION_SNAPSHOT_DIR = Path.of("tmp", "explosion_debug_frames");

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

    /// Пересчитывает surfaces[x] = y клетки воздуха сразу над самым верхним твёрдым блоком.
    public static void computeSurfaces(World w) {
        w.recomputeSurfaces();
    }

    /// Инициализирует TemperatureMap под текущий Global.world в CPU-режиме.
    /// Все клетки получают свойства блоков, все чанки помечаются активными.
    public static void initHeadlessTemperatureMap() {
        World w = Global.world;
        if (w == null) {
            throw new IllegalStateException("Global.world is null");
        }
        TemperatureMap.MAX_FRAME_BUDGET_NANOS = Long.MAX_VALUE;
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

        int chunksX = (w.sizeX + (1 << TemperatureMap.chunkShift) - 1) >> TemperatureMap.chunkShift;
        int chunksY = (w.sizeY + (1 << TemperatureMap.chunkShift) - 1) >> TemperatureMap.chunkShift;
        for (int cy = 0; cy < chunksY; cy++) {
            for (int cx = 0; cx < chunksX; cx++) {
                TemperatureMap.markChunkActive(cx, cy);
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

    public record VisualizeOptions(int sizeX, int sizeY, int ticks, int every, int fps,
                                   Path output, Path snapshotDir, boolean explosion) {
        public static VisualizeOptions defaults() {
            return new VisualizeOptions(DEFAULT_SIZE, DEFAULT_SIZE, DEFAULT_TICKS, DEFAULT_EVERY,
                    DEFAULT_FPS, DEFAULT_OUTPUT, DEFAULT_SNAPSHOT_DIR, false);
        }

        public static VisualizeOptions explosionDefaults() {
            return new VisualizeOptions(DEFAULT_SIZE, DEFAULT_SIZE, DEFAULT_EXPLOSION_TICKS, 1,
                    DEFAULT_FPS, DEFAULT_EXPLOSION_OUTPUT, DEFAULT_EXPLOSION_SNAPSHOT_DIR, true);
        }
    }

    public static void runVisualization(VisualizeOptions opt) throws IOException, InterruptedException {
        initHeadless();
        if (opt.every <= 0) {
            throw new IllegalArgumentException("every must be > 0");
        }
        Path out = opt.output.toAbsolutePath();
        Path snapDir = opt.snapshotDir.toAbsolutePath();
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        Files.createDirectories(snapDir);

        World world = createHeadlessWorld(opt.sizeX, opt.sizeY, 0xC0FFEEL);
        buildDebugTerrain(world);
        initHeadlessTemperatureMap();
        if (opt.explosion) {
            // Спокойный нейтральный фон, чтобы визуализировался именно взрыв, а не общая циркуляция.
            clearFieldsToZero();
            seedExplosion(world);
        } else {
            seedInitialTemperatures(world);
        }

        System.out.printf("TemperatureMapDebug: scenario=%s world=%dx%d ticks=%d every=%d frames~%d%n",
                opt.explosion ? "explosion" : "thermal",
                opt.sizeX, opt.sizeY, opt.ticks, opt.every, opt.ticks / opt.every + 1);

        ProcessBuilder ffmpegPb = new ProcessBuilder(
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-f", "rawvideo", "-pix_fmt", "rgb24",
                "-s", opt.sizeX + "x" + opt.sizeY,
                "-r", String.valueOf(opt.fps),
                "-i", "-",
                "-an", "-c:v", "libx264", "-preset", "medium", "-crf", "18",
                "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                out.toString());
        ffmpegPb.redirectError(ProcessBuilder.Redirect.INHERIT);
        Process ffmpeg = ffmpegPb.start();
        int frameCount = 0;
        long startNs = System.nanoTime();
        long lastLogNs = startNs;
        int expectedFrames = opt.ticks / opt.every + 1;
        int snapshotEvery = Math.max(1, expectedFrames / 8);

        int[] rgb = new int[opt.sizeX * opt.sizeY];
        byte[] raw = new byte[opt.sizeX * opt.sizeY * 3];

        try (OutputStream pipe = new BufferedOutputStream(ffmpeg.getOutputStream(), 1 << 20);
             BatchScope scope = new BatchScope(world.genPool)) {
            for (int tick = 0; tick <= opt.ticks; tick++) {
                if (tick % opt.every == 0) {
                    if (opt.explosion) {
                        renderExplosionFrameBytes(world, TemperatureMap.getTemps(), TemperatureMap.getDensity(),
                                TemperatureMap.getVx(), TemperatureMap.getVy(), rgb, raw, opt.sizeX, opt.sizeY);
                    } else {
                        renderFrameBytes(world, TemperatureMap.getTemps(), rgb, raw, opt.sizeX, opt.sizeY);
                    }
                    pipe.write(raw);
                    frameCount++;

                    boolean lastFrame = tick + opt.every > opt.ticks;
                    if (frameCount == 1 || lastFrame || frameCount % snapshotEvery == 0) {
                        saveSnapshot(snapDir, tick, opt.sizeX, opt.sizeY, raw);
                    }
                }
                if (tick == opt.ticks) {
                    break;
                }
                TemperatureMap.update(scope);
                scope.awaitAll();

                long now = System.nanoTime();
                if (now - lastLogNs >= 2_000_000_000L || tick + 1 == opt.ticks) {
                    lastLogNs = now;
                    double elapsed = (now - startNs) / 1e9;
                    double tps = (tick + 1) / Math.max(elapsed, 1e-9);
                    System.out.printf("  tick %d/%d (%.1fs, %.1f tick/s, frames=%d)%n",
                            tick + 1, opt.ticks, elapsed, tps, frameCount);
                }
            }
        } finally {
            try {
                ffmpeg.getOutputStream().close();
            } catch (IOException ignored) {
            }
        }

        if (!ffmpeg.waitFor(60, TimeUnit.SECONDS)) {
            ffmpeg.destroyForcibly();
            throw new IOException("ffmpeg did not finish in time");
        }
        if (ffmpeg.exitValue() != 0) {
            throw new IOException("ffmpeg exited with code " + ffmpeg.exitValue());
        }

        double elapsed = (System.nanoTime() - startNs) / 1e9;
        System.out.printf("TemperatureMapDebug: done: %d frames, %.1fs, video=%s, snapshots=%s%n",
                frameCount, elapsed, out, snapDir);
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
    }

    private static void seedExplosion(World w) {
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
        float radius = Math.max(8f, w.sizeX * 0.018f);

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
                density[idx] += (float) (3000.0 * core);
                temps[idx] = Math.max(temps[idx], (float) (20.0 + 1200.0 * core * fall));
            }
        }
        TemperatureMap.markAreaActive(ex, ey, rInt + 2);
        System.out.printf("TemperatureMapDebug: explosion seeded at (%d,%d), radius=%.1f%n", ex, ey, radius);
    }

    private static void renderFrameBytes(World w, float[] temps, int[] rgb, byte[] raw,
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
        rgbToRaw(rgb, raw);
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
    private static void renderExplosionFrameBytes(World w, float[] temps, float[] density,
                                                  float[] vx, float[] vy,
                                                  int[] rgb, byte[] raw,
                                                  int sizeX, int sizeY) {
        short[] tiles = w.tiles;
        final double logPressureMax = Math.log1p(3000.0);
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
        rgbToRaw(rgb, raw);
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
        String scenario = "thermal";
        int sizeArg = -1;
        int ticksArg = -1;
        int everyArg = -1;
        int fpsArg = -1;
        Path outputArg = null;
        Path snapshotsArg = null;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            String val = i + 1 < args.length ? args[i + 1] : null;
            switch (a) {
                case "--scenario" -> scenario = args[++i];
                case "--size" -> sizeArg = Integer.parseInt(args[++i]);
                case "--ticks" -> ticksArg = Integer.parseInt(args[++i]);
                case "--every" -> everyArg = Integer.parseInt(args[++i]);
                case "--fps" -> fpsArg = Integer.parseInt(args[++i]);
                case "--output" -> outputArg = Path.of(args[++i]);
                case "--snapshots" -> snapshotsArg = Path.of(args[++i]);
                default -> throw new IllegalArgumentException("Unknown argument: " + a + (val != null ? " " + val : ""));
            }
        }

        boolean explosion;
        switch (scenario) {
            case "thermal" -> explosion = false;
            case "explosion" -> explosion = true;
            default -> throw new IllegalArgumentException("Unknown scenario: " + scenario + " (expected thermal|explosion)");
        }

        int sizeX = sizeArg > 0 ? sizeArg : DEFAULT_SIZE;
        int ticks = ticksArg > 0 ? ticksArg : explosion ? DEFAULT_EXPLOSION_TICKS : DEFAULT_TICKS;
        int every = everyArg > 0 ? everyArg : explosion ? 1 : DEFAULT_EVERY;
        int fps = fpsArg > 0 ? fpsArg : DEFAULT_FPS;
        Path output = outputArg != null ? outputArg : explosion ? DEFAULT_EXPLOSION_OUTPUT : DEFAULT_OUTPUT;
        Path snapshots = snapshotsArg != null ? snapshotsArg
                : explosion ? DEFAULT_EXPLOSION_SNAPSHOT_DIR : DEFAULT_SNAPSHOT_DIR;

        runVisualization(new VisualizeOptions(sizeX, sizeX, ticks, every, fps, output, snapshots, explosion));
    }
}
