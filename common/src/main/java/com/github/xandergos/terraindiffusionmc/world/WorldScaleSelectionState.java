package com.github.xandergos.terraindiffusionmc.world;

import java.util.concurrent.atomic.AtomicReference;

/**
 * In-memory handoff for world-creation terrain settings selection.
 *
 * <p>In single-player, client and integrated server run in the same JVM, so this allows
 * the world-creation UI to pass initial terrain settings to server-side world initialization.
 */
public final class WorldScaleSelectionState {
    private static final AtomicReference<Integer> PENDING_SCALE = new AtomicReference<>();
    private static final AtomicReference<Boolean> PENDING_CLIMATE_BETA_ENABLED = new AtomicReference<>();

    private WorldScaleSelectionState() {
    }

    /**
     * Stores a pending scale selected in world creation UI.
     */
    public static void setPendingScale(int selectedScale) {
        PENDING_SCALE.set(WorldScaleManager.clampScale(selectedScale));
    }

    /**
     * Stores whether the world creation UI should enable the pipeline beta climate channel.
     */
    public static void setPendingClimateBetaEnabled(boolean enabled) {
        PENDING_CLIMATE_BETA_ENABLED.set(enabled);
    }

    /**
     * Stores all pending world-creation terrain settings at once.
     */
    public static void setPendingSettings(int selectedScale, boolean climateBetaEnabled) {
        setPendingScale(selectedScale);
        setPendingClimateBetaEnabled(climateBetaEnabled);
    }

    /**
     * Returns and clears the pending scale, if any.
     */
    public static Integer consumePendingScale() {
        return PENDING_SCALE.getAndSet(null);
    }

    /**
     * Returns and clears the pending climate-beta flag, if any.
     */
    public static Boolean consumePendingClimateBetaEnabled() {
        return PENDING_CLIMATE_BETA_ENABLED.getAndSet(null);
    }

    /**
     * Returns the currently selected pending scale, or the default if none is set.
     */
    public static int getPendingScaleOrDefault() {
        Integer pendingScale = PENDING_SCALE.get();
        return pendingScale != null ? pendingScale : WorldScaleManager.DEFAULT_SCALE;
    }

    /**
     * Returns the currently selected pending climate-beta flag, or the default if none is set.
     */
    public static boolean getPendingClimateBetaEnabledOrDefault() {
        Boolean pendingClimateBetaEnabled = PENDING_CLIMATE_BETA_ENABLED.get();
        return pendingClimateBetaEnabled != null
                ? pendingClimateBetaEnabled
                : WorldScaleManager.DEFAULT_USE_CLIMATE_BETA;
    }
}
