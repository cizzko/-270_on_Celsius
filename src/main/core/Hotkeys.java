package core;

import org.lwjgl.glfw.GLFW;

import core.World.Creatures.Player.WorkbenchMenu.WorkbenchLogic;
import core.ui.menu.Pause;
import core.ui.widget.Dialog;
import core.util.Commandline;
import core.util.Config;
import core.util.Debug;

import static core.Global.*;
import static core.Window.windowFocused;
import static org.lwjgl.glfw.GLFW.GLFW_MOUSE_BUTTON_LEFT;

public final class Hotkeys {
    public static void inputUpdate() {
        if (Global.input.justPressed(GLFW.GLFW_KEY_F11)) {
            Window.toggleFullscreen();
        }
        //todo вообще для тестов добавил, но оказалось удобно, надо кнопку подобрать
        if (Global.input.justPressed(GLFW.GLFW_KEY_F12)) {
            try {
                AutoSaveController.autosave();
            } catch (Exception t) {
                Application.log.error(t);
            }
        }
        if (Debug.debugLevel > 0 && Global.input.pressed(GLFW.GLFW_KEY_Z)) { // Z+(скролл вверх/вниз)
            if (input.scrollDelta() > 0) {
                camera.setZoom(camera.zoom() * 1.1f);
            } else if (input.scrollDelta() < 0) {
                camera.setZoom(camera.zoom() / 1.1f);
            }
        }
    }

    public static void updateHotkeys(PlayGameScene scene) {
        Pause pauseMenu = UIMenus.pause();
        if (Global.input.justPressed(GLFW.GLFW_KEY_ESCAPE)) {
            if (Commandline.isConsoleOpen()) {
                Commandline.toggle();
                return;
            }
            Dialog closed = uiScene.closeTopmost();
            if (closed != null) {
                if (closed == pauseMenu) {
                    scene.setPaused(false);
                }
                return;
            }
            if (WorkbenchLogic.isOpen()) {
                WorkbenchLogic.closeBuildMenu();
                return;
            }
            boolean toggle = pauseMenu.toggle();
            if (toggle) {
                uiScene.setFocus(pauseMenu);
            }
            scene.setPaused(toggle);
        } else {
            if (scene.isPaused()) {
                return;
            }

            if (!windowFocused && Config.getBoolean("Autopause")) {
                UIMenus.pause().show();
                scene.setPaused(true);
            }
        }

    }
}
