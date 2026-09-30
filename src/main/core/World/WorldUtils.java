package core.World;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ThreadLocalRandom;

import core.Application;
import core.Global;
import core.World.Creatures.Physics;
import core.WorldCoordinates;
import core.content.ItemStack;
import core.content.creatures.Creature;
import core.content.creatures.ItemEntity;
import core.content.entity.CreatureEntity;
import core.content.structures.Structure;
import core.math.Point2i;
import core.util.Config;

import static core.Global.*;
import static core.World.World.findSurfaceY;
import static core.World.WorldGenerator.WorldGeneratorConstants.COPY_SIZE;
import static core.WorldCoordinates.toWorld;

public class WorldUtils {

    public static int mirrorPos(int x) {
        int rightBorder = (world.sizeX - COPY_SIZE);
        int leftBorder = COPY_SIZE;
        int dx = rightBorder - leftBorder;

        if (x > rightBorder) {
            return x - dx;
        } else if (x < leftBorder) {
            return x + dx;
        }
        return x;
    }

    /// @return абсолютное значение в блоках от игрока до мыши
    public static int getDistanceToMouse() {
        Point2i blockPos = input.mouseBlockPos();
        return Math.abs(player.blockX() - blockPos.x) + Math.abs(player.blockY() - blockPos.y);
    }

    public static int getDistanceBetweenBlocks(Point2i mainPoint, Point2i secondPoint) {
        return Math.abs(mainPoint.x - secondPoint.x) + Math.abs(mainPoint.y - secondPoint.y);
    }

    /// @param spawnRules предохраняет от спавна в потенциально опасном для логики отрезке COPY_SIZE*2
    public static <E extends CreatureEntity> E spawn(Creature entity, boolean spawnRules) {
        int bx;
        if (!spawnRules) {
            bx = ThreadLocalRandom.current().nextInt(0, world.sizeX);
        } else {
            bx = Math.clamp(ThreadLocalRandom.current().nextInt(0, world.sizeX), COPY_SIZE * 2, world.sizeX - COPY_SIZE * 2);
        }
        return spawn0(entity, bx);
    }

    public static ItemEntity dropItem(ItemStack itemStack, double x, double y) {
        double rx = x + ThreadLocalRandom.current().nextFloat(0.15f, 0.3f);
        double ry = y + ThreadLocalRandom.current().nextFloat(0.1f, 0.25f);
        return spawnItemEntity(itemStack, rx, ry);
    }

    public static ItemEntity spawnItemEntity(ItemStack itemStack, double x, double y) {
        short id = Global.entityPool.acquireId();
        var ent = new ItemEntity(itemStack);

        ent.setId(id);
        ent.setPosition(x, y);
        ent.init();

        Global.entityPool.add(ent);
        return ent;
    }

    private static <E extends CreatureEntity> E spawn0(Creature entity, double bx) {
        double wy = findSurfaceY(WorldCoordinates.toBlock(bx), 5) + 1;

        var tex = entity.texture;
        if (Physics.checkIntersection(bx, wy, toWorld(tex.width()), toWorld(tex.height()))) {
            Application.log.warn("Unable spawning at: ({}, {})", bx, wy);
            return spawn0(entity, bx + 1);
        }

        @SuppressWarnings("unchecked")
        var ent = (E) entity.create(bx, wy);
        return ent;
    }

    public static boolean checkPlaceRules(int x, int y, Structure structure) {
        for (Structure.Part p : structure.blocks) {
            if (!world.checkPlaceRules(x + p.offsetX, y + p.offsetY, p.block())) {
                return false;
            }
        }
        return true;
    }

    public static void setStructure(int x, int y, Structure tree) {
        // if (!checkPlaceRules(x, y, tree)) {
        //     return;
        // }
        for (Structure.Part p : tree.blocks) {
            world.set(x + p.offsetX, y + p.offsetY, p.block(), false);
        }
    }

    public static boolean saveWorld(World world, Path file) {
        if (world == null || file == null) {
            Application.log.error("Failed to save world: world or file is null");
            return false;
        }
        Path tmpFile = null;
        try {
            Path parent = file.getParent();
            if (parent != null && Files.notExists(parent)) {
                Files.createDirectories(parent);
            }
            tmpFile = file.resolveSibling(file.getFileName().toString() + ".tmp");
            Config.json.writeValue(tmpFile.toFile(), world);

            if (!Files.exists(tmpFile) || Files.size(tmpFile) == 0) {
                throw new IOException("Save verification failed: temp file is missing or empty (" + tmpFile + ")");
            }

            try {
                Files.move(tmpFile, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmpFile, file, StandardCopyOption.REPLACE_EXISTING);
            }

            if (!Files.exists(file) || Files.size(file) == 0) {
                throw new IOException("Save verification failed: destination file is missing or empty (" + file + ")");
            }
            return true;
        } catch (Exception e) {
            Application.log.error("Failed to write world to file '{}'", file, e);
            if (tmpFile != null) {
                try {
                    Files.deleteIfExists(tmpFile);
                } catch (Exception ignored) {}
            }
            return false;
        }
    }

    public static World loadWorld(Path file) {
        return null;
    }
}
