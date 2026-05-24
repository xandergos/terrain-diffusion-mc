package com.github.xandergos.terraindiffusionmc.world;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/**
 * Persisted per-world settings for terrain diffusion.
 *
 * <p>This is stored in the world save via Minecraft's persistent state manager.
 */
public final class WorldScaleSettingsState extends SavedData {
    private static final Codec<WorldScaleSettingsState> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Codec.INT.optionalFieldOf("scale", WorldScaleManager.DEFAULT_SCALE).forGetter(WorldScaleSettingsState::getScale),
            Codec.BOOL.optionalFieldOf("explicit_scale", false).forGetter(WorldScaleSettingsState::hasExplicitScale),
            Codec.BOOL.optionalFieldOf("use_climate_beta", WorldScaleManager.DEFAULT_USE_CLIMATE_BETA).forGetter(WorldScaleSettingsState::isClimateBetaEnabled)
    ).apply(instance, WorldScaleSettingsState::new));

    private int scale;
    private boolean explicitScale;
    private boolean climateBetaEnabled;

    private WorldScaleSettingsState(int configuredScale, boolean hasExplicitScale, boolean useClimateBeta) {
        this.scale = WorldScaleManager.clampScale(configuredScale);
        this.explicitScale = hasExplicitScale;
        this.climateBetaEnabled = useClimateBeta;
    }

    /**
     * Creates a default state for worlds that do not yet have saved terrain diffusion settings.
     */
    public static WorldScaleSettingsState createDefault() {
        return new WorldScaleSettingsState(
                WorldScaleManager.DEFAULT_SCALE,
                false,
                WorldScaleManager.DEFAULT_USE_CLIMATE_BETA);
    }

    /**
     * Type descriptor used by the persistent state manager.
     */
    public static final SavedDataType<WorldScaleSettingsState> TYPE =
            new SavedDataType<>("terrain_diffusion_world_settings", WorldScaleSettingsState::createDefault, CODEC, null);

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
     * Returns whether the pipeline beta climate channel should influence biome classification.
     */
    public boolean isClimateBetaEnabled() {
        return climateBetaEnabled;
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
     * Applies whether the pipeline beta climate channel should influence biome classification.
     */
    public void setClimateBetaEnabled(boolean enabled) {
        this.climateBetaEnabled = enabled;
        setDirty();
    }

    /**
     * Applies all persisted terrain diffusion world settings and marks the state dirty.
     */
    public void setSettings(int configuredScale, boolean useClimateBeta) {
        this.scale = WorldScaleManager.clampScale(configuredScale);
        this.explicitScale = true;
        this.climateBetaEnabled = useClimateBeta;
        setDirty();
    }
}
