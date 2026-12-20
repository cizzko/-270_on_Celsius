package core.graphic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.*;

final class PngTests {
    @TempDir
    Path tempDir;

    @Test
    void readsRealAssetsExactlyLikeImageIO() throws IOException {
        // Наш декодер обязан совпадать с ImageIO пиксель-в-пиксель на ассетах игры.
        for (String rel : new String[]{
                "src/assets/World/Other/cursorDefault.png",
                "src/assets/World/textureNotFound.png",
                "src/assets/UI/comeOutOtter.png",
        }) {
            Path path = Path.of(rel);
            BufferedImage expected = ImageIO.read(path.toFile());
            assertNotNull(expected, rel);
            try (var actual = PNG.readPNG(path)) {
                assertEquals(expected.getWidth(), actual.width(), rel);
                assertEquals(expected.getHeight(), actual.height(), rel);
                for (int y = 0; y < expected.getHeight(); y++) {
                    for (int x = 0; x < expected.getWidth(); x++) {
                        assertEquals(Color.argbToRgba8888(expected.getRGB(x, y)), actual.getRGBA(x, y),
                                rel + " @ " + x + "," + y);
                    }
                }
            }
        }
    }

    @Test
    void readsImageIoEncodedImagesOfVariousTypes() throws IOException {
        // TYPE_BYTE_GRAY сюда нельзя: его ColorSpace линейный, getRGB гамма-разворачивает
        // значение, а в PNG лежит сырой байт. Серый покрыт рукописными тестами ниже.
        int[] types = {
                BufferedImage.TYPE_INT_ARGB,
                BufferedImage.TYPE_INT_RGB,
                BufferedImage.TYPE_3BYTE_BGR,
                BufferedImage.TYPE_4BYTE_ABGR,
        };
        Random rnd = new Random(42);
        for (int type : types) {
            var src = new BufferedImage(13, 7, type);
            for (int y = 0; y < src.getHeight(); y++) {
                for (int x = 0; x < src.getWidth(); x++) {
                    src.setRGB(x, y, rnd.nextInt());
                }
            }
            Path path = tempDir.resolve("type" + type + ".png");
            assertTrue(ImageIO.write(src, "png", path.toFile()));
            try (var actual = PNG.readPNG(path)) {
                for (int y = 0; y < src.getHeight(); y++) {
                    for (int x = 0; x < src.getWidth(); x++) {
                        assertEquals(Color.argbToRgba8888(src.getRGB(x, y)), actual.getRGBA(x, y),
                                "type " + type + " @ " + x + "," + y);
                    }
                }
            }
        }
    }

    @Test
    void jdkInflaterFallbackAgreesWithNativePath() throws IOException {
        // Без нативного handle тест сравнивал бы JDK сам с собой — скипаемся честно.
        org.junit.jupiter.api.Assumptions.assumeTrue(PNG.UNCOMPRESS != null, "native zlib unavailable");
        System.out.println("native zlib library: " + PNG.ZLIB_LIBRARY);
        Path path = Path.of("src/assets/World/textureNotFound.png");
        try (var nativePath = PNG.readPNG(path)) {
            boolean previous = PNG.useNativeZlib;
            PNG.useNativeZlib = false;
            try (var fallback = PNG.readPNG(path)) {
                for (int y = 0; y < fallback.height(); y++) {
                    for (int x = 0; x < fallback.width(); x++) {
                        assertEquals(nativePath.getRGBA(x, y), fallback.getRGBA(x, y));
                    }
                }
            } finally {
                PNG.useNativeZlib = previous;
            }
        }
    }

    @Test
    void allFiveFilters() throws IOException {
        // 3x5 RGBA8, в каждой строке свой фильтр; соседние пиксели специально разные,
        // чтобы Sub/Average/Paeth нельзя было "случайно" угадать.
        int w = 3, h = 5;
        int[][] pixels = new int[h][w];
        Random rnd = new Random(7);
        byte[][] origRows = new byte[h][w * 4];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                pixels[y][x] = rnd.nextInt();
                for (int c = 0; c < 4; c++) {
                    origRows[y][x * 4 + c] = (byte) (pixels[y][x] >>> (24 - 8 * c));
                }
            }
        }
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        for (int y = 0; y < h; y++) {
            int filter = y; // 0..4 по строкам
            raw.write(filter);
            for (int i = 0; i < origRows[y].length; i++) {
                int left = i >= 4 ? origRows[y][i - 4] & 0xFF : 0;
                int up = y > 0 ? origRows[y - 1][i] & 0xFF : 0;
                int upLeft = y > 0 && i >= 4 ? origRows[y - 1][i - 4] & 0xFF : 0;
                int pred = switch (filter) {
                    case 0 -> 0;
                    case 1 -> left;
                    case 2 -> up;
                    case 3 -> (left + up) >>> 1;
                    default -> paeth(left, up, upLeft);
                };
                raw.write((origRows[y][i] - pred) & 0xFF);
            }
        }
        Path path = writePng("filters.png", w, h, 8, 6, 0, raw.toByteArray(), null, null);
        try (var img = PNG.readPNG(path)) {
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    assertEquals(pixels[y][x], img.getRGBA(x, y), x + "," + y);
                }
            }
        }
    }

    @Test
    void sixteenBitRgbWithTransparency() throws IOException {
        // 2x1 RGB16: второй пиксель полностью совпадает с tRNS-ключом.
        byte[] row = {
                0x12, 0x34, 0x56, 0x78, (byte) 0x9A, (byte) 0xBC,
                0x01, 0x00, 0x02, 0x00, 0x03, 0x00,
        };
        byte[] trns = {1, 0, 2, 0, 3, 0};
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        raw.write(0);
        raw.write(row);
        Path path = writePng("rgb16.png", 2, 1, 16, 2, 0, raw.toByteArray(), null, trns);
        try (var img = PNG.readPNG(path)) {
            assertEquals(0x12569aff, img.getRGBA(0, 0)); // старшие байты сэмплов
            assertEquals(0x01020300, img.getRGBA(1, 0));
        }
    }

    @Test
    void oneBitGrayscaleUnpacksMsbFirst() throws IOException {
        // 9 пикселей: 10110010 1....... (паддинг в конце байта игнорируется)
        byte[] raw = {0, (byte) 0b10110010, (byte) 0b10000000};
        Path path = writePng("gray1.png", 9, 1, 1, 0, 0, raw, null, null);
        int[] expectedBits = {1, 0, 1, 1, 0, 0, 1, 0, 1};
        try (var img = PNG.readPNG(path)) {
            for (int x = 0; x < 9; x++) {
                int g = expectedBits[x] == 1 ? 0xFF : 0x00;
                assertEquals(g << 24 | g << 16 | g << 8 | 0xFF, img.getRGBA(x, 0), "x=" + x);
            }
        }
    }

    @Test
    void fourBitPaletteWithAlphaTrns() throws IOException {
        // Индексы 0,1,2,3 упакованы в 2 байта; палитра из 4 цветов, tRNS только для 0 и 2.
        byte[] palette = {
                (byte) 0xFF, 0, 0,
                0, (byte) 0xFF, 0,
                0, 0, (byte) 0xFF,
                0x11, 0x22, 0x33,
        };
        byte[] trns = {0x40, (byte) 0xFF, (byte) 0x80};
        byte[] raw = {0, 0x01, 0x23};
        Path path = writePng("pal4.png", 4, 1, 4, 3, 0, raw, palette, trns);
        try (var img = PNG.readPNG(path)) {
            assertEquals(0xff000040, img.getRGBA(0, 0));
            assertEquals(0x00ff00ff, img.getRGBA(1, 0));
            assertEquals(0x0000ff80, img.getRGBA(2, 0));
            assertEquals(0x112233ff, img.getRGBA(3, 0));
        }
    }

    @Test
    void grayAlpha8() throws IOException {
        byte[] raw = {0, 0x10, (byte) 0xFF, 0x20, 0x40};
        Path path = writePng("ga8.png", 2, 1, 8, 4, 0, raw, null, null);
        try (var img = PNG.readPNG(path)) {
            assertEquals(0x101010ff, img.getRGBA(0, 0));
            assertEquals(0x20202040, img.getRGBA(1, 0));
        }
    }

    @Test
    void interlacedPngIsRejected() throws IOException {
        // interlace=1 — намеренная ошибка по требованию: Adam7 не поддерживаем.
        // Содержимое IDAT не важно, отказ происходит уже на IHDR.
        byte[] raw = {0, 0x10, 0x20, 0x30, (byte) 0xFF};
        Path path = writePng("interlaced.png", 1, 1, 8, 6, 1, raw, null, null);
        IOException e = assertThrows(IOException.class, () -> PNG.readPNG(path));
        assertTrue(e.getMessage().contains("Interlaced"), e.getMessage());
    }

    @Test
    void rejectsBadSignatureCrcAndTruncation() throws IOException {
        Path badSig = tempDir.resolve("bad.png");
        Files.write(badSig, new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9});
        assertThrows(IOException.class, () -> PNG.readPNG(badSig));

        // Валидный PNG, но CRC у IDAT подпорчен: собираем вручную и трогаем CRC-байты последнего чанка перед IEND.
        byte[] raw = {0, 0x10, 0x20, 0x30, (byte) 0xFF};
        Path good = writePng("ok.png", 1, 1, 8, 6, 0, raw, null, null);
        byte[] bytes = Files.readAllBytes(good);
        int idat = indexOf(bytes, new byte[]{'I', 'D', 'A', 'T'});
        int idatLen = ((bytes[idat - 4] & 0xFF) << 24) | ((bytes[idat - 3] & 0xFF) << 16) | ((bytes[idat - 2] & 0xFF) << 8) | bytes[idat - 1] & 0xFF;
        bytes[idat + 4 + idatLen] ^= 0x5A;
        Path badCrc = tempDir.resolve("badcrc.png");
        Files.write(badCrc, bytes);
        assertThrows(IOException.class, () -> PNG.readPNG(badCrc));

        Path truncated = tempDir.resolve("trunc.png");
        Files.write(truncated, new byte[0]);
        assertThrows(IOException.class, () -> PNG.readPNG(truncated));
    }

    // --- рукописная сборка PNG ---

    private Path writePng(String name, int w, int h, int bitDepth, int colorType, int interlace,
                          byte[] rawWithFilterBytes, byte[] palette, byte[] trns) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
        ByteArrayOutputStream ihdr = new ByteArrayOutputStream();
        writeU32(ihdr, w);
        writeU32(ihdr, h);
        ihdr.write(bitDepth);
        ihdr.write(colorType);
        ihdr.write(0); // compression
        ihdr.write(0); // filter
        ihdr.write(interlace);
        writeChunk(baos, "IHDR", ihdr.toByteArray());
        if (palette != null) writeChunk(baos, "PLTE", palette);
        if (trns != null) writeChunk(baos, "tRNS", trns);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (var deflater = new DeflaterOutputStream(compressed)) {
            deflater.write(rawWithFilterBytes);
        }
        writeChunk(baos, "IDAT", compressed.toByteArray());
        writeChunk(baos, "IEND", new byte[0]);

        Path path = tempDir.resolve(name);
        Files.write(path, baos.toByteArray());
        return path;
    }

    private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) throws IOException {
        byte[] typeBytes = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        writeU32(out, data.length);
        out.write(typeBytes);
        out.write(data);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        writeU32(out, (int) crc.getValue());
    }

    private static void writeU32(ByteArrayOutputStream out, int value) {
        out.write(value >>> 24);
        out.write(value >>> 16);
        out.write(value >>> 8);
        out.write(value);
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static int paeth(int a, int b, int c) {
        int p = a + b - c;
        int pa = Math.abs(p - a), pb = Math.abs(p - b), pc = Math.abs(p - c);
        if (pa <= pb && pa <= pc) return a;
        if (pb <= pc) return b;
        return c;
    }
}
