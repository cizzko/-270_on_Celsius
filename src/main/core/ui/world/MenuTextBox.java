package core.ui.world;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.jetbrains.annotations.Nullable;

import core.Window;
import core.g2d.Font;

public final class MenuTextBox implements WorldMenuPart {
    private static final int SCALE_FIT_STEPS = 8;
    private static final float CAP_CENTER_RATIO = 0.38f;

    private final float x, maxWidth, lineHeight, fontScale;
    private final int colorRgba8888;
    private final int maxLines;
    private final Supplier<Float> ySupplier;
    private final Supplier<@Nullable String> textSupplier;

    private final List<String> lines = new ArrayList<>();
    private final StringBuilder lineBuffer = new StringBuilder();
    private boolean centerVertically;
    private float minFontScale;

    public MenuTextBox(float x, float topY, float maxWidth, float lineHeight, int maxLines, float fontScale, int colorRgba8888, Supplier<@Nullable String> textSupplier) {
        this(x, () -> topY, maxWidth, lineHeight, maxLines, fontScale, colorRgba8888, textSupplier);
    }

    public MenuTextBox(float x,
                       Supplier<Float> ySupplier,
                       float maxWidth,
                       float lineHeight,
                       int maxLines,
                       float fontScale,
                       int colorRgba8888,
                       Supplier<@Nullable String> textSupplier) {
        this.x = x;
        this.ySupplier = ySupplier;
        this.maxWidth = maxWidth;
        this.lineHeight = lineHeight;
        this.maxLines = maxLines;
        this.fontScale = fontScale;
        this.minFontScale = fontScale;
        this.colorRgba8888 = colorRgba8888;
        this.textSupplier = textSupplier;
    }

    public MenuTextBox verticalCenter() {
        centerVertically = true;
        return this;
    }

    public MenuTextBox minScale(float minScale) {
        minFontScale = Math.min(fontScale, Math.max(0.05f, minScale));
        return this;
    }

    @Override
    public void draw(WorldMenu menu) {
        String text = textSupplier.get();
        if (text == null || text.isEmpty() || maxLines <= 0) {
            return;
        }
        Font font = Window.defaultFont;
        float effectiveScale = resolveScale(font, text);

        float ratio = fontScale > 0f ? effectiveScale / fontScale : 1f;
        float stepY = lineHeight * ratio;
        float anchorY = ySupplier.get();
        float curY;
        if (centerVertically) {
            float capMidOffset = (font.descent() + font.leading() + font.ascent() * CAP_CENTER_RATIO) * effectiveScale;
            curY = anchorY + (lines.size() - 1) * 0.5f * stepY - capMidOffset;
        } else {
            curY = anchorY;
        }

        for (String line : lines) {
            if (!line.isEmpty()) {
                menu.drawText(x, curY, line, font, effectiveScale, colorRgba8888);
            }
            curY -= stepY;
        }
    }

    private float resolveScale(Font font, String text) {
        if (minFontScale >= fontScale) {
            collectLines(font, text, fontScale, true);
            return fontScale;
        }
        if (collectLines(font, text, fontScale, false)) {
            return fontScale;
        }
        float low = minFontScale;
        float high = fontScale;
        for (int i = 0; i < SCALE_FIT_STEPS; i++) {
            float mid = (low + high) * 0.5f;
            if (collectLines(font, text, mid, false)) {
                low = mid;
            } else {
                high = mid;
            }
        }
        if (collectLines(font, text, low, false)) {
            return low;
        }
        collectLines(font, text, minFontScale, true);
        return minFontScale;
    }

    private boolean collectLines(Font font, String text, float scale, boolean allowWordSplit) {
        lines.clear();
        int len = text.length();
        int paraStart = 0;
        for (int i = 0; i <= len; i++) {
            boolean isEscapedBreak = i + 1 < len && text.charAt(i) == '\\' && text.charAt(i + 1) == 'n';
            boolean isBreak = i == len || text.charAt(i) == '\n' || isEscapedBreak;
            if (!isBreak) {
                continue;
            }
            if (lines.size() >= maxLines) {
                return false;
            }
            if (i == paraStart) {
                lines.add("");
            } else if (!wrapParagraph(font, text, paraStart, i, scale, allowWordSplit)) {
                return false;
            }
            if (isEscapedBreak) {
                i++;
            }
            paraStart = i + 1;
        }
        return true;
    }

    private boolean wrapParagraph(Font font, String text, int start, int end, float scale, boolean allowWordSplit) {
        lineBuffer.setLength(0);
        float lineW = 0f;
        float spaceW = glyphWidth(font, ' ', scale);
        int wordStart = start;

        for (int i = start; i <= end; i++) {
            if (i < end && text.charAt(i) != ' ') {
                continue;
            }
            if (i == wordStart) {
                if (!lineBuffer.isEmpty() && lineW + spaceW <= maxWidth) {
                    lineBuffer.append(' ');
                    lineW += spaceW;
                }
                wordStart = i + 1;
                continue;
            }
            float wordW = measureRangeWidth(font, text, wordStart, i, scale);
            if (!lineBuffer.isEmpty()) {
                if (lineW + spaceW + wordW <= maxWidth) {
                    lineBuffer.append(' ').append(text, wordStart, i);
                    lineW += spaceW + wordW;
                    wordStart = i + 1;
                    continue;
                }
                if (!flushLine()) {
                    return false;
                }
                lineW = 0f;
            }
            if (wordW <= maxWidth) {
                lineBuffer.append(text, wordStart, i);
                lineW = wordW;
            } else {
                if (!allowWordSplit) {
                    return false;
                }
                lineW = appendWrappedWord(font, text, wordStart, i, scale);
                if (lineW < 0f) {
                    return false;
                }
            }
            wordStart = i + 1;
        }
        return lineBuffer.isEmpty() || flushLine();
    }

    private float appendWrappedWord(Font font, String text, int wordStart, int wordEnd, float scale) {
        float lineW = 0f;
        for (int c = wordStart; c < wordEnd; c++) {
            char ch = text.charAt(c);
            float cw = glyphWidth(font, ch, scale);
            if (!lineBuffer.isEmpty() && lineW + cw > maxWidth) {
                if (!flushLine()) {
                    return -1f;
                }
                lineW = 0f;
            }
            lineBuffer.append(ch);
            lineW += cw;
        }
        return lineW;
    }

    private boolean flushLine() {
        if (lines.size() >= maxLines) {
            lineBuffer.setLength(0);
            return false;
        }
        lines.add(lineBuffer.toString());
        lineBuffer.setLength(0);
        return true;
    }

    private float measureRangeWidth(Font font, CharSequence text, int start, int end, float scale) {
        float total = 0f;
        for (int i = start; i < end; i++) {
            total += glyphWidth(font, text.charAt(i), scale);
        }
        return total;
    }

    private float glyphWidth(Font font, char ch, float scale) {
        Font.Glyph glyph = font.getGlyph(ch);
        if (glyph == null) {
            glyph = font.unknownGlyph();
        }
        return glyph == null ? 0f : glyph.width() * scale;
    }
}
