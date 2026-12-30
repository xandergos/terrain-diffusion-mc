package com.github.xandergos.terraindiffusionmc.config;

/**
 * Immutable snapshot of all {@code terrain-diffusion-mc.toml} configuration values.
 */
public record ConfigValues(
        InferenceDevice inferenceDevice,
        boolean offloadModels,
        boolean validateModel,
        int explorerPort,
        int tileSize,
        int spawnSearchInitialSize,
        int spawnSearchMaxSize,
        double baseElevationScale
) {
    public static final InferenceDevice DEFAULT_INFERENCE_DEVICE = InferenceDevice.GPU;
    public static final boolean DEFAULT_OFFLOAD_MODELS = true;
    public static final boolean DEFAULT_VALIDATE_MODEL = true;
    public static final int DEFAULT_EXPLORER_PORT = 19801;
    public static final int DEFAULT_TILE_SIZE = 256;
    public static final int DEFAULT_SPAWN_SEARCH_INITIAL_SIZE = 16;
    public static final int DEFAULT_SPAWN_SEARCH_MAX_SIZE = 128;
    public static final double DEFAULT_BASE_ELEVATION_SCALE = 1.0;

    public static final int MIN_PORT = 1;
    public static final int MAX_PORT = 65535;
    public static final int MIN_SPAWN_SEARCH_SIZE = 1;
    public static final int MAX_SPAWN_SEARCH_SIZE = 1024;
    public static final double MIN_BASE_ELEVATION_SCALE = 0.1;
    public static final double MAX_BASE_ELEVATION_SCALE = 1.0;

    public ConfigValues {
        inferenceDevice = inferenceDevice != null ? inferenceDevice : DEFAULT_INFERENCE_DEVICE;
        if (!isValidPort(explorerPort)) {
            explorerPort = DEFAULT_EXPLORER_PORT;
        }
        if (!isValidTileSize(tileSize)) {
            tileSize = DEFAULT_TILE_SIZE;
        }
        spawnSearchInitialSize = clamp(spawnSearchInitialSize, MIN_SPAWN_SEARCH_SIZE, MAX_SPAWN_SEARCH_SIZE);
        spawnSearchMaxSize = clamp(spawnSearchMaxSize, MIN_SPAWN_SEARCH_SIZE, MAX_SPAWN_SEARCH_SIZE);
        if (spawnSearchInitialSize > spawnSearchMaxSize) {
            spawnSearchMaxSize = spawnSearchInitialSize;
        }
        baseElevationScale = clampBaseElevationScale(baseElevationScale);
    }

    /**
     * Returns the default configuration values.
     */
    public static ConfigValues defaults() {
        return new ConfigValues(
                DEFAULT_INFERENCE_DEVICE,
                DEFAULT_OFFLOAD_MODELS,
                DEFAULT_VALIDATE_MODEL,
                DEFAULT_EXPLORER_PORT,
                DEFAULT_TILE_SIZE,
                DEFAULT_SPAWN_SEARCH_INITIAL_SIZE,
                DEFAULT_SPAWN_SEARCH_MAX_SIZE,
                DEFAULT_BASE_ELEVATION_SCALE
        );
    }

    /**
     * Returns {@code true} if {@code value} is a valid TCP port number ({@code 1..65535}).
     */
    public static boolean isValidPort(int value) {
        return value >= MIN_PORT && value <= MAX_PORT;
    }

    /**
     * Returns {@code true} if {@code value} is a positive power of two (128, 256, 512, ...).
     */
    public static boolean isValidTileSize(int value) {
        return value > 0 && (value & (value - 1)) == 0;
    }

    /**
     * Returns {@code true} if {@code value} is finite and within {@code [0.1, 1.0]}.
     */
    public static boolean isValidBaseElevationScale(double value) {
        return Double.isFinite(value)
                && value >= MIN_BASE_ELEVATION_SCALE
                && value <= MAX_BASE_ELEVATION_SCALE;
    }

    /**
     * Maps non-finite values to {@link #DEFAULT_BASE_ELEVATION_SCALE} and clamps finite
     * values to {@code [0.1, 1.0]}.
     */
    public static double clampBaseElevationScale(double value) {
        if (!Double.isFinite(value)) {
            return DEFAULT_BASE_ELEVATION_SCALE;
        }
        return Math.max(MIN_BASE_ELEVATION_SCALE, Math.min(MAX_BASE_ELEVATION_SCALE, value));
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
