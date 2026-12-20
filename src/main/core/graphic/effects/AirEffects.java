package core.graphic.effects;

public final class AirEffects {
    private AirEffects() {
    }

    public static final HeatHazePost heatHazePost = new HeatHazePost();
    public static final SuctionEffect suction = new SuctionEffect();
    public static final SparkExplosionEffect sparkExplosion = new SparkExplosionEffect();

    public static void update(float dt) {
        heatHazePost.updateCpu(dt);
        suction.update(dt);
        sparkExplosion.update(dt);
    }

    public static void updateGpu() {
        heatHazePost.updateGpu();
    }

    public static boolean bind() {
        if (heatHazePost.active()) {
            heatHazePost.bind();
            return true;
        }
        return false;
    }

    public static void draw() {
        if (heatHazePost.active()) {
            heatHazePost.draw();
        }
        if (suction.active()) {
            suction.draw();
        }
        if (sparkExplosion.active()) {
            sparkExplosion.draw();
        }
    }

    public static void unbind() {
        heatHazePost.unbind();
    }

    public static void onReset() {
        heatHazePost.reset();
    }
}
