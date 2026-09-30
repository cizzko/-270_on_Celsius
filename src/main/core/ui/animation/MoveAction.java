package core.ui.animation;

public final class MoveAction<A extends MoveAction.Positioned> extends TemporalAction<A> {

    public interface Positioned {
        float x();
        float y();

        void moveTo(float x, float y);
    }

    private float fromX, fromY, toX, toY;

    @Override
    protected void begin() {
        fromX = actor.x();
        fromY = actor.y();
    }

    @Override
    protected void update(float percent) {
        actor.moveTo(fromX + (toX - fromX) * percent, fromY + (toY - fromY) * percent);
    }

    public void setTo(float x, float y) {
        toX = x;
        toY = y;
    }
}
