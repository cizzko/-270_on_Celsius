package core.ui.world;

import java.util.function.Supplier;
import java.util.function.ToIntFunction;

import org.jetbrains.annotations.Nullable;

import core.Window;
import core.content.ItemStack;
import core.content.items.Item;
import core.g2d.Atlas;
import core.graphic.Color;

public final class MenuRequirements implements WorldMenuPart {
    private static final int AVAILABLE_BORDER = Color.rgba8888(31, 37, 77, 210);
    private static final int MISSING_BORDER = Color.rgba8888(55, 62, 95, 145);
    private static final int MISSING_ITEM_TINT = Color.rgba8888(135, 140, 155, 130);
    private static final int COUNT_COLOR = Color.rgba8888(225, 236, 255, 240);
    private static final int MISSING_COUNT_COLOR = Color.rgba8888(165, 175, 195, 180);

    private final float x, topY, slotSize, slotStep, worldIconSize;
    private final int columns, maxRows;
    private final Supplier<@Nullable Item> itemSupplier;
    private final ToIntFunction<Item> availableCountSupplier;

    public MenuRequirements(float x, float topY, float slotSize, float slotStep, float worldIconSize, int columns, int maxRows, Supplier<@Nullable Item> itemSupplier, ToIntFunction<Item> availableCountSupplier) {
        this.x = x;
        this.topY = topY;
        this.slotSize = slotSize;
        this.slotStep = slotStep;
        this.worldIconSize = worldIconSize;
        this.columns = columns;
        this.maxRows = maxRows;
        this.itemSupplier = itemSupplier;
        this.availableCountSupplier = availableCountSupplier;
    }

    @Override
    public void draw(WorldMenu menu) {
        Item selected = itemSupplier.get();
        if (selected == null || selected.requirements == null || selected.requirements.length == 0) {
            return;
        }
        int maxSlots = columns * maxRows;
        int drawn = 0;

        for (int i = 0; i < selected.requirements.length && drawn < maxSlots; i++) {
            ItemStack req = selected.requirements[i];
            if (req == null) {
                continue;
            }
            int col = drawn % columns;
            int row = drawn / columns;
            float sx = x + col * slotStep;
            float sy = topY - row * slotStep;

            int have = availableCountSupplier.applyAsInt(req.item());
            boolean enough = have >= req.count();

            menu.drawRectBorder(sx, sy, slotSize, slotSize, 1.2f, enough ? AVAILABLE_BORDER : MISSING_BORDER);

            Atlas.Region tex = req.item().texture;
            float scale = menu.fitIconScale(tex, worldIconSize);
            float iw = tex.width() * scale;
            float ih = tex.height() * scale;
            float ix = sx + (slotSize - iw) * 0.5f;
            float iy = sy + (slotSize - ih) * 0.5f;
            menu.drawSprite(tex, ix, iy, iw, ih, enough ? Color.white : MISSING_ITEM_TINT);

            if (req.count() > 1) {
                String countText = req.count() > 99 ? "99+" : String.valueOf(req.count());
                menu.drawTextRaw(ix, iy, countText, Window.defaultFont, menu.worldPixelsToLayout(1f),
                        enough ? COUNT_COLOR : MISSING_COUNT_COLOR);
            }
            drawn++;
        }
    }
}
