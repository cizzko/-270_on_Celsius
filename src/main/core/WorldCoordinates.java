package core;

import core.graphic.GuiDrawing;

import static java.lang.Math.floor;

public final class WorldCoordinates {
    private WorldCoordinates() {}

    public static final float BLOCK_SIZE = GuiDrawing.blockSize;
    public static final float INV_BLOCK_SIZE = 1.0f / BLOCK_SIZE;

    /// Допуск для полуоткрытых диапазонов клеток AABB.
    /// Должен быть больше остатка float-коллизий (~1e-7) и меньше FLOOR_EPS.
    public static final float BLOCK_EPS = 1e-5f;
    /// Вертикальный допуск контакта с полом.
    public static final float FLOOR_EPS = 1e-4f;

    public static float toPixels(float world) { return world * BLOCK_SIZE; }

    public static float toWorld(float pixels) { return pixels * INV_BLOCK_SIZE; }

    public static short toBlock(float world) { return (short) floor(world); }
    public static short toBlock(double world) { return (short) floor(world); }

    /// Первая клетка, с которой AABB имеет положительное пересечение (с допуском).
    public static short toBlockMin(double world) { return toBlock(world + BLOCK_EPS); }
    /// Последняя клетка (включительно), с которой AABB имеет положительное пересечение.
    public static short toBlockMax(double world) { return toBlock(world - BLOCK_EPS); }

    public static float toOffset(double world) { return (float) (world - floor(world)); }
}
