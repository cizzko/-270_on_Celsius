package core.g2d;

import core.util.FutureUtil;

import static core.Global.assets;
import static core.assets.AssetsManager.*;

public final class Shaders {
    private Shaders() {}

    public static Shader defaultShader;
    public static Shader repeat;
    public static Shader world;
    public static Shader heatHaze;
    public static Shader particleQuad;

    public static void init() {
        defaultShader = FutureUtil.join(assets.load(Shader.class, "default", LoadType.SYNC));
        StackfulRender.init(defaultShader);
    }

    public static void loadAll() {
        repeat = FutureUtil.join(assets.load(Shader.class, "repeat", LoadType.SYNC));
        world  = FutureUtil.join(assets.load(Shader.class, "world", LoadType.SYNC));
        heatHaze = FutureUtil.join(assets.load(Shader.class, "heatHaze", LoadType.SYNC));
        particleQuad = FutureUtil.join(assets.load(Shader.class, "particleQuad", LoadType.SYNC));
    }
}
