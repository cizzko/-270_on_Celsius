package core.ui.world;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

public final class MenuTabs implements WorldMenuPart {
    public record Tab(float x, float y, float w, float h, BooleanSupplier available) {}

    private final List<Tab> tabs = new ArrayList<>();
    private final float markerOffsetX, markerOffsetY, markerW, markerH;
    private final int markerColor, unavailableColor;
    private final IntConsumer onTabChanged;

    private int activeIndex;

    public MenuTabs(float markerOffsetX, float markerOffsetY, float markerW, float markerH, int markerColor, int unavailableColor, IntConsumer onTabChanged) {
        this.markerOffsetX = markerOffsetX;
        this.markerOffsetY = markerOffsetY;
        this.markerW = markerW;
        this.markerH = markerH;
        this.markerColor = markerColor;
        this.unavailableColor = unavailableColor;
        this.onTabChanged = onTabChanged;
    }

    public MenuTabs addTab(float x, float y, float w, float h, BooleanSupplier available) {
        tabs.add(new Tab(x, y, w, h, available));
        return this;
    }

    public int activeIndex() {
        return activeIndex;
    }

    public void setActiveIndex(int index) {
        if (index < 0 || index >= tabs.size()) {
            return;
        }
        if (activeIndex != index) {
            activeIndex = index;
            onTabChanged.accept(activeIndex);
        }
    }

    public void validateActive() {
        if (activeIndex > 0 && (activeIndex >= tabs.size() || !tabs.get(activeIndex).available().getAsBoolean())) {
            setActiveIndex(0);
        }
    }

    @Override
    public boolean handleInput(WorldMenu menu, float mousePxX, float mousePxY, boolean leftClicked, float scrollDelta) {
        validateActive();
        if (!leftClicked) {
            return false;
        }
        for (int i = 0; i < tabs.size(); i++) {
            Tab tab = tabs.get(i);
            if (!tab.available().getAsBoolean()) {
                continue;
            }
            if (mousePxX >= tab.x && mousePxX <= tab.x + tab.w && mousePxY >= tab.y && mousePxY <= tab.y + tab.h) {
                setActiveIndex(i);
                return true;
            }
        }
        return false;
    }

    @Override
    public void draw(WorldMenu menu) {
        validateActive();
        if (activeIndex >= 0 && activeIndex < tabs.size()) {
            Tab active = tabs.get(activeIndex);
            menu.drawRect(active.x + markerOffsetX, active.y + markerOffsetY, markerW, markerH, markerColor);
        }
        for (Tab tab : tabs) {
            if (!tab.available().getAsBoolean()) {
                menu.drawRect(tab.x, tab.y, tab.w, tab.h, unavailableColor);
            }
        }
    }
}
