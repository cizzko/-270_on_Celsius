package core.World.Creatures.Player.WorkbenchMenu;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.jetbrains.annotations.Nullable;

import core.Application;
import core.World.Creatures.Player.Inventory.Inventory;
import core.content.ItemStack;
import core.content.blocks.Workbench;
import core.content.creatures.ItemEntity;
import core.content.entity.comp.InventoryComponent;
import core.content.items.Item;
import core.graphic.Color;
import core.graphic.GuiDrawing;
import core.graphic.ShadowMap;
import core.math.TmpShapes;
import core.ui.world.MenuItemPreview;
import core.ui.world.MenuRequirements;
import core.ui.world.MenuSlotGrid;
import core.ui.world.MenuTextBox;
import core.ui.world.WorldMenu;

import static core.Global.content;
import static core.Global.player;
import static core.WorldCoordinates.toWorld;

public final class WorkbenchLogic {
    private static final int IN_ROW = 5;
    private static final float MENU_TARGET_HEIGHT = 188f;
    private static final int MENU_BLOCK_OFFSET_Y = 2;
    private static final int RAIL_PLAYER_OFFSET_X = 3;
    private static final int RAIL_BLOCK_OFFSET_Y = 0;
    private static final float MENU_TO_RAIL_GAP_PX = 16f;

    private static final int TITLE_COLOR = Color.rgba8888(235, 242, 255, 255);
    private static final int DESC_COLOR = Color.rgba8888(210, 225, 250, 240);

    public static final EnumMap<Workbench.Tier, Workbench> nearbyWorkbench = new EnumMap<>(Workbench.Tier.class);

    private static boolean inventoryWasOpenBeforeMenu;

    private static final MenuSlotGrid<Item> grid = new MenuSlotGrid<>(2f, 4f, 313f, 222f, 14.5f, 170f, IN_ROW, 60f, 59f, 48f, GuiDrawing.itemSize, null, WorkbenchLogic::getCurrentItems, item -> item)
            .scrollbar(308f, 12f, 218f, 3f, 24f, Color.rgba8888(170, 205, 255, 145))
            .onSelect(Inventory::onWorkbenchChanged)
            .onActivate(WorkbenchLogic::craftSelected);

    private static final WorldMenu menu = new WorldMenu("UI/GUI/workbenchMenu/menuPanel", MENU_TARGET_HEIGHT)
            .beamOrigin(() -> player == null ? null : ItemEntity.linkStart(player))
            .add(grid)
            .add(new MenuItemPreview(327f, 174.425f, GuiDrawing.itemSize, WorkbenchLogic::getSelectedItem, WorkbenchLogic::craftSelected))
            .add(new MenuTextBox(373f, 194f, 92f, 22f, 2, 1.25f, TITLE_COLOR, WorkbenchLogic::selectedTitle).verticalCenter().minScale(0.62f))
            .add(new MenuRequirements(327f, 113f, 44f, 47f, GuiDrawing.itemSize, 3, 2, WorkbenchLogic::getSelectedItem, CraftNeeds::countItem))
            .add(new MenuTextBox(327f, WorkbenchLogic::descriptionTopY, 138f, 16.5f, 4, 0.65f, DESC_COLOR, WorkbenchLogic::selectedDescription));

    private WorkbenchLogic() {
    }

    public static boolean isOpen() {
        return menu.isOpen();
    }

    public static double defaultMenuBlockX() {
        return targetRailMinX() - toWorld(MENU_TO_RAIL_GAP_PX) - menu.worldWidth();
    }

    public static double centeredMenuBlockX() {
        player.hitboxTo(TmpShapes.aabb1);
        return TmpShapes.aabb1.centerX() - menu.worldWidth() * 0.5;
    }

    public static double targetMenuBlockX() {
        return Inventory.hasCompactVisible() ? defaultMenuBlockX() : centeredMenuBlockX();
    }

    public static boolean overlapsDefaultMenu(int blockX, int blockY, int worldItemSizePx) {
        double menuMinX = defaultMenuBlockX();
        double menuMaxX = menuMinX + menu.worldWidth();
        double menuMinY = targetMenuBlockY();
        double menuMaxY = menuMinY + menu.worldHeight();
        double itemSize = toWorld(worldItemSizePx);
        return blockX + itemSize > menuMinX && blockX < menuMaxX
                && blockY + itemSize > menuMinY && blockY < menuMaxY;
    }

    public static int targetMenuBlockY() {
        return player.blockY() + MENU_BLOCK_OFFSET_Y;
    }

    public static int targetRailMinX() {
        return player.blockX() + RAIL_PLAYER_OFFSET_X;
    }

    public static int targetRailMinY() {
        return targetMenuBlockY() + RAIL_BLOCK_OFFSET_Y;
    }

    public static @Nullable Item getSelectedItem() {
        return menu.isOpen() ? grid.selectedEntry() : null;
    }

    public static boolean isMouseOverMenu() {
        return player != null && !Inventory.isFrozen() && menu.isMouseOver();
    }

    public static void updateInput() {
        if (Inventory.isFrozen() || !menu.isOpen() || player == null) {
            return;
        }
        menu.update(targetMenuBlockX(), targetMenuBlockY());
    }

    public static void draw() {
        if (!menu.isOpen() || player == null || Inventory.isFrozen()) {
            return;
        }
        menu.draw();
    }

    public static void splatLinkLight(ShadowMap.Emitter out) {
        if (!menu.isOpen() || player == null || Inventory.isFrozen()) {
            return;
        }
        menu.splatBeamsLight(out);
    }

    private static @Nullable String selectedTitle() {
        Item item = getSelectedItem();
        return item == null ? null : item.getName();
    }

    private static float descriptionTopY() {
        Item item = getSelectedItem();
        if (item != null && item.requirements != null && item.requirements.length > 3) {
            return 48f;
        }
        return 95f;
    }

    private static @Nullable String selectedDescription() {
        Item item = getSelectedItem();
        return item == null ? null : item.getDescription();
    }

    private static List<Item> getCurrentItems() {
        Set<Item> unique = new LinkedHashSet<>(content.getCraftsFor(null));
        for (Workbench.Tier tier : Workbench.Tier.values()) {
            Workbench wb = nearbyWorkbench.get(tier);
            if (wb != null) {
                List<Item> wbCrafts = content.getCraftsFor(wb);
                if (wbCrafts != null) {
                    unique.addAll(wbCrafts);
                }
            }
        }
        return new ArrayList<>(unique);
    }

    private static void craftSelected() {
        Item item = getSelectedItem();
        if (player == null || !CraftNeeds.canCraft(item)) {
            return;
        }
        ItemStack crafted = new ItemStack(item, item.createCount);
        InventoryComponent.TransitionResult stat = player.addItem(crafted);
        if (stat == InventoryComponent.TransitionResult.MOVE
                || (stat == InventoryComponent.TransitionResult.PARTIAL_MOVE && crafted.isEmpty())) {
            CraftNeeds.consumeForCraft(item);
            Inventory.onWorkbenchChanged();
        } else {
            Application.log.warn("Failed to add crafted item {} ({})", item.key, stat);
        }
    }

    public static void toggleBuildMenu() {
        setOpen(!menu.isOpen());
    }

    public static void closeBuildMenu() {
        setOpen(false);
    }

    public static void resetState() {
        setOpen(false);
        nearbyWorkbench.clear();
        grid.reset();
        inventoryWasOpenBeforeMenu = false;
    }

    public static void setOpen(boolean open) {
        if (menu.isOpen() == open) {
            return;
        }
        if (open) {
            inventoryWasOpenBeforeMenu = Inventory.inventoryOpen;
            grid.reset();
            menu.setOpen(true);
            if (!Inventory.inventoryOpen) {
                Inventory.setOpen(true);
            } else {
                Inventory.onWorkbenchChanged();
            }
            if (player != null) {
                menu.openAt(targetMenuBlockX(), targetMenuBlockY());
            } else {
                menu.openAt(0, 0);
            }
        } else {
            menu.close();
            if (!inventoryWasOpenBeforeMenu) {
                Inventory.setOpen(false);
            } else {
                Inventory.onWorkbenchChanged();
            }
        }
        ShadowMap.setDirty(true);
    }
}
