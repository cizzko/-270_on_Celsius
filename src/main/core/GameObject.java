package core;

public abstract class GameObject implements AssetLifecycle, WorldPart {

    private boolean paused;

    @Override
    public void onLoaded() {
    }

    @Override
    public void onUnloaded() {

    }

    @Override
    public void pause() {
        paused = true;
    }

    @Override
    public void resume() {
        paused = false;
    }

    protected boolean paused() {
        return paused;
    }

    public void update() {

    }

    public void draw() {

    }
}
