package core.g2d;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Future;

import core.assets.AssetHandler;
import core.assets.AssetReleaser;
import core.assets.AssetResolver;

import static org.lwjgl.opengl.GL46.*;

public final class GifAnimationHandler extends AssetHandler<GifAnimation, GifAnimationHandler.Params, GifAnimationHandler.State> {

    public GifAnimationHandler() {
        super(GifAnimation.class, "");
    }

    @Override
    public void release(AssetReleaser rel, GifAnimation asset) {
        asset.close();
    }

    @Override
    public void loadAsync(AssetResolver res, String name, Params params, State state) {
        state.framesData = res.fork(() -> {
            Path file = dir.resolve(name);
            if (!Files.exists(file) && !name.endsWith(".gif")) {
                file = dir.resolve(name + ".gif");
            }
            try (InputStream in = Files.newInputStream(file)) {
                return GifAnimation.decodeFrames(in);
            }
        });
    }

    @Override
    public GifAnimation loadSync(AssetResolver res, String name, Params params, State state) {
        GifAnimation.FrameData[] frameData = state.framesData.resultNow();
        return GifAnimation.fromFrames(frameData, params.target, params.minFilter, params.magFilter, params.wrapS, params.wrapT);
    }

    @Override
    protected Params createParams() {
        return new Params();
    }

    @Override
    protected State createState() {
        return new State();
    }

    public static final class Params {
        public int target = GL_TEXTURE_2D;
        public int minFilter = GL_NEAREST;
        public int magFilter = GL_NEAREST;
        public int wrapS = GL_CLAMP_TO_EDGE;
        public int wrapT = GL_CLAMP_TO_EDGE;
    }

    public static final class State {
        private Future<GifAnimation.FrameData[]> framesData;
    }
}
