package core.World.WorldGenerator;

import core.Constants;
import core.WorldPart;
import core.g2d.Render;
import core.g2d.StackfulRender;
import core.g2d.Texture;
import core.graphic.Color;

import static core.Global.player;
import static core.Global.world;

public class Background {
    static final float SCALE_X = 1.5f;
    static final float SCALE_Y = 1.5f;
    static final long FADE_DURATION = 3000;
    static final float BACKDROP_WIDTH = 3000f * SCALE_X;
    static final int color = Color.rgba8888(255, 255, 255, 255);

    static Biomes currentBiome = null;
    static Biomes previousBiome = null;
    static long swap = 0;

    static int drawAlpha;
    static Biomes drawPrevBack;
    static Biomes drawCurrBack;
    static float drawX;

    static double backgroundScrollX = 0f;
    static double lastPlayerX = 0f;
    static boolean isInitialized = false;
    private static volatile boolean frozen;

    public static void pause() {
        frozen = true;
    }

    public static void resume() {
        frozen = false;
    }

    public static boolean isFrozen() {
        return frozen;
    }

    public static WorldPart part() {
        return Part.INSTANCE;
    }

    private static final class Part implements WorldPart {
        static final Part INSTANCE = new Part();

        @Override
        public void pause() {
            Background.pause();
        }

        @Override
        public void resume() {
            Background.resume();
        }
    }

    public static void update() {
        if (frozen) {
            return;
        }
        Biomes biome = world.getBiomes(player.blockX());
        long t = System.currentTimeMillis();

        if (currentBiome == null) {
            currentBiome = biome;
        } else if (biome != currentBiome) {
            previousBiome = currentBiome;
            currentBiome = biome;
            swap = t;
        }

        float leftBorder = Constants.World.SWAP_AREA;
        float rightBorder = world.sizeX - Constants.World.SWAP_AREA;
        float worldWidth = rightBorder - leftBorder;
        double playerX = player.x();

        if (!isInitialized) {
            lastPlayerX = playerX;
            isInitialized = true;
        }

        double deltaPlayerX = playerX - lastPlayerX;
        if (Math.abs(deltaPlayerX) > worldWidth * 0.5f) {
            if (deltaPlayerX > 0) {
                deltaPlayerX -= worldWidth;
            } else {
                deltaPlayerX += worldWidth;
            }
        }

        backgroundScrollX -= (float) (deltaPlayerX * 1.2f);
        backgroundScrollX %= BACKDROP_WIDTH;
        if (backgroundScrollX > 0) {
            backgroundScrollX -= BACKDROP_WIDTH;
        }
        lastPlayerX = playerX;

        drawX = (float) backgroundScrollX;
        long last = t - swap;
        if (last > FADE_DURATION) {
            last = FADE_DURATION;
        }

        drawAlpha = (int) (last * 255 / FADE_DURATION);
        drawPrevBack = previousBiome;
        drawCurrBack = currentBiome;

        if (last >= FADE_DURATION) {
            previousBiome = null;
        }
    }

    public static void draw() {
        StackfulRender.pushState(() -> {
            StackfulRender.z(Render.LAYER_SCENERY);
            StackfulRender.scale(SCALE_X, SCALE_Y);

            var bPrev = drawPrevBack;
            var bCurr = drawCurrBack;
            int alphaOld = 255 - drawAlpha;
            if (bPrev != null && alphaOld > 0) {
                drawBackdrop(bPrev.getBackdrop(), Color.withA(color, alphaOld), drawX);
            }
            if (bCurr != null) {
                drawBackdrop(bCurr.getBackdrop(), Color.withA(color, bPrev != null ? drawAlpha : 255), drawX);
            }
        });
    }

    private static void drawBackdrop(Texture backdrop, int color, float startX) {
        StackfulRender.draw(backdrop, color, startX, 0);
        StackfulRender.draw(backdrop, color, startX + BACKDROP_WIDTH, 0);
        StackfulRender.draw(backdrop, color, startX - BACKDROP_WIDTH, 0);
    }
}
