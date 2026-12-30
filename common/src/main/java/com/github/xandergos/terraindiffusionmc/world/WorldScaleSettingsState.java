package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.config.ConfigValues;
import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.saveddata.SavedData;

/**
 * Persisted per-world settings for terrain diffusion.
 *
 * <p>This is stored in the world save via Minecraft's saved data storage.
 */
public final class WorldScaleSettingsState extends SavedData {

    private static final Codec<WorldScaleSettingsState> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Codec.INT.optionalFieldOf("scale", WorldScaleManager.DEFAULT_SCALE)
                    .forGetter(WorldScaleSettingsState::getScale),
            Codec.BOOL.optionalFieldOf("explicit_scale", false)
                    .forGetter(WorldScaleSettingsState::hasExplicitScale),
            Codec.DOUBLE.optionalFieldOf("base_elevation_scale", ConfigValues.DEFAULT_BASE_ELEVATION_SCALE)
                    .forGetter(WorldScaleSettingsState::getBaseElevationScale),
            Codec.BOOL.optionalFieldOf("explicit_base_elevation_scale", false)
                    .forGetter(WorldScaleSettingsState::hasExplicitBaseElevationScale)
    ).apply(instance, WorldScaleSettingsState::new));

    private int scale;
    private boolean explicitScale;
    private double baseElevationScale;
    private boolean explicitBaseElevationScale;

    /**
     * Creates a state from persisted or default values.
     */
    private WorldScaleSettingsState(
            int configuredScale,
            boolean hasExplicitScale,
            double configuredBaseElevationScale,
            boolean hasExplicitBaseElevationScale) {
        this.scale = WorldScaleManager.clampScale(configuredScale);
        this.explicitScale = hasExplicitScale;
        this.baseElevationScale = ConfigValues.clampBaseElevationScale(configuredBaseElevationScale);
        this.explicitBaseElevationScale = hasExplicitBaseElevationScale;
    }

    public static WorldScaleSettingsState createDefault() {
        return new WorldScaleSettingsState(
                WorldScaleManager.DEFAULT_SCALE,
                false,
                ConfigValues.DEFAULT_BASE_ELEVATION_SCALE,
                false
        );
    }

    /**
     * Type descriptor used by the saved data storage.
     */
    public static final SavedData.Factory<WorldScaleSettingsState> TYPE =
            new SavedData.Factory<>(
                    WorldScaleSettingsState::createDefault,
                    WorldScaleSettingsState::fromNbt,
                    null
            );

    // Type descriptor helper
    public static WorldScaleSettingsState fromNbt(CompoundTag nbt, HolderLookup.Provider registryLookup) {
        return CODEC.parse(NbtOps.INSTANCE, nbt)
                .result()
                .orElseGet(WorldScaleSettingsState::createDefault);
    }

    // Type descriptor helper
    @Override
    public CompoundTag save(CompoundTag nbt, HolderLookup.Provider registryLookup) {
        CODEC.encodeStart(NbtOps.INSTANCE, this)
                .result()
                .ifPresent(encoded -> nbt.merge((CompoundTag) encoded));
        return nbt;
    }

    /**
     * Returns the currently persisted world scale.
     */
    public int getScale() {
        return scale;
    }

    /**
     * Returns whether this world has an explicitly chosen scale.
     */
    public boolean hasExplicitScale() {
        return explicitScale;
    }

    /**
     * Applies a new persisted world scale and marks the state dirty.
     */
    public void setScale(int configuredScale) {
        this.scale = WorldScaleManager.clampScale(configuredScale);
        this.explicitScale = true;
        setDirty();
    }

    /**
     * Returns the currently persisted regional base elevation scale for this world.
     */
    public double getBaseElevationScale() {
        return baseElevationScale;
    }

    /**
     * Returns whether this world has an explicitly persisted base elevation scale.
     */
    public boolean hasExplicitBaseElevationScale() {
        return explicitBaseElevationScale;
    }

    /**
     * Persists the regional base elevation scale for this world and marks the state dirty.
     */
    public void setBaseElevationScale(double configuredBaseElevationScale) {
        this.baseElevationScale = ConfigValues.clampBaseElevationScale(configuredBaseElevationScale);
        this.explicitBaseElevationScale = true;
        setDirty();
    }
}
