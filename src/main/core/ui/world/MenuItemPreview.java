package core.ui.world;

import java.util.function.Supplier;

import org.jetbrains.annotations.Nullable;

import core.content.items.Item;
import core.graphic.Color;

public final class MenuItemPreview implements WorldMenuPart {
    private final float x, y, worldIconSize;
    private final Supplier<@Nullable Item> itemSupplier;
    private final Runnable onClick;

    public MenuItemPreview(float x, float y, float worldIconSize, Supplier<@Nullable Item> itemSupplier, Runnable onClick) {
        this.x = x;
        this.y = y;
        this.worldIconSize = worldIconSize;
        this.itemSupplier = itemSupplier;
        this.onClick = onClick;
    }

    @Override
    public boolean handleInput(WorldMenu menu, float mousePxX, float mousePxY, boolean leftClicked, float scrollDelta) {
        if (!leftClicked || itemSupplier.get() == null) {
            return false;
        }
        float boxSize = menu.worldPixelsToLayout(worldIconSize);
        if (mousePxX >= x && mousePxX <= x + boxSize && mousePxY >= y && mousePxY <= y + boxSize) {
            onClick.run();
            return true;
        }
        return false;
    }

    @Override
    public void draw(WorldMenu menu) {
        Item item = itemSupplier.get();
        if (item == null) {
            return;
        }
        float boxSize = menu.worldPixelsToLayout(worldIconSize);
        menu.drawIconFit(item.texture, x, y, boxSize, boxSize, worldIconSize, Color.white);
    }
}
