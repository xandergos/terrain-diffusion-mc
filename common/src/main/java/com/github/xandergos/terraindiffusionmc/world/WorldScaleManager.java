package com.github.xandergos.terraindiffusionmc.world;

import net.minecraft.server.level.ServerLevel;

/**
 * Runtime access for world-scoped terrain settings.
 */
public final class WorldScaleManager {
    public static final int DEFAULT_SCALE = 2;
    public static final boolean DEFAULT_USE_CLIMATE_BETA = false;
    private static final int MIN_SCALE = 1;
    public static final int MAX_SCALE = 6;

    private static volatile int currentScale = DEFAULT_SCALE;
    private static volatile boolean currentClimateBetaEnabled = DEFAULT_USE_CLIMATE_BETA;

    private WorldScaleManager() {
    }

    /**
     * Loads or creates per-world terrain settings and sets the active runtime values.
     *
     * <p>If the world has no explicit stored settings yet, this applies pending
     * world-creation selection when present, otherwise falls back to the defaults.
     */
    public static void initializeForWorld(ServerLevel serverWorld) {
        WorldScaleSettingsState worldScaleSettingsState = serverWorld.getDataStorage()
                .computeIfAbsent(WorldScaleSettingsState.TYPE);

        if (!worldScaleSettingsState.hasExplicitScale()) {
            Integer pendingScale = WorldScaleSelectionState.consumePendingScale();
            Boolean pendingClimateBeta = WorldScaleSelectionState.consumePendingClimateBetaEnabled();
            int resolvedScale = pendingScale != null ? pendingScale : DEFAULT_SCALE;
            boolean resolvedClimateBeta = pendingClimateBeta != null ? pendingClimateBeta : DEFAULT_USE_CLIMATE_BETA;
            worldScaleSettingsState.setSettings(resolvedScale, resolvedClimateBeta);
        }

        currentScale = clampScale(worldScaleSettingsState.getScale());
        currentClimateBetaEnabled = worldScaleSettingsState.isClimateBetaEnabled();
    }

    /**
     * Returns the currently active world scale.
     */
    public static int getCurrentScale() {
        return currentScale;
    }

    /**
     * Returns whether biome classification should use the pipeline beta climate channel.
     */
    public static boolean isClimateBetaEnabled() {
        return currentClimateBetaEnabled;
    }

    /**
     * Updates world scale for the currently loaded world and persists it immediately.
     */
    public static void setCurrentScale(ServerLevel serverWorld, int configuredScale) {
        int clampedScale = clampScale(configuredScale);
        WorldScaleSettingsState worldScaleSettingsState = serverWorld.getDataStorage()
                .computeIfAbsent(WorldScaleSettingsState.TYPE);
        worldScaleSettingsState.setScale(clampedScale);
        currentScale = clampedScale;
    }

    /**
     * Updates the current world's climate beta setting and persists it immediately.
     */
    public static void setCurrentClimateBetaEnabled(ServerLevel serverWorld, boolean enabled) {
        WorldScaleSettingsState worldScaleSettingsState = serverWorld.getDataStorage()
                .computeIfAbsent(WorldScaleSettingsState.TYPE);
        worldScaleSettingsState.setClimateBetaEnabled(enabled);
        currentClimateBetaEnabled = enabled;
    }

    /**
     * Clamps world scale to supported runtime bounds.
     */
    public static int clampScale(int configuredScale) {
        return Math.max(MIN_SCALE, Math.min(MAX_SCALE, configuredScale));
    }
}
