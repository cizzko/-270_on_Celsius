package core;

import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

import core.World.Creatures.Player.Inventory.Inventory;
import core.g2d.StackfulRender;
import core.graphic.effects.AirEffects;
import core.math.AABB;
import core.util.Commandline;

import static core.Global.player;
import static core.g2d.Render.LAYER_ENTITIES;
//а я не знаю как красивее
public final class AutosaveScene {

    private static final float EXIT_TIME = 0.45f;
    private static final float ENTER_TIME = 0.45f;
    private static final float HOLD_DELAY = 3.0f;
    private static final float MAX_TOTAL_TIME = 20f;
    private static final float SAVE_FINISH_TIMEOUT = 2.0f;
    private static final float CLOSE_SETTLE_DELAY = 0.2f;

    private final PlayGameScene scene;
    private final Cassette cassette = new Cassette();
    private final AABB suctionHole = new AABB();

    private Stage stage = Stage.NONE;
    private float time;
    private boolean saved;
    private float homeX, homeY;
    private Inventory.Snapshot snapshot;
    private volatile BooleanSupplier saveAction;
    private float holdStartTime = -1f;
    private float waitTailStartTime = -1f;
    private float closeDoneStartTime = -1f;
    private float failShakeStartTime = -1f;
    private float failExplodedStartTime = -1f;
    private volatile boolean saveFinished = false;
    private volatile boolean saveSucceeded = false;
    private boolean thawPending;
    private float thawWaitTime;
    private long saveStartNanos;

    private enum Stage {
        NONE,
        EXIT,
        HOLD,
        WAIT_TAIL,
        CLOSE,
        ENTER,
        FAIL_SHAKE,
        FAIL_EXPLODED
    }

    public AutosaveScene(PlayGameScene scene) {
        this.scene = scene;
    }

    public boolean running() {
        return stage != Stage.NONE || thawPending;
    }

    public void preload() {
        cassette.preload();
    }

    public void start(Runnable saveAction) {
        start(() -> {
            saveAction.run();
            return true;
        });
    }

    public void start(BooleanSupplier saveAction) {
        if (running()) {
            return;
        }
        this.saveAction = saveAction;
        stage = Stage.EXIT;
        time = 0;
        holdStartTime = -1f;
        waitTailStartTime = -1f;
        closeDoneStartTime = -1f;
        failShakeStartTime = -1f;
        failExplodedStartTime = -1f;
        saved = false;
        saveFinished = false;
        saveSucceeded = false;

        scene.freezeAll();
        snapshot = Inventory.capture();
        Inventory.setOpen(false);

        float cx = (float) (player.x() + player.width() / 2);
        float cy = (float) (player.y() + player.height() / 2);
        float hx = cx;
        float hy = (float) (player.y() + player.height() + 3f);
        homeX = cx;
        homeY = cy;

        cassette.begin(cx, cy);
        cassette.startExit(hx, hy, EXIT_TIME * Time.ONE_SECOND);
    }

    private void aimSuctionAtHole() {
        if (cassette.writeHoleBounds(suctionHole)) {
            AirEffects.suction.setTargetArea(suctionHole);
        } else {
            AirEffects.suction.setTarget(cassette.x(), cassette.y());
        }
    }

    public void update() {
        if (thawPending) {
            thawWaitTime += Time.delta;
            if (saveFinished) {
                completeFinish();
            } else if (thawWaitTime >= SAVE_FINISH_TIMEOUT * Time.ONE_SECOND) {
                Application.log.warn("Autosave write still running after " + SAVE_FINISH_TIMEOUT + "s, thawing world anyway");
                completeFinish();
            }
            return;
        }
        if (stage == Stage.NONE) {
            return;
        }
        float delta = Time.delta;
        time += delta;

        cassette.update(delta);
        aimSuctionAtHole();

        cassette.setShakeIntensity(AirEffects.suction.shakeFactor());

        switch (stage) {
            case EXIT:
                if (cassette.isActionDone()) {
                    stage = Stage.HOLD;
                    cassette.startOpening();
                    AirEffects.suction.start(cassette.x(), cassette.y());
                    aimSuctionAtHole();
                }
                break;
            case HOLD:
                if (!saved) {
                    saved = true;
                    saveStartNanos = System.nanoTime();
                    saveFinished = false;
                    saveSucceeded = false;
                    BooleanSupplier action = saveAction;
                    CompletableFuture.runAsync(() -> {
                        try {
                            boolean ok = (action != null) && action.getAsBoolean();
                            saveSucceeded = ok;
                            if (!ok) {
                                Application.log.error("Autosave reported failure");
                                Commandline.error("Autosave failed: disk write returned false");
                            }
                        } catch (Exception ex) {
                            saveSucceeded = false;
                            Application.log.error("Autosave execution exception", ex);
                            Commandline.error("Autosave execution exception: " + ex.getMessage(), ex);
                        } finally {
                            saveFinished = true;
                        }
                    });
                    holdStartTime = time;
                }

                if (saveFinished) {
                    boolean holdDone = (time - holdStartTime) >= HOLD_DELAY * Time.ONE_SECOND;
                    if (holdDone) {
                        long elapsedMs = (System.nanoTime() - saveStartNanos) / 1_000_000;
                        Application.log.info("Autosave write: " + elapsedMs + " ms");
                        AirEffects.suction.stop();
                        stage = Stage.WAIT_TAIL;
                        waitTailStartTime = time;
                    }
                }
                break;
            case WAIT_TAIL:
                boolean tailFinished = !AirEffects.suction.active() || (AirEffects.suction.aliveCount() == 0 && !AirEffects.suction.sucking());
                boolean tailTimeout = (time - waitTailStartTime) >= 4.0f * Time.ONE_SECOND;
                if (tailFinished || tailTimeout) {
                    if (saveSucceeded) {
                        cassette.startClosing();
                        stage = Stage.CLOSE;
                    } else {
                        cassette.triggerMalfunction();
                        stage = Stage.FAIL_SHAKE;
                        failShakeStartTime = time;
                    }
                }
                break;
            case CLOSE:
                if (closeDoneStartTime < 0f) {
                    if (cassette.isClosingDone()) {
                        closeDoneStartTime = time;
                    }
                } else if ((time - closeDoneStartTime) >= CLOSE_SETTLE_DELAY * Time.ONE_SECOND) {
                    cassette.startEnter(homeX, homeY, ENTER_TIME * Time.ONE_SECOND);
                    stage = Stage.ENTER;
                }
                break;
            case ENTER:
                if (cassette.isActionDone()) {
                    finish();
                }
                break;
            case FAIL_SHAKE:
                if ((time - failShakeStartTime) >= 0.8f * Time.ONE_SECOND) {
                    AirEffects.sparkExplosion.explode(cassette.x(), cassette.y());
                    cassette.destroy();
                    stage = Stage.FAIL_EXPLODED;
                    failExplodedStartTime = time;
                }
                break;
            case FAIL_EXPLODED:
                if ((time - failExplodedStartTime) >= 0.85f * Time.ONE_SECOND) {
                    Application.log.error("Autosave failed: Cassette exploded!");
                    Commandline.error("Autosave failed: Cassette overloaded and exploded!");
                    finish();
                }
                break;
        }
        if (time > MAX_TOTAL_TIME * Time.ONE_SECOND) {
            Application.log.warn("Autosave scene timeout, forcing finish");
            finish();
        }
    }

    public void draw() {
        if (stage != Stage.NONE) {
            StackfulRender.pushState(() -> {
                StackfulRender.z(LAYER_ENTITIES);
                cassette.draw();
            });
        }
    }

    private void completeFinish() {
        if (!thawPending) {
            return;
        }
        thawPending = false;
        scene.thawAll();
        Application.log.info("Autosave scene finished");
    }

    public void finish() {
        if (stage == Stage.NONE) {
            return;
        }
        time = 0;
        holdStartTime = -1f;
        waitTailStartTime = -1f;
        closeDoneStartTime = -1f;
        failShakeStartTime = -1f;
        failExplodedStartTime = -1f;
        saved = false;
        saveSucceeded = false;
        saveAction = null;
        cassette.setShakeIntensity(0f);
        try {
            if (snapshot != null) {
                Inventory.restore(snapshot);
                snapshot = null;
            }
            AirEffects.suction.stopImmediate();
        } finally {
            thawPending = true;
            thawWaitTime = 0f;
            stage = Stage.NONE;
        }
        if (saveFinished) {
            completeFinish();
        }
    }
}
