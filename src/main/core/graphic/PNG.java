package core.graphic;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.zip.CRC32;
import java.util.zip.Inflater;

/// Читатель PNG на Foreign Function & Memory API — замена `ImageIO.read(.., "png", ..)`
/// для текстур игры: без AWT, без промежуточного `BufferedImage` и кучи на пиксель.
///
/// Как устроен конвейер:
/// 1. `readPNG(Path)` приоритетно маппит файл в память (`FileChannel.map` в confined-арену,
///    без копирования); если mmap недоступен — читает в арену обычным чтением.
///    `readPNG(InputStream)` читает в арену растущим сегментом. Чанки
///    (`IHDR`/`PLTE`/`tRNS`/`IDAT`) парсятся прямо из сегмента; CRC каждого чанка
///    проверяется, вся ancillary-мелочинь игнорируется.
/// 2. Конкатенированные `IDAT` декомпрессируются одним FFM-downcall в `uncompress`
///    (размер распакованного буфера известен из `IHDR` точно); приоритетно ищется
///    zlib-ng (`libz-ng`), затем обычный zlib, затем фолбэк на JDK `Inflater` в тот же сегмент.
/// 3. Unfilter (None/Sub/Up/Average/Paeth) делается на месте в распакованном сегменте,
///    пиксели сразу пишутся в нативный сегмент [`Image`] — промежуточных кучек нет.
///
/// Результат всегда `RGBA8888` 8 бит: палитры разворачиваются, серый — в RGB,
/// 16 бит режутся до старшего байта, `tRNS` превращается в альфу, где альфы нет — `0xFF`.
/// Поддерживаются все типы цвета (0/2/3/4/6) и глубины 1/2/4/8/16.
/// Interlaced (Adam7, `interlace=1`) намеренно не поддерживается: на таком файле — `IOException`.
public final class PNG {
    private PNG() {}

    private static final byte[] SIGNATURE = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};

    /// Тестовый крючок: форсировать JDK-`Inflater` вместо нативного zlib.
    static volatile boolean useNativeZlib = true;

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase().contains("win");
    private static final ValueLayout C_ULONG = WINDOWS ? ValueLayout.JAVA_INT : ValueLayout.JAVA_LONG;

    private static final Arena LIBRARY_ARENA = Arena.ofShared();

    /// `sizeT` — длины в API это `size_t` (zlib-ng native, `zng_uncompress`):
    /// на Windows это 8 байт, в отличие от compat `uncompress` с 4-байтным `ulong`.
    private record ZlibLookup(MethodHandle handle, String library, boolean sizeT) {}

    private static final ZlibLookup ZLIB = lookupUncompress();

    // Пакетная видимость — для тестов (проверка, что нативный путь реально доступен и какой либой).
    static final MethodHandle UNCOMPRESS = ZLIB.handle();
    static final String ZLIB_LIBRARY = ZLIB.library();

    private record Ihdr(int width, int height, int bitDepth, int colorType) {}

    public static Image readPNG(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        long size = Files.size(path);
        if (size < SIGNATURE.length) {
            throw new IOException("File too small to be PNG");
        }
        try (var arena = Arena.ofConfined()) {
            try (var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                MemorySegment file = mapOrRead(channel, size, arena);
                return decode(file, arena);
            }
        }
    }

    /// Приоритетно — mmap файла в арену (ноль копий, страницы из page cache).
    /// Откат на обычное чтение, если файл не маппится или больше одного мэппинга за раз.
    private static MemorySegment mapOrRead(FileChannel channel, long size, Arena arena) throws IOException {
        if (size <= Integer.MAX_VALUE) {
            try {
                return channel.map(FileChannel.MapMode.READ_ONLY, 0, size, arena);
            } catch (IOException | RuntimeException e) {
                // Не смаппили — читаем ниже.
            }
        }
        MemorySegment file = arena.allocate(ValueLayout.JAVA_BYTE, size);
        ByteBuffer buffer = file.asByteBuffer();
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) {
                throw new IOException("Truncated PNG file");
            }
        }
        return file;
    }

    public static Image readPNG(InputStream in) throws IOException {
        Objects.requireNonNull(in, "in");
        try (var arena = Arena.ofConfined()) {
            MemorySegment file = readIntoArena(in, arena);
            return decode(file, arena);
        }
    }

    /// Читает поток сразу в арену с удвоением сегмента; кучи на весь файл не выделяется
    /// (только маленький переиспользуемый scratch).
    private static MemorySegment readIntoArena(InputStream in, Arena arena) throws IOException {
        long capacity = 64 * 1024;
        MemorySegment segment = arena.allocate(ValueLayout.JAVA_BYTE, capacity);
        byte[] scratch = new byte[8192];
        MemorySegment scratchSegment = MemorySegment.ofArray(scratch);
        long written = 0;
        for (;;) {
            int n = in.read(scratch);
            if (n < 0) {
                break;
            }
            if (written + n > capacity) {
                if (capacity > Long.MAX_VALUE / 2) {
                    throw new IOException("PNG stream too large");
                }
                long newCapacity = Math.max(capacity * 2, written + n);
                MemorySegment grown = arena.allocate(ValueLayout.JAVA_BYTE, newCapacity);
                MemorySegment.copy(segment, 0, grown, 0, written);
                segment = grown;
                capacity = newCapacity;
            }
            MemorySegment.copy(scratchSegment, 0, segment, written, n);
            written += n;
        }
        if (written < SIGNATURE.length) {
            throw new IOException("File too small to be PNG");
        }
        return segment.asSlice(0, written);
    }

    private static Image decode(MemorySegment file, Arena arena) throws IOException {
        long fileSize = file.byteSize();
        for (int i = 0; i < SIGNATURE.length; i++) {
            if (file.get(ValueLayout.JAVA_BYTE, i) != SIGNATURE[i]) {
                throw new IOException("Invalid PNG signature");
            }
        }

        Ihdr ihdr = null;
        byte[] palette = null;
        byte[] transparency = null;
        List<long[]> idatChunks = new ArrayList<>(); // {offset данных, длина}
        long idatTotal = 0;
        boolean sawIend = false;

        long offset = SIGNATURE.length;
        boolean firstChunk = true;
        while (offset < fileSize) {
            if (fileSize - offset < 12) {
                throw new IOException("Truncated PNG chunk at " + offset);
            }
            long length = u32(file, offset);
            if (length > Integer.MAX_VALUE) {
                throw new IOException("PNG chunk too large: " + length);
            }
            String type = chunkType(file, offset + 4);
            long dataOffset = offset + 8;
            long crcOffset = dataOffset + length;
            if (crcOffset + 4 > fileSize) {
                throw new IOException("Truncated PNG chunk '" + type + "'");
            }
            verifyCrc(file, offset + 4, (int) length + 4, u32(file, crcOffset), type);

            if (firstChunk && !"IHDR".equals(type)) {
                throw new IOException("First PNG chunk must be IHDR, got " + type);
            }
            firstChunk = false;

            switch (type) {
                case "IHDR" -> {
                    if (ihdr != null) throw new IOException("Duplicate IHDR");
                    if (length != 13) throw new IOException("Invalid IHDR length: " + length);
                    ihdr = parseIhdr(file, dataOffset);
                }
                case "PLTE" -> {
                    if (length % 3 != 0) throw new IOException("Invalid PLTE length: " + length);
                    palette = copyBytes(file, dataOffset, (int) length);
                }
                case "tRNS" -> transparency = copyBytes(file, dataOffset, (int) length);
                case "IDAT" -> {
                    idatChunks.add(new long[]{dataOffset, length});
                    idatTotal += length;
                }
                case "IEND" -> sawIend = true;
                default -> {
                    // Неизвестный critical-чанк (заглавная первая буква) по спеке — ошибка, ancillary пропускаем.
                    if (type.charAt(0) >= 'A' && type.charAt(0) <= 'Z') {
                        throw new IOException("Unsupported critical PNG chunk: " + type);
                    }
                }
            }
            if (sawIend) break;
            offset = crcOffset + 4;
        }
        if (ihdr == null) throw new IOException("Missing IHDR");
        if (idatChunks.isEmpty()) throw new IOException("Missing IDAT");
        if (!sawIend) throw new IOException("Missing IEND");
        if (ihdr.colorType() == 3 && palette == null) throw new IOException("Missing PLTE for palette image");

        int channels = channels(ihdr.colorType());
        int bitsPerPixel = ihdr.bitDepth() * channels;
        long rawSize = rawSize(ihdr, bitsPerPixel);

        MemorySegment compressed = arena.allocate(ValueLayout.JAVA_BYTE, idatTotal);
        long copied = 0;
        for (long[] chunk : idatChunks) {
            MemorySegment.copy(file, chunk[0], compressed, copied, chunk[1]);
            copied += chunk[1];
        }

        MemorySegment raw = arena.allocate(ValueLayout.JAVA_BYTE, rawSize);
        inflate(compressed, raw, rawSize);

        Transparency trns = parseTransparency(transparency, ihdr);
        var image = Image.uninitialized(ihdr.width(), ihdr.height(), Image.Format.RGBA8888);
        try {
            unpack(raw, image, ihdr, palette, trns);
        } catch (IOException | RuntimeException e) {
            image.free();
            throw e;
        }
        return image;
    }

    // --- распаковка ---

    private record Transparency(byte[] paletteAlpha, int gray, int red, int green, int blue, boolean hasColorKey) {
        static Transparency none() {
            return new Transparency(null, 0, 0, 0, 0, false);
        }
    }

    private static Transparency parseTransparency(byte[] trns, Ihdr ihdr) throws IOException {
        if (trns == null) {
            return Transparency.none();
        }
        return switch (ihdr.colorType()) {
            case 0 -> {
                if (trns.length != 2) throw new IOException("Invalid tRNS length for grayscale: " + trns.length);
                int gray = (trns[0] & 0xFF) << 8 | trns[1] & 0xFF;
                yield new Transparency(null, gray, 0, 0, 0, true);
            }
            case 2 -> {
                if (trns.length != 6) throw new IOException("Invalid tRNS length for RGB: " + trns.length);
                int r = (trns[0] & 0xFF) << 8 | trns[1] & 0xFF;
                int g = (trns[2] & 0xFF) << 8 | trns[3] & 0xFF;
                int b = (trns[4] & 0xFF) << 8 | trns[5] & 0xFF;
                yield new Transparency(null, 0, r, g, b, true);
            }
            case 3 -> new Transparency(trns, 0, 0, 0, 0, false);
            default -> throw new IOException("tRNS not allowed for color type " + ihdr.colorType());
        };
    }

    private static void unpack(MemorySegment raw, Image image, Ihdr ihdr, byte[] palette, Transparency trns) throws IOException {
        int channels = channels(ihdr.colorType());
        int filterBpp = Math.max(1, (channels * ihdr.bitDepth() + 7) / 8);
        MemorySegment dst = image.rawData();
        int width = ihdr.width();
        int height = ihdr.height();

        long rowBytes = (width * (long) channels * ihdr.bitDepth() + 7) / 8;
        long cursor = 0;
        long prevRow = -1;
        for (int y = 0; y < height; y++) {
            int filter = raw.get(ValueLayout.JAVA_BYTE, cursor) & 0xFF;
            long row = cursor + 1;
            unfilter(raw, row, rowBytes, prevRow, filterBpp, filter);
            long dstRow = (long) y * width;
            for (int x = 0; x < width; x++) {
                int rgba8888 = extractPixel(raw, row, x, ihdr, palette, trns);
                dst.setAtIndex(ValueLayout.JAVA_INT, dstRow + x, Integer.reverseBytes(rgba8888));
            }
            prevRow = row;
            cursor = row + rowBytes;
        }
        if (cursor != raw.byteSize()) {
            throw new IOException("PNG raster size mismatch: consumed " + cursor + "/" + raw.byteSize());
        }
    }

    private static void unfilter(MemorySegment raw, long row, long rowBytes, long prevRow, int filterBpp, int filter) throws IOException {
        switch (filter) {
            case 0 -> { /* None */ }
            case 1 -> {
                for (long i = filterBpp; i < rowBytes; i++) {
                    raw.set(ValueLayout.JAVA_BYTE, row + i,
                            (byte) (raw.get(ValueLayout.JAVA_BYTE, row + i) + raw.get(ValueLayout.JAVA_BYTE, row + i - filterBpp)));
                }
            }
            case 2 -> {
                if (prevRow < 0) return;
                // Линейная сумма двух строк — цикл сам векторизуется JIT'ом.
                for (long i = 0; i < rowBytes; i++) {
                    raw.set(ValueLayout.JAVA_BYTE, row + i,
                            (byte) (raw.get(ValueLayout.JAVA_BYTE, row + i) + raw.get(ValueLayout.JAVA_BYTE, prevRow + i)));
                }
            }
            case 3 -> {
                for (long i = 0; i < rowBytes; i++) {
                    int left = i >= filterBpp ? raw.get(ValueLayout.JAVA_BYTE, row + i - filterBpp) & 0xFF : 0;
                    int up = prevRow >= 0 ? raw.get(ValueLayout.JAVA_BYTE, prevRow + i) & 0xFF : 0;
                    raw.set(ValueLayout.JAVA_BYTE, row + i,
                            (byte) (raw.get(ValueLayout.JAVA_BYTE, row + i) + ((left + up) >>> 1)));
                }
            }
            case 4 -> {
                for (long i = 0; i < rowBytes; i++) {
                    int a = i >= filterBpp ? raw.get(ValueLayout.JAVA_BYTE, row + i - filterBpp) & 0xFF : 0;
                    int b = prevRow >= 0 ? raw.get(ValueLayout.JAVA_BYTE, prevRow + i) & 0xFF : 0;
                    int c = prevRow >= 0 && i >= filterBpp ? raw.get(ValueLayout.JAVA_BYTE, prevRow + i - filterBpp) & 0xFF : 0;
                    raw.set(ValueLayout.JAVA_BYTE, row + i,
                            (byte) (raw.get(ValueLayout.JAVA_BYTE, row + i) + paeth(a, b, c)));
                }
            }
            default -> throw new IOException("Unknown PNG filter type: " + filter);
        }
    }

    private static int paeth(int a, int b, int c) {
        int p = a + b - c;
        int pa = Math.abs(p - a);
        int pb = Math.abs(p - b);
        int pc = Math.abs(p - c);
        if (pa <= pb && pa <= pc) return a;
        if (pb <= pc) return b;
        return c;
    }

    /// Сырой сэмпл канала: для 16 бит — полное значение (для сравнения с tRNS),
    /// для младших глубин — значение как есть (1..255 по глубине).
    private static int sample(MemorySegment raw, long row, int px, int channel, Ihdr ihdr) {
        int bitDepth = ihdr.bitDepth();
        int channels = channels(ihdr.colorType());
        if (bitDepth == 16) {
            long off = row + ((long) px * channels + channel) * 2;
            return (raw.get(ValueLayout.JAVA_BYTE, off) & 0xFF) << 8 | raw.get(ValueLayout.JAVA_BYTE, off + 1) & 0xFF;
        }
        if (bitDepth == 8) {
            return raw.get(ValueLayout.JAVA_BYTE, row + (long) px * channels + channel) & 0xFF;
        }
        // bitDepth < 8: только grayscale/palette, один канал, биты от старшего.
        long bitPos = (long) px * bitDepth;
        int packed = raw.get(ValueLayout.JAVA_BYTE, row + (bitPos >>> 3)) & 0xFF;
        int shift = 8 - bitDepth - (int) (bitPos & 7);
        return (packed >>> shift) & ((1 << bitDepth) - 1);
    }

    private static int sampleToByte(int sample, int bitDepth) {
        if (bitDepth == 16) return sample >>> 8;
        if (bitDepth == 8) return sample;
        int max = (1 << bitDepth) - 1;
        return sample * 255 / max;
    }

    private static int extractPixel(MemorySegment raw, long row, int px, Ihdr ihdr, byte[] palette, Transparency trns) throws IOException {
        int bitDepth = ihdr.bitDepth();
        return switch (ihdr.colorType()) {
            case 0 -> {
                int gray = sample(raw, row, px, 0, ihdr);
                int alpha = trns.hasColorKey() && gray == trns.gray() ? 0 : 0xFF;
                int b = sampleToByte(gray, bitDepth);
                yield b << 24 | b << 16 | b << 8 | alpha;
            }
            case 2 -> {
                int r = sample(raw, row, px, 0, ihdr);
                int g = sample(raw, row, px, 1, ihdr);
                int b = sample(raw, row, px, 2, ihdr);
                int alpha = trns.hasColorKey() && r == trns.red() && g == trns.green() && b == trns.blue() ? 0 : 0xFF;
                yield sampleToByte(r, bitDepth) << 24 | sampleToByte(g, bitDepth) << 16 | sampleToByte(b, bitDepth) << 8 | alpha;
            }
            case 3 -> {
                int index = sample(raw, row, px, 0, ihdr);
                if (index * 3 + 2 >= palette.length) {
                    throw new IOException("Palette index out of range: " + index);
                }
                int alpha = trns.paletteAlpha() != null && index < trns.paletteAlpha().length ? trns.paletteAlpha()[index] & 0xFF : 0xFF;
                yield (palette[index * 3] & 0xFF) << 24 | (palette[index * 3 + 1] & 0xFF) << 16 | (palette[index * 3 + 2] & 0xFF) << 8 | alpha;
            }
            case 4 -> {
                int gray = sampleToByte(sample(raw, row, px, 0, ihdr), bitDepth);
                int alpha = sampleToByte(sample(raw, row, px, 1, ihdr), bitDepth);
                yield gray << 24 | gray << 16 | gray << 8 | alpha;
            }
            case 6 -> {
                int r = sampleToByte(sample(raw, row, px, 0, ihdr), bitDepth);
                int g = sampleToByte(sample(raw, row, px, 1, ihdr), bitDepth);
                int b = sampleToByte(sample(raw, row, px, 2, ihdr), bitDepth);
                int a = sampleToByte(sample(raw, row, px, 3, ihdr), bitDepth);
                yield r << 24 | g << 16 | b << 8 | a;
            }
            default -> throw new IOException("Unsupported PNG color type: " + ihdr.colorType());
        };
    }

    // --- inflate ---

    /// Сбой именно вызова downcall'а (не данных): тогда идём в JDK-фолбэк.
    /// Ошибка данных (`rc != 0`) сюда не попадает и пробрасывается как IOException.
    private static final class NativeInvokeFailure extends RuntimeException {
        NativeInvokeFailure(Throwable cause) {
            super(cause);
        }
    }

    /// Длина в нативном API 64-битная: везде, кроме compat-`uncompress` на Windows (там ulong = int).
    private static boolean nativeLongLen() {
        return ZLIB.sizeT() || !WINDOWS;
    }

    private static void inflate(MemorySegment compressed, MemorySegment raw, long rawSize) throws IOException {
        boolean nativeUsable = useNativeZlib && UNCOMPRESS != null
                && !(!nativeLongLen() && (compressed.byteSize() > Integer.MAX_VALUE || rawSize > 0xFFFF_FFFFL));
        if (nativeUsable) {
            try {
                inflateNative(compressed, raw, rawSize);
                return;
            } catch (NativeInvokeFailure e) {
                // Механизм вызова недоступен на этой платформе — попробуем JDK Inflater ниже.
            }
        }
        inflateJdk(compressed, raw, rawSize);
    }

    private static void inflateNative(MemorySegment compressed, MemorySegment raw, long rawSize) throws IOException {
        // uncompress/zng_uncompress(dest, &destLen, source, sourceLen)
        boolean longLen = nativeLongLen();
        try (var arena = Arena.ofConfined()) {
            MemorySegment destLen = arena.allocate(longLen ? ValueLayout.JAVA_LONG : ValueLayout.JAVA_INT);
            if (longLen) {
                destLen.set(ValueLayout.JAVA_LONG, 0, rawSize);
            } else {
                destLen.set(ValueLayout.JAVA_INT, 0, (int) rawSize);
            }
            int rc;
            try {
                // Отдельные точки вызова: четвёртый аргумент статически int либо long под ABI этой либы.
                if (longLen) {
                    rc = (int) UNCOMPRESS.invoke(raw, destLen, compressed, compressed.byteSize());
                } else {
                    rc = (int) UNCOMPRESS.invoke(raw, destLen, compressed, (int) compressed.byteSize());
                }
            } catch (Throwable e) {
                throw new NativeInvokeFailure(e);
            }
            if (rc != 0) {
                throw new IOException("zlib uncompress failed: " + rc);
            }
            long written = longLen
                    ? destLen.get(ValueLayout.JAVA_LONG, 0)
                    : destLen.get(ValueLayout.JAVA_INT, 0) & 0xFFFF_FFFFL;
            if (written != rawSize) {
                throw new IOException("Decompressed size mismatch: " + written + "/" + rawSize);
            }
        }
    }

    private static void inflateJdk(MemorySegment compressed, MemorySegment raw, long rawSize) throws IOException {
        var inflater = new Inflater();
        try {
            inflater.setInput(compressed.asByteBuffer());
            ByteBuffer out = raw.asByteBuffer();
            while (!inflater.finished()) {
                int n = inflater.inflate(out);
                if (n == 0 && !inflater.finished()) {
                    if (inflater.needsInput()) {
                        throw new IOException("Truncated zlib stream in IDAT");
                    }
                    if (inflater.needsDictionary()) {
                        throw new IOException("PNG IDAT requires a preset dictionary");
                    }
                    throw new IOException("zlib inflate stalled");
                }
            }
            if (inflater.getBytesWritten() != rawSize) {
                throw new IOException("Decompressed size mismatch: " + inflater.getBytesWritten() + "/" + rawSize);
            }
        } catch (java.util.zip.DataFormatException e) {
            throw new IOException("Invalid zlib stream in IDAT", e);
        } finally {
            inflater.end();
        }
    }

    /// Приоритет: zlib-ng, затем обычный zlib. Внутри библиотеки сначала пробуем
    /// native-символ zlib-ng `zng_uncompress`, затем compat `uncompress`.
    private static ZlibLookup lookupUncompress() {
        try {
            var linker = Linker.nativeLinker();
            String[] candidates = WINDOWS
                    ? new String[]{"zlib-ng.dll", "zlib-ng2.dll", "zlib1.dll", "zlib.dll"}
                    : System.getProperty("os.name", "").toLowerCase().contains("mac")
                    ? new String[]{"libz-ng.dylib", "libz.dylib"}
                    : new String[]{"libz-ng.so.2", "libz-ng.so.1", "libz-ng.so", "libz.so.1", "libz.so"};
            String[] symbols = {"zng_uncompress", "uncompress"};
            for (String candidate : candidates) {
                SymbolLookup library;
                try {
                    library = SymbolLookup.libraryLookup(candidate, LIBRARY_ARENA);
                } catch (Throwable ignored) {
                    continue; // Библиотеки нет на этой машине.
                }
                for (String symbol : symbols) {
                    var lookedUp = library.find(symbol);
                    if (lookedUp.isPresent()) {
                        boolean sizeT = symbol.equals("zng_uncompress");
                        var handle = linker.downcallHandle(lookedUp.get(),
                                FunctionDescriptor.of(ValueLayout.JAVA_INT,
                                        ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                        sizeT ? ValueLayout.JAVA_LONG : C_ULONG));
                        return new ZlibLookup(handle, candidate, sizeT);
                    }
                }
            }
            for (String symbol : symbols) {
                var lookedUp = linker.defaultLookup().find(symbol);
                if (lookedUp.isPresent()) {
                    boolean sizeT = symbol.equals("zng_uncompress");
                    var handle = linker.downcallHandle(lookedUp.get(),
                            FunctionDescriptor.of(ValueLayout.JAVA_INT,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                    sizeT ? ValueLayout.JAVA_LONG : C_ULONG));
                    return new ZlibLookup(handle, "<default>", sizeT);
                }
            }
            return new ZlibLookup(null, null, false);
        } catch (Throwable e) {
            // Нет native-доступа (например, тесты без --enable-native-access) — фолбэк на Inflater.
            return new ZlibLookup(null, null, false);
        }
    }

    // --- заголовки/чанки ---

    private static Ihdr parseIhdr(MemorySegment file, long off) throws IOException {
        long width = u32(file, off);
        long height = u32(file, off + 4);
        if (width <= 0 || height <= 0) {
            throw new IOException("Invalid PNG dimensions: " + width + "x" + height);
        }
        int bitDepth = file.get(ValueLayout.JAVA_BYTE, off + 8) & 0xFF;
        int colorType = file.get(ValueLayout.JAVA_BYTE, off + 9) & 0xFF;
        int compression = file.get(ValueLayout.JAVA_BYTE, off + 10) & 0xFF;
        int filter = file.get(ValueLayout.JAVA_BYTE, off + 11) & 0xFF;
        int interlace = file.get(ValueLayout.JAVA_BYTE, off + 12) & 0xFF;

        if (compression != 0) throw new IOException("Unsupported PNG compression method: " + compression);
        if (filter != 0) throw new IOException("Unsupported PNG filter method: " + filter);
        if (interlace == 1) throw new IOException("Interlaced PNG (Adam7) is not supported");
        if (interlace != 0) throw new IOException("Invalid PNG interlace method: " + interlace);
        if (bitDepth != 1 && bitDepth != 2 && bitDepth != 4 && bitDepth != 8 && bitDepth != 16) {
            throw new IOException("Unsupported PNG bit depth: " + bitDepth);
        }
        switch (colorType) {
            case 0, 2, 3, 4, 6 -> { /* допустимые типы */ }
            default -> throw new IOException("Unsupported PNG color type: " + colorType);
        }
        if (colorType == 3 && bitDepth > 8) {
            throw new IOException("Palette PNG with bit depth > 8");
        }
        if (colorType != 0 && colorType != 3 && bitDepth < 8) {
            throw new IOException("PNG color type " + colorType + " with bit depth < 8");
        }
        if (width > Integer.MAX_VALUE || height > Integer.MAX_VALUE) {
            throw new IOException("PNG dimensions too large: " + width + "x" + height);
        }
        return new Ihdr((int) width, (int) height, bitDepth, colorType);
    }

    private static int channels(int colorType) {
        return switch (colorType) {
            case 0, 3 -> 1;
            case 2 -> 3;
            case 4 -> 2;
            case 6 -> 4;
            default -> throw new IllegalArgumentException("color type " + colorType);
        };
    }

    private static long rawSize(Ihdr ihdr, int bitsPerPixel) throws IOException {
        try {
            long rowBytes = (ihdr.width() * (long) bitsPerPixel + 7) / 8;
            return Math.multiplyExact((long) ihdr.height(), Math.addExact(rowBytes, 1));
        } catch (ArithmeticException e) {
            throw new IOException("PNG raster size overflow", e);
        }
    }

    private static void verifyCrc(MemorySegment file, long offset, int length, long expected, String type) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(file.asSlice(offset, length).asByteBuffer());
        if (crc.getValue() != expected) {
            throw new IOException("CRC mismatch in PNG chunk '" + type + "'");
        }
    }

    private static String chunkType(MemorySegment file, long offset) {
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            bytes[i] = file.get(ValueLayout.JAVA_BYTE, offset + i);
        }
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    private static long u32(MemorySegment file, long offset) {
        return ((long) (file.get(ValueLayout.JAVA_BYTE, offset) & 0xFF) << 24)
                | (file.get(ValueLayout.JAVA_BYTE, offset + 1) & 0xFFL) << 16
                | (file.get(ValueLayout.JAVA_BYTE, offset + 2) & 0xFFL) << 8
                | file.get(ValueLayout.JAVA_BYTE, offset + 3) & 0xFFL;
    }

    private static byte[] copyBytes(MemorySegment file, long offset, int length) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[i] = file.get(ValueLayout.JAVA_BYTE, offset + i);
        }
        return bytes;
    }
}
