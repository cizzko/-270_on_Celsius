package core.g2d;

import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Future;

import javax.imageio.ImageIO;

import com.fasterxml.jackson.databind.node.ObjectNode;

import core.assets.AssetHandler;
import core.assets.AssetReleaser;
import core.assets.AssetResolver;
import core.graphic.TexturePalette;
import core.util.Config;

import static core.g2d.Atlas.*;
import static core.math.MathUtil.toShortExact;

public final class AtlasHandler extends AssetHandler<Atlas, Void, AtlasHandler.State> {
    public AtlasHandler() {
        super(Atlas.class, "");
    }

    @Override
    public void release(AssetReleaser rel, Atlas asset) {
        rel.release(asset.texture);
    }

    @Override
    public void loadAsync(AssetResolver res, String name, Void params, State state) {
        state.texture = res.load(Texture.class, name + ATLAS_EXT);
        state.meta = res.fork(() -> {
            ObjectNode meta;
            try (var is = Files.newInputStream(dir.resolve(name + META_EXT))) {
                meta = (ObjectNode) Config.json.readTree(is);
            }

            var atlas = new Atlas();
            var tmpRegions = new HashMap<String, Atlas.Region>();
            int atlasWidth = meta.required("width").asInt();
            int atlasHeight = meta.required("height").asInt();
            meta.required("regions").forEachEntry((regionName, regMeta) -> {
                var regionObject = (ObjectNode) regMeta;
                short x = toShortExact(regionObject.required("x").asInt());
                short y = toShortExact(regionObject.required("y").asInt());
                short width = toShortExact(regionObject.required("width").asInt());
                short height = toShortExact(regionObject.required("height").asInt());
                tmpRegions.put(regionName, new Atlas.Region(atlas, regionName, x, y, width, height,
                        atlasWidth, atlasHeight));
            });
            String errorRegionName = meta.required("error").asText();

            Atlas.Region errorRegion = tmpRegions.get(errorRegionName);
            if (errorRegion == null) {
                throw new IllegalArgumentException("No error region");
            }
            atlas.regions = Map.copyOf(tmpRegions);
            atlas.errorRegion = errorRegion;

            // TODO: а что в смысле 2 раза читаем атлас. Либо читать в loadSync либо тут...
            try (var is = Files.newInputStream(dir.resolve(name + ATLAS_EXT))) {
                TexturePalette.sampleAtlas(atlas.regions, ImageIO.read(is));
            }
            return atlas;
        });
    }

    @Override
    public Atlas loadSync(AssetResolver res, String name, Void params, State state) {
        var atlas = state.meta.resultNow();
        atlas.texture = state.texture.resultNow();
        return atlas;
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
        private Future<Texture> texture;
        private Future<Atlas> meta;
    }
}
