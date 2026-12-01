package core.ui.world;

import java.util.function.BooleanSupplier;

public final class MenuButton implements WorldMenuPart {
    private final float x, y, w, h;
    private final Runnable onClick;
    private final BooleanSupplier enabled;

    public MenuButton(float x, float y, float w, float h, Runnable onClick) {
        this(x, y, w, h, () -> true, onClick);
    }

    public MenuButton(float x, float y, float w, float h, BooleanSupplier enabled, Runnable onClick) {
        this.x = x;
        this.y = y;
        this.w = w;
        this.h = h;
        this.enabled = enabled;
        this.onClick = onClick;
    }

    @Override
    public boolean handleInput(WorldMenu menu, float mousePxX, float mousePxY, boolean leftClicked, float scrollDelta) {
        if (!leftClicked || !enabled.getAsBoolean()) {
            return false;
        }
        if (mousePxX >= x && mousePxX <= x + w && mousePxY >= y && mousePxY <= y + h) {
            onClick.run();
            return true;
        }
        return false;
    }

    @Override
    public void draw(WorldMenu menu) {
    }
}
