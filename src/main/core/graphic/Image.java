package core.graphic;

import core.math.MathUtil;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.NativeResource;

import java.awt.image.BufferedImage;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Objects;

import static org.lwjgl.opengl.GL46C.GL_RGBA;
import static org.lwjgl.opengl.GL46C.GL_UNSIGNED_INT_8_8_8_8_REV;

/// Пиксельный буфер в нативной памяти с API и семантикой `BufferedImage`
/// (`getWidth`/`getHeight`/`getType`, `getRGB`/`setRGB` в ARGB, конструктор),
/// но без AWT/`java.desktop` на горячем пути и сразу в укладке, которую ждёт `BitMap`/GL.
/// Графики (`createGraphics`) тут нет — AWT-рендер по-прежнему живёт в `BufferedImage`.
///
/// Пиксели в проекте адресуются как `rgba8888` (`Color.red = 0xff0000ff`):
/// `R` в старшем байте, `A` в младшем; для этого есть `getRGBA`/`setRGBA`.
/// `getRGB`/`setRGB` — как у `BufferedImage`: пиксель как ARGB (`0xAARRGGBB`),
/// для `RGB888` альфа при чтении всегда `0xFF`, при записи игнорируется (как `TYPE_INT_RGB`).
/// Внутренняя укладка `RGBA8888` та же, что у `BitMap` из `TextureLoader` —
/// `reverseBytes(rgba)` в `JAVA_INT`, поэтому конверсия в `BitMap` это чистый `memcpy`.
///
/// Координаты: `(0, 0)` — верхний левый угол, как у `BufferedImage`.
/// Конструктор ([`Image(int, int, Format)`], как `BufferedImage(w,h,type)`) зануляет пиксели;
/// содержимое после [`uninitialized`] не определено (как `nmemAlloc`, не `calloc`).
/// Не потокобезопасен; после [`free`] любые обращения к пикселям бросают `IllegalStateException`.
public final class Image implements NativeResource {

    public enum Format {
        RGBA8888(4),
        RGB888(3);

        private final int bytesPerPixel;

        Format(int bytesPerPixel) {
            this.bytesPerPixel = bytesPerPixel;
        }

        public int bytesPerPixel() {
            return bytesPerPixel;
        }
    }

    private final int width;
    private final int height;
    private final Format format;

    private MemorySegment data;
    private boolean closed;

    private Image(int width, int height, Format format, MemorySegment data) {
        this.width = width;
        this.height = height;
        this.format = format;
        this.data = data;
    }

    /// Как `new BufferedImage(width, height, type)`: пиксели занулены (прозрачный чёрный).
    /// Картинку нужно освобождать через [`free`]/`close()`.
    public Image(int width, int height, Format format) {
        this(width, height, Objects.requireNonNull(format, "format"), allocate(width, height, format, true));
    }

    /// Аллоцирует буфер без инициализации пикселей.
    public static Image uninitialized(int width, int height, Format format) {
        Objects.requireNonNull(format, "format");
        return new Image(width, height, format, allocate(width, height, format, false));
    }

    private static MemorySegment allocate(int width, int height, Format format, boolean zeroed) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Image dimensions must be positive: " + width + "x" + height);
        }
        long byteSize;
        try {
            byteSize = Math.multiplyExact(Math.multiplyExact((long) width, height), format.bytesPerPixel);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Image size overflow: " + width + "x" + height + " " + format, e);
        }
        long ptr = MemoryUtil.nmemAlignedAllocChecked(Integer.BYTES, byteSize);
        MemorySegment segment = MemorySegment.ofAddress(ptr).reinterpret(byteSize);
        if (zeroed) {
            segment.fill((byte) 0);
        }
        return segment;
    }

    /// Аллоцирует буфер и заливает его одним цветом.
    public static Image filled(int width, int height, Format format, int rgba8888) {
        var image = uninitialized(width, height, format);
        image.fill(rgba8888);
        return image;
    }

    /// Копирует любой `BufferedImage` (через нормализующий `getRGB`, поэтому тип исходника не важен).
    /// Альфа для `RGB888` теряется.
    public static Image fromBufferedImage(BufferedImage image, Format format) {
        Objects.requireNonNull(image, "image");
        Objects.requireNonNull(format, "format");
        int width = image.getWidth();
        int height = image.getHeight();
        int pixelCount;
        try {
            pixelCount = Math.multiplyExact(width, height);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Image size overflow: " + width + "x" + height, e);
        }
        // Сначала куча и getRGB — нативный буфер аллоцируем последним, чтобы не течь на ошибках выше.
        int[] argb = new int[pixelCount];
        image.getRGB(0, 0, width, height, argb, 0, width);
        var result = uninitialized(width, height, format);
        try {
            for (int i = 0; i < argb.length; i++) {
                result.rawSet(i, Color.argbToRgba8888(argb[i]));
            }
        } catch (RuntimeException e) {
            result.free();
            throw e;
        }
        return result;
    }

    public static Image fromBufferedImage(BufferedImage image) {
        return fromBufferedImage(image, Format.RGBA8888);
    }

    /// Копирует `BitMap` (инвариант проекта: 4 байта/пиксель, `reverseBytes(rgba)` в `JAVA_INT`).
    /// Сам `bitmap` остаётся у вызывающего (например, его закроет `Texture.load`).
    public static Image fromBitMap(BitMap bitmap, Format format) {
        Objects.requireNonNull(bitmap, "bitmap");
        Objects.requireNonNull(format, "format");
        int width = Short.toUnsignedInt(bitmap.width());
        int height = Short.toUnsignedInt(bitmap.height());
        long pixels = (long) width * height;
        MemorySegment src = bitmap.data();
        if (src == null || src.byteSize() < pixels * Integer.BYTES) {
            throw new IllegalArgumentException(
                    "BitMap data too small for " + width + "x" + height + ": " + (src == null ? null : src.byteSize()));
        }
        var result = uninitialized(width, height, format);
        try {
            for (long i = 0; i < pixels; i++) {
                result.rawSet(i, Integer.reverseBytes(src.getAtIndex(ValueLayout.JAVA_INT, i)));
            }
        } catch (RuntimeException e) {
            result.free();
            throw e;
        }
        return result;
    }

    public static Image fromBitMap(BitMap bitmap) {
        return fromBitMap(bitmap, Format.RGBA8888);
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    public Format format() {
        return format;
    }

    /// Как `BufferedImage.getWidth()`.
    public int getWidth() {
        return width;
    }

    /// Как `BufferedImage.getHeight()`.
    public int getHeight() {
        return height;
    }

    /// Как `BufferedImage.getType()`, но [`Format`] вместо int-констант `TYPE_*`.
    public Format getType() {
        return format;
    }

    /// Пиксель как `rgba8888`; для `RGB888` альфа всегда `0xFF`.
    public int getRGBA(int x, int y) {
        checkOpen();
        return rawGet(indexOf(x, y));
    }

    public void setRGBA(int x, int y, int rgba8888) {
        checkOpen();
        rawSet(indexOf(x, y), rgba8888);
    }

    public void setRGBA(int x, int y, int r, int g, int b, int a) {
        setRGBA(x, y, Color.rgba8888(r, g, b, a));
    }

    /// Как `BufferedImage.getRGB(x, y)`: пиксель как ARGB (`0xAARRGGBB`).
    /// Для `RGB888` альфа всегда `0xFF`, как у `TYPE_INT_RGB`.
    public int getRGB(int x, int y) {
        return Color.rgbaToArgb8888(getRGBA(x, y));
    }

    /// Как `BufferedImage.setRGB(x, y, rgb)`: значение — ARGB.
    /// Для `RGB888` альфа игнорируется, как у `TYPE_INT_RGB`.
    public void setRGB(int x, int y, int argb8888) {
        setRGBA(x, y, Color.argbToRgba8888(argb8888));
    }

    /// Как `BufferedImage.getRGB(x, y, w, h, rgb, offset, scansize)`:
    /// пиксели области пишутся в `rgb[offset + row*scansize + col]` в ARGB.
    public void getRGB(int x, int y, int w, int h, int[] rgb, int offset, int scansize) {
        checkOpen();
        validateBulk(x, y, w, h, rgb, offset, scansize);
        for (int row = 0; row < h; row++) {
            long srcRow = (long) (y + row) * width + x;
            int dst = offset + row * scansize;
            for (int col = 0; col < w; col++) {
                rgb[dst + col] = Color.rgbaToArgb8888(rawGet(srcRow + col));
            }
        }
    }

    /// Как `BufferedImage.setRGB(x, y, w, h, rgb, offset, scansize)`:
    /// пиксели области читаются из `rgb[offset + row*scansize + col]` в ARGB.
    public void setRGB(int x, int y, int w, int h, int[] rgb, int offset, int scansize) {
        checkOpen();
        validateBulk(x, y, w, h, rgb, offset, scansize);
        for (int row = 0; row < h; row++) {
            long dstRow = (long) (y + row) * width + x;
            int src = offset + row * scansize;
            for (int col = 0; col < w; col++) {
                rawSet(dstRow + col, Color.argbToRgba8888(rgb[src + col]));
            }
        }
    }

    private void validateBulk(int x, int y, int w, int h, int[] rgb, int offset, int scansize) {
        Objects.requireNonNull(rgb, "rgb");
        if (x < 0 || y < 0 || w < 0 || h < 0
                || (long) x + w > width || (long) y + h > height) {
            throw new IndexOutOfBoundsException(
                    "Region (" + x + ", " + y + ", " + w + "x" + h + ") outside " + width + "x" + height);
        }
        if (offset < 0 || scansize < 0) {
            throw new IndexOutOfBoundsException("offset/scansize must be >= 0: " + offset + "/" + scansize);
        }
        if (w > 0 && h > 0) {
            long required = (long) offset + (long) (h - 1) * scansize + w;
            if (required > rgb.length) {
                throw new IndexOutOfBoundsException(
                        "rgb array too small for region: need " + required + ", have " + rgb.length);
            }
        }
    }

    public void fill(int rgba8888) {
        checkOpen();
        long pixels = (long) width * height;
        for (long i = 0; i < pixels; i++) {
            rawSet(i, rgba8888);
        }
    }

    /// Перезаписывающая копия пикселей `src` в `(dx, dy)` с обрезкой по границам обоих картинок.
    /// Это не альфа-композитинг `Graphics.drawImage`: полупрозрачные пиксели копируются как есть.
    public void blit(Image src, int dx, int dy) {
        Objects.requireNonNull(src, "src");
        blit(src, dx, dy, 0, 0, src.width, src.height);
    }

    public void blit(Image src, int dx, int dy, int sx, int sy, int w, int h) {
        Objects.requireNonNull(src, "src");
        checkOpen();
        src.checkOpen();
        if (src == this) {
            throw new IllegalArgumentException("Cannot blit an image onto itself");
        }
        if (sx < 0 || sy < 0 || w <= 0 || h <= 0 || (long) sx + w > src.width || (long) sy + h > src.height) {
            throw new IndexOutOfBoundsException(
                    "Source rect (" + sx + ", " + sy + ", " + w + "x" + h + ") outside " + src.width + "x" + src.height);
        }
        // Пересечение dest-rect с границами этой картинки; sx/sy сдвигаем симметрично.
        // Вся арифметика в long: dx/dy/w/h могут быть у краёв int-диапазона.
        long srcX = sx, srcY = sy, copyW = w, copyH = h, dstX = dx, dstY = dy;
        if (dstX < 0) { srcX -= dstX; copyW += dstX; dstX = 0; }
        if (dstY < 0) { srcY -= dstY; copyH += dstY; dstY = 0; }
        if (dstX + copyW > width) copyW = width - dstX;
        if (dstY + copyH > height) copyH = height - dstY;
        if (copyW <= 0 || copyH <= 0) return;

        for (long y = 0; y < copyH; y++) {
            long srcRow = (srcY + y) * src.width + srcX;
            long dstRow = (dstY + y) * width + dstX;
            for (long x = 0; x < copyW; x++) {
                rawSet(dstRow + x, src.rawGet(srcRow + x));
            }
        }
    }

    /// Копия в `BitMap` для `Texture.load`: всегда `RGBA` + `GL_UNSIGNED_INT_8_8_8_8_REV`,
    /// как в `TextureLoader.decodeArgbPixels` (для `RGB888` альфа разворачивается в `0xFF`).
    /// Владение новым сегментом переходит в `BitMap`; эта картинка остаётся пригодна к использованию.
    public BitMap toBitMap() {
        checkOpen();
        short w = MathUtil.toShortExact(width);
        short h = MathUtil.toShortExact(height);
        long pixels = (long) width * height;
        long byteSize = pixels * Integer.BYTES;
        long ptr = MemoryUtil.nmemAlignedAllocChecked(Integer.BYTES, byteSize);
        MemorySegment segment = MemorySegment.ofAddress(ptr).reinterpret(byteSize);
        try {
            if (format == Format.RGBA8888) {
                MemorySegment.copy(data, 0, segment, 0, byteSize);
            } else {
                for (long i = 0; i < pixels; i++) {
                    segment.setAtIndex(ValueLayout.JAVA_INT, i, Integer.reverseBytes(rawGet(i)));
                }
            }
        } catch (RuntimeException e) {
            MemoryUtil.nmemFree(ptr);
            throw e;
        }
        return new BitMap(w, h, segment, GL_RGBA, GL_UNSIGNED_INT_8_8_8_8_REV);
    }

    /// Сырой сегмент для пакетных кодеков в этом пакете (`PNG`): укладка — как у `BitMap`
    /// (`reverseBytes(rgba)` в `JAVA_INT` для `RGBA8888`, байты `R,G,B` для `RGB888`).
    /// Жив, пока картинка не закрыта; сам сегмент освобождать нельзя.
    MemorySegment rawData() {
        checkOpen();
        return data;
    }

    @Override
    public void free() {
        if (closed) {
            return;
        }
        closed = true;
        MemorySegment segment = data;
        data = null;
        if (segment != null) {
            MemoryUtil.nmemFree(segment.address());
        }
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("Image already closed");
        }
    }

    private long indexOf(int x, int y) {
        if (x < 0 || x >= width || y < 0 || y >= height) {
            throw new IndexOutOfBoundsException("(" + x + ", " + y + ") outside " + width + "x" + height);
        }
        return (long) y * width + x;
    }

    private int rawGet(long pixelIndex) {
        return switch (format) {
            case RGBA8888 -> Integer.reverseBytes(data.getAtIndex(ValueLayout.JAVA_INT, pixelIndex));
            case RGB888 -> {
                long off = pixelIndex * 3;
                int r = data.get(ValueLayout.JAVA_BYTE, off) & 0xFF;
                int g = data.get(ValueLayout.JAVA_BYTE, off + 1) & 0xFF;
                int b = data.get(ValueLayout.JAVA_BYTE, off + 2) & 0xFF;
                yield (r << 24) | (g << 16) | (b << 8) | 0xFF;
            }
        };
    }

    private void rawSet(long pixelIndex, int rgba8888) {
        switch (format) {
            case RGBA8888 -> data.setAtIndex(ValueLayout.JAVA_INT, pixelIndex, Integer.reverseBytes(rgba8888));
            case RGB888 -> {
                long off = pixelIndex * 3;
                data.set(ValueLayout.JAVA_BYTE, off, (byte) (rgba8888 >>> 24));
                data.set(ValueLayout.JAVA_BYTE, off + 1, (byte) (rgba8888 >>> 16));
                data.set(ValueLayout.JAVA_BYTE, off + 2, (byte) (rgba8888 >>> 8));
            }
        }
    }
}
