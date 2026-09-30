package core.graphic.effects;

public abstract class Effect {
    protected boolean active;

    public abstract void update(float dt);

    public abstract void draw();

    public abstract void setActive(boolean active);
}
