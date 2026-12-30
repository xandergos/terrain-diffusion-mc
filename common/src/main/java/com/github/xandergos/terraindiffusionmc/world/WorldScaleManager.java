package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.config.ConfigValues;
import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import net.minecraft.server.level.ServerLevel;

/**
 * Runtime access for world-scoped terrain scale and per-world elevation shaping settings.
 */
public final class WorldScaleManager {
    public static final int DEFAULT_SCALE = 2;
    private static final int MIN_SCALE = 1;
    public static final int MAX_SCALE = 6;

    private static volatile int currentScale = DEFAULT_SCALE;
    private static volatile Float activeWorldBaseElevationScale = null;

    private WorldScaleManager() {
    }

    /**
     * Loads or creates per-world terrain settings and sets the active runtime values.
     *
     * <p>
     * For newly created worlds (no explicit saved scale or base elevation scale yet),
     * this snapshots the current global {@code terrain.base_elevation_scale} into the save.
     * Pre-existing worlds created before {@code base_elevation_scale} existed (explicit scale
     * already saved, no explicit base elevation scale) lock to {@code 1.0} so global config
     * changes never introduce chunk-border seams in older saves.
     */
    public static void initializeForWorld(ServerLevel serverWorld) {
        WorldScaleSettingsState worldScaleSettingsState = serverWorld.getDataStorage()
                .computeIfAbsent(WorldScaleSettingsState.TYPE, "terrain_diffusion_world_settings");

        boolean hadExplicitScale = worldScaleSettingsState.hasExplicitScale();
        if (!hadExplicitScale) {
            Integer pendingScale = WorldScaleSelectionState.consumePendingScale();
            int resolvedScale = pendingScale != null ? pendingScale : DEFAULT_SCALE;
            worldScaleSettingsState.setScale(resolvedScale);
        }

        if (!worldScaleSettingsState.hasExplicitBaseElevationScale()) {
            double resolvedBaseElevationScale = hadExplicitScale
                    ? ConfigValues.DEFAULT_BASE_ELEVATION_SCALE
                    : TerrainDiffusionConfig.baseElevationScale();
            worldScaleSettingsState.setBaseElevationScale(resolvedBaseElevationScale);
        }

        currentScale = clampScale(worldScaleSettingsState.getScale());
        activeWorldBaseElevationScale = (float) worldScaleSettingsState.getBaseElevationScale();
    }

    /**
     * Returns the currently active world scale.
     */
    public static int getCurrentScale() {
        return currentScale;
    }

    /**
     * Returns the active world's persisted regional base elevation scale when a world is
     * loaded, or falls back to the global TOML configuration otherwise (e.g. standalone explorer).
     */
    public static float getCurrentBaseElevationScale() {
        Float worldValue = activeWorldBaseElevationScale;
        if (worldValue != null) {
            return worldValue;
        }
        return (float) TerrainDiffusionConfig.baseElevationScale();
    }

    /**
     * Returns true if a world-scoped {@code base_elevation_scale} is currently active.
     */
    public static boolean hasActiveWorldBaseElevationScale() {
        return activeWorldBaseElevationScale != null;
    }

    /**
     * Clears the active world-scoped {@code base_elevation_scale} on server stop so
     * non-world tools fall back to global configuration.
     */
    public static void resetWorldBaseElevationScale() {
        activeWorldBaseElevationScale = null;
    }

    /** Test hook: sets the runtime scale without a ServerLevel / persistence. */
    public static void setScaleForTesting(int configuredScale) {
        currentScale = clampScale(configuredScale);
    }

    /**
     * Test hook: sets or clears ({@code null}) the runtime world-scoped
     * {@code base_elevation_scale} without a ServerLevel / persistence.
     */
    public static void setBaseElevationScaleForTesting(Float configuredScale) {
        activeWorldBaseElevationScale = configuredScale != null
                ? (float) ConfigValues.clampBaseElevationScale(configuredScale)
                : null;
    }

    /**
     * Updates world scale for the currently loaded world and persists it
     * immediately.
     */
    public static void setCurrentScale(ServerLevel serverWorld, int configuredScale) {
        int clampedScale = clampScale(configuredScale);

        WorldScaleSettingsState worldScaleSettingsState = serverWorld.getDataStorage()
                .computeIfAbsent(WorldScaleSettingsState.TYPE, "terrain_diffusion_world_settings");

        worldScaleSettingsState.setScale(clampedScale);
        currentScale = clampedScale;
    }

    /**
     * Clamps world scale to supported runtime bounds.
     */
    public static int clampScale(int configuredScale) {
        return Math.max(MIN_SCALE, Math.min(MAX_SCALE, configuredScale));
    }
}
