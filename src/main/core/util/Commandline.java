package core.util;

import java.util.concurrent.ConcurrentLinkedQueue;

import core.Window;
import core.g2d.Fill;
import core.g2d.Font;
import core.g2d.Render;
import core.g2d.StackfulRender;
import core.graphic.Color;
import core.graphic.GuiDrawing;
import core.math.Vector2f;
import core.ui.Styles;
import core.ui.Table;
import core.ui.widget.Console;
import core.ui.widget.TextField;
import core.ui.widget.Widgets;

import static core.Global.*;
import static org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE;
import static org.lwjgl.glfw.GLFW.GLFW_KEY_F5;
import static org.lwjgl.glfw.GLFW.GLFW_MOUSE_BUTTON_LEFT;

public class Commandline {

    static class DebugConsole extends Table {

        Console outputConsole;
        TextField textField;

        public DebugConsole() {
            super("Console");

            this.setTouchable(false);
            this.outputConsole = Widgets.console("Console");
            this.cell(this.textField = new TextField("Console", Styles.DEFAULT_TEXT_FIELD), c -> {
                c.widget.enterCallback = snippet -> JavaInterpreter.execute(snippet, this.outputConsole);
                c.fixedX(650);
                c.expandX();

                c.widget.style.background = Fill.cachedRect;
                c.widget.color.set(Styles.DIRTY_BLACK);
            });
            this.row();

            this.cell(this.outputConsole, c -> {
                c.padBottom(20);
                c.fixedX(650);
                c.fixedY(650);
                c.growY();
                c.expand();
            });
        }

        @Override
        protected void onSizeComplete() {
            x = parent.x();
            y = parent.y() + parent.height() - actualHeight;
        }

        void toggle() {
            uiScene.toggle(this);
            if (uiScene.contains(this)) {
                uiScene.setScrollFocus(textField);
                uiScene.setKeyboardFocus(textField);
            } else {
                uiScene.setKeyboardFocus(null);
                uiScene.setScrollFocus(null);
            }
        }
    }

    static final DebugConsole console = new DebugConsole();
    private static final ConcurrentLinkedQueue<String> PENDING_LOGS = new ConcurrentLinkedQueue<>();
    private static volatile boolean unreadError = false;

    public static void error(String msg) {
        error(msg, null);
    }

    public static void error(String msg, Exception t) {
        unreadError = true;
        if (msg != null && !msg.isEmpty()) {
            PENDING_LOGS.add("[ERROR] " + msg);
        }
        if (t != null) {
            PENDING_LOGS.add("  " + t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : ""));
            StackTraceElement[] trace = t.getStackTrace();
            if (trace != null) {
                int limit = Math.min(trace.length, 5);
                for (int i = 0; i < limit; i++) {
                    PENDING_LOGS.add("    at " + trace[i].getClassName() + "." + trace[i].getMethodName() +
                            "(" + trace[i].getFileName() + ":" + trace[i].getLineNumber() + ")");
                }
                if (trace.length > limit) {
                    PENDING_LOGS.add("    ... " + (trace.length - limit) + " more");
                }
            }
        }
    }

    public static void log(String msg) {
        if (msg != null) {
            PENDING_LOGS.add(msg);
        }
    }

    public static boolean isConsoleOpen() {
        return uiScene != null && uiScene.contains(console);
    }

    public static void toggle() {
        console.toggle();
        if (isConsoleOpen()) {
            unreadError = false;
        }
    }

    public static void inputUpdate() {
        String item;
        while ((item = PENDING_LOGS.poll()) != null) {
            console.outputConsole.add(item);
        }

        if (isConsoleOpen()) {
            if (input.justPressed(GLFW_KEY_F5) || input.justPressed(GLFW_KEY_ESCAPE)) {
                toggle();
                return;
            }
        } else {
            if ((Debug.debugLevel >= 3 || unreadError) && input.justPressed(GLFW_KEY_F5)) {
                toggle();
                return;
            }
        }

        if (unreadError && !isConsoleOpen() && input.justClicked(GLFW_MOUSE_BUTTON_LEFT)) {
            //todo магик циферки
            float x = 16f;
            float y = input.viewportHeight() - 28f;
            Vector2f m = input.mousePos();
            if (m.x >= x - 8 && m.x <= x + 35 && m.y >= y - 5 && m.y <= y + 25) {
                toggle();
            }
        }
    }

    public static void draw() {
        if (!unreadError || isConsoleOpen()) {
            return;
        }

        Font font = Styles.DEBUG_TEXT.font != null ? Styles.DEBUG_TEXT.font : Window.defaultFont;
        if (font == null) {
            return;
        }

        StackfulRender.z(Render.LAYER_DEBUG);
        StackfulRender.blending(Render.BLENDING_PREMUL);

        int color = Color.rgba8888(255, 255, 255, (int) ((0.15f + 0.80f * (0.5f + 0.5f * (float) Math.sin((System.currentTimeMillis() % 100000L) * 0.001 * 5.0))) * 255));

        GuiDrawing.drawTextUncached(font, 16f, input.viewportHeight() - 28f, "f5", color);
        StackfulRender.blending(Render.BLENDING_NORMAL);
    }
}
