package core.graphic;

import org.junit.jupiter.api.Test;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static org.junit.jupiter.api.Assertions.*;

final class ImageTests {

    @Test
    void constructorZeroesLikeBufferedImage() {
        try (var img = new Image(3, 2, Image.Format.RGBA8888)) {
            assertEquals(3, img.getWidth());
            assertEquals(2, img.getHeight());
            assertEquals(Image.Format.RGBA8888, img.getType());
            for (int y = 0; y < 2; y++) {
                for (int x = 0; x < 3; x++) {
                    assertEquals(0, img.getRGBA(x, y));
                    assertEquals(0, img.getRGB(x, y));
                }
            }
        }
        assertThrows(IllegalArgumentException.class, () -> new Image(0, 1, Image.Format.RGBA8888));
    }

    @Test
    void rgbSemanticsMatchBufferedImageArgb() {
        try (var img = new Image(2, 2, Image.Format.RGBA8888)) {
            img.setRGB(0, 0, 0x80FF0000); // ARGB: полупрозрачный красный
            assertEquals(0x80FF0000, img.getRGB(0, 0));
            assertEquals(0xFF000080, img.getRGBA(0, 0));

            img.setRGBA(1, 0, 0x00FF00FF); // repo-формат: зелёный непрозрачный
            assertEquals(0xFF00FF00, img.getRGB(1, 0));
        }
        try (var img = new Image(1, 1, Image.Format.RGB888)) {
            img.setRGB(0, 0, 0x00112233); // альфа игнорируется, как TYPE_INT_RGB
            assertEquals(0xFF112233, img.getRGB(0, 0));
            assertEquals(0x112233FF, img.getRGBA(0, 0));
        }
    }

    @Test
    void bulkRgbMatchesBufferedImageLayout() {
        // Семантика BufferedImage.getRGB/setRGB(x,y,w,h,rgb,offset,scansize).
        try (var img = new Image(4, 3, Image.Format.RGBA8888)) {
            int[] data = new int[16];
            for (int i = 0; i < data.length; i++) data[i] = 0xFF000000 | (i * 0x010101);
            img.setRGB(1, 1, 2, 2, data, 3, 4);
            assertEquals(data[3], img.getRGB(1, 1));
            assertEquals(data[4], img.getRGB(2, 1));
            assertEquals(data[7], img.getRGB(1, 2));
            assertEquals(data[8], img.getRGB(2, 2));
            assertEquals(0, img.getRGB(0, 0));

            int[] out = new int[16];
            img.getRGB(1, 1, 2, 2, out, 5, 4);
            assertEquals(data[3], out[5]);
            assertEquals(data[4], out[6]);
            assertEquals(data[7], out[9]);
            assertEquals(data[8], out[10]);

            assertThrows(IndexOutOfBoundsException.class, () -> img.getRGB(3, 0, 2, 1, out, 0, 4));
            assertThrows(IndexOutOfBoundsException.class, () -> img.setRGB(0, 0, 2, 2, out, 15, 4));
            assertThrows(IndexOutOfBoundsException.class, () -> img.getRGB(0, 0, 1, 1, out, -1, 4));
        }
    }

    @Test
    void boundsAndLifecycle() {
        assertThrows(IllegalArgumentException.class, () -> Image.uninitialized(0, 1, Image.Format.RGBA8888));
        assertThrows(IllegalArgumentException.class, () -> Image.uninitialized(1, -1, Image.Format.RGBA8888));
        assertThrows(NullPointerException.class, () -> Image.uninitialized(1, 1, null));

        var img = Image.uninitialized(2, 2, Image.Format.RGBA8888);
        assertThrows(IndexOutOfBoundsException.class, () -> img.setRGBA(2, 0, 0xffffffff));
        assertThrows(IndexOutOfBoundsException.class, () -> img.getRGBA(0, -1));
        assertThrows(IndexOutOfBoundsException.class, () -> img.setRGB(-1, 0, 0));
        img.fill(0x01020304);
        assertEquals(0x01020304, img.getRGBA(1, 1));
        img.free();
        img.free(); // двойное закрытие — не двойной free
        assertThrows(IllegalStateException.class, () -> img.getRGBA(0, 0));
        assertThrows(IllegalStateException.class, () -> img.setRGBA(0, 0, 0));
        assertThrows(IllegalStateException.class, () -> img.getRGB(0, 0));
    }

    @Test
    void rgb888AlphaReadsBackAsOpaque() {
        try (var img = Image.filled(3, 2, Image.Format.RGB888, 0x11223344)) {
            assertEquals(0x112233ff, img.getRGBA(2, 1));
            assertEquals(0xff112233, img.getRGB(2, 1));
        }
    }

    @Test
    void bitMapConversionMatchesRepoLayout() {
        try (var img = Image.uninitialized(2, 1, Image.Format.RGB888)) {
            img.setRGBA(0, 0, 0xff0000ff);
            img.setRGBA(1, 0, 0x00ff00ff);
            try (var bitmap = img.toBitMap()) {
                assertEquals(2, bitmap.width());
                assertEquals(1, bitmap.height());
                MemorySegment data = bitmap.data();
                assertEquals(Integer.reverseBytes(0xff0000ff), data.getAtIndex(ValueLayout.JAVA_INT, 0));
                assertEquals(Integer.reverseBytes(0x00ff00ff), data.getAtIndex(ValueLayout.JAVA_INT, 1));
                try (var back = Image.fromBitMap(bitmap)) {
                    assertEquals(0xff0000ff, back.getRGBA(0, 0));
                    assertEquals(0x00ff00ff, back.getRGBA(1, 0));
                }
            }
            // Оригинал не закрыт конвертацией.
            assertEquals(0xff0000ff, img.getRGBA(0, 0));
        }
    }

    @Test
    void blitClipsAndConvertsFormats() {
        try (var src = Image.filled(2, 2, Image.Format.RGBA8888, 0xaabbccdd);
             var dst = Image.filled(2, 2, Image.Format.RGB888, 0x000000ff)) {
            dst.blit(src, -1, -1); // влезает только src(1,1) -> dst(0,0)
            assertEquals(0xaabbccff, dst.getRGBA(0, 0));
            assertEquals(0x000000ff, dst.getRGBA(1, 0));
            assertEquals(0x000000ff, dst.getRGBA(0, 1));
            dst.blit(src, 1, 1);
            assertEquals(0xaabbccff, dst.getRGBA(1, 1));
            assertThrows(IllegalArgumentException.class, () -> dst.blit(dst, 0, 0));
            // Экстремальные координаты клиппятся в long-арифметике, а не переполняются в int.
            dst.blit(src, Integer.MAX_VALUE, Integer.MIN_VALUE);
            assertThrows(IndexOutOfBoundsException.class, () -> dst.blit(src, 0, 0, Integer.MAX_VALUE, 0, 2, 1));
        }
    }
}
