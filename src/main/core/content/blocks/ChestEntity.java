package core.content.blocks;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.SerializerProvider;
import core.World.Creatures.Player.Inventory.Inventory;
import core.graphic.GuiDrawing;
import core.content.ItemGrid;
import core.content.ItemStack;
import core.content.entity.BaseBlockEntity;
import core.g2d.Render;
import core.g2d.StackfulRender;
import core.math.Point2i;
import core.math.TmpShapes;

import java.io.IOException;

import static core.Global.*;
import static core.WorldCoordinates.toBlock;
import static core.WorldCoordinates.toWorld;
import static org.lwjgl.glfw.GLFW.GLFW_MOUSE_BUTTON_LEFT;

public class ChestEntity extends BaseBlockEntity<Chest> {
    public static final float MENU_X_OFFSET = toWorld(61);
    public static final float MENU_Y_OFFSET = toWorld(56);

    public static final int BORDER      = 10;
    public static final float CELL_SIZE = 54;

    private ItemStack[][] storage;
    private boolean isClicked;
    private Point2i draggedCell;

    private ItemStack[][] getStorage() {
        if (storage == null) {
            storage = new ItemStack[block.width][block.height];
        }
        return storage;
    }

    public ChestEntity(Chest block) {
        super(block);
    }

    private boolean inBounds(int i, int j) {
        return i >= 0 && i < block.width &&
               j >= 0 && j < block.height;
    }

    @Override
    public TransitionResult insertItem(ItemStack item) {
        return ItemGrid.tryAddTo(getStorage(), item);
    }

    @Override
    public void update() {
        if (isClicked) {
            var worldPos = input.mouseWorldPos();

            if (worldPos.x > x - MENU_X_OFFSET && worldPos.x < x + toWorld(109) &&
                         worldPos.y > y + MENU_Y_OFFSET && worldPos.y < y + toWorld(218)) {
                Point2i underMouse = getItemUnderMouse();
                if (inBounds(underMouse.x, underMouse.y) && getStorage()[underMouse.x][underMouse.y] != null) {
                    draggedCell = underMouse;
                }
            }

            if (!player.within(x, y, 3)) {
                isClicked = false;
            }
        }

        if (draggedCell != null) {
            if (input.clicked(GLFW_MOUSE_BUTTON_LEFT)) {
                ItemStack item = getStorage()[draggedCell.x][draggedCell.y];
                if (item != null) {
                    // TODO: ЗДЕСЬ НИКАКОГО РЕНДЕРА !!!! ДОЛЖЕН БЫТЬ СЛОТ "РУК" У ИГРОКА
                    // Point2i mousePos = input.mousePos();
                    // float uiScale = item.item().uiScale();
                    // Atlas.Region tex = item.item().texture;
                    // StackfulRender.draw(tex, mousePos.x - 15, mousePos.y - 15, tex.width() * uiScale, tex.height() * uiScale);
                }
            } else {
                // TODO
                // Point2i inventoryUMB = Inventory.getFocusedItemIdx();
                // if (inventoryUMB != null && player.getItem(inventoryUMB) == null) {
                //     ItemGrid.moveTo(getStorage(), player.items(), draggedCell, inventoryUMB);
                // }
                // draggedCell = null;
            }
        }
    }

    @Override
    public void drawGui() {
        if (!isClicked) {
            return;
        }

        StackfulRender.pushState(() -> {
            var worldPos = TmpShapes.v1d
                    .set(x - MENU_X_OFFSET, y + MENU_Y_OFFSET);
            var screenPos = TmpShapes.v1f;
            camera.projectTo(worldPos, screenPos);
            float sx = screenPos.x;
            float sy = screenPos.y;

            StackfulRender.z(Render.LAYER_GUI);
            StackfulRender.draw(atlas.get("UI/GUI/inventory/chestInventory"), sx, sy);
            var storage = getStorage();
            for (int x = 0; x < storage.length; x++) {
                var line = storage[x];
                for (int y = 0; y < line.length; y++) {
                    var itemStack = line[y];
                    if (itemStack != null) {
                        GuiDrawing.drawItemStack(BORDER + sx + x * CELL_SIZE, BORDER + sy + y * CELL_SIZE, itemStack);
                    }
                }
            }
        });
    }

    @Override
    public void onMouseClick() {
        isClicked = !isClicked;
    }

    @Override
    public void serialize(JsonGenerator gen, SerializerProvider provider) throws IOException {
        gen.writeStartObject();
        if (storage != null) {
            gen.writeFieldName("storage");
            gen.writeObject(storage);
        }
        gen.writeEndObject();
    }

    @Override
    public void deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        assert p.currentToken() == JsonToken.START_OBJECT;

        JsonToken t;
        while ((t = p.nextToken()) != null) {
            if (t == JsonToken.END_OBJECT) {
                break;
            }
            if (t == JsonToken.FIELD_NAME && "storage".equals(p.currentName())) {
                p.nextToken();
                storage = ctxt.readValue(p, ItemStack[][].class);
            }
        }

        assert p.currentToken() == JsonToken.END_OBJECT;
    }

    private Point2i getItemUnderMouse() {
        var worldPos = input.mouseWorldPos();
        return new Point2i(
                toBlock((worldPos.x - (x - MENU_X_OFFSET)) / CELL_SIZE),
                toBlock((worldPos.y - (y + MENU_Y_OFFSET)) / CELL_SIZE));
    }
}
