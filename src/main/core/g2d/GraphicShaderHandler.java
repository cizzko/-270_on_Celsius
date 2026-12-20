package core.g2d;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import core.assets.AssetHandler;
import core.assets.AssetReleaser;
import core.assets.AssetResolver;
import core.util.Config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.Future;

import static core.g2d.OpenGL.*;

public final class GraphicShaderHandler extends AssetHandler<Shader, Void, GraphicShaderHandler.State> {
    public GraphicShaderHandler() {
        super(Shader.class, "shaders/graphic");
    }

    @Override
    public void release(AssetReleaser rel, Shader asset) {
        asset.close();
    }

    @Override
    public void loadAsync(AssetResolver res, String name, Void params, State state) {
        state.vertexFormatSource = res.fork(() -> {
            ObjectNode node;
            try (var is = Files.newInputStream(dir.resolve(name + Shader.META_EXT))) {
                node = (ObjectNode) Config.json.readTree(is);
            }
            state.fragSource = res.fork(() -> Files.readString(dir.resolve(appendExt(node.path("fragment"), name, Shader.FRAG_EXT))));
            state.vertSource = res.fork(() -> Files.readString(dir.resolve(appendExt(node.path("vertex"), name, Shader.VERT_EXT))));

            var attributes = node.path("attributes");

            var attributesList = new ArrayList<VertexAttribute>(attributes.size());
            attributes.forEachEntry((_, value) -> {
                int size = value.required("size").asInt();
                var type = VertexAttribute.Type.valueOf(
                        value.required("type").asText().toUpperCase(Locale.ROOT));
                int divisor = value.path("divisor").asInt(0);
                int stream = value.path("stream").asInt(0);

                var formatStr = value.required("format").asText().toUpperCase(Locale.ROOT);
                var format = switch (formatStr) {
                    case "DIRECT" -> switch (type) {
                        case FLOAT -> VertexAttribute.Format.DIRECT_FLOAT;
                        case UNSIGNED_BYTE, BYTE, UNSIGNED_SHORT, SHORT, UNSIGNED_INT, INT ->
                                VertexAttribute.Format.INTEGRAL;
                    };
                    case "NORMALIZED" -> VertexAttribute.Format.NORMALIZED;
                    default -> throw new IllegalArgumentException("Unknown format: '" + formatStr + "'");
                };
                attributesList.add(VertexAttribute.create(size, type, divisor, format, stream));
            });

            return new VertexFormat(attributesList.toArray(new VertexAttribute[0]));
        });
    }

    @Override
    public Shader loadSync(AssetResolver res, String name, Void params, State state) throws Exception {
        var vertSource = state.vertSource.resultNow();
        var fragSource = state.fragSource.resultNow();
        var vertexFormat = state.vertexFormatSource.resultNow();
        var preproc = GLSLPreprocessor.processPipeline(
                name, vertSource, fragSource, OpenGL.computeInjectedText(),
                CAN_USE_EXPLICIT_UNIFORM_LOCATIONS,
                CAN_USE_EXPLICIT_OUT_LOCATIONS,
                GL_ARB_bindless_texture);
        return Shader.load(name, preproc, vertexFormat);
    }

    @Override
    protected Void createParams() {
        return null;
    }

    @Override
    protected State createState() {
        return new State();
    }

    public static final class State {
        Future<String> vertSource, fragSource;
        Future<VertexFormat> vertexFormatSource;
    }

    private static Path appendExt(JsonNode nameProperty, String name, String ext) {
        String text = nameProperty.asText(null);
        return Path.of(text == null ? (name + ext) : text);
    }
}
