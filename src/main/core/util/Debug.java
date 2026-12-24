package core.util;

import core.GameState;
import core.PlayGameScene;
import core.Time;
import core.UIScene;
import core.World.TemperatureMap;
import core.World.Weather.Sun;
import core.content.ItemStack;
import core.content.blocks.Block;
import core.content.blocks.data.TileData;
import core.content.entity.LivingEntity;
import core.content.items.Item;
import core.g2d.Fill;
import core.g2d.Font;
import core.g2d.GpuTimer;
import core.g2d.Render;
import core.g2d.StackfulRender;
import core.graphic.Color;
import core.graphic.ShadowMap;
import core.graphic.WorldDrawing;
import core.math.TmpShapes;
import core.math.Vector2d;
import core.ui.Styles;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.jetbrains.annotations.Nullable;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import static core.Application.log;
import static core.Global.*;
import static core.WorldCoordinates.*;
import static core.content.ItemStack.itemStack;
import static core.graphic.Color.*;
import static core.graphic.GuiDrawing.drawTextUncached;
import static org.lwjgl.glfw.GLFW.*;

public class Debug {
    public static final DecimalFormat FLOATS = new DecimalFormat("#.####", new DecimalFormatSymbols(Locale.ROOT));

    public static final int debugLevel = Config.getInt("Debug");

    // Директория ./tmp для созданных картинок и прочего
    public static final String TEMP_DIR = "tmp";

    // Включается по нажатию F3 английской
    public static boolean debugMesh = false;
    public static boolean frameHistogram = false;
    public static boolean physBorders = false;

    public static final boolean hardBoundsCheck = false;


    @SuppressWarnings("unchecked")
    public static <T extends Throwable> void rethrow(Throwable t) throws T {
        throw (T) t;
    }

    // region GameState.MENU
    public static void initMenu() {
        if (once2) {
            return;
        }
        once2 = true;
        Debug.initDebugValuesMenu();
    }

    // endregion
    // region GameState.PLAYING
    public static void initPlaying() {
        // TODO: Дефолтные предметы в отдельном json
        giveItems();
        initDebugValuesGame();
    }

    // endregion


    public static void initDebugValuesMenu() {
        if (debugLevel < 1) {
            return;
        }
        setDebugValue(() -> "UpdateFPS: " + app.fps());
        setDebugValue(() -> "RenderFPS: " + renderThread.fps());
        setDebugValue(() -> "Frame P99: update " + FLOATS.format(app.frameP99Ms())
                + " ms, render " + FLOATS.format(renderThread.frameP99Ms()) + " ms");

        if (debugLevel < 2) {
            return;
        }

        setDebugValue(() -> "DeltaTime: " + Time.delta);
    }

    static String formatWorldPos(Vector2d pos) {
        int x = toBlock(pos.x);
        int y = toBlock(pos.y);
        float offsetX = (float) (pos.x - x);
        float offsetY = (float) (pos.y - y);
        return FLOATS.format((double)x + offsetX) + " / " + FLOATS.format((double)y + offsetY);
    }

    static boolean once, once2;

    public static void initDebugValuesGame() {
        if (debugLevel < 2 || once) {
            return;
        }
        once = true;

        setDebugValue(GameState.PLAYING, () -> {
            var worldPos = TmpShapes.v1d.set(player.lastX(), player.lastY());
            return "Last XY: " + formatWorldPos(worldPos);
        });
        setDebugValue(GameState.PLAYING, () -> {
            var worldPos = player.posTo(TmpShapes.v1d);
            return "XY: " + formatWorldPos(worldPos);
        });
        setDebugValue(GameState.PLAYING, () -> "XY to blocks: " + player.blockX() + ", " + player.blockY());
        setDebugValue(GameState.PLAYING, () -> "Camera: " + formatWorldPos(camera.position));
        setDebugValue(GameState.PLAYING, () -> "Velocity: " + player.velocity());
        setDebugValue(GameState.PLAYING, () ->
                "HP: " + FLOATS.format(player.hp()) +
                "/" + FLOATS.format(player.maxHp()) + " (" + FLOATS.format(player.hpFract()) + ")");
        setDebugValue(GameState.PLAYING, () -> {
            var mouseBlockPos = input.mouseBlockPos();
            var mouseBlock = world.getBlock(mouseBlockPos);
            String blockId = mouseBlock != null ? mouseBlock.key + " (BID: " + mouseBlock.id + ")" : "<void>";
            return "Mouse: " + mouseBlockPos + " ID: " + blockId + " HP: " + world.getHp(mouseBlockPos) +
                   " Shadow: " + ShadowMap.getColorTo(mouseBlockPos.x, mouseBlockPos.y, TmpShapes.c1) +
                    " Temp: " + TemperatureMap.getTempCell(mouseBlockPos.x, Math.max(0, mouseBlockPos.y));
        });
        setDebugValue(GameState.PLAYING, () -> "TempMap TPS: " + TemperatureMap.tickRate);

        setDebugValue(GameState.PLAYING, () -> "PlayerTemp: " + player.getCurrentTemp() +
                ", around: " + TemperatureMap.getTempCell(player.blockX(), player.blockY(), player.heatRadius()));

        setDebugValue(GameState.PLAYING, () -> {
            return "sun time: " + Sun.getTimeAtWorldX(player.x());
        });
    }


    public static void drawDebugBorders() {
        if (!physBorders || debugLevel < 2) {
            return;
        }

        StackfulRender.z(Render.LAYER_DEBUG);

        entityPool.forEachType(LivingEntity.class, ent -> {
            var pos = ent.posTo(TmpShapes.v1d);
            var rel = camera.relativize(pos);
            Fill.rectangleBorder(rel.x, rel.y, ent.width(), ent.height(), INV_BLOCK_SIZE, white);
            WorldDrawing.drawGameText(rel.x, rel.y, "HasFloor: " + ent.hasFloor(), black);
        });
    }

    public static void giveItems() {
        String[] ids = {"stone", "dirt", "sand", "grass", "copper", "iron", "aluminum", "trunk", "foliage", "smallStone", "stick", "stoneGear", "copperIngot", "glass", "salt", "stoneDust", "copperWire", "glassLens", "aluminumPipe", "simpleElectricMotor", "blockDeleter", "aluminum", "chest", "stick", "redHammer", "grass", "workbenchSmall", "workbenchMedium", "smallStone", "stoneOven", "simpleHeatInsulator"};
        for (String id : ids) {
            player.addItem(new ItemStack(content.itemById(id), ThreadLocalRandom.current().nextInt(1, 100)));
        }
    }

    interface PixelOperator {
        int apply(int x, int y);
    }

    private static void saveTempData(String name, @Nullable BatchScope scope, PixelOperator pixelAct) {
        Executor ex = scope;
        if (ex == null)
            ex = Thread.ofPlatform()::start;

        log.debug("Saving {}.png", name);
        ex.execute(() -> {
            BufferedImage image = new BufferedImage(world.sizeX, world.sizeY, BufferedImage.TYPE_INT_RGB);
            Path path = ((assets != null) ? assets.workingDir() : Path.of(System.getProperty("user.dir")).toAbsolutePath()).resolve(TEMP_DIR).resolve(name + ".png");
            try {
                Files.createDirectories(path.getParent());
            } catch (IOException e) {
                log.error("Failed to create dir: {}", path, e);
                return;
            }
            for (int y = 0; y < world.sizeY; y++) {
                for (int x = 0; x < world.sizeX; x++) {
                    int ry = (world.sizeY - 1) - y;
                    image.setRGB(x, ry, pixelAct.apply(x, y));
                }
            }
            try {
                ImageIO.write(image, "png", path.toFile());
                log.debug("Saving done {}.png", name);
            } catch (IOException e) {
                log.error("", e);
            }
        });
    }

    public static void saveWorldImage() {
        if (debugLevel < 2) {
            return;
        }
        log.debug("Saving world image..");
        Thread.ofPlatform().start(() -> {
            // у виртуальных нет имени)
            // FIXME(Skat): забавный факт. на большом мире сохранение изображение настолько долгое, что если выйти из мира, то он упадёт)
            Thread.currentThread().setName("WorldImageSaver");
            BufferedImage image = new BufferedImage(world.sizeX, world.sizeY, BufferedImage.TYPE_INT_RGB);
            Path path = ((assets != null) ? assets.workingDir() : Path.of(System.getProperty("user.dir")).toAbsolutePath()).resolve(TEMP_DIR).resolve("worldImage.png");
            try {
                Files.createDirectories(path.getParent());
            } catch (IOException e) {
                log.error("Failed to create dir: {}", path, e);
                return;
            }

            for (int y = 0; y < world.sizeY; y++) {
                for (int x = 0; x < world.sizeX; x++) {
                    int block = world.getBlockId(x, y);
                    if (block != 0) {
                        image.setRGB(x, (world.sizeY - 1) - y, 0xFFFFFF);
                    } else {
                        image.setRGB(x, (world.sizeY - 1) - y, 0x000000);
                    }
                }
            }
            try {
                ImageIO.write(image, "png", path.toFile());
                log.debug("Saving world image done");
            } catch (IOException e) {
                log.error("", e);
            }
        });
    }

    public static void saveTemp(String name, BatchScope scope) {
        float[] localTemps = TemperatureMap.getTemps().clone();
        //final int shift = TemperatureMap.chunkShift;
        int shift = 1;
        final int mask = (1 << shift) - 1;

        saveTempData(name, scope, (x, y) -> {
            int cx = x >> shift;
            int cy = y >> shift;
            float t = localTemps[TemperatureMap.pos2index(x, y)];
            int r = t >= 0f ? (int) Math.min(255f, Math.max(0f, t * 2.96020408f)) : 0;
            int b = t < 0f ? (int) Math.min(255f, Math.max(0f, -t * 2.96396746f)) : 0;
            int g = 0;

            int block = world.getBlockId(x, y);
            if (block != 0) {
                int blockBrightness = 25;
                r = Math.min(255, r + blockBrightness);
                g = Math.min(255, g + blockBrightness);
                b = Math.min(255, b + blockBrightness);
            }

            int localX = x & mask;
            int localY = y & mask;


            return (255 << 24) | (r << 16) | (g << 8) | b;
        });
    }

//    public static void savePressures(String name, BatchScope scope) {
//        float[] localDensity = TemperatureMap.getDensity().clone();
//
//        saveTempData(name, scope, (x, y) -> {
//            float p = localDensity[TemperatureMap.pos2index(x, y)];
//            float norm = p / 2.0f;
//
//            int r = (int) Math.clamp(norm * 255f, 0, 255);
//            int b = (int) Math.clamp(-norm * 255f, 0, 255);
//
//            return (255 << 24) | (r << 16) | b;
//        });
//    }

    public static void debugHotKeys() {
        if (debugLevel < 2) {
            return;
        }

        if (input.justPressed(GLFW_KEY_F1)) {
            app.setFramerate(60);
        }
        if (input.justPressed(GLFW_KEY_F2)) {
            app.setFramerate(1000);
        }
        debugUIHotkeys();
    }

    public static void menuHotKeys() {
        if (debugLevel < 2) {
            return;
        }
        debugUIHotkeys();
    }

    static void debugUIHotkeys() {
        if (input.justPressed(GLFW_KEY_F9)) {
            UIScene.toggleDebug();
        }
        if (input.justPressed(GLFW_KEY_F10)) {
            uiScene.debug();
        }
        if (hotkeyPressed(GLFW_KEY_F3, GLFW_KEY_M)) {
            debugMesh = !debugMesh;
        }
        if (hotkeyPressed(GLFW_KEY_F3, GLFW_KEY_F)) {
            frameHistogram = !frameHistogram;
        }
        // Строгий порядок F3 -> D: D это ещё и клавиша движения, при ходьбе дамп
        // не должен переключаться от нажатия F3 с зажатой D.
        if (input.pressed(GLFW_KEY_F3) && input.justPressed(GLFW_KEY_D)) {
            boolean wasEnabled = ScopeProfiler.isEnabled();
            ScopeProfiler.toggle();
            if (ScopeProfiler.isEnabled()) {
                GpuTimer.resetDropped();
            } else if (wasEnabled) {
                saveProfilerDump();
            }
        }
        if (ScopeProfiler.isEnabled() && hotkeyPressed(GLFW_KEY_F3, GLFW_KEY_R)) {
            ScopeProfiler.reset();
            GpuTimer.resetDropped();
        }
    }

    // TODO нужны комбинации клавиш на уровне InputHandler
    static boolean hotkeyPressed(int first, int second) {
        return input.pressed(first) && input.justPressed(second) ||
               input.justPressed(first) && input.pressed(second);
    }

    public static void drawPlayerBorders() {
        if (debugLevel < 2) {
            return;
        }

        StackfulRender.z(Render.LAYER_DEBUG);
        Fill.lineWidth(toWorld(1));

        if (!player.isDead()) {
            var hitbox = TmpShapes.aabb1;
            player.hitboxTo(hitbox);

            //todo
            if (true) { // Блоки интегрированной модели
                short minX = hitbox.blockMinX();
                short minY = hitbox.blockMinY();
                short maxX = hitbox.blockMaxX();
                short maxY = hitbox.blockMaxY();

                for (short y = minY; y <= maxY; y++) {
                    for (short x = minX; x <= maxX; x++) {
                        Fill.rectangleBorder(x, y, 1, 1, white);
                    }
                }
            }
            { // Блоки которые считаются за пол. Черная обводка

                short minX = hitbox.blockMinX();
                short maxX = hitbox.blockMaxX();
                short footY = toBlock(hitbox.minY - FLOOR_EPS);

                for (short x = minX; x <= maxX; x++) {
                    var block = world.getBlock(x, footY);
                    if (block == null) continue;
                    if (block.type == Block.Type.SOLID) {
                        Fill.rectangleBorder(x, footY, block.tileCountX, block.tileCountY, black);
                    }
                }
            }
        }

        { // Мультиблоки: Корень красный, дочерние синие
            var hitbox = TmpShapes.aabb1;
            camera.boundsTo(hitbox);
            hitbox.clampToWorld();

            short minX = hitbox.blockMinX();
            short minY = hitbox.blockMinY();
            short maxX = hitbox.blockMaxX();
            short maxY = hitbox.blockMaxY();

            for (short y = minY; y <= maxY; y++) {
                for (short x = minX; x <= maxX; x++) {
                    var obj = world.getBlock(x, y);
                    if (obj == null || obj == Block.AIR) {
                        continue;
                    }

                    var data = world.getData(x, y);
                    if (data instanceof TileData.MultiblockPart) {
                        Fill.rectangleBorder(x, y, 1, 1, blue);
                    } else if (world.getRootBlockPosTo(x, y, TmpShapes.p1) && TmpShapes.p1.equals(x, y)) {
                        Fill.rectangleBorder(x, y, 1, 1, red);
                    }
                }
            }
        }

        Fill.resetLineWidth();
    }

    static final ObjectArrayList<Supplier<String>> debugValues = new ObjectArrayList<>();

    ///фактически можно вызывать откуда угодно, но рекомендуется ставить в DebugTools.initDebugValuesGame() или DebugTools.initDebugValuesMenu()
    public static void setDebugValue(Supplier<String> format) {
        if (Debug.debugLevel <= 0) {
            return;
        }
        debugValues.add(format);
    }

    public static void setDebugValue(GameState state, Supplier<String> format) {
        if (Debug.debugLevel <= 0) {
            return;
        }

        debugValues.add(() -> {
            if (state == gameState)
                return format.get();
            return null;
        });
    }

    static final int debugTextBackColor = Color.rgba8888(0, 0, 0, 255 / 2);
    private static final DateTimeFormatter PROFILE_DUMP_DATE_FORMAT = DateTimeFormatter.ofPattern("dd_MM_yyyy");

    static Path profilerDumpPath(Path workingDir, LocalDate date) {
        return workingDir.resolve(TEMP_DIR).resolve("dumps")
                .resolve("profile_" + date.format(PROFILE_DUMP_DATE_FORMAT) + ".txt");
    }

    static void saveProfilerDump() {
        Path workingDir = (assets != null)
                ? assets.workingDir()
                : Path.of(System.getProperty("user.dir")).toAbsolutePath();
        Path path = profilerDumpPath(workingDir, LocalDate.now());
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, ScopeProfiler.formatDump(GpuTimer.droppedSamples()), StandardCharsets.UTF_8);
            log.info("Saved profiler dump to {}", path);
        } catch (IOException e) {
            log.error("Failed to save profiler dump to {}", path, e);
        }
    }

    public static void drawTextValues() {
        if (Debug.debugLevel <= 0) {
            return;
        }
        StackfulRender.z(Render.LAYER_DEBUG);
        StackfulRender.blending(Render.BLENDING_PREMUL);
        var font = Styles.DEBUG_TEXT.font;
        int color = Styles.DEBUG_TEXT.color.rgba8888();

        float bx = 0;
        float by = input.viewportHeight() - font.lineHeight();
        var list = debugValues;
        float maxValueWidth = 0;
        {
            float y = by;
            for (var debugValue : list) {
                String value = debugValue.get();
                if (value == null) continue;
                float textWidth = textWidth(font, value);
                maxValueWidth = Math.max(maxValueWidth, textWidth);
                Fill.rect(bx, y, textWidth, font.lineHeight(), debugTextBackColor);
                y -= font.lineHeight();
            }
        }
        for (var debugValue : list) {
            String value = debugValue.get();
            if (value == null) continue;
            drawTextUncached(font, bx, by, value, color);
            by -= font.lineHeight();
        }

        if (debugLevel >= 2 && ScopeProfiler.isEnabled()) {
            drawProfilerDump(by, maxValueWidth);
        }

        if (debugLevel > 2 && frameHistogram) {
            float width = 200;
            float height = 100;
            renderFrameTimeGraph(input.viewportWidth() - width, input.viewportHeight() - height, width, height);
        }
        StackfulRender.blending(Render.BLENDING_NORMAL);
    }

    /// Дамп ScopeProfiler столбиками: NAME | MIN | AVG | MAX | CALLS (ns).
    /// Записи сгруппированы по имени прохода (cpu.* и gpu.* идут подряд), группы
    /// отсортированы по max: сверху самые тяжёлые. Рисуется отдельной панелью справа;
    /// если она пересекается по X со строками debug-значений, начинается под ними
    /// ({@code valuesBottom}).
    static void drawProfilerDump(float valuesBottom, float valuesWidth) {
        var rows = ScopeProfiler.groupedSnapshot();
        var font = Styles.DEBUG_TEXT.font;
        int color = Styles.DEBUG_TEXT.color.rgba8888();
        float line = font.lineHeight();
        float pad = Math.max(12f, textWidth(font, "   "));

        String[] header = {"NAME", "MIN(ns)", "AVG(ns)", "MAX(ns)", "CALLS"};
        float[] widths = new float[header.length];
        for (int i = 0; i < header.length; i++) {
            widths[i] = textWidth(font, header[i]);
        }
        for (var row : rows) {
            widths[0] = Math.max(widths[0], textWidth(font, row.name()));
            widths[1] = Math.max(widths[1], textWidth(font, Long.toString(row.minNs())));
            widths[2] = Math.max(widths[2], textWidth(font, Long.toString(row.avgNs())));
            widths[3] = Math.max(widths[3], textWidth(font, Long.toString(row.maxNs())));
            widths[4] = Math.max(widths[4], textWidth(font, Long.toString(row.calls())));
        }
        float[] xs = new float[header.length];
        xs[0] = 0;
        for (int i = 1; i < xs.length; i++) {
            xs[i] = xs[i - 1] + widths[i - 1] + pad;
        }
        float totalWidth = xs[xs.length - 1] + widths[widths.length - 1];

        float maxPanelWidth = input.viewportWidth() - 16f;
        if (totalWidth > maxPanelWidth) {
            // Сжимаем колонку имени, чтобы числовые столбцы не уехали за экран.
            widths[0] = Math.max(textWidth(font, "NAME"), widths[0] - (totalWidth - maxPanelWidth));
            for (int i = 1; i < xs.length; i++) {
                xs[i] = xs[i - 1] + widths[i - 1] + pad;
            }
            totalWidth = xs[xs.length - 1] + widths[widths.length - 1];
        }

        float x0 = Math.max(0f, input.viewportWidth() - totalWidth - 8f);
        float y = input.viewportHeight() - line;
        if (debugLevel > 2 && frameHistogram) {
            // Не перекрываем график кадров (200x100 в правом верхнем углу).
            y -= 100f + line;
        }
        if (x0 <= valuesWidth + 4f) {
            // Панель пересекается по X со строками debug-значений: уходим под них.
            y = Math.min(y, valuesBottom);
        }
        if (y < 0) {
            return;
        }
        drawProfilerRow(font, color, x0, y, line, totalWidth, header, xs, widths);
        y -= line;

        long dropped = GpuTimer.droppedSamples();
        if (dropped > 0 && y >= 0) {
            // Счётчик дропов держим у шапки: он не должен уезжать в обрезку.
            Fill.rect(x0, y, totalWidth, line, debugTextBackColor);
            drawTextUncached(font, x0, y, "dropped GPU queries: " + dropped, color);
            y -= line;
        }

        if (y < 0) {
            return;
        }
        // Строка на y занимает [y, y + line], поэтому y сам ещё помещается.
        int capacity = (int) (y / line) + 1;
        int visible;
        if (rows.size() <= capacity) {
            visible = rows.size();
        } else {
            // Reserve the last fitting line for the "... N more" indicator and cut on a
            // group boundary: a cpu.*/gpu.* pair is never split by truncation.
            int maxRows = capacity - 1;
            visible = 0;
            while (visible < maxRows && visible < rows.size()) {
                String key = ScopeProfiler.groupKey(rows.get(visible).name());
                int end = visible;
                while (end < rows.size() && ScopeProfiler.groupKey(rows.get(end).name()).equals(key)) {
                    end++;
                }
                if (end > maxRows) {
                    break;
                }
                visible = end;
            }
        }
        for (int i = 0; i < visible; i++) {
            var row = rows.get(i);
            drawProfilerRow(font, color, x0, y, line, totalWidth,
                    new String[]{fitText(font, row.name(), widths[0]), Long.toString(row.minNs()),
                            Long.toString(row.avgNs()), Long.toString(row.maxNs()),
                            Long.toString(row.calls())},
                    xs, widths);
            y -= line;
        }
        int hidden = rows.size() - visible;
        if (hidden > 0) {
            drawProfilerRow(font, color, x0, y, line, totalWidth,
                    new String[]{"... " + hidden + " more", "", "", "", ""}, xs, widths);
        }
    }

    /// Обрезает строку с "..." так, чтобы она влезла в maxWidth (шрифт пропорциональный).
    static String fitText(Font font, String text, float maxWidth) {
        if (textWidth(font, text) <= maxWidth) {
            return text;
        }
        String ellipsis = "...";
        float ellipsisWidth = textWidth(font, ellipsis);
        int end = text.length();
        while (end > 0 && textWidth(font, text.substring(0, end)) + ellipsisWidth > maxWidth) {
            end--;
        }
        return text.substring(0, end) + ellipsis;
    }

    private static void drawProfilerRow(Font font, int color, float x0, float y, float line,
                                        float totalWidth, String[] cells, float[] xs, float[] widths) {
        Fill.rect(x0, y, totalWidth, line, debugTextBackColor);
        for (int i = 0; i < cells.length; i++) {
            float x = x0 + xs[i];
            if (i > 0) {
                // Числовые столбцы прижимаем вправо, имя метода оставляем слева.
                x += widths[i] - textWidth(font, cells[i]);
            }
            drawTextUncached(font, x, y, cells[i], color);
        }
    }

    static float textWidth(Font font, String text) {
        float w = 0;
        for (int i = 0, n = text.length(); i < n; i++) {
            char c = text.charAt(i);
            w += font.getGlyph(c).width();
        }
        return w;
    }

    static final int background2 = Color.rgba8888(0, 0, 0, 255 / 3);

    public static void renderFrameTimeGraph(float x, float y, float width, float height) {
        final float barPadding = 0.5f;

        Fill.rect(x, y, width, height, background2);

        var profiler = app.profiler;
        int samples = profiler.maxSamples();

        float barWidth = width / samples;
        float visualBarWidth = Math.max(0.5f, barWidth - barPadding);

        // Не хочу сейчас разбираться, пусть vsync=60 fps
        int targetFrametime = app.framerate() > 0 ? app.framerate() : 60;
        float targetMs = 1000f / targetFrametime;
        float maxVisibleMs = targetMs * 2f;

        for (int i = 0; i < samples; i++) {
            // Инвертируем индекс:
            // - i = 0:           нарисует самый старый кадр
            // - i = samples - 1: нарисует самый последний добавленный кадр (head - 1)
            float currentMs = profiler.getSample(i);

            float barX = x + i * barWidth;
            float barHeight = Math.min(currentMs / maxVisibleMs, 1f) * height;
            int color = currentMs > targetMs + 1.0f ? red : white;

            Fill.rect(barX, y, visualBarWidth, barHeight, color);
        }

        // Зеленая линия обозначает целевой фреймрейт
        Fill.lineWidth(1f);
        float targetY = y + (targetMs / maxVisibleMs) * height;
        Fill.line(x, targetY, x + width, targetY, green);
        Fill.resetLineWidth();
    }
}
