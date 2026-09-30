package core;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

import core.World.WorldUtils;
import core.util.Commandline;
import core.util.Config;

import static core.Global.*;

public class AutoSaveController {
    private static long lastSaveTimestamp = System.currentTimeMillis();

    private static final DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy_MM_dd_HH-mm-ss")
            .localizedBy(Locale.getDefault());

    private static AutosaveScene scene;

    public static void setScene(AutosaveScene scene) {
        AutoSaveController.scene = scene;
    }

    public static boolean update() {
        try {
            if ((System.currentTimeMillis() - lastSaveTimestamp) / 1000 >= Config.getInt("AutosaveWorldFrequency", 60 * 60)) {
                lastSaveTimestamp = System.currentTimeMillis();
                requestSave();
                return true;
            }
        } catch (Exception t) {
            Application.log.error("Error during AutoSaveController update", t);
        }
        return false;
    }

    public static void autosave() {
        requestSave();
    }

    private static void requestSave() {
        try {
            if (scene != null) {
                if (!scene.running()) {
                    scene.start(AutoSaveController::saveToNewFile);
                } else {
                    Application.log.warn("Autosave request ignored: scene is already running");
                }
            } else {
                saveToNewFile();
            }
        } catch (Exception t) {
            Application.log.error("Failed to request autosave", t);
        }
    }

    public static boolean saveToNewFile() {
        try {
            LocalDateTime now = LocalDateTime.now()
                    .truncatedTo(ChronoUnit.MILLIS);

            Path saveFile = assets.workingDir().resolve("open_worl_" + now.format(formatter) + ".json");
            return WorldUtils.saveWorld(world, saveFile);
        } catch (Exception t) {
            Application.log.error("Failed to save to new file", t);
            Commandline.error("Failed to save to new file: " + t.getMessage(), t);
            return false;
        }
    }
}
