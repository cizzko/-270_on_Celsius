package core.World.Creatures.Player.Inventory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.random.RandomGenerator;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntComparator;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.shorts.ShortArrays;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import core.Time;
import core.World.Creatures.Physics;
import core.World.Creatures.Player.WorkbenchMenu.CraftNeeds;
import core.World.Creatures.Player.WorkbenchMenu.WorkbenchLogic;
import core.World.WorldUtils;
import core.WorldPart;
import core.content.ItemStack;
import core.content.blocks.Block;
import core.content.creatures.ItemEntity;
import core.content.creatures.PlayerEntity;
import core.content.items.Item;
import core.content.items.ItemBlock;
import core.g2d.Atlas;
import core.g2d.StackfulRender;
import core.graphic.ShadowMap;
import core.graphic.WorldDrawing;
import core.math.Point2i;
import core.math.Vector2d;
import core.util.Config;
import core.util.FixedBitset;

import static core.Global.*;
import static core.World.WorldUtils.getDistanceToMouse;
import static core.WorldCoordinates.toWorld;
import static core.graphic.Color.rgba8888;
import static org.lwjgl.glfw.GLFW.GLFW_KEY_TAB;
import static org.lwjgl.glfw.GLFW.GLFW_MOUSE_BUTTON_LEFT;
import static org.lwjgl.glfw.GLFW.GLFW_MOUSE_BUTTON_RIGHT;

// TODO перетаскивание предметов должно учитывать коллизию с миром, т.е. никакого перетаскивания в блоки
//  размер инвентаря фиксирован и новые предметы(>42) пропадут
public class Inventory {
    public static boolean inventoryOpen = false;

    private static volatile boolean frozen;
    private static final boolean buildGrid = Config.getBoolean("BuildGrid");

    private static final int VISIBLE_COLUMNS = 6;
    private static final int VISIBLE_ROWS = 5;
    private static final int COMPACT_COLUMNS = 2;
    private static final int COMPACT_ROWS = 4;
    private static final int COMPACT_CAPACITY = COMPACT_COLUMNS * COMPACT_ROWS;
    private static final int START_Y_OFFSET = 4;
    private static final int HORIZONTAL_OFFSET = 1;
    private static final int SEARCH_RADIUS = 20;
    private static final float FOLLOW_SPEED = 0.1f;
    private static final float LEAVE_SPEED = 0.1f;

    private static final float MAX_HOLD_DISTANCE = 10f;
    private static final int MAX_PLACEMENT_VERTICAL = 15;
    private static final int MAX_PLACEMENT_HORIZONTAL = 20;

    private static float animationPhase = 0f;
    private static final float ANIMATION_PERIOD_TICKS = Time.ONE_SECOND / 0.45f;
    private static final float MAX_DROP_SPEED = 1.5f;
    private static final float MIN_DROP_RADIAL_SPEED = 0.4f;
    private static final int DROP_GRACE_TICKS = 15;

    private static int scrollOffset = 0;

    private static final ArrayList<ItemStack> allItems = new ArrayList<>();
    private static final ArrayList<Point2i> allSlots = new ArrayList<>();
    private static final ArrayList<ActiveEntity> activeEntities = new ArrayList<>();
    private static final ArrayList<Integer> display = new ArrayList<>();
    private static final ArrayList<Point2i> targets = new ArrayList<>();

    private static final Map<String, Integer> pinned = new LinkedHashMap<>();
    private static final Int2IntOpenHashMap candidateByItem = new Int2IntOpenHashMap();
    private static final Map<String, Point2i> relCell = new HashMap<>();
    private static int lastScroll = 0;
    private static long lastSig = 0;
    private static long lastStackSig = 0;
    private static boolean dynamicLightActive;

    private static final int[][] DIRS = {{0, 1}, {0, -1}, {1, 0}, {-1, 0}};

    private static final int SEARCH_DIAMETER = SEARCH_RADIUS * 2 + 1;
    private static final short[] bfsQueue = new short[SEARCH_DIAMETER * SEARCH_DIAMETER];
    private static final long[] bfsVisited = FixedBitset.createBitSet(SEARCH_DIAMETER * SEARCH_DIAMETER);

    // Кандидаты хранятся упакованными относительно (candidateOriginX, candidateOriginY):
    // (lx << 6) | ly. SEARCH_DIAMETER = 41, поэтому 6 бит на ось достаточно.
    private static final short[] candidates = new short[SEARCH_DIAMETER * SEARCH_DIAMETER];
    private static int candidateCount;
    private static int candidateOriginX, candidateOriginY;

    private static int candidateX(short key) {
        return candidateOriginX + (key >> 6);
    }

    private static int candidateY(short key) {
        return candidateOriginY + (key & 0x3F);
    }

    private static short candidateKey(int x, int y) {
        return (short) (((x - candidateOriginX) << 6) | (y - candidateOriginY));
    }

    private static final float DRAG_START_DISTANCE = 10f;
    private static int dragIdx = -1;
    private static boolean dragMoved = false;
    private static float dragStartX = 0, dragStartY = 0;
    private static double dragGrabX = 0, dragGrabY = 0;
    private static final Point2i dragFrom = new Point2i();

    static {
        ShadowMap.setDynamicLightProvider(Inventory::splatLinkLight);
    }

    public static void update() {
        if (frozen) {
            return;
        }
        if (input.justPressed(GLFW_KEY_TAB)) {
            inventoryOpen = !inventoryOpen;
            if (inventoryOpen) {
                open();
            } else {
                close();
                WorkbenchLogic.closeBuildMenu();
            }
        }

        if (!inventoryOpen) {
            clearDynamicLightIfNeeded();
            return;
        }

        float scrollDelta = input.scrollDelta();
        if (scrollDelta != 0 && !allItems.isEmpty() && !WorkbenchLogic.isOpen()) {
            scrollOffset = (scrollOffset + (scrollDelta > 0 ? 1 : -1) + allItems.size()) % allItems.size();
            onScroll();
        } else {
            reconcile();
        }

        updateActive();
        updateSelection();

        if (input.justClicked(GLFW_MOUSE_BUTTON_LEFT) && !WorkbenchLogic.isMouseOverMenu()) {
            int i = entityAtMouse();
            if (i >= 0) {
                startDrag(i);
            }
        }
        if (dragIdx >= 0 && input.clicked(GLFW_MOUSE_BUTTON_LEFT)) {
            dragMove();
        }
        if (input.releasedButton(GLFW_MOUSE_BUTTON_LEFT) && dragIdx >= 0) {
            endDrag();
        }
        if (input.justClicked(GLFW_MOUSE_BUTTON_RIGHT) && !WorkbenchLogic.isMouseOverMenu()) {
            togglePin();
        }

        syncDynamicLightState();
    }

    private static void syncDynamicLightState() {
        boolean active = hasDynamicLinkLight();
        if (active || dynamicLightActive) {
            ShadowMap.setDirty(true);
        }
        dynamicLightActive = active;
    }

    private static boolean hasDynamicLinkLight() {
        for (ActiveEntity a : activeEntities) {
            if (!a.leaving) {
                return true;
            }
        }
        return WorkbenchLogic.isOpen();
    }

    private static void clearDynamicLightIfNeeded() {
        if (dynamicLightActive) {
            dynamicLightActive = false;
            ShadowMap.setDirty(true);
        }
    }

    private static void open() {
        lastSig = 0;
        buildItems();
        if (!allItems.isEmpty()) {
            scrollOffset = ((scrollOffset % allItems.size()) + allItems.size()) % allItems.size();
        } else {
            scrollOffset = 0;
        }
        calcCandidates();
        rebuildVisible();
        syncDynamicLightState();
    }

    private static void close() {
        dynamicLightActive = false;
        ShadowMap.setDirty(true);
        clearActive();
        allItems.clear();
        allSlots.clear();
        candidateCount = 0;
        display.clear();
        targets.clear();
        lastSig = 0;
        lastStackSig = 0;
        candidateByItem.clear();
        relCell.clear();
        lastScroll = 0;
        resetDrag();
    }

    public static void onWorkbenchChanged() {
        if (!inventoryOpen) {
            return;
        }
        rebuild();
    }

    public static void setOpen(boolean open) {
        if (inventoryOpen == open) {
            return;
        }
        inventoryOpen = open;
        if (open) {
            open();
        } else {
            close();
        }
    }

    public static boolean isFrozen() {
        return frozen;
    }

    public static void pause() {
        frozen = true;
        ShadowMap.setDirty(true);
    }

    public static void resume() {
        frozen = false;
    }

    public static WorldPart part() {
        return Part.INSTANCE;
    }

    private static final class Part implements WorldPart {
        static final Part INSTANCE = new Part();

        @Override
        public void pause() {
            Inventory.pause();
        }

        @Override
        public void resume() {
            Inventory.resume();
        }
    }

    public static final class Snapshot {
        public boolean inventoryOpen;
        public int scrollOffset;
        public int itemInHandX = -1, itemInHandY = -1;
        public int draggingX = -1, draggingY = -1;
        public int dragIdx = -1;
        public boolean dragMoved;
        public float dragStartX, dragStartY;
        public double dragGrabX, dragGrabY;
        public int dragFromX, dragFromY;
        public Map<String, Integer> pinned = new HashMap<>();
        public Map<String, Point2i> relCell = new HashMap<>();
    }

    //todo красота какая
    public static Snapshot capture() {
        Snapshot s = new Snapshot();
        s.inventoryOpen = inventoryOpen;
        s.scrollOffset = scrollOffset;
        s.itemInHandX = player.itemInHandIdx.x;
        s.itemInHandY = player.itemInHandIdx.y;
        s.draggingX = player.draggingItemIdx.x;
        s.draggingY = player.draggingItemIdx.y;
        s.dragIdx = dragIdx;
        s.dragMoved = dragMoved;
        s.dragStartX = dragStartX;
        s.dragStartY = dragStartY;
        s.dragGrabX = dragGrabX;
        s.dragGrabY = dragGrabY;
        s.dragFromX = dragFrom.x;
        s.dragFromY = dragFrom.y;
        s.pinned.putAll(pinned);
        for (Map.Entry<String, Point2i> e : relCell.entrySet()) {
            s.relCell.put(e.getKey(), new Point2i(e.getValue()));
        }
        return s;
    }

    public static void restore(Snapshot s) {
        setOpen(s.inventoryOpen);
        player.itemInHandIdx.set(s.itemInHandX, s.itemInHandY);
        if (s.draggingX >= 0) {
            player.draggingItemIdx.set(s.draggingX, s.draggingY);
        }
        if (s.inventoryOpen) {
            scrollOffset = s.scrollOffset;
            pinned.clear();
            pinned.putAll(s.pinned);
            relCell.clear();
            relCell.putAll(s.relCell);
            dragIdx = s.dragIdx;
            dragMoved = s.dragMoved;
            dragStartX = s.dragStartX;
            dragStartY = s.dragStartY;
            dragGrabX = s.dragGrabX;
            dragGrabY = s.dragGrabY;
            dragFrom.set(s.dragFromX, s.dragFromY);
            if (dragIdx < 0 || dragIdx >= activeEntities.size()) {
                resetDrag();
            }
        }
    }

    private static void buildItems() {
        allItems.clear();
        allSlots.clear();
        var items = player.items();
        for (int row = 0; row < items.size(); row++) {
            var line = items.get(row);
            for (int col = 0; col < line.size(); col++) {
                ItemStack stack = line.get(col);
                if (stack != null) {
                    allItems.add(stack);
                    allSlots.add(new Point2i(row, col));
                }
            }
        }
    }

    private static void clearActive() {
        for (ActiveEntity a : activeEntities) {
            if (!a.entity.isDead()) {
                a.entity.remove();
            }
        }
        activeEntities.clear();
    }

    private static ItemEntity createPreview(ItemStack stack, Point2i pos) {
        ItemEntity ent = WorldUtils.spawnItemEntity(stack, pos.x, pos.y);
        ent.updateLastPosition();
        ent.preview = true;
        ent.setPhase(animationPhase);
        return ent;
    }

    private static void addActive(ItemEntity ent, int itemIdx, Point2i target, boolean leaving, boolean entering) {
        activeEntities.add(new ActiveEntity(ent, itemIdx, target, leaving, entering, 0));
    }

    private static void rebuildVisible() {
        clearActive();
        computeDisplay();
        for (int i = 0; i < display.size(); i++) {
            int itemIdx = display.get(i);
            Point2i target = targets.get(i);
            addActive(createPreview(allItems.get(itemIdx), target), itemIdx, target, false, false);
        }
    }

    private static void onScroll() {
        reconcile();
    }

    private static void reconcile() {
        int playerStackCount = countStacks();
        boolean compact = WorkbenchLogic.isOpen();
        long stackSig = compact ? stackSignature() : 0L;

        if (playerStackCount != allItems.size() || (compact && stackSig != lastStackSig)) {
            buildItems();
            calcCandidates();
            computeDisplay();
            refresh();
            return;
        }

        calcCandidates();
        computeDisplay();

        Set<Integer> newVisible = new HashSet<>(display);

        for (ActiveEntity a : activeEntities) {
            if (a.leaving) {
                continue;
            }
            if (!newVisible.contains(a.itemIndex)) {
                a.leaving = true;
                a.entering = false;
                a.target = new Point2i(player.blockX(), player.blockY());
            }
        }

        for (int i = 0; i < display.size(); i++) {
            int itemIdx = display.get(i);
            if (!isItemActive(itemIdx)) {
                addActive(createPreview(allItems.get(itemIdx), targets.get(i)),
                        itemIdx, targets.get(i), false, true);
            }
        }

        Map<Integer, Point2i> targetByItemIdx = new HashMap<>();
        for (int i = 0; i < display.size(); i++) {
            targetByItemIdx.put(display.get(i), targets.get(i));
        }
        for (ActiveEntity a : activeEntities) {
            if (a.leaving || a.entering) {
                continue;
            }
            Point2i newTarget = targetByItemIdx.get(a.itemIndex);
            if (newTarget != null) {
                a.target = newTarget;
            }
        }
    }

    private static void computeDisplay() {
        display.clear();
        targets.clear();
        int totalItems = allItems.size();
        if (totalItems == 0 || candidateCount == 0) {
            return;
        }

        long currentSignature = candidatesSignature();
        boolean shapeChanged = currentSignature != lastSig;
        lastSig = currentSignature;

        candidateByItem.clear();
        IntSet usedCandidates = new IntOpenHashSet();

        Map<String, Integer> itemIdxByKey = new LinkedHashMap<>();
        for (int i = 0; i < allItems.size(); i++) {
            if (allItems.get(i).count() > 0) {
                itemIdxByKey.putIfAbsent(allItems.get(i).item().key, i);
            }
        }

        for (Map.Entry<String, Integer> e : pinned.entrySet()) {
            if (usedCandidates.size() >= candidateCount) {
                break;
            }
            Integer itemIdx = itemIdxByKey.get(e.getKey());
            if (itemIdx == null) {
                continue;
            }
            int anchor = e.getValue();
            if (WorkbenchLogic.isOpen() && anchor >= candidateCount) {
                anchor = firstFreeCandidate(usedCandidates);
            } else if (anchor < 0 || anchor >= candidateCount || usedCandidates.contains(anchor)) {
                anchor = nearestFree(anchor, usedCandidates);
            }
            candidateByItem.put((int)itemIdx, anchor);
            usedCandidates.add(anchor);
        }

        IntArrayList freeCandidates = new IntArrayList();
        for (int c = 0; c < candidateCount; c++) {
            if (!usedCandidates.contains(c)) {
                freeCandidates.add(c);
            }
        }
        boolean compact = WorkbenchLogic.isOpen();
        lastStackSig = compact ? stackSignature() : 0L;

        if (compact) {
            fillCompactCandidates(freeCandidates, usedCandidates);
        } else {
            boolean relayout = scrollOffset != lastScroll || shapeChanged;
            int startIdx = ((scrollOffset % totalItems) + totalItems) % totalItems;

            for (int offset = 0; offset < totalItems && !freeCandidates.isEmpty(); offset++) {
                int itemIdx = (startIdx + offset) % totalItems;
                if (candidateByItem.containsKey(itemIdx)) {
                    continue;
                }
                int chosen;
                if (!relayout) {
                    Point2i rel = relCell.get(allItems.get(itemIdx).item().key);
                    if (rel != null) {
                        int desired = cellIndex(player.blockX() + rel.x, player.blockY() + rel.y);
                        if (desired >= 0 && freeCandidates.contains(desired)) {
                            chosen = desired;
                        } else {
                            chosen = nearestFreeTo(player.blockX() + rel.x, player.blockY() + rel.y, freeCandidates);
                        }
                    } else {
                        chosen = freeCandidates.getInt(0);
                    }
                } else {
                    chosen = freeCandidates.getInt(0);
                }
                candidateByItem.put(itemIdx, chosen);
                usedCandidates.add(chosen);
                freeCandidates.rem(chosen);
            }
        }

        IntArrayList sorted = new IntArrayList(candidateByItem.keySet());
        sorted.sort(IntComparator.comparing(candidateByItem::get));
        for (int itemIdx : sorted) {
            display.add(itemIdx);
            short targetKey = candidates[candidateByItem.get(itemIdx)];
            targets.add(new Point2i(candidateX(targetKey), candidateY(targetKey)));
        }

        relCell.clear();
        for (int i = 0; i < display.size(); i++) {
            Point2i target = targets.get(i);
            relCell.put(
                    allItems.get(display.get(i)).item().key,
                    new Point2i(target.x - player.blockX(), target.y - player.blockY()));
        }
        lastScroll = scrollOffset;
    }

    private static void fillCompactCandidates(IntArrayList freeCandidates, IntSet usedCandidates) {
        if (freeCandidates.isEmpty()) {
            return;
        }
        Set<Item> usedKeys = new HashSet<>();
        for (int itemIdx : candidateByItem.keySet()) {
            usedKeys.add(allItems.get(itemIdx).item());
        }

        for (Item relevantItem : CraftNeeds.collectRelevantKeys(WorkbenchLogic.getSelectedItem())) {
            if (freeCandidates.isEmpty() || usedKeys.contains(relevantItem)) {
                return;
            }
            for (int i = 0; i < allItems.size(); i++) {
                ItemStack item = allItems.get(i);
                if (candidateByItem.containsKey(i) || item.count() <= 0) {
                    continue;
                }
                if (item.item().equals(relevantItem)) {
                    int chosen = freeCandidates.removeInt(0);
                    candidateByItem.put(i, chosen);
                    usedCandidates.add(chosen);
                    usedKeys.add(relevantItem);
                    break;
                }
            }
        }

        ArrayList<Integer> uniqueRest = new ArrayList<>();
        ArrayList<Integer> dupRest = new ArrayList<>();
        for (int i = 0; i < allItems.size(); i++) {
            ItemStack item = allItems.get(i);
            if (candidateByItem.containsKey(i) || item.count() <= 0) {
                continue;
            }
            if (usedKeys.add(item.item())) {
                uniqueRest.add(i);
            } else {
                dupRest.add(i);
            }
        }
        uniqueRest.sort(Comparator.comparing(idx -> allItems.get(idx).item().key));
        dupRest.sort(Comparator.comparing(idx -> allItems.get(idx).item().key));

        Item selected = WorkbenchLogic.getSelectedItem();
        long selectedHash = selected == null ? 0L : selected.key.hashCode();
        RandomGenerator rng = new SplittableRandom(selectedHash * 31L + compactKeySeed());

        Collections.shuffle(uniqueRest, rng);
        Collections.shuffle(dupRest, rng);

        for (int idx : uniqueRest) {
            if (freeCandidates.isEmpty()) {
                return;
            }
            int chosen = freeCandidates.removeInt(0);
            candidateByItem.put(idx, chosen);
            usedCandidates.add(chosen);
        }
        for (int idx : dupRest) {
            if (freeCandidates.isEmpty()) {
                return;
            }
            int chosen = freeCandidates.removeInt(0);
            candidateByItem.put(idx, chosen);
            usedCandidates.add(chosen);
        }
    }

    private static int firstFreeCandidate(IntSet used) {
        for (int i = 0; i < candidateCount; i++) {
            if (!used.contains(i)) {
                return i;
            }
        }
        return 0;
    }

    private static long compactKeySeed() {
        long sum = 0L;
        long mix = 0L;
        for (ItemStack stack : allItems) {
            if (stack != null && stack.count() > 0) {
                //чудесатые буквы цифры
                //ну ты жесть, Окиз
                long h = stack.item().key.hashCode() * 0x9E3779B97F4A7C15L;
                sum += h;
                mix ^= Long.rotateLeft(h, 17);
            }
        }
        return sum ^ mix;
    }

    private static long stackSignature() {
        long sig = 17L;
        ObjectArrayList<ObjectArrayList<ItemStack>> items = player.items();
        for (ObjectArrayList<ItemStack> line : items) {
            for (ItemStack stack : line) {
                if (stack != null) {
                    sig = sig * 31L + stack.item().key.hashCode();
                    sig = sig * 31L + stack.count();
                }
            }
        }
        return sig;
    }

    private static int nearestFree(int anchor, IntSet used) {
        if (candidateCount == 0) {
            return 0;
        }
        if (anchor < 0) {
            anchor = 0;
        }
        for (int radius = 0; radius < candidateCount; radius++) {
            for (int sign = 1; sign >= -1; sign -= 2) {
                int idx = anchor + sign * radius;
                if (idx >= 0 && idx < candidateCount && !used.contains(idx)) {
                    return idx;
                }
            }
        }
        for (int i = 0; i < candidateCount; i++) {
            if (!used.contains(i)) {
                return i;
            }
        }
        return 0;
    }

    private static int cellIndex(int x, int y) {
        for (int i = 0; i < candidateCount; i++) {
            short c = candidates[i];
            if (candidateX(c) == x && candidateY(c) == y) {
                return i;
            }
        }
        return -1;
    }

    private static boolean inSafeZone(double wx, double wy) {
        int idx = dragIdx;
        for (int i = 0; i < activeEntities.size(); i++) {
            if (i == idx) {
                continue;
            }
            ActiveEntity a = activeEntities.get(i);
            if (a.leaving || a.entering) {
                continue;
            }
            ItemEntity ent = a.entity;
            double dx = (ent.x() + ent.width() * 0.5) - wx;
            double dy = (ent.y() + ent.height() * 0.5) - wy;
            double dist = Math.hypot(dx, dy);
            if (dist <= 1.0) {
                return true;
            }
        }
        return false;
    }

    private static int nearestFreeTo(int x, int y, IntArrayList free) {
        int best = free.getInt(0);
        long bestDist = Long.MAX_VALUE;
        for (int i = 0; i < free.size(); i++) {
            int idx = free.getInt(i);
            short c = candidates[idx];
            int cx = candidateX(c);
            int cy = candidateY(c);
            long d = (long) (cx - x) * (cx - x) + (long) (cy - y) * (cy - y);
            if (d < bestDist) {
                bestDist = d;
                best = idx;
            }
        }
        return best;
    }

    private static void updateActive() {
        float dt = Time.delta;
        animationPhase = (animationPhase + dt) % ANIMATION_PERIOD_TICKS;
        if (animationPhase < 0f) {
            animationPhase += ANIMATION_PERIOD_TICKS;
        }

        for (int i = activeEntities.size() - 1; i >= 0; i--) {
            ActiveEntity a = activeEntities.get(i);
            if (a.entity.isDead()) {
                removeActive(i);
                continue;
            }
            if (i == dragIdx) {
                continue;
            }
            a.spawnTicks++;

            Point2i target = a.target;
            boolean leaving = a.leaving;
            boolean entering = a.entering;
            ItemEntity ent = a.entity;

            float speed = leaving ? LEAVE_SPEED : FOLLOW_SPEED;
            float alpha = 1f - (float) Math.exp(-speed * dt);
            double newX = ent.x() + (target.x - ent.x()) * alpha;
            double newY = ent.y() + (target.y - ent.y()) * alpha;
            ent.setPosition(newX, newY);
            ent.updateLastPosition();
            ent.velocity().set(0, 0);
            ent.acceleration().set(0, 0);

            double dist = Math.sqrt((target.x - newX) * (target.x - newX) + (target.y - newY) * (target.y - newY));
            if (leaving && dist < 0.3) {
                ent.remove();
                removeActive(i);
            } else if (entering && dist < 0.1) {
                a.entering = false;
            }
        }
        if (dropAny()) {
            rebuild();
            return;
        }
    }

    private static boolean dropAny() {
        int bestIndex = -1;
        double bestDist = -1;

        for (int i = 0; i < activeEntities.size(); i++) {
            ActiveEntity a = activeEntities.get(i);
            if (a.leaving || a.entering || i == dragIdx || a.spawnTicks < DROP_GRACE_TICKS) {
                continue;
            }

            ItemEntity ent = a.entity;
            double dx = player.x() - ent.x();
            double dy = player.y() - ent.y();
            double dist = Math.hypot(dx, dy);
            if (dist < 1e-4) {
                continue;
            }

            float ratio = (float) (dist / MAX_HOLD_DISTANCE);
            float hold = Math.max(0f, Math.min(1f, 1f - ratio * ratio));
            float radialSpeed = (float) (player.velocity().x * dx + player.velocity().y * dy) / (float) dist;

            if (radialSpeed > hold * MAX_DROP_SPEED && radialSpeed > MIN_DROP_RADIAL_SPEED && dist > bestDist) {
                bestDist = dist;
                bestIndex = i;
            }
        }

        if (bestIndex < 0) {
            return false;
        }

        ActiveEntity best = activeEntities.get(bestIndex);
        ItemEntity ent = best.entity;
        int itemIdx = best.itemIndex;
        ent.preview = false;
        ent.velocity().set(player.velocity().x, player.velocity().y);
        ent.acceleration().set(0, 0);
        ent.selected = false;
        ent.pinned = false;
        removeFromInv(itemIdx);
        removeActive(bestIndex);
        return true;
    }

    private static void removeFromInv(int itemIdx) {
        Point2i slot = allSlots.get(itemIdx);
        player.setItem(slot.x, slot.y, null);
        if (player.itemInHandIdx.equals(slot)) {
            player.resetItemInHand();
        }
    }

    private static void rebuild() {
        lastSig = 0;
        buildItems();
        calcCandidates();
        computeDisplay();
        reassignTargets();
    }

    private static void reassignTargets() {
        Map<String, Queue<Integer>> activeByKey = new HashMap<>();
        for (int i = 0; i < activeEntities.size(); i++) {
            ActiveEntity a = activeEntities.get(i);
            if (a.leaving) {
                continue;
            }
            activeByKey.computeIfAbsent(a.entity.itemStack.item().key, k -> new ArrayDeque<>()).add(i);
        }

        Map<String, Integer> neededByKey = new HashMap<>();
        for (int itemIdx : display) {
            neededByKey.merge(allItems.get(itemIdx).item().key, 1, Integer::sum);
        }

        for (ActiveEntity a : activeEntities) {
            if (a.leaving) {
                continue;
            }
            String key = a.entity.itemStack.item().key;
            int left = neededByKey.getOrDefault(key, 0);
            if (left > 0) {
                neededByKey.put(key, left - 1);
            } else {
                a.leaving = true;
                a.entering = false;
                a.target = new Point2i(player.blockX(), player.blockY());
            }
        }

        for (int i = 0; i < display.size(); i++) {
            int itemIdx = display.get(i);
            Point2i target = targets.get(i);
            String key = allItems.get(itemIdx).item().key;
            ActiveEntity a = takeActive(activeByKey.get(key));

            if (a != null) {
                ItemStack stack = allItems.get(itemIdx);
                if (a.entity.itemStack != stack) {
                    double oldX = a.entity.x();
                    double oldY = a.entity.y();

                    a.entity.remove();
                    ItemEntity replacement = WorldUtils.spawnItemEntity(stack, oldX, oldY);

                    replacement.updateLastPosition();
                    replacement.preview = true;
                    replacement.setPhase(animationPhase);
                    a.entity = replacement;
                    a.spawnTicks = 0;
                }
                a.itemIndex = itemIdx;
                a.target = target;
                a.entering = false;
            } else {
                addActive(createPreview(allItems.get(itemIdx), target), itemIdx, target, false, true);
            }
        }
        updateSelection();
    }

    private static ActiveEntity takeActive(Queue<Integer> candidates) {
        while (candidates != null && !candidates.isEmpty()) {
            ActiveEntity a = activeEntities.get(candidates.poll());
            if (!a.leaving) {
                return a;
            }
        }
        return null;
    }

    private static int countStacks() {
        int count = 0;
        var items = player.items();
        for (var line : items) {
            for (var stack : line) {
                if (stack != null) {
                    count++;
                }
            }
        }
        return count;
    }

    private static void refresh() {
        reassignTargets();
    }

    private static void removeActive(int index) {
        activeEntities.remove(index);
    }

    private static void updateSelection() {
        for (ActiveEntity a : activeEntities) {
            ItemEntity ent = a.entity;
            if (a.itemIndex < 0 || a.itemIndex >= allItems.size()) {
                ent.selected = false;
                ent.pinned = false;
                continue;
            }
            boolean selected = false;
            if (player.hasItemInHand() && !a.leaving && !a.entering) {
                Point2i slot = allSlots.get(a.itemIndex);
                selected = player.itemInHandIdx.equals(slot);
            }
            ent.selected = selected;
            ent.pinned = pinned.containsKey(allItems.get(a.itemIndex).item().key);
        }
    }

    public static void updateBlocksPreview() {
        if (frozen || WorkbenchLogic.isMouseOverMenu()) {
            return;
        }
        var itemInHand = player.getItemInHand();
        if (itemInHand != null && itemInHand.item() instanceof ItemBlock b) {
            Point2i blockPos = input.mouseBlockPos();

            if (!player.hasDraggingItem()) {
                boolean canBuild = getDistanceToMouse() < 8 && world.checkPlaceRules(blockPos.x, blockPos.y, b.block);
                WorldDrawing.addBlockPreview(blockPos.x, blockPos.y, b.block.id, (byte) b.block.maxHp, canBuild);
            }
        }
    }

    public static void drawGrid(int blockX, int blockY) {
        if (!buildGrid || player.hasDraggingItem()) {
            return;
        }
        var itemInHand = player.getItemInHand();
        if (itemInHand != null && itemInHand.item() instanceof ItemBlock) {
            Atlas.Region tex = atlas.get("World/buildGrid");
            float w = toWorld(tex.width());
            float h = toWorld(tex.height());
            StackfulRender.draw(tex,
                    rgba8888(230, 230, 230, 150),
                    blockX - toWorld(243f), blockY - toWorld(244f), w, h);
        }
    }

    private static void calcCandidates() {
        candidateCount = 0;
        if (player == null || world == null) {
            return;
        }

        boolean compact = WorkbenchLogic.isOpen();
        int centerX = compact ? player.blockX() : player.blockX() + HORIZONTAL_OFFSET;
        int playerBY = player.blockY();

        int originX = centerX - SEARCH_RADIUS;
        int originY = playerBY - SEARCH_RADIUS;
        candidateOriginX = originX;
        candidateOriginY = originY;
        int lxMin = Math.max(0, -originX);
        int lxMax = Math.min(SEARCH_DIAMETER - 1, world.sizeX - 1 - originX);
        int lyMin = Math.max(0, -originY);
        int lyMax = Math.min(SEARCH_DIAMETER - 1, world.sizeY - 1 - originY);

        Arrays.fill(bfsVisited, 0L);
        int head = 0, tail = 0;
        int startKey = SEARCH_RADIUS * SEARCH_DIAMETER + SEARCH_RADIUS;
        bfsQueue[tail++] = (short) startKey;
        FixedBitset.setBit(bfsVisited, startKey);

        while (head < tail) {
            int key = bfsQueue[head++];
            int lx = key % SEARCH_DIAMETER;
            int ly = key / SEARCH_DIAMETER;

            for (int[] dir : DIRS) {
                int nlx = lx + dir[0];
                int nly = ly + dir[1];
                if (nlx < lxMin || nlx > lxMax || nly < lyMin || nly > lyMax) {
                    continue;
                }
                int nkey = nly * SEARCH_DIAMETER + nlx;
                if (FixedBitset.isSet(bfsVisited, nkey) || !isFree(originX + nlx, originY + nly)) {
                    continue;
                }
                FixedBitset.setBit(bfsVisited, nkey);
                bfsQueue[tail++] = (short) nkey;
            }
        }

        int fromBX = player.blockX();
        int fromBY = playerBY;
        for (int qi = 0; qi < tail; qi++) {
            int key = bfsQueue[qi];
            int x = originX + key % SEARCH_DIAMETER;
            int y = originY + key / SEARCH_DIAMETER;
            if ((x == fromBX && y == fromBY)
                    || Math.abs(x - fromBX) > MAX_PLACEMENT_HORIZONTAL
                    || Math.abs(y - fromBY) > MAX_PLACEMENT_VERTICAL
                    || !lineOfSight(fromBX, fromBY, x, y)) {
                continue;
            }
            candidates[candidateCount++] = candidateKey(x, y);
        }

        if (compact) {
            int railMinX = WorkbenchLogic.targetRailMinX();
            int railMaxX = railMinX + COMPACT_COLUMNS - 1;
            int railMinY = WorkbenchLogic.targetRailMinY();
            int railMaxY = railMinY + COMPACT_ROWS - 1;

            int kept = 0;
            for (int i = 0; i < candidateCount; i++) {
                short key = candidates[i];
                int cx = candidateX(key);
                int cy = candidateY(key);
                if (cx < railMinX || cx > railMaxX
                        || cy < railMinY || cy > railMaxY
                        || WorkbenchLogic.overlapsDefaultMenu(cx, cy, ItemEntity.ITEM_DROPPED_SIZE)) {
                    continue;
                }
                candidates[kept++] = key;
            }
            candidateCount = kept;

            ShortArrays.quickSort(candidates, 0, candidateCount, (a, b) -> {
                int ax = candidateX(a), ay = candidateY(a);
                int bx = candidateX(b), by = candidateY(b);
                int dxA = ax < railMinX ? railMinX - ax : (ax > railMaxX ? ax - railMaxX : 0);
                int dyA = ay < railMinY ? (railMinY - ay) * 2 : (ay > railMaxY ? ay - railMaxY : 0);
                int dxB = bx < railMinX ? railMinX - bx : (bx > railMaxX ? bx - railMaxX : 0);
                int dyB = by < railMinY ? (railMinY - by) * 2 : (by > railMaxY ? by - railMaxY : 0);

                int penaltyA = dxA + dyA;
                int penaltyB = dxB + dyB;
                if (penaltyA != penaltyB) {
                    return Integer.compare(penaltyA, penaltyB);
                }
                if (ay != by) {
                    return Integer.compare(ay, by);
                }
                return Integer.compare(ax, bx);
            });
            if (candidateCount > COMPACT_CAPACITY) {
                candidateCount = COMPACT_CAPACITY;
            }
        } else {
            int targetWidth = VISIBLE_COLUMNS;
            int targetHeight = VISIBLE_ROWS;
            int startY = playerBY + START_Y_OFFSET;

            ShortArrays.quickSort(candidates, 0, candidateCount, (a, b) -> {
                int ax = candidateX(a), ay = candidateY(a);
                int bx = candidateX(b), by = candidateY(b);
                int penaltyA = Math.max(0, Math.abs(ax - centerX) - targetWidth / 2) +
                               Math.max(0, (ay >= startY ? (ay - startY) : (startY - ay) * 2) - targetHeight);
                int penaltyB = Math.max(0, Math.abs(bx - centerX) - targetWidth / 2) +
                               Math.max(0, (by >= startY ? (by - startY) : (startY - by) * 2) - targetHeight);

                if (penaltyA != penaltyB) {
                    return Integer.compare(penaltyA, penaltyB);
                }
                if (ay != by) {
                    return Integer.compare(ay, by);
                }
                return Integer.compare(ax, bx);
            });
        }
    }

    private static boolean isFree(int x, int y) {
        return x >= 0 && x < world.sizeX && y >= 0 && y < world.sizeY
                && !world.isBlockType(x, y, Block.Type.SOLID);
    }

    private static boolean lineOfSight(int fromX, int fromY, int toX, int toY) {
        return ItemEntity.raycastTo(fromX, fromY, toX, toY, (x, y) -> !isFree(x, y));
    }

    private static long candidatesSignature() {
        if (candidateCount == 0) {
            return 0;
        }
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        for (int i = 0; i < candidateCount; i++) {
            int x = candidateX(candidates[i]);
            int y = candidateY(candidates[i]);
            if (x < minX) {
                minX = x;
            }
            if (x > maxX) {
                maxX = x;
            }
            if (y < minY) {
                minY = y;
            }
            if (y > maxY) {
                maxY = y;
            }
        }
        int width = maxX - minX + 1;
        int height = maxY - minY + 1;
        return ((long) width << 32) | ((long) height << 16) | (candidateCount & 0xFFFF);
    }

    private static int entityAtMouse() {
        var mouseWorldPos = input.mouseWorldPos();
        double mx = mouseWorldPos.x;
        double my = mouseWorldPos.y;

        for (ActiveEntity a : activeEntities) {
            ItemEntity ent = a.entity;
            if (ent.isDead() || a.leaving) {
                continue;
            }

            double rx = Physics.applyAlpha(ent.lastX(), ent.x());
            double ry = Physics.applyAlpha(ent.lastY(), ent.y()) + ent.bobOffset();
            float w = ent.width();
            float h = ent.height();

            if (mx >= rx && mx <= rx + w && my >= ry && my <= ry + h) {
                return activeEntities.indexOf(a);
            }
        }
        return -1;
    }

    private static void previewClick(int i) {
        if (i < 0) {
            return;
        }
        Point2i slot = allSlots.get(activeItemIdx(i));
        if (player.itemInHandIdx.equals(slot)) {
            player.resetItemInHand();
        } else {
            player.itemInHandIdx.set(slot);
        }
    }

    private static int entityAtCell(int bx, int by) {
        for (int i = 0; i < activeEntities.size(); i++) {
            if (i == dragIdx) {
                continue;
            }
            ActiveEntity a = activeEntities.get(i);
            if (a.leaving || a.entering) {
                continue;
            }
            if (a.target.x == bx && a.target.y == by) {
                return i;
            }
        }
        return -1;
    }

    private static void startDrag(int entityIndex) {
        dragIdx = entityIndex;
        dragMoved = false;
        dragStartX = input.mousePos().x;
        dragStartY = input.mousePos().y;

        Point2i t = activeEntities.get(entityIndex).target;
        dragFrom.set(t.x, t.y);

        Vector2d mw = input.mouseWorldPos();
        ItemEntity ent = activeEntities.get(entityIndex).entity;
        dragGrabX = ent.x() - mw.x;
        dragGrabY = ent.y() - mw.y;
    }

    private static void dragMove() {
        int idx = dragIdx;
        if (idx < 0 || idx >= activeEntities.size()) {
            resetDrag();
            return;
        }
        var mp = input.mousePos();
        float dx = mp.x - dragStartX;
        float dy = mp.y - dragStartY;
        if (!dragMoved && dx * dx + dy * dy > DRAG_START_DISTANCE * DRAG_START_DISTANCE) {
            dragMoved = true;
            ActiveEntity a = activeEntities.get(idx);
            if (a.itemIndex < 0 || a.itemIndex >= allSlots.size()) {
                resetDrag();
                return;
            }
            Point2i slot = allSlots.get(a.itemIndex);
            player.draggingItemIdx.set(slot.x, slot.y);
        }
        if (dragMoved) {
            var mw = input.mouseWorldPos();
            ItemEntity ent = activeEntities.get(idx).entity;
            ent.setPosition(mw.x + dragGrabX, mw.y + dragGrabY);
            ent.updateLastPosition();
        }
    }

    private static void endDrag() {
        int idx = dragIdx;
        if (idx < 0 || idx >= activeEntities.size()) {
            resetDrag();
            return;
        }
        if (!dragMoved) {
            previewClick(idx);
            resetDrag();
            return;
        }

        int fromItemIdx = activeEntities.get(idx).itemIndex;
        if (fromItemIdx < 0 || fromItemIdx >= allSlots.size()) {
            resetDrag();
            return;
        }
        if (dropsOnRelease()) {
            drop(fromItemIdx, idx);
        } else {
            Point2i mbp = input.mouseBlockPos();
            int toEntity = entityAtCell(mbp.x, mbp.y);
            if (toEntity >= 0) {
                int toItemIdx = activeEntities.get(toEntity).itemIndex;
                if (toItemIdx >= 0 && toItemIdx < allSlots.size()) {
                    swap(fromItemIdx, toItemIdx, toEntity);
                }
            }
        }
        resetDrag();
    }

    private static void resetDrag() {
        dragIdx = -1;
        dragMoved = false;
        player.resetDraggingItem();
    }

    public static boolean isDragged(ItemEntity ent) {
        int idx = dragIdx;
        return idx >= 0 && idx < activeEntities.size() && activeEntities.get(idx).entity == ent;
    }

    private static boolean dropsOnRelease() {
        if (!dragMoved) {
            return false;
        }
        Point2i mbp = input.mouseBlockPos();
        if (entityAtCell(mbp.x, mbp.y) >= 0) {
            return false;
        }
        Vector2d mw = input.mouseWorldPos();

        return !inSafeZone(mw.x, mw.y);
    }

    public static boolean isDraggingOutside() {
        return dropsOnRelease();
    }

    private static void swap(int fromItemIdx, int toItemIdx, int toEntIdx) {
        if (fromItemIdx == toItemIdx) {
            return;
        }

        Point2i fromSlot = allSlots.get(fromItemIdx);
        Point2i toSlot = allSlots.get(toItemIdx);
        var fromStack = allItems.get(fromItemIdx);
        var toStack = allItems.get(toItemIdx);

        player.setItem(fromSlot, toStack);
        player.setItem(toSlot, fromStack);

        if (player.itemInHandIdx.equals(fromSlot)) {
            player.itemInHandIdx.set(toSlot.x, toSlot.y);
        } else if (player.itemInHandIdx.equals(toSlot)) {
            player.itemInHandIdx.set(fromSlot.x, fromSlot.y);
        }

        Point2i toCell = activeEntities.get(toEntIdx).target;
        relCell.put(fromStack.item().key,
                new Point2i(toCell.x - player.blockX(), toCell.y - player.blockY()));
        relCell.put(toStack.item().key,
                new Point2i(dragFrom.x - player.blockX(), dragFrom.y - player.blockY()));

        updatePin(fromStack.item().key, toCell);
        updatePin(toStack.item().key, dragFrom);

        rebuildAfterSwap();
    }

    private static void updatePin(String key, Point2i cell) {
        Integer pinnedAnchor = pinned.get(key);
        if (pinnedAnchor == null) {
            return;
        }
        int newAnchor = cellIndex(cell.x, cell.y);
        if (newAnchor >= 0) {
            pinned.put(key, newAnchor);
        } else {
            pinned.remove(key);
        }
    }

    private static void rebuildAfterSwap() {
        buildItems();
        calcCandidates();
        computeDisplay();
        refresh();
    }

    private static void drop(int fromItemIdx, int fromEntIdx) {
        ItemEntity ent = activeEntities.get(fromEntIdx).entity;
        Point2i slot = allSlots.get(fromItemIdx);
        var stack = allItems.get(fromItemIdx);

        player.setItem(slot.x, slot.y, null);
        if (player.itemInHandIdx.equals(slot)) {
            player.resetItemInHand();
        }
        pinned.remove(stack.item().key);

        var mw = input.mouseWorldPos();
        ent.preview = false;
        ent.setPosition(mw.x, mw.y);
        ent.updateLastPosition();
        ent.velocity().set(0, 0);
        ent.acceleration().set(0, 0);
        ent.selected = false;
        ent.pinned = false;

        removeActive(fromEntIdx);
        rebuild();
    }

    private static void togglePin() {
        int i = entityAtMouse();
        if (i < 0) {
            return;
        }
        int itemIdx = activeItemIdx(i);
        String key = allItems.get(itemIdx).item().key;
        if (pinned.containsKey(key)) {
            pinned.remove(key);
        } else {
            int candIdx = candidateByItem.get(itemIdx);
            pinned.put(key, candIdx);
        }
        reconcile();
        updateActive();
        updateSelection();
    }

    public static void splatLinkLight(ShadowMap.Emitter out) {
        if (!inventoryOpen) {
            return;
        }
        PlayerEntity pl = player;
        if (pl == null) {
            return;
        }
        for (ActiveEntity a : activeEntities) {
            if (a.leaving) {
                continue;
            }
            a.entity.splatLinkLight(out, pl);
        }
        WorkbenchLogic.splatLinkLight(out);
    }

    private static boolean isItemActive(int itemIdx) {
        for (ActiveEntity a : activeEntities) {
            if (a.itemIndex == itemIdx && !a.leaving) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasCompactVisible() {
        return inventoryOpen && (!display.isEmpty() || !activeEntities.isEmpty());
    }

    private static int activeItemIdx(int index) {
        return activeEntities.get(index).itemIndex;
    }

    private static class ActiveEntity {
        ItemEntity entity;
        int itemIndex;
        Point2i target;
        boolean leaving;
        boolean entering;
        int spawnTicks;

        ActiveEntity(ItemEntity entity, int itemIndex, Point2i target, boolean leaving, boolean entering, int spawnTicks) {
            this.entity = entity;
            this.itemIndex = itemIndex;
            this.target = target;
            this.leaving = leaving;
            this.entering = entering;
            this.spawnTicks = spawnTicks;
        }
    }
}
