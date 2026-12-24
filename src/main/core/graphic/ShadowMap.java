package core.graphic;

import core.GameState;
import core.Global;
import core.World.Weather.Sun;
import core.g2d.Lines;
import core.math.AABB;
import core.util.Debug;
import core.util.ScopeProfiler;

import java.util.Arrays;

import static core.Global.*;
import static core.WorldCoordinates.*;
import static core.math.MathUtil.lerp;
import static java.lang.Math.*;

public final class ShadowMap {

    private static final Color sunFade = new Color(0xFF0000);

    static byte[] light, tmp;
    static byte[] skyCol;
    static byte[] dyn;
    static int[] dynTouched;
    static int dynTouchedCount;
    static byte[] tileTrans, tileEmission; // исходные от блоков; числовые проценты [0,100]
    static byte[] trans, diffusion;        // предвычисленные значения
    static short[] lightHeightMap;
    static boolean heightsInitialized;

    static int rows = 0, cols = 0;
    static short minX, minY, maxX, maxY;

    static boolean dirty;

    static final float SQRT2 = (float) sqrt(2);

    // Коэффициенты затухания за одну клетку
    // Чем меньше - тем быстрее темнеет.
    static final float FALLOFF_AIR    = 0.91f; // свет почти не теряется в воздухе
    static final float FALLOFF_SOLID;          // в твёрдом блоке гаснет быстро

    static final float MIN_LIGHT = 10 / 255f;
    static final int MIN_LIGHT_Q = 10; // тот же порог в Q8 (byte 0..255)

    // Радиус влияния одного источника (в блоках)
    static int LIGHT_RADIUS;

    static final float SOLID_VISIBLE_DEPTH = 0.95f;
    static float VISIBLE_THRESHOLD = 0.42f;

    private static final int[] GRAY_RGBA = new int[256];

    static final int MARGIN = 42;
    private static final AABB viewport = new AABB();
    private static final long SKY_CHECK_INTERVAL_NS = 50_000_000L; // не чаще 20 Гц
    private static long lastSkyCheckNs;

    static {
        FALLOFF_SOLID = (float) pow(VISIBLE_THRESHOLD, 1.0 / SOLID_VISIBLE_DEPTH);
        LIGHT_RADIUS = (int) ceil(log(MIN_LIGHT) / log(FALLOFF_AIR));
        for (int i = 0; i < GRAY_RGBA.length; i++) {
            GRAY_RGBA[i] = Color.rgba8888(i, i, i, 255);
        }
    }

    static int pos2index(int x, int y) {
        int dx = x - minX;
        int dy = y - minY;
        if (Debug.debugLevel > 0)
            if (dx < 0 || dx >= cols || dy < 0 || dy >= rows)
                throw new IllegalArgumentException("Coordinates out of current ShadowMap bounds: " + cols + " x " + rows + " : " + x + ", " + y);
        return dx + cols * dy;
    }

    static boolean inBounds(int x, int y) {
        return x >= minX && x <= maxX && y >= minY && y <= maxY;
    }

    private static float checkAdjacentLight(int x, int y, float skyLight) {
        return inBounds(x, y) && seesSkyNotBlock(x, y)
                ? skyLight
                : 0;
    }

    private static float skyLight(int x) {
        return Sun.sunLightAt(x);
                // 1f - sunFade.rf();
    }

    private static float adjacentLight(int x, int y, float skyLight) {
        return max(checkAdjacentLight(x - 1, y, skyLight), checkAdjacentLight(x + 1, y, skyLight));
    }

    private static float applySkyLight(int x, int y, float skyLight) {
        return seesSky(x, y) ? skyLight : 0f;
    }

    private static boolean seesSkyNotBlock(int x, int y) {
        short t = Global.world.tiles[Global.world.pos2index(x, y)];
        if (tileTrans[t] < 100)
            return false;
        return y >= lightHeightMap[x];
    }

    private static boolean seesSky(int x, int y) {
        return y >= lightHeightMap[x];
    }

    public static void updateByCameraMove() {
        // Пересчёт отложен до updateIfDirty(): он сам сравнит viewport и пересчитает свет,
        // если камера/окно действительно сдвинули или изменили видимую область.
    }

    private static boolean updateViewport() {
        camera.boundsTo(viewport);
        viewport.floorToBlock();
        viewport.clampToWorldMargin(MARGIN);

        short newMinX = (short) viewport.minX;
        short newMinY = (short) viewport.minY;
        short newMaxX = (short) viewport.maxX;
        short newMaxY = (short) viewport.maxY;

        int newRows = newMaxY - newMinY + 1;
        int newCols = newMaxX - newMinX + 1;

        boolean sizeChanged = newRows != rows || newCols != cols;
        boolean moved = newMinX != minX || newMinY != minY || newMaxX != maxX || newMaxY != maxY;

        minX = newMinX;
        minY = newMinY;
        maxX = newMaxX;
        maxY = newMaxY;

        if (sizeChanged) {
            rows = newRows;
            cols = newCols;
            light = new byte[rows * cols];
            tmp   = new byte[rows * cols];
            dyn   = new byte[rows * cols];
            dynTouched = new int[rows * cols];
            dynTouchedCount = 0;
            skyCol = new byte[cols];
        }
        ensureDynamic();
        return sizeChanged || moved;
    }

    private static void ensureDynamic() {
        int need = rows * cols;
        if (dyn == null || dyn.length != need) {
            dyn = new byte[need];
            dynTouched = new int[need];
            dynTouchedCount = 0;
        }
        if (skyCol == null || skyCol.length != cols) {
            skyCol = new byte[cols];
        }
    }

    public static void setDirty(int x, int y, int tileCountX, int tileCountY) {
        if (gameState != GameState.PLAYING)
            return;

        int blockX1 = x + tileCountX - 1;
        int blockY1 = y + tileCountY - 1;

        {
            int x0 = max(0, x);
            int y0 = max(0, y);
            int x1 = min(world.sizeX - 1, blockX1);
            int y1 = min(world.sizeY - 1, blockY1);

            updateHeightsFromRange(x0, x1, y0, y1);
        }

        if (blockX1 < minX || x > maxX || blockY1 < minY || y > maxY) {
            return;
        }

        dirty = true;
    }

    private static void updateHeightsFromRange(int x0, int x1, int y0, int y1) {
        if (x0 > x1 || y0 > y1) {
            return;
        }
        long prof = ScopeProfiler.begin();
        try {
            if (!heightsInitialized) {
                updateHeights();
                return;
            }

            final var worl = world;
            final int sizeX = worl.sizeX;
            final var tiles = worl.tiles;

            for (int x = x0; x <= x1; x++) {
                int oldH = lightHeightMap[x];
                // Изменения ниже текущей вершины не могут её подвинуть.
                if (y1 < oldH) {
                    continue;
                }

                int newH = -1;
                int idx = x + sizeX * y1;
                // Сначала проверяем только затронутый диапазон — обычно это 1 клетка.
                for (int y = y1; y >= y0; y--, idx -= sizeX) {
                    if (tileTrans[tiles[idx]] < 100) {
                        newH = y;
                        break;
                    }
                }

                if (newH < 0) {
                    if (oldH < y0) {
                        // Старая вершина ниже изменённого диапазона и не тронута.
                        newH = oldH;
                    } else {
                        // Старая вершина была внутри изменённого диапазона и исчезла —
                        // ищем следующую непрозрачную клетку ниже.
                        int y = y0 - 1;
                        idx = x + sizeX * y;
                        for (; y >= 0; y--, idx -= sizeX) {
                            if (tileTrans[tiles[idx]] < 100) {
                                newH = y;
                                break;
                            }
                        }
                        if (newH < 0) {
                            newH = 0;
                        }
                    }
                }

                lightHeightMap[x] = (short) newH;
            }
        } finally {
            ScopeProfiler.end("cpu.shadow.heightsRange", prof);
        }
    }

    private static boolean isReady() {
        return light != null && cols > 0 && rows > 0
                && minX <= maxX && minY <= maxY
                && cols == maxX - minX + 1 && rows == maxY - minY + 1
                && light.length >= cols * rows;
    }

    public static Color getEntityColorTo(double x, double y, float width, float height, Color out) {
        if (!isReady()) {
            out.set(Color.WHITE);
            return out;
        }
        double cx = x + width / 2.0;

        int x0 = toBlock(cx);
        int y0 = toBlock(y);
        int x1 = x0 + 1;
        int y1 = y0 + 1;

        int cx0 = Math.clamp(x0, (int) minX, (int) maxX);
        int cx1 = Math.clamp(x1, (int) minX, (int) maxX);
        int cy0 = Math.clamp(y0, (int) minY, (int) maxY);
        int cy1 = Math.clamp(y1, (int) minY, (int) maxY);
        int ix0 = cx0 - minX;
        int ix1 = cx1 - minX;
        int row0 = (cy0 - minY) * cols;
        int row1 = (cy1 - minY) * cols;

        float tX = toOffset(cx);
        float tY = toOffset(y);

        float s00 = from_byte(light[row0 + ix0]); // Bottom-Left
        float s10 = from_byte(light[row0 + ix1]); // Bottom-Right
        float s01 = from_byte(light[row1 + ix0]); // Top-Left
        float s11 = from_byte(light[row1 + ix1]); // Top-Right

        float lightBottom = lerp(s00, s10, tX);
        float lightTop    = lerp(s01, s11, tX);
        float gray        = lerp(lightBottom, lightTop, tY);

        int r = Color.toInt(gray);
        out.set(r, r, r, 255);
        return out;
    }

    private static void recalcRegionProfiled(int rx0, int ry0, int rx1, int ry1) {
        long prof = ScopeProfiler.begin();
        try {
            recalcRegion(rx0, ry0, rx1, ry1);
        } finally {
            ScopeProfiler.end("cpu.shadow.recalc", prof);
        }
    }

    private static void recalcRegion(int rx0, int ry0, int rx1, int ry1) {
        var light = ShadowMap.light;

        long profDynamic = ScopeProfiler.begin();
        try {
            buildDynamic();
        } finally {
            ScopeProfiler.end("cpu.shadow.dynamic", profDynamic);
        }

        long profBase = ScopeProfiler.begin();
        try {
            final var worl = world;
            final var tiles = worl.tiles;
            final int worldWidth = worl.sizeX;
            final var heights = lightHeightMap;
            final var emissionTable = tileEmission;
            final var dynamic = ShadowMap.dyn;
            final var sky = ShadowMap.skyCol;

            // Небо зависит только от x — считаем один раз на колонку, а не на клетку.
            for (int x = rx0; x <= rx1; x++) {
                sky[x - minX] = to_byte(skyLight(x));
            }

            // Базовый проход: Q8 (0..255), без float.
            for (int y = ry0; y <= ry1; y++) {
                int wi = worldWidth * y + rx0;
                int i = cols * (y - minY) + (rx0 - minX);
                for (int x = rx0; x <= rx1; x++, wi++, i++) {
                    int tile = tiles[wi];
                    int emission = emissionTable[tile] & 0xFF;
                    int dynLight = dynamic[i] & 0xFF;
                    if (dynLight > emission) emission = dynLight;

                    if (y >= heights[x]) {
                        int skyLight = sky[x - minX] & 0xFF;
                        light[i] = (byte) Math.max(skyLight, emission);
                    } else {
                        light[i] = (byte) emission;
                    }
                }
            }
        } finally {
            ScopeProfiler.end("cpu.shadow.base", profBase);
        }

        long profPropagate = ScopeProfiler.begin();
        try {
            recalcPropagation(rx0, ry0, rx1, ry1);
        } finally {
            ScopeProfiler.end("cpu.shadow.propagate", profPropagate);
        }

        long profBlur = ScopeProfiler.begin();
        try {
            blurLightRegion(rx0, ry0, rx1, ry1);
        } finally {
            ScopeProfiler.end("cpu.shadow.blur", profBlur);
        }
    }

    private static void recalcPropagation(int rx0, int ry0, int rx1, int ry1) {
        var light = ShadowMap.light;
        final var worl = world;
        final var tiles = worl.tiles;
        final int worldWidth = worl.sizeX;
        final var transTable = trans;
        final var diffusionTable = diffusion;

        // слева-сверху -> вправо-вниз
        for (int y = ry0; y <= ry1; y++) {
            int wi = worldWidth * y + rx0;
            int i = cols * (y - minY) + (rx0 - minX);
            for (int x = rx0; x <= rx1; x++, wi++, i++) {
                int v = light[i] & 0xFF;
                int tile = tiles[wi];
                int f = transTable[tile] & 0xFF;
                boolean mx = x > minX;
                boolean my = y > minY;
                if (mx) {
                    int n = light[i - 1] & 0xFF;
                    if (n > MIN_LIGHT_Q) {
                        int c = (n * f) / 255;
                        if (c > v) v = c;
                    }
                }
                if (my) {
                    int n = light[i - cols] & 0xFF;
                    if (n > MIN_LIGHT_Q) {
                        int c = (n * f) / 255;
                        if (c > v) v = c;
                    }
                }
                if (mx & my) {
                    int n = light[i - cols - 1] & 0xFF;
                    if (n > MIN_LIGHT_Q) {
                        int c = (n * (diffusionTable[tile] & 0xFF)) / 255;
                        if (c > v) v = c;
                    }
                }
                light[i] = (byte) v;
            }
        }

        // справа-снизу -> влево-вверх
        for (int y = ry1; y >= ry0; y--) {
            int wi = worldWidth * y + rx1;
            int i = cols * (y - minY) + (rx1 - minX);
            for (int x = rx1; x >= rx0; x--, wi--, i--) {
                int v = light[i] & 0xFF;
                int tile = tiles[wi];
                int f = transTable[tile] & 0xFF;
                boolean mx = x < maxX;
                boolean my = y < maxY;
                if (mx) {
                    int n = light[i + 1] & 0xFF;
                    if (n > MIN_LIGHT_Q) {
                        int c = (n * f) / 255;
                        if (c > v) v = c;
                    }
                }
                if (my) {
                    int n = light[i + cols] & 0xFF;
                    if (n > MIN_LIGHT_Q) {
                        int c = (n * f) / 255;
                        if (c > v) v = c;
                    }
                }
                if (mx & my) {
                    int n = light[i + cols + 1] & 0xFF;
                    if (n > MIN_LIGHT_Q) {
                        int c = (n * (diffusionTable[tile] & 0xFF)) / 255;
                        if (c > v) v = c;
                    }
                }
                light[i] = (byte) v;
            }
        }

        // справа-сверху -> влево-вниз
        for (int y = ry0; y <= ry1; y++) {
            int wi = worldWidth * y + rx1;
            int i = cols * (y - minY) + (rx1 - minX);
            for (int x = rx1; x >= rx0; x--, wi--, i--) {
                int v = light[i] & 0xFF;
                int tile = tiles[wi];
                int f = transTable[tile] & 0xFF;
                boolean mx = x < maxX;
                boolean my = y > minY;
                if (mx) {
                    int n = light[i + 1] & 0xFF;
                    if (n > MIN_LIGHT_Q) {
                        int c = (n * f) / 255;
                        if (c > v) v = c;
                    }
                }
                if (my) {
                    int n = light[i - cols] & 0xFF;
                    if (n > MIN_LIGHT_Q) {
                        int c = (n * f) / 255;
                        if (c > v) v = c;
                    }
                }
                if (mx & my) {
                    int n = light[i - cols + 1] & 0xFF;
                    if (n > MIN_LIGHT_Q) {
                        int c = (n * (diffusionTable[tile] & 0xFF)) / 255;
                        if (c > v) v = c;
                    }
                }
                light[i] = (byte) v;
            }
        }

        // слева-снизу -> вправо-вверх
        for (int y = ry1; y >= ry0; y--) {
            int wi = worldWidth * y + rx0;
            int i = cols * (y - minY) + (rx0 - minX);
            for (int x = rx0; x <= rx1; x++, wi++, i++) {
                int v = light[i] & 0xFF;
                int tile = tiles[wi];
                int f = transTable[tile] & 0xFF;
                boolean mx = x > minX;
                boolean my = y < maxY;
                if (mx) {
                    int n = light[i - 1] & 0xFF;
                    if (n > MIN_LIGHT_Q) {
                        int c = (n * f) / 255;
                        if (c > v) v = c;
                    }
                }
                if (my) {
                    int n = light[i + cols] & 0xFF;
                    if (n > MIN_LIGHT_Q) {
                        int c = (n * f) / 255;
                        if (c > v) v = c;
                    }
                }
                if (mx & my) {
                    int n = light[i + cols - 1] & 0xFF;
                    if (n > MIN_LIGHT_Q) {
                        int c = (n * (diffusionTable[tile] & 0xFF)) / 255;
                        if (c > v) v = c;
                    }
                }
                light[i] = (byte) v;
            }
        }
    }

    private static void blurLightRegion(int rx0, int ry0, int rx1, int ry1) {
        var src = ShadowMap.light;
        var tmp = ShadowMap.tmp;

        for (int y = ry0; y <= ry1; y++) {
            int i = cols * (y - minY) + (rx0 - minX);
            for (int x = rx0; x <= rx1; x++, i++) {
                int sum = (src[i] & 0xFF) * 4;
                int w = 4;

                if (x > minX) {
                    sum += (src[i - 1] & 0xFF) * 2;
                    w += 2;
                }
                if (x < maxX) {
                    sum += (src[i + 1] & 0xFF) * 2;
                    w += 2;
                }

                tmp[i] = (byte) (sum / w);
            }
        }

        for (int y = ry0; y <= ry1; y++) {
            int i = cols * (y - minY) + (rx0 - minX);
            for (int x = rx0; x <= rx1; x++, i++) {
                int sum = (tmp[i] & 0xFF) * 4;
                int w = 4;

                if (y > minY) {
                    sum += (tmp[i - cols] & 0xFF) * 2;
                    w += 2;
                }
                if (y < maxY) {
                    sum += (tmp[i + cols] & 0xFF) * 2;
                    w += 2;
                }

                light[i] = (byte) (sum / w);
            }
        }
    }


    public static void init() {
        lightHeightMap = new short[world.sizeX];
        heightsInitialized = false;
        dirty = true;
        lastSkyCheckNs = 0L;

        var blkRegistry = Global.content.blocksRegistry;
        var blocks = blkRegistry.values();
        tileTrans     = new byte[blocks.length];
        tileEmission  = new byte[blocks.length];

        trans         = new byte[blocks.length];
        diffusion     = new byte[blocks.length];

        for (int tileId = 0; tileId < blocks.length; tileId++) {
            var block = blocks[tileId];
            float tran = normalize(block.lightTransmission);
            tileTrans[tileId]     = block.lightTransmission;
            tileEmission[tileId]  = to_byte(normalize(block.lightEmission));

            if (tileId == 0) {
                float range       = (float)pow(FALLOFF_AIR, SQRT2); // [0,1]
                trans[tileId]     = to_byte(FALLOFF_AIR);
                diffusion[tileId] = to_byte(normalize(block.lightDiffusion) * range);
            } else {
                float range       = (float)pow(tran, SQRT2); // [0,1]
                float shadowTrans = lerp(FALLOFF_SOLID, FALLOFF_AIR, tran);
                trans[tileId]     = to_byte(shadowTrans);
                diffusion[tileId] = to_byte(range * shadowTrans); // [0,1] * [0,1] = [0,1]
            }
        }
    }

    static int to_q(float val) {
        return (int) (unjava_clamp(val) * 0xff);
    }

    static byte  to_byte(float val)  { return (byte) to_q(val); }
    static float from_byte(byte val) { return (float)Byte.toUnsignedInt(val) / 0xff; }

    @SuppressWarnings("MathClampMigration")
    static float unjava_clamp(float v) {
        return Math.min(1, Math.max(v, 0));
    }

    static float normalize(int val) {
        return unjava_clamp(((float)val)/100f);
    }

    public interface DynamicLightProvider {
        void splat(Emitter out);
    }

    public interface Emitter {
        void add(double wx, double wy, float power);
    }

    private static DynamicLightProvider dynamicProvider;

    public static void setDynamicLightProvider(DynamicLightProvider provider) {
        dynamicProvider = provider;
    }

    public static void splatBeam(Emitter out, float x0, float y0, float x1, float y1, float intensity) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float len = (float) Math.hypot(dx, dy);
        if (len <= 0.01f) {
            return;
        }
        long prof = ScopeProfiler.begin();
        try {
            int steps = Math.max(1, (int) Math.ceil(len / 0.3f));
            for (int i = 0; i <= steps; i++) {
                float t = (float) i / steps;
                float power = intensity * Lines.linkLightProfile(t);
                if (power > 0f) {
                    out.add(x0 + dx * t, y0 + dy * t, power);
                }
            }
        } finally {
            ScopeProfiler.end("cpu.shadow.beam", prof);
        }
    }

    private static void buildDynamic() {
        if (rows <= 0 || cols <= 0) {
            return;
        }
        ensureDynamic();
        for (int k = 0; k < dynTouchedCount; k++) {
            dyn[dynTouched[k]] = 0;
        }
        dynTouchedCount = 0;

        DynamicLightProvider provider = dynamicProvider;
        if (provider == null) {
            return;
        }
        provider.splat(EMITTER);
    }

    private static final Emitter EMITTER = (wx, wy, power) -> {
        if (power <= 0f) {
            return;
        }
        int q = to_q(power);
        if (q <= 0) {
            return;
        }
        int bx = (int) floor(wx);
        int by = (int) floor(wy);
        if (!inBounds(bx, by)) {
            return;
        }
        int i = pos2index(bx, by);
        int cur = dyn[i] & 0xFF;
        if (cur >= q) {
            return;
        }
        if (cur == 0) {
            if (dynTouchedCount >= dynTouched.length) {
                return;
            }
            dynTouched[dynTouchedCount++] = i;
        }
        dyn[i] = (byte) q;
    };

    public static void setSunFade(int rgba8888) {
        if (rgba8888 != sunFade.rgba8888()) {
            dirty = true;
            sunFade.setRgba8888(rgba8888);
        }

    }

    public static void setDirty(boolean value) {
        dirty = value;
    }

    /**
     * Сырой байт света [0..255] без клампа MIN_LIGHT.
     * @return -1, если карта ещё не готова или координаты вне viewport
     */
    public static int rawLightByte(int x, int y) {
        if (light == null || x < minX || x > maxX || y < minY || y > maxY) {
            return -1;
        }
        return light[(x - minX) + cols * (y - minY)] & 0xFF;
    }

    /** Байт света для рендера: MIN_LIGHT_Q-кламп, вне карты — белый (255). */
    public static int lightByte(int x, int y) {
        int l = rawLightByte(x, y);
        return l < 0 ? 255 : Math.max(MIN_LIGHT_Q, l);
    }

    /** Готовый RGBA8888 из палитры серого с клампом MIN_LIGHT_Q. */
    public static int lightRgba(int x, int y) {
        int l = rawLightByte(x, y);
        return GRAY_RGBA[l < 0 ? 255 : Math.max(MIN_LIGHT_Q, l)];
    }

    /** RGBA8888 из палитры серого без клампа света. */
    public static int rawLightRgba(int x, int y) {
        int l = rawLightByte(x, y);
        return GRAY_RGBA[l < 0 ? 255 : l];
    }

    /** RGBA8888 для произвольного Q8-значения серого 0..255. */
    public static int grayRgba(int value) {
        return GRAY_RGBA[value & 0xFF];
    }

    public static Color getColorTo(int x, int y, Color out) {
        out.setRgba8888(lightRgba(x, y));
        return out;
    }

    public static Color rawColorTo(int x, int y, Color out) {
        out.setRgba8888(rawLightRgba(x, y));
        return out;
    }

    public static void updateHeights() {
        long prof = ScopeProfiler.begin();
        try {
            if (lightHeightMap == null || lightHeightMap.length != world.sizeX) {
                lightHeightMap = new short[world.sizeX];
            }
            Arrays.fill(lightHeightMap, (short)0); // для корректности, всё равно это почти бесплатно

            var worl = world;
            final int sizeX = worl.sizeX;
            final int sizeY = worl.sizeY;
            final var tiles = worl.tiles;
            final var heights = lightHeightMap;

            int idx = 0;
            for (int y = 0; y < sizeY; y++) {
                for (int x = 0; x < sizeX; x++, idx++) {
                    if (tileTrans[tiles[idx]] < 100) {
                        heights[x] = (short) y;
                    }
                }
            }
            heightsInitialized = true;
            dirty = true;
        } finally {
            ScopeProfiler.end("cpu.shadow.heightsFull", prof);
        }
    }

    private static boolean skyChanged() {
        if (skyCol == null || skyCol.length != cols) {
            return true;
        }
        long now = System.nanoTime();
        if (now - lastSkyCheckNs < SKY_CHECK_INTERVAL_NS) {
            return false;
        }
        lastSkyCheckNs = now;
        for (int x = minX; x <= maxX; x++) {
            if ((skyCol[x - minX] & 0xFF) != to_q(skyLight(x))) {
                return true;
            }
        }
        return false;
    }

    public static void updateIfDirty() {
        boolean viewportChanged = updateViewport();
        if (!dirty && !viewportChanged && !skyChanged()) {
            return;
        }
        dirty = false;

        recalcRegionProfiled(minX, minY, maxX, maxY);
        lastSkyCheckNs = System.nanoTime();
    }
}
