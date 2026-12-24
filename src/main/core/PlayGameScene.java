package core;

import java.util.function.Consumer;

import core.World.Creatures.Physics;
import core.World.Creatures.Player.Inventory.Inventory;
import core.World.Creatures.Player.WorkbenchMenu.WorkbenchLogic;
import core.World.TemperatureMap;
import core.World.Weather.Sun;
import core.World.WorldGenerator.Background;
import core.g2d.Shaders;
import core.g2d.StackfulRender;
import core.gen.Uniforms;
import core.graphic.GuiDrawing;
import core.graphic.ShadowMap;
import core.graphic.WorldDrawing;
import core.graphic.effects.AirEffects;
import core.util.Commandline;
import core.util.Debug;

import static core.Global.*;
import static core.UIMenus.hudGroup;
import static core.World.Creatures.Player.Player.drawCurrentHP;
import static core.World.Creatures.Player.Player.updateInventoryInteraction;
import static core.g2d.Render.*;

public final class PlayGameScene extends GameScene {
    public final Sun sun = new Sun();

    private AutosaveScene autosave = new AutosaveScene(this);

    private boolean paused;

    public void togglePaused() {
        paused = !paused;
    }

    public void setPaused(boolean state) {
        if (paused == state) {
            return;
        }
        paused = state;
        if (autosave.running()) {
            return;
        }
        if (state) {
            freezeAll();
        } else {
            thawAll();
        }
    }

    public boolean isPaused() {
        return paused;
    }

    void freezeAll() {
        forEachPart(WorldPart::pause);
    }

    void thawAll() {
        forEachPart(WorldPart::resume);
    }

    private void forEachPart(Consumer<WorldPart> part) {
        if (player != null) {
            part.accept(player);
        }
        if (world != null) {
            part.accept(world);
        }
        part.accept(sun);
        part.accept(Physics.part());
        part.accept(Background.part());
        part.accept(Inventory.part());
        part.accept(TemperatureMap.part());
    }

    @Override
    public void onInit() {
        Debug.initPlaying();
        AutoSaveController.setScene(autosave);
        try {
            autosave.preload();
        } catch (Exception t) {
            Application.log.error("Cassette texture preload failed", t);
        }
        uiScene.add(hudGroup);
    }

    @Override
    protected void inputUpdate() {
        Hotkeys.inputUpdate();

        Hotkeys.updateHotkeys(this);
        WorkbenchLogic.updateInput();
        Commandline.inputUpdate();
        if (!paused && !autosave.running()) {
            updateInventoryInteraction();
        }
        Inventory.update();
    }

    @Override
    protected void update() {
        try {
            if (autosave.running()) {
                autosave.update();
                AirEffects.update(Time.delta);
                return;
            }
            AutoSaveController.update();
        } catch (Exception t) {
            Application.log.error("Error updating autosave in PlayGameScene", t);
            autosave.finish();
        }
        Physics.updatePhysics(this);
        player.updateCamera();
        sun.update();
        Background.update();
        if (!paused) {
            WorkbenchLogic.nearbyWorkbench.clear();
        }
        world.update();
        Inventory.updateBlocksPreview();
        AirEffects.update(Time.delta);
    }

    @Override
    protected void draw() {
        // Единая точка синхронизации ShadowMap перед любым чтением:
        // покрывает обычный кадр, паузу, автосейв и resize окна.
        ShadowMap.updateIfDirty();

        StackfulRender.z(LAYER_BACKGROUND);
        sun.draw();
        Background.draw();
        StackfulRender.z(LAYER_BLOCKS);
        StackfulRender.camera(camera);
        WorldDrawing.drawBlocks();
        Debug.drawPlayerBorders();

        StackfulRender.z(LAYER_ENTITIES);
        try (var state = StackfulRender.pushState()) {
            var worldShader = Shaders.world;
            state.shader = worldShader;
            var uniformBuffer = StackfulRender.uniformBuffer();
            var ublock = uniformBuffer.allocate(worldShader);
            ublock.pushVec2f(Uniforms.WorldShader.u_logical_ratio, Global.camera.projectionScale);
            uniformBuffer.push(ublock);

            state.uniformBlock(ublock);
            WorldDrawing.drawEntities();
            Debug.drawDebugBorders();
        }

        autosave.draw();

        WorkbenchLogic.draw();
        GuiDrawing.drawBlocksGui();

        uiScene.draw();
        drawCurrentHP();
        Debug.drawTextValues();
        Commandline.draw();
    }

    @Override
    protected void drawLoading() {

    }

    @Override
    public void onUnloaded() {
        super.onUnloaded();
        thawAll();
        Inventory.setOpen(false);
        WorkbenchLogic.resetState();
        uiScene.remove(hudGroup);
        player = null;
        world = null;
        entityPool.clear();
        WorldDrawing.resetState();
        TemperatureMap.stop();
        AirEffects.onReset();
    }
}
