package core.graphic;

import core.g2d.Atlas;

import java.awt.image.BufferedImage;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

//todo можно и покрасивее
//TODO чисто текстуры и регионы игрового контента
public final class TexturePalette {
    private TexturePalette() {}
    private static final HashMap<String, Integer> COLORS = new HashMap<>();
    private static final HashMap<String, TextureEdges> EDGES = new HashMap<>();

    public static final int DEFAULT_COLOR = Color.white;

    public record EdgePoint(byte relX, byte relY, int color) {
        public float relXNorm() {
            return Byte.toUnsignedInt(relX) / 255f;
        }

        public float relYNorm() {
            return Byte.toUnsignedInt(relY) / 255f;
        }
    }

    public static final class TextureEdges {
        private static final EdgePoint[] EMPTY = new EdgePoint[0];

        public final EdgePoint[] left;
        public final EdgePoint[] right;
        public final EdgePoint[] down;
        public final EdgePoint[] up;
        public final float widthBlocks;
        public final float heightBlocks;

        public TextureEdges(EdgePoint[] left, EdgePoint[] right, EdgePoint[] down, EdgePoint[] up,
                            float widthBlocks, float heightBlocks) {
            this.left = (left != null && left.length > 0) ? left : EMPTY;
            this.right = (right != null && right.length > 0) ? right : EMPTY;
            this.down = (down != null && down.length > 0) ? down : EMPTY;
            this.up = (up != null && up.length > 0) ? up : EMPTY;
            this.widthBlocks = widthBlocks;
            this.heightBlocks = heightBlocks;
        }

        public EdgePoint randomLeft(ThreadLocalRandom rnd) {
            return left.length == 0 ? null : left[rnd.nextInt(left.length)];
        }

        public EdgePoint randomRight(ThreadLocalRandom rnd) {
            return right.length == 0 ? null : right[rnd.nextInt(right.length)];
        }

        public EdgePoint randomDown(ThreadLocalRandom rnd) {
            return down.length == 0 ? null : down[rnd.nextInt(down.length)];
        }

        public EdgePoint randomUp(ThreadLocalRandom rnd) {
            return up.length == 0 ? null : up[rnd.nextInt(up.length)];
        }
    }

    public static int get(Atlas.Region region) {
        return COLORS.getOrDefault(region.name(), DEFAULT_COLOR);
    }

    public static void put(String key, int rgba8888) {
        COLORS.put(key, rgba8888);
    }

    public static TextureEdges edges(Atlas.Region region) {
        return region != null ? EDGES.get(region.name()) : null;
    }

    public static void putEdges(String key, TextureEdges edgeData) {
        EDGES.put(key, edgeData);
    }

    public static void sampleAtlas(Map<String, Atlas.Region> regions, BufferedImage sheet) {
        if (sheet == null) return;
        regions.forEach((name, region) -> {
            put(name, boundaryColor(sheet,
                    region.x(), region.y(), region.width(), region.height()));
            putEdges(name, computeEdges(sheet,
                    region.x(), region.y(), region.width(), region.height()));
        });
    }

    public static void sampleImage(String key, BitMap pixels) {
        put(key, boundaryColor(pixels));
        putEdges(key, computeEdges(pixels));
    }

    public static TextureEdges computeEdges(BufferedImage img, int ox, int oy, int width, int height) {
        return computeEdges(width, height, (x, y, outRgba) -> {
            int argb = img.getRGB(ox + x, oy + y);
            if (!opaque(argb)) {
                return false;
            }
            outRgba[0] = Color.argbToRgba8888(argb);
            return true;
        });
    }

    public static TextureEdges computeEdges(BitMap pixels) {
        int width = Short.toUnsignedInt(pixels.width());
        int height = Short.toUnsignedInt(pixels.height());
        MemorySegment data = pixels.data();
        return computeEdges(width, height, (x, y, outRgba) -> {
            int rgba = rgbaAt(data, x, y, width);
            if (!opaqueRgba(rgba)) {
                return false;
            }
            outRgba[0] = rgba;
            return true;
        });
    }

    private interface PixelRgba {
        boolean get(int x, int y, int[] outRgba);
    }

    private static TextureEdges computeEdges(int width, int height, PixelRgba reader) {
        float invWidth = 1.0f / (float) width;
        float invHeight = 1.0f / (float) height;
        float invBlockSize = 1.0f / (float) GuiDrawing.blockSize;
        int[] outRgba = new int[1];

        ArrayList<EdgePoint> leftList = new ArrayList<>(height);
        for (int py = 0; py < height; py++) {
            for (int px = 0; px < width; px++) {
                if (reader.get(px, py, outRgba)) {
                    leftList.add(edgePoint(px * invWidth, (height - 1 - py + 0.5f) * invHeight, outRgba[0]));
                    break;
                }
            }
        }

        ArrayList<EdgePoint> rightList = new ArrayList<>(height);
        for (int py = 0; py < height; py++) {
            for (int px = width - 1; px >= 0; px--) {
                if (reader.get(px, py, outRgba)) {
                    rightList.add(edgePoint((px + 1.0f) * invWidth, (height - 1 - py + 0.5f) * invHeight, outRgba[0]));
                    break;
                }
            }
        }

        ArrayList<EdgePoint> downList = new ArrayList<>(width);
        for (int px = 0; px < width; px++) {
            for (int py = height - 1; py >= 0; py--) {
                if (reader.get(px, py, outRgba)) {
                    downList.add(edgePoint((px + 0.5f) * invWidth, (height - 1 - py) * invHeight, outRgba[0]));
                    break;
                }
            }
        }

        ArrayList<EdgePoint> upList = new ArrayList<>(width);
        for (int px = 0; px < width; px++) {
            for (int py = 0; py < height; py++) {
                if (reader.get(px, py, outRgba)) {
                    upList.add(edgePoint((px + 0.5f) * invWidth, (height - py) * invHeight, outRgba[0]));
                    break;
                }
            }
        }

        return new TextureEdges(
                leftList.toArray(new EdgePoint[0]),
                rightList.toArray(new EdgePoint[0]),
                downList.toArray(new EdgePoint[0]),
                upList.toArray(new EdgePoint[0]),
                width * invBlockSize,
                height * invBlockSize
        );
    }

    private static EdgePoint edgePoint(float relX, float relY, int color) {
        return new EdgePoint(to_byte(relX), to_byte(relY), color);
    }

    private static byte to_byte(float val) {
        return (byte) Math.round(Math.clamp(val, 0f, 1f) * 255f);
    }

    private static int boundaryColor(BufferedImage img, int ox, int oy, int width, int height) {
        for (int x = 0; x < width; x++) {
            int color = img.getRGB(ox + x, oy);
            if (opaque(color)) return Color.argbToRgba8888(color);
            if (height > 1) {
                color = img.getRGB(ox + x, oy + height - 1);
                if (opaque(color)) return Color.argbToRgba8888(color);
            }
        }
        for (int y = 1; y < height - 1; y++) {
            int color = img.getRGB(ox, oy + y);
            if (opaque(color)) return Color.argbToRgba8888(color);
            if (width > 1) {
                color = img.getRGB(ox + width - 1, oy + y);
                if (opaque(color)) return Color.argbToRgba8888(color);
            }
        }
        return DEFAULT_COLOR;
    }

    private static int boundaryColor(BitMap pixels) {
        int width = Short.toUnsignedInt(pixels.width());
        int height = Short.toUnsignedInt(pixels.height());
        MemorySegment data = pixels.data();
        for (int x = 0; x < width; x++) {
            int color = rgbaAt(data, x, 0, width);
            if (opaqueRgba(color)) return color;
            if (height > 1) {
                color = rgbaAt(data, x, height - 1, width);
                if (opaqueRgba(color)) return color;
            }
        }
        for (int y = 1; y < height - 1; y++) {
            int color = rgbaAt(data, 0, y, width);
            if (opaqueRgba(color)) return color;
            if (width > 1) {
                color = rgbaAt(data, width - 1, y, width);
                if (opaqueRgba(color)) return color;
            }
        }
        return DEFAULT_COLOR;
    }

    private static int rgbaAt(MemorySegment data, int x, int y, int width) {
        return Integer.reverseBytes(data.getAtIndex(ValueLayout.JAVA_INT, (long) y * width + x));
    }

    private static boolean opaque(int argb8888) {
        return ((argb8888 >>> 24) & 0xFF) >= 25;
    }

    private static boolean opaqueRgba(int rgba8888) {
        return (rgba8888 & 0xFF) >= 25;
    }
}
