package core.ui.animation;

public final class ScaleAction<A extends ScaleAction.Scaled> extends TemporalAction<A> {

    public interface Scaled {
        float scale();

        void scaleTo(float scale);
    }

    private float fromScale, toScale;

    @Override
    protected void begin() {
        fromScale = actor.scale();
    }

    @Override
    protected void update(float percent) {
        actor.scaleTo(fromScale + (toScale - fromScale) * percent);
    }

    public void setTo(float scale) {
        toScale = scale;
    }
}
