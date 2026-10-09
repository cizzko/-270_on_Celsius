package core.g2d;

import java.io.InputStream;
import java.util.Arrays;
import java.util.Iterator;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageInputStream;

import core.graphic.BitMap;
import core.graphic.TextureLoader;
import core.util.Disposable;

public final class GifAnimation implements Disposable {

    public record FrameData(BitMap bitMap, float durationSec) {}

    private Texture[] frames;
    private float[] durations;
    private float totalDuration;
    private int width, height;

    private float time;
    private boolean playing;
    private boolean loop;
    private boolean finished;
    private int currentFrameIndex;

    public GifAnimation(Texture[] frames, float[] durations, float totalDuration, int width, int height) {
        this.frames = frames;
        this.durations = durations;
        this.totalDuration = totalDuration;
        this.width = width;
        this.height = height;
    }

    public static FrameData[] decodeFrames(InputStream in) throws Exception {
        try (ImageInputStream stream = ImageIO.createImageInputStream(in)) {
            Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("gif");
            if (!readers.hasNext()) {
                throw new IllegalStateException("No GIF reader available");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream);
                int count = reader.getNumImages(true);
                FrameData[] result = new FrameData[count];
                int canvasWidth = reader.getWidth(0);
                int canvasHeight = reader.getHeight(0);
                int pixelCount = canvasWidth * canvasHeight;
                int[] canvas = new int[pixelCount];

                for (int i = 0; i < count; i++) {
                    float delaySec = 0.1f;
                    Disposal disposal = Disposal.NONE;
                    try {
                        IIOMetadata meta = reader.getImageMetadata(i);
                        if (meta != null) {
                            IIOMetadataNode root = (IIOMetadataNode) meta.getAsTree("javax_imageio_gif_image_1.0");
                            for (int j = 0; j < root.getLength(); j++) {
                                IIOMetadataNode node = (IIOMetadataNode) root.item(j);

                                if (node.getNodeName().equalsIgnoreCase("GraphicControlExtension")) {
                                    String delayAttr = node.getAttribute("delayTime");

                                    if (!delayAttr.isEmpty()) {
                                        int cs = Integer.parseInt(delayAttr);
                                        if (cs > 0) {
                                            delaySec = cs * 0.01f;
                                        }
                                    }
                                    disposal = Disposal.parse(node.getAttribute("disposalMethod"));
                                }
                            }
                        }
                    } catch (Exception ignored) {}

                    int[] saved = disposal == Disposal.RESTORE_TO_PREVIOUS ? canvas.clone() : null;

                    int[] frame = new int[pixelCount];
                    reader.read(i).getRGB(0, 0, canvasWidth, canvasHeight, frame, 0, canvasWidth);
                    composite(canvas, frame);

                    BitMap bitMap = TextureLoader.decodeArgbPixels(canvas.clone(), canvasWidth, canvasHeight);
                    result[i] = new FrameData(bitMap, delaySec);

                    switch (disposal) {
                        case RESTORE_TO_BACKGROUND -> Arrays.fill(canvas, 0);
                        case RESTORE_TO_PREVIOUS -> System.arraycopy(saved, 0, canvas, 0, pixelCount);
                        default -> { }
                    }
                }
                return result;
            } finally {
                reader.dispose();
            }
        }
    }

    private static void composite(int[] canvas, int[] frame) {
        for (int idx = 0; idx < canvas.length; idx++) {
            int src = frame[idx];
            int srcAlpha = src >>> 24;
            if (srcAlpha == 0) {
                continue;
            }
            int dst = canvas[idx];
            if (srcAlpha == 255) {
                canvas[idx] = src;
                continue;
            }
            float srcA = srcAlpha / 255f;
            float dstA = (dst >>> 24) / 255f;
            float outA = srcA + dstA * (1f - srcA);
            if (outA <= 0f) {
                canvas[idx] = 0;
                continue;
            }
            float invOutA = 1f / outA;
            float srcWeight = srcA * invOutA;
            float dstWeight = dstA * (1f - srcA) * invOutA;

            canvas[idx] = (Math.min(255, (int) (outA * 255f + 0.5f)) << 24)
                    | (Math.min(255, (int) (((src >> 16 & 0xFF) * srcWeight + (dst >> 16 & 0xFF) * dstWeight) + 0.5f)) << 16)
                    | (Math.min(255, (int) (((src >> 8 & 0xFF) * srcWeight + (dst >> 8 & 0xFF) * dstWeight) + 0.5f)) << 8)
                    | Math.min(255, (int) (((src & 0xFF) * srcWeight + (dst & 0xFF) * dstWeight) + 0.5f));
        }
    }

    public static GifAnimation fromFrames(FrameData[] frameData, int target, int minFilter, int magFilter, int wrapS, int wrapT) {
        Texture[] textures = new Texture[frameData.length];
        float[] durations = new float[frameData.length];
        float totalDuration = 0f;
        int w = 0, h = 0;

        for (int i = 0; i < frameData.length; i++) {
            textures[i] = Texture.load(frameData[i].bitMap(), target, minFilter, magFilter, wrapS, wrapT);
            durations[i] = frameData[i].durationSec();
            totalDuration += durations[i];
            if (w == 0) {
                w = textures[i].width();
                h = textures[i].height();
            }
        }
        return new GifAnimation(textures, durations, totalDuration, w, h);
    }

    public void play(boolean loop) {
        this.loop = loop;
        playing = true;
        finished = false;
        time = 0f;
        currentFrameIndex = 0;
    }

    public void stop() {
        playing = false;
    }

    public void reset() {
        time = 0f;
        currentFrameIndex = 0;
        finished = false;
        playing = false;
    }

    public void update(float dtSec) {
        if (!playing || finished || frames.length == 0) {
            return;
        }
        if (totalDuration <= 0f) {
            currentFrameIndex = frames.length - 1;
            finished = true;
            return;
        }
        time += dtSec;
        if (!loop && time >= totalDuration) {
            finished = true;
            currentFrameIndex = frames.length - 1;
            return;
        }
        float t = loop ? (time % totalDuration) : time;
        float acc = 0f;
        for (int i = 0; i < durations.length; i++) {
            acc += durations[i];
            if (t < acc || i == durations.length - 1) {
                currentFrameIndex = i;
                break;
            }
        }
    }

    public Texture currentFrame() {
        if (frames.length == 0) {
            return null;
        }
        return frames[currentFrameIndex];
    }

    public Texture frame(int index) {
        if (frames.length == 0) {
            return null;
        }
        return frames[Math.max(0, Math.min(frames.length - 1, index))];
    }

    public Texture frameAt(float timeSec, boolean loop) {
        if (frames.length == 0) {
            return null;
        }
        if (!loop && timeSec >= totalDuration) {
            return frames[frames.length - 1];
        }
        float t = loop ? (timeSec % totalDuration) : timeSec;
        float acc = 0f;
        for (int i = 0; i < durations.length; i++) {
            acc += durations[i];
            if (t < acc || i == durations.length - 1) {
                return frames[i];
            }
        }
        return frames[frames.length - 1];
    }

    public boolean finished() {
        return finished;
    }

    public boolean playing() {
        return playing;
    }

    public float duration() {
        return totalDuration;
    }

    public int frameCount() {
        return frames.length;
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    @Override
    public void close() {
        for (Texture t : frames) {
            if (t != null) {
                t.close();
            }
        }
    }

    private enum Disposal {
        NONE, DO_NOT_DISPOSE, RESTORE_TO_BACKGROUND, RESTORE_TO_PREVIOUS;

        private static Disposal parse(String value) {
            if (value == null) {
                return NONE;
            }
            return switch (value) {
                case "restoreToBackgroundColor" -> RESTORE_TO_BACKGROUND;
                case "restoreToPrevious" -> RESTORE_TO_PREVIOUS;
                case "doNotDispose" -> DO_NOT_DISPOSE;
                default -> NONE;
            };
        }
    }
}
