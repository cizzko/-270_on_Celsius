package core.content;

import core.content.entity.LivingEntity;
import core.math.AABB;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.Arrays;
import java.util.Comparator;
import java.util.function.Consumer;

import static core.WorldCoordinates.*;

/// Линейное Квадродерево на основе кодов Мортона
public final class EntityIndex {
    final AABB tmp = new AABB();
    final ObjectArrayList<EntityRef> elements = new ObjectArrayList<>();
    private int[] maxEndTree = new int[0];
    private int treeBase = 1;

    public void presize(int size) {
        elements.ensureCapacity(size);
    }

    static final class EntityRef {
        final LivingEntity entity;
        final int mortonStart, mortonEnd;

        EntityRef(LivingEntity entity, int mortonStart, int mortonEnd) {
            this.entity = entity;
            this.mortonStart = mortonStart;
            this.mortonEnd = mortonEnd;
        }
    }

    public void insert(LivingEntity entity) {
        entity.hitboxTo(tmp);

        short minX = tmp.blockMinX();
        short minY = tmp.blockMinY();
        short maxX = tmp.blockMaxX();
        short maxY = tmp.blockMaxY();

        int mortonStart = encode(minX, minY);
        int mortonEnd = encode(maxX, maxY);
        elements.add(new EntityRef(entity, mortonStart, mortonEnd));
    }

    public void build() {
        elements.sort(MortonComparator.INSTANCE);

        int n = elements.size();
        int base = 1;
        while (base < n) {
            base <<= 1;
        }
        treeBase = base;
        if (maxEndTree.length != base * 2) {
            maxEndTree = new int[base * 2];
        } else {
            Arrays.fill(maxEndTree, 0);
        }

        for (int i = 0; i < n; i++) {
            maxEndTree[base + i] = elements.get(i).mortonEnd;
        }
        for (int i = base - 1; i > 0; i--) {
            int left = maxEndTree[i << 1];
            int right = maxEndTree[i << 1 | 1];
            maxEndTree[i] = Integer.compareUnsigned(left, right) >= 0 ? left : right;
        }
    }

    public void intersect(LivingEntity entity, Consumer<LivingEntity> action) {
        entity.hitboxTo(tmp);
        intersect(tmp.minX, tmp.minY, tmp.maxX - tmp.minX, tmp.maxY - tmp.minY, action);
    }

    public boolean any(double x, double y, double width, double height) {
        short minX = toBlockMin(x);
        short minY = toBlockMin(y);
        short maxX = toBlockMax(x + width);
        short maxY = toBlockMax(y + height);

        return query(encode(minX, minY), encode(maxX, maxY),
                x, y, x + width, y + height, null, true);
    }

    public void intersect(double x, double y, double width, double height, Consumer<LivingEntity> action) {
        short minX = toBlockMin(x);
        short minY = toBlockMin(y);
        short maxX = toBlockMax(x + width);
        short maxY = toBlockMax(y + height);

        query(encode(minX, minY), encode(maxX, maxY),
                x, y, x + width, y + height, action, false);
    }

    private boolean query(int searchMin, int searchMax,
                          double minX, double minY, double maxX, double maxY,
                          Consumer<LivingEntity> action, boolean stopAtFirst) {
        int limit = upperBoundStart(searchMax);
        if (limit == 0 || elements.isEmpty()) {
            return false;
        }
        if (Integer.compareUnsigned(maxEndTree[1], searchMin) < 0) {
            return false;
        }
        return queryNode(1, 0, treeBase, limit, searchMin,
                minX, minY, maxX, maxY, action, stopAtFirst);
    }

    private boolean queryNode(int node, int left, int right, int limit, int searchMin,
                              double minX, double minY, double maxX, double maxY,
                              Consumer<LivingEntity> action, boolean stopAtFirst) {
        if (left >= limit || Integer.compareUnsigned(maxEndTree[node], searchMin) < 0) {
            return false;
        }
        if (right - left == 1) {
            if (left >= elements.size()) {
                return false;
            }
            var ent = elements.get(left);
            if (Integer.compareUnsigned(ent.mortonEnd, searchMin) < 0) {
                return false;
            }
            ent.entity.hitboxTo(tmp);
            if (tmp.intersects(minX, minY, maxX, maxY)) {
                if (action != null) {
                    action.accept(ent.entity);
                }
                return true;
            }
            return false;
        }

        int mid = (left + right) >>> 1;
        boolean found = queryNode(node << 1, left, mid, limit, searchMin,
                minX, minY, maxX, maxY, action, stopAtFirst);
        if (found && stopAtFirst) {
            return true;
        }
        boolean foundRight = queryNode(node << 1 | 1, mid, right, limit, searchMin,
                minX, minY, maxX, maxY, action, stopAtFirst);
        return found || foundRight;
    }

    private int upperBoundStart(int searchMax) {
        int low = 0;
        int high = elements.size();
        Object[] e = elements.elements();
        while (low < high) {
            int mid = (low + high) >>> 1;
            var ent = (EntityRef) e[mid];
            if (Integer.compareUnsigned(ent.mortonStart, searchMax) <= 0) {
                low = mid + 1;
            } else {
                high = mid;
            }
        }
        return low;
    }

    public void clear() {
        elements.clear();
    }

    static int encode(int x, int y) { // как хорошо что в jdk есть методы которые знают для чего использовать 1.5 человека
        return Integer.expand(x, 0x55555555) | Integer.expand(y, 0xAAAAAAAA);
    }

    static int decodeX(int code) { return Integer.compress(code, 0x55555555); }
    static int decodeY(int code) { return Integer.compress(code, 0xAAAAAAAA); }

    enum MortonComparator implements Comparator<EntityRef> {
        INSTANCE;

        public int compare(EntityRef o1, EntityRef o2) {
            return Integer.compareUnsigned(o1.mortonStart, o2.mortonStart);
        }
    }
}
