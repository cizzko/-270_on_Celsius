package core.ui.widget;

import java.util.ArrayList;

import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;

import core.g2d.Fill;
import core.graphic.Color;
import core.graphic.GuiDrawing;
import core.input.InputListener;
import core.math.MathUtil;
import core.math.Rectangle;
import core.ui.ClickListener;
import core.ui.ClickType;
import core.ui.Style;
import core.ui.Styles;

public final class Console extends Panel {
    private static final int FLAG_ZERO = GROUP_LAST_FLAG << 1;

    public static final float sliderWidth  = 8;
    public static final float sliderHeight = 30;

    private ArrayList<String> history = new ArrayList<>();
    private int historySize = 64;

    private int index;
    private float sliderY;

    public Console(@Nullable String id, Style.Panel style) {
        super(id, style);
        setFlag(FLAG_ZERO, true);

        addListener(new InputListener() {
            @Override
            public void onScroll(float xOffset, float yOffset) {
                int direction = -(int)Math.signum(yOffset);
                if (index + direction >= history.size() || index + direction < 0) {
                    return;
                }
                index += direction;
                computeSliderY();
            }
        });

        addListener(new ClickListener(GLFW.GLFW_MOUSE_BUTTON_1, ClickType.PRESS) {
            boolean scrolling;

            @Override
            protected void onPress(float mx, float my) {
                if (Rectangle.contains(x, y, 20, height, mx, my)) {
                    scrolling = true;
                }
            }

            @Override
            protected void onRelease(float x, float y) {
                scrolling = false;
            }

            @Override
            protected void onDrag(float mx, float my) {
                if (scrolling) {
                    sliderY = Math.clamp(my,
                            y+sliderHeight/2f,
                            y+height-sliderHeight/2f);
                    setFlag(FLAG_ZERO, false);
                    updateIndex(sliderValue());
                }
            }
        });
    }

    private void computeSliderY() {
        sliderY = MathUtil.lerp(y+height-sliderHeight/2f, y+sliderHeight/2f, (float)index/(history.size() - 1));
    }

    private void updateIndex(int i) {
        index = i;
    }

    private float sliderY() {
        if (isFlag(FLAG_ZERO)) {
            setFlag(FLAG_ZERO, false);
            sliderY = y+height-sliderHeight/2f;
        }
        return sliderY;
    }

    public int sliderValue() {
        float relativePos = (sliderY() - y) / (height-sliderHeight);
        relativePos = Math.clamp(relativePos, 0, 1);
        relativePos = 1f - relativePos;
        int cnt = history.size() - 1;
        if (cnt < 0)
            cnt = 0;
        return Math.round(relativePos * cnt + 0);
    }

    public Console add(String str) {
        if (history.size() >= historySize) {
            history.removeFirst();
        } else {
            index++;
        }
        history.add(str);
        return this;
    }

    @Override
    protected void drawThis() {
        super.drawThis();

        int begin = Math.max(0, index - historySize);
        int end = Math.min(history.size(), index + 1);
        int lineHeight = 30;
        int ox = 25;
        int oy = 20;
        float lineY = y + oy;
        for (String str : history.subList(begin, end).reversed()) {
            if (lineY + lineHeight >= y+height) {
                break;
            }

            GuiDrawing.drawText(x + ox, lineY, str, (str.startsWith("[ERROR]") || str.startsWith("  ") || str.contains("Exception") || str.contains("Error")) ? Color.red : Styles.TEXT_COLOR.rgba8888());
            lineY += lineHeight;
        }

        float sliderX = x + sliderWidth / 2f;
        float sliderY = sliderY();
        Fill.rect(sliderX, y, sliderWidth, height, Styles.DEFAULT_PANEL_COLOR);
        Fill.rect(sliderX, sliderY - sliderHeight / 2f, sliderWidth, sliderHeight, Styles.GRAY_BRIGHT);
    }

    public void clearHistory() {
        index = 0;
        history.clear();
        computeSliderY();
    }
}
