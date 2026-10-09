package core.graphic;

import core.math.MathUtil;
import org.lwjgl.system.MemoryUtil;

import java.awt.image.BufferedImage;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

import static java.awt.image.BufferedImage.TYPE_4BYTE_ABGR;
import static java.awt.image.BufferedImage.TYPE_INT_ARGB;
import static org.lwjgl.opengl.GL46C.*;

public final class TextureLoader {
    private TextureLoader() {}

    public static BitMap decodeImage(BufferedImage image) {
        int imageType = image.getType();
        if (imageType != TYPE_4BYTE_ABGR && imageType != TYPE_INT_ARGB)
            throw new IllegalArgumentException("Image type is not ABGR");

        int width = image.getWidth();
        int height = image.getHeight();

        int[] pixels = new int[width * height];
        image.getRGB(0, 0, width, height, pixels, 0, width);

        return decodeArgbPixels(pixels, width, height);
    }

    public static BitMap decodeArgbPixels(int[] argbPixels, int width, int height) {
        short wU16 = MathUtil.toShortExact(width);
        short wV16 = MathUtil.toShortExact(height);

        long byteSize = (long)width * height * Integer.BYTES;
        long ptr = MemoryUtil.nmemAlignedAllocChecked(Integer.BYTES, byteSize);
        MemorySegment segment = MemorySegment.ofAddress(ptr)
                .reinterpret(byteSize);

        int pixelCount = width * height;
        for (int idx = 0; idx < pixelCount; idx++) {
            segment.setAtIndex(ValueLayout.JAVA_INT, idx, Integer.reverseBytes(Color.argbToRgba8888(argbPixels[idx])));
        }

        return new BitMap(wU16, wV16, segment, GL_RGBA, GL_UNSIGNED_INT_8_8_8_8_REV);
    }
}
