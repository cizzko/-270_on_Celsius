package core.World.Creatures.Player.WorkbenchMenu;

import java.util.LinkedHashSet;
import java.util.Set;

import it.unimi.dsi.fastutil.shorts.Short2IntOpenHashMap;
import it.unimi.dsi.fastutil.shorts.ShortLinkedOpenHashSet;
import it.unimi.dsi.fastutil.shorts.ShortOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import org.jetbrains.annotations.Nullable;

import core.content.ItemStack;
import core.content.blocks.Workbench;
import core.content.items.Item;

import static core.Global.content;
import static core.Global.player;

public final class CraftNeeds {
    private static final int MAX_SUBCRAFT_DEPTH = 4;

    private CraftNeeds() {
    }

    public static Short2IntOpenHashMap countPlayerItems() {
        var counts = new Short2IntOpenHashMap();
        if (player == null) {
            return counts;
        }
        for (ObjectArrayList<ItemStack> line : player.items()) {
            for (ItemStack stack : line) {
                if (stack != null && stack.count() > 0) {
                    counts.addTo(stack.item().id, stack.count());
                }
            }
        }
        return counts;
    }

    public static int countItem(@Nullable Item item) {
        if (item == null || player == null) {
            return 0;
        }
        int total = 0;
        for (ObjectArrayList<ItemStack> line : player.items()) {
            for (ItemStack stack : line) {
                if (stack != null && stack.count() > 0 && stack.item().equals(item)) {
                    total += stack.count();
                }
            }
        }
        return total;
    }

    public static boolean canCraft(@Nullable Item target) {
        if (target == null || player == null) {
            return false;
        }
        if (target.requirements == null || target.requirements.length == 0) {
            return true;
        }
        var counts = countPlayerItems();
        for (ItemStack req : target.requirements) {
            if (req == null) {
                continue;
            }
            int have = counts.get(req.item().id);
            if (have < req.count()) {
                return false;
            }
        }
        return true;
    }

    public static void consumeForCraft(Item target) {
        if (target.requirements == null || player == null) {
            return;
        }
        ObjectArrayList<ObjectArrayList<ItemStack>> items = player.items();
        for (ItemStack req : target.requirements) {
            if (req == null || req.count() <= 0) {
                continue;
            }
            int remaining = req.count();
            for (int row = 0; row < items.size() && remaining > 0; row++) {
                ObjectArrayList<ItemStack> line = items.get(row);
                for (int col = 0; col < line.size() && remaining > 0; col++) {
                    ItemStack stack = line.get(col);

                    if (stack != null && stack.item().equals(req.item())) {
                        int take = Math.min(remaining, stack.count());
                        player.takeItem(row, col, take);
                        remaining -= take;
                    }
                }
            }
        }
    }

    public static LinkedHashSet<Item> collectRelevantKeys(@Nullable Item target) {
        LinkedHashSet<Item> result = new LinkedHashSet<>();
        if (target == null || target.requirements == null || target.requirements.length == 0 || player == null) {
            return result;
        }
        var counts = countPlayerItems();
        var visited = new ShortOpenHashSet();
        visited.add(target.id);

        for (ItemStack req : target.requirements) {
            if (req == null) {
                continue;
            }
            Item reqItem = req.item();
            int have = counts.get(reqItem.id);
            if (have < req.count()) {
                collectSubcraftMaterials(reqItem, counts, visited, 0, result);
            }
        }

        for (ItemStack req : target.requirements) {
            if (req == null) {
                continue;
            }
            if (counts.get(req.item().id) > 0) {
                result.add(req.item());
            }
        }
        return result;
    }

    private static void collectSubcraftMaterials(Item item, Short2IntOpenHashMap counts, ShortOpenHashSet visited, int depth, LinkedHashSet<Item> out) {
        if (depth >= MAX_SUBCRAFT_DEPTH || item.requirements == null || item.requirements.length == 0) {
            return;
        }
        if (!canCraftHere(item) || !visited.add(item.id)) {
            return;
        }
        for (ItemStack subReq : item.requirements) {
            if (subReq == null) {
                continue;
            }
            Item subItem = subReq.item();
            int have = counts.get(subItem.id);
            if (have > 0) {
                out.add(subItem);
            }
            if (have < subReq.count()) {
                collectSubcraftMaterials(subItem, counts, visited, depth + 1, out);
            }
        }
        visited.remove(item.id);
    }

    private static boolean canCraftHere(Item item) {
        if (item.createWith == null) {
            return true;
        }
        return item.createWith instanceof Workbench wb && WorkbenchLogic.nearbyWorkbench.containsKey(wb.tier);
    }
}
