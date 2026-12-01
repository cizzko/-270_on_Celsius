package core.World.Creatures.Player.WorkbenchMenu;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import org.jetbrains.annotations.Nullable;

import core.content.ItemStack;
import core.content.blocks.Workbench;
import core.content.items.Item;

import static core.Global.player;

public final class CraftNeeds {
    private static final int MAX_SUBCRAFT_DEPTH = 4;

    private CraftNeeds() {
    }

    public static Map<String, Integer> countPlayerItems() {
        Map<String, Integer> counts = new HashMap<>();
        if (player == null) {
            return counts;
        }
        ObjectArrayList<ObjectArrayList<ItemStack>> items = player.items();
        for (ObjectArrayList<ItemStack> line : items) {
            for (ItemStack stack : line) {
                if (stack != null && stack.count() > 0) {
                    counts.merge(stack.item().key, stack.count(), Integer::sum);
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
        ObjectArrayList<ObjectArrayList<ItemStack>> items = player.items();
        for (ObjectArrayList<ItemStack> line : items) {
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
        Map<String, Integer> counts = countPlayerItems();
        for (ItemStack req : target.requirements) {
            if (req == null) {
                continue;
            }
            int have = counts.getOrDefault(req.item().key, 0);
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

    public static Set<String> collectRelevantKeys(@Nullable Item target) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        if (target == null || target.requirements == null || target.requirements.length == 0 || player == null) {
            return result;
        }
        Map<String, Integer> counts = countPlayerItems();
        Set<String> visited = new HashSet<>();
        visited.add(target.key);

        for (ItemStack req : target.requirements) {
            if (req == null) {
                continue;
            }
            Item reqItem = req.item();
            int have = counts.getOrDefault(reqItem.key, 0);
            if (have < req.count()) {
                collectSubcraftMaterials(reqItem, counts, visited, 0, result);
            }
        }

        for (ItemStack req : target.requirements) {
            if (req == null) {
                continue;
            }
            String key = req.item().key;
            if (counts.getOrDefault(key, 0) > 0) {
                result.add(key);
            }
        }
        return result;
    }

    private static void collectSubcraftMaterials(Item item, Map<String, Integer> counts, Set<String> visited, int depth, LinkedHashSet<String> out) {
        if (depth >= MAX_SUBCRAFT_DEPTH || item.requirements == null || item.requirements.length == 0) {
            return;
        }
        if (!canCraftHere(item) || !visited.add(item.key)) {
            return;
        }
        for (ItemStack subReq : item.requirements) {
            if (subReq == null) {
                continue;
            }
            Item subItem = subReq.item();
            int have = counts.getOrDefault(subItem.key, 0);
            if (have > 0) {
                out.add(subItem.key);
            }
            if (have < subReq.count()) {
                collectSubcraftMaterials(subItem, counts, visited, depth + 1, out);
            }
        }
        visited.remove(item.key);
    }

    private static boolean canCraftHere(Item item) {
        if (item.createWith == null) {
            return true;
        }
        return item.createWith instanceof Workbench wb && WorkbenchLogic.nearbyWorkbench.containsKey(wb.tier);
    }
}
