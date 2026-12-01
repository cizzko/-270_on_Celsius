package core.ui.world;

public interface WorldMenuPart {
    default boolean handleInput(WorldMenu menu, float mousePxX, float mousePxY, boolean leftClicked, float scrollDelta) {
        return false;
    }

    void draw(WorldMenu menu);
}
