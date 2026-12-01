package core.ui.widget;

import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;

import org.jetbrains.annotations.Nullable;

import core.ui.LayoutElement;
import core.ui.LayoutGroup;
import core.ui.effect.ProjectorEffect;

public final class ProjectorBox extends LayoutGroup<ProjectorBox> {
    private static final float UI_PIXEL_UNIT = 1f;

    private final ProjectorEffect effect = new ProjectorEffect();
    private final Reference2IntOpenHashMap<LayoutElement<?>> savedColors = new Reference2IntOpenHashMap<>();

    public ProjectorBox(@Nullable String id, LayoutElement<?> child) {
        super(id);
        if (child.parent() != null) {
            child.remove();
        }
        add(child);
    }

    public static ProjectorBox wrap(LayoutElement<?> child) {
        return new ProjectorBox(child.id(), child);
    }

    public ProjectorEffect effect() {
        return effect;
    }

    @Override
    protected void updateLayout() {
        if (fillParent() && parent != null) {
            width = parent.width();
            height = parent.height();
        }
        layout();
    }

    @Override
    public void layout() {
        for (LayoutElement<?> child : children) {
            child.set(x, y, width, height);
            child.layout();
            child.onLayoutComplete();
        }
    }

    @Override
    public float minWidth() {
        float min = minWidth;
        for (LayoutElement<?> child : children) {
            min = Math.max(min, child.minWidth());
        }
        return min;
    }

    @Override
    public float minHeight() {
        float min = minHeight;
        for (LayoutElement<?> child : children) {
            min = Math.max(min, child.minHeight());
        }
        return min;
    }

    @Override
    public float prefWidth() {
        float pref = prefWidth;
        for (LayoutElement<?> child : children) {
            pref = Math.max(pref, child.prefWidth());
        }
        return pref;
    }

    @Override
    public float prefHeight() {
        float pref = prefHeight;
        for (LayoutElement<?> child : children) {
            pref = Math.max(pref, child.prefHeight());
        }
        return pref;
    }

    @Override
    public float maxWidth() {
        float max = maxWidth;
        for (LayoutElement<?> child : children) {
            max = Math.min(max, child.maxWidth());
        }
        return max;
    }

    @Override
    public float maxHeight() {
        float max = maxHeight;
        for (LayoutElement<?> child : children) {
            max = Math.min(max, child.maxHeight());
        }
        return max;
    }

    @Override
    public void update(float dt) {
        effect.update(dt);
        super.update(dt);
    }

    @Override
    public void draw() {
        if (!effect.enabled()) {
            super.draw();
            return;
        }
        drawThis();
        drawAfterMe();
        for (LayoutElement<?> child : children) {
            if (!child.visible()) {
                continue;
            }
            if (child instanceof Image img) {
                effect.drawSprite(img.drawable(), img.x(), img.y(), img.width(), img.height(), img.color.rgba8888(), UI_PIXEL_UNIT);
            } else {
                savedColors.clear();
                applyTintTree(child);
                try {
                    child.draw();
                } finally {
                    restoreTintTree();
                }
            }
        }
        effect.drawOverlay(x, y, width, height, UI_PIXEL_UNIT);
    }

    private void applyTintTree(LayoutElement<?> element) {
        savedColors.put(element, element.color.rgba8888());
        element.color.setRgba8888(effect.applyTint(element.color.rgba8888()));
        if (element instanceof LayoutGroup<?> group) {
            for (LayoutElement<?> child : group.children()) {
                applyTintTree(child);
            }
        }
    }

    private void restoreTintTree() {
        for (Reference2IntMap.Entry<LayoutElement<?>> entry : savedColors.reference2IntEntrySet()) {
            entry.getKey().color.setRgba8888(entry.getIntValue());
        }
    }
}
