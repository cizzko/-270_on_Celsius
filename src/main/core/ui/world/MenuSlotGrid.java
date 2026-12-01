package core.ui.world;

import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

import org.jetbrains.annotations.Nullable;

import core.content.items.Item;
import core.g2d.Atlas;
import core.graphic.Color;

import static core.Global.atlas;

public final class MenuSlotGrid<T> implements WorldMenuPart {
    private static final long DOUBLE_CLICK_MS = 350L;

    private final float viewX, viewY, viewW, viewH;
    private final float startX, topY, cellW, cellH, cellBoxSize, worldIconSize;
    private final int columns;
    private final float scrollStep;
    private final Supplier<List<T>> itemsSupplier;
    private final Function<T, Item> itemExtractor;
    private final @Nullable String selectionRegionName;

    private float scrollbarX = -1f, scrollbarTrackMinY, scrollbarTrackMaxY, scrollbarW = 4f, scrollbarH = 20f;
    private int scrollbarColor = Color.rgba8888(160, 195, 255, 140);
    private int selectionBorderColor = Color.rgba8888(190, 225, 255, 235);
    private float selectionOffsetX, selectionOffsetY;
    private @Nullable Runnable onSelect;
    private @Nullable Runnable onActivate;

    private float scroll;
    private int selectedIdx = -1;
    private @Nullable T selectedEntry;
    private int lastClickedIdx = -1;
    private long lastClickMs;

    public MenuSlotGrid(float viewX, float viewY, float viewW, float viewH, float startX, float topY, int columns, float cellW, float cellH, float cellBoxSize, float worldIconSize,
                        @Nullable String selectionRegionName,
                        Supplier<List<T>> itemsSupplier,
                        Function<T, Item> itemExtractor) {

        this.viewX = viewX;
        this.viewY = viewY;
        this.viewW = viewW;
        this.viewH = viewH;
        this.startX = startX;
        this.topY = topY;
        this.columns = columns;
        this.cellW = cellW;
        this.cellH = cellH;
        this.cellBoxSize = cellBoxSize;
        this.worldIconSize = worldIconSize;
        this.selectionRegionName = selectionRegionName;
        this.itemsSupplier = itemsSupplier;
        this.itemExtractor = itemExtractor;
        this.scrollStep = 22f;
    }

    public MenuSlotGrid<T> scrollbar(float x, float trackMinY, float trackMaxY, float w, float h, int color) {
        scrollbarX = x;
        scrollbarTrackMinY = trackMinY;
        scrollbarTrackMaxY = trackMaxY;
        scrollbarW = w;
        scrollbarH = h;
        scrollbarColor = color;
        return this;
    }

    public MenuSlotGrid<T> selectionBorderColor(int color) {
        selectionBorderColor = color;
        return this;
    }

    public MenuSlotGrid<T> selectionOffset(float ox, float oy) {
        selectionOffsetX = ox;
        selectionOffsetY = oy;
        return this;
    }

    public MenuSlotGrid<T> onSelect(@Nullable Runnable action) {
        onSelect = action;
        return this;
    }

    public MenuSlotGrid<T> onActivate(@Nullable Runnable action) {
        onActivate = action;
        return this;
    }

    public int selectedIndex() {
        return selectedIdx;
    }

    private void clampSelection(@Nullable List<T> items) {
        if (items == null) {
            if (selectedIdx != -1 || selectedEntry != null) {
                selectedIdx = -1;
                selectedEntry = null;
                notifySelect();
            }
            return;
        }
        if (selectedEntry != null) {
            if (selectedIdx < 0 || selectedIdx >= items.size() || !items.get(selectedIdx).equals(selectedEntry)) {
                int found = items.indexOf(selectedEntry);
                selectedIdx = found;
                if (found < 0) {
                    selectedEntry = null;
                    notifySelect();
                }
            }
        } else if (selectedIdx >= items.size()) {
            selectedIdx = -1;
            notifySelect();
        }
    }

    public @Nullable T selectedEntry() {
        List<T> items = itemsSupplier.get();
        clampSelection(items);
        if (items == null || selectedIdx < 0 || selectedIdx >= items.size()) {
            return null;
        }
        return items.get(selectedIdx);
    }

    public void reset() {
        boolean changed = selectedIdx != -1 || selectedEntry != null;
        selectedIdx = -1;
        selectedEntry = null;
        lastClickedIdx = -1;
        lastClickMs = 0L;
        scroll = 0f;
        if (changed) {
            notifySelect();
        }
    }

    private void notifySelect() {
        if (onSelect != null) {
            onSelect.run();
        }
    }

    @Override
    public boolean handleInput(WorldMenu menu, float mousePxX, float mousePxY, boolean leftClicked, float scrollDelta) {
        List<T> items = itemsSupplier.get();
        clampSelection(items);
        float maxScroll = maxScroll(items);
        if (mousePxX >= viewX && mousePxX <= viewX + viewW && mousePxY >= viewY && mousePxY <= viewY + viewH) {
            scroll = Math.clamp(scroll - scrollDelta * scrollStep, 0f, maxScroll);
        } else {
            scroll = Math.clamp(scroll, 0f, maxScroll);
        }

        if (!leftClicked || items == null) {
            return false;
        }
        for (int i = 0; i < items.size(); i++) {
            int col = i % columns;
            int row = i / columns;
            float cellX = startX + col * cellW;
            float cellY = topY - row * cellH + scroll;
            if (isCellVisible(cellY) && mousePxX >= cellX && mousePxX <= cellX + cellBoxSize && mousePxY >= cellY && mousePxY <= cellY + cellBoxSize) {
                boolean selectionChanged = selectedIdx != i;
                selectedIdx = i;
                selectedEntry = items.get(i);
                if (selectionChanged) {
                    notifySelect();
                }
                long now = System.currentTimeMillis();
                if (onActivate != null && lastClickedIdx == i && now - lastClickMs <= DOUBLE_CLICK_MS) {
                    onActivate.run();
                    lastClickedIdx = -1;
                } else {
                    lastClickedIdx = i;
                    lastClickMs = now;
                }
                return true;
            }
        }
        return false;
    }

    @Override
    public void draw(WorldMenu menu) {
        List<T> items = itemsSupplier.get();
        clampSelection(items);
        if (items != null) {
            for (int i = 0; i < items.size(); i++) {
                int col = i % columns;
                int row = i / columns;
                float cellX = startX + col * cellW;
                float cellY = topY - row * cellH + scroll;
                if (!isCellVisible(cellY)) {
                    continue;
                }
                Item item = itemExtractor.apply(items.get(i));
                if (item != null) {
                    menu.drawIconFit(item.texture, cellX, cellY, cellBoxSize, cellBoxSize, worldIconSize, Color.white);
                }
            }

            if (selectedIdx >= 0) {
                int selCol = selectedIdx % columns;
                int selRow = selectedIdx / columns;
                float selY = topY - selRow * cellH + scroll;
                if (isCellVisible(selY)) {
                    float selX = startX + selCol * cellW;
                    if (selectionRegionName != null) {
                        Atlas.Region selTex = atlas.get(selectionRegionName);
                        menu.drawSprite(selTex, selX + selectionOffsetX, selY + selectionOffsetY, selTex.width(), selTex.height());
                    } else {
                        menu.drawRectBorder(selX, selY, cellBoxSize, cellBoxSize, 1.5f, selectionBorderColor);
                    }
                }
            }
        }

        float maxScroll = maxScroll(items);
        if (scrollbarX >= 0f && maxScroll > 0f) {
            float topThumbY = scrollbarTrackMaxY - scrollbarH;
            float trackSpan = Math.max(0f, topThumbY - scrollbarTrackMinY);
            float barY = topThumbY - (scroll / maxScroll) * trackSpan;
            menu.drawRect(scrollbarX, barY, scrollbarW, scrollbarH, scrollbarColor);
        }
    }

    private boolean isCellVisible(float cellY) {
        return cellY >= viewY && cellY + cellBoxSize <= viewY + viewH;
    }

    private float maxScroll(@Nullable List<T> items) {
        if (items == null || items.isEmpty()) {
            return 0f;
        }
        int totalRows = (items.size() + columns - 1) / columns;
        return Math.max(0f, (totalRows - 1) * cellH - (topY - viewY));
    }
}
