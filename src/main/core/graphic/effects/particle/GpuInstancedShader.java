package core.graphic.effects.particle;

import core.Global;
import core.assets.AssetsManager;
import core.g2d.Shader;
import core.g2d.ShaderHandler;
import core.g2d.Shaders;
import core.util.Disposable;

public final class GpuInstancedShader implements Disposable {
    private final Shader shader;

    public GpuInstancedShader(Shader shader) {
        this.shader = shader;
    }

    public Shader shader() {
        return shader;
    }

    public static GpuInstancedShader load(String name, String fragFile) {
        return new GpuInstancedShader(Global.assets.load(Shader.class, name, AssetsManager.LoadType.SYNC,
                (ShaderHandler.Params params) -> params.fragFile = fragFile).resultNow());
    }

    public void use() {
        shader.use();
    }

    public void setLogicalRatio(float x, float y) {
        shader.setUniformVec2f("u_logical_ratio", x, y);
    }

    public void setCameraPos(float x, float y) {
        shader.setUniformVec2f("u_camera_pos", x, y);
    }

    public void setTime(float t) {
        shader.setUniformFloat("u_time", t);
    }

    @Override
    public void close() {
        shader.close();
    }

    @Override
    public String toString() {
        return "GpuInstancedShader{gl=" + shader + '}';
    }
}
