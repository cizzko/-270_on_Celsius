package core.content.blocks;

import core.content.*;
import core.content.entity.BlockEntity;
import core.g2d.Atlas;
import org.jetbrains.annotations.MustBeInvokedByOverriders;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

import static core.WorldCoordinates.toBlock;
import static core.WorldCoordinates.toWorld;
import static core.math.MathUtil.toByteExact;
import static core.math.MathUtil.toShortExact;
import static core.util.TypeUtil.canonicalNameOrParent;

public class Block implements ContentType, Loadable {
    public static Block AIR;

    public final String key;
    public short id;

    public byte tileCountX, tileCountY;

    public short maxHp;
    public byte resistance; // [0,100]
    public float density;
    public short thermalCapacity, thermalConductivity, emissivity, albedo;
    public float glowCoeff;
    public byte lightTransmission, lightDiffusion, lightEmission;
    public Atlas.Region texture;
    public ItemStack[] requirements;
    public @Nullable Block createWith;
    public Type type;

    public Block(String key) {
        this.key = key;
    }

    @Override
    @MustBeInvokedByOverriders
    public void load(ContentLoader cnt) {
        this.maxHp = toShortExact(cnt.node().path("MaxHp").asInt(100));
        //теплопередача
        //не может быть больше половину сапасити
        this.thermalConductivity = toShortExact(cnt.node().path("ThermalConductivity").asInt(170));
        //теплоемкость
        this.thermalCapacity = toShortExact(cnt.node().path("ThermalCapacity").asInt(600));
        //радиационное излучение
        this.emissivity = toShortExact(cnt.node().path("Emissivity").asInt(100));
        //отражение лучей
        this.albedo = toShortExact(cnt.node().path("Albedo").asInt(15));
        //todo это же альбедо..
        this.glowCoeff = (float) cnt.node().path("GlowCoeff").asDouble(1);

        this.texture = cnt.readTexture("Texture");
        this.requirements = cnt.readItemStacksUnresolved(cnt.node().path("Requirements"));

        this.tileCountX = toByteExact(toBlock(toWorld(texture.width())));
        this.tileCountY = toByteExact(toBlock(toWorld(texture.height())));

        String createWithId = cnt.node().path("CreateWith").asText(null);
        this.createWith = (createWithId == null || createWithId.equals("player")) ? null : cnt.readBlockUnresolved("CreateWith");

        this.density = (float) cnt.node().path("Density").asDouble(1);
        this.resistance        = toByteExact(cnt.node().path("Resistance").asInt(90));
        this.lightTransmission = toByteExact(cnt.node().path("LightTransmission").asInt(100));
        this.lightDiffusion    = toByteExact(cnt.node().path("LightDiffusion").asInt(10));
        this.lightEmission     = toByteExact(cnt.node().path("LightEmission").asInt(0));
        this.type = Type.valueOf(cnt.node().path("Type").asText(Type.SOLID.name()).toUpperCase(Locale.ROOT));
    }

    @Override
    @MustBeInvokedByOverriders
    public void resolve(ContentResolver res) {
        res.resolveItemStacks(requirements);
        if (createWith != null) {
            this.createWith = res.resolveBlock(createWith);
        }
    }

    public final String key() {
        return key;
    }

    public final short id() { return id; }
    public final void setId(short id) { this.id = id; }

    public boolean isMultiblock() { return tileCountX > 1 || tileCountY > 1; }

    public @Nullable BlockEntity createEntity(int x, int y) {
        var ent = constructEntity();
        if (ent != null) {
            ent.setPosition(x, y);
            ent.init();
        }
        return ent;
    }

    public boolean isEntity() {
        return false;
    }

    protected @Nullable BlockEntity constructEntity() { return null; }

    @Override
    public final boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Block that)) {
            return false;
        }
        return key.equals(that.key);
    }

    @Override
    public final int hashCode() {
        return key.hashCode();
    }

    //todo
    @Override
    public final String toString() {
        return canonicalNameOrParent(getClass()) + "['" + key + "']";
    }

    // Никогда не переставляйте порядок констант в этом перечислении
    // От этого зависит работа ContentManager
    // TODO(Skat): есть идея прямо в классе тут хранить beginId,endId промежутки
    public enum Type {
        GAS,
        LIQUID,
        SOLID,    // Твёрдая поверхность на которой можно стоять и строить
        PLASMA,
        WALKABLE;  // Листва, паутина и остальные блоки, через которые можно проходить (падать)

        public static final Type[] VALUES = values();
    }
}
