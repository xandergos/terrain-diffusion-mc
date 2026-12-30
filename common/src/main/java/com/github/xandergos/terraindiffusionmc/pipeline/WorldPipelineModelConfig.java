package com.github.xandergos.terraindiffusionmc.pipeline;

import com.google.gson.Gson;
import com.google.gson.annotations.SerializedName;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Loads model-specific WorldPipeline constants from a JSON resource.
 *
 * <p>
 * The file format mirrors the Python WorldPipeline config so swapping
 * to a different trained model can be done by replacing a single config file.
 */
public final class WorldPipelineModelConfig {
    private static final String CONFIG_FILE_NAME = "world_pipeline_config.json";
    private static final Gson GSON = new Gson();
    private static volatile ConfigJson CONFIG;

    private WorldPipelineModelConfig() {
    }

    private static ConfigJson config() {
        ConfigJson current = CONFIG;
        if (current != null) {
            return current;
        }
        synchronized (WorldPipelineModelConfig.class) {
            if (CONFIG == null) {
                CONFIG = loadConfig();
            }
            return CONFIG;
        }
    }

    /** Native meters-per-pixel resolution used by the model outputs. */
    public static float nativeResolution() {
        return config().nativeResolution;
    }

    /** Latent compression factor between native and latent grids. */
    public static int latentCompression() {
        return config().latentCompression;
    }

    /** Coarse output denormalization means (6 channels). */
    public static float[] coarseMeans() {
        return config().coarseMeans.clone();
    }

    /** Coarse output denormalization stds (6 channels). */
    public static float[] coarseStds() {
        return config().coarseStds.clone();
    }

    /** Per-conditioning-channel SNR values (5 channels). */
    public static float[] conditioningSnr() {
        return config().condSnr.clone();
    }

    /** Synthetic map frequency multipliers (5 channels). */
    public static float[] frequencyMultipliers() {
        return config().frequencyMult.clone();
    }

    /** Residual output mean used at decode time. */
    public static float residualMean() {
        return config().residualMean;
    }

    /** Residual output std used at decode time. */
    public static float residualStd() {
        return config().residualStd;
    }

    /** Coarse pooling factor in the source Python pipeline config. */
    public static int coarsePooling() {
        return config().coarsePooling;
    }

    /** Coarse elevation pooling mode metadata from pipeline config. */
    public static String elevCoarsePoolMode() {
        return config().elevCoarsePoolMode;
    }

    /** Coarse p5 pooling mode metadata from pipeline config. */
    public static String p5CoarsePoolMode() {
        return config().p5CoarsePoolMode;
    }

    /** Histogram raw metadata from pipeline config; may be null. */
    public static float[] histogramRaw() {
        float[] raw = config().histogramRaw;
        return raw == null ? null : raw.clone();
    }

    /** Synthetic-map drop-water percentage metadata from pipeline config. */
    public static float dropWaterPercent() {
        return config().dropWaterPercent;
    }

    private static ConfigJson loadConfig() {
        try {
            if (!Boolean.getBoolean("terraindiffusion.skipModelInit")) {
                ModelAssetManager.ensureMetadataReady();
            }

            Path configPath = ModelAssetManager.resolveAssetPath(CONFIG_FILE_NAME);
            if (!Files.exists(configPath)) {
                return createTestDefaultConfig();
            }

            try (Reader configReader = Files.newBufferedReader(configPath, StandardCharsets.UTF_8)) {
                ConfigJson config = GSON.fromJson(configReader, ConfigJson.class);
                validateConfig(config);
                return config;
            }
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to load model config from " + CONFIG_FILE_NAME, exception);
        }
    }

    private static ConfigJson createTestDefaultConfig() {
        ConfigJson config = new ConfigJson();
        config.nativeResolution = 30.0f;
        config.latentCompression = 8;
        config.coarsePooling = 1;
        config.coarseMeans = new float[] { 0f, 0f, 15f, 450f, 800f, 65f };
        config.coarseStds = new float[] { 1f, 1f, 20f, 450f, 700f, 35f };
        config.condSnr = new float[] { 1f, 1f, 1f, 1f, 1f };
        config.frequencyMult = new float[] { 1f, 1f, 1f, 1f, 1f };
        config.histogramRaw = new float[] { 0f, 0f, 0f, 0f, 0f };
        config.residualMean = 0f;
        config.residualStd = 1f;
        config.elevCoarsePoolMode = "mean";
        config.p5CoarsePoolMode = "p5";
        config.dropWaterPercent = 0f;
        return config;
    }

    private static void validateConfig(ConfigJson config) {
        if (config == null) {
            throw new IllegalArgumentException("Model config is empty");
        }
        requireArrayLength(config.coarseMeans, 6, "coarse_means");
        requireArrayLength(config.coarseStds, 6, "coarse_stds");
        requireArrayLength(config.condSnr, 5, "cond_snr");
        requireArrayLength(config.frequencyMult, 5, "frequency_mult");
        if (config.coarsePooling <= 0) {
            throw new IllegalArgumentException("coarse_pooling must be > 0");
        }
        if (config.histogramRaw != null && config.histogramRaw.length != 5) {
            throw new IllegalArgumentException("histogram_raw must contain exactly 5 values when provided");
        }
        if (config.latentCompression <= 0) {
            throw new IllegalArgumentException("latent_compression must be > 0");
        }
        if (config.nativeResolution <= 0f) {
            throw new IllegalArgumentException("native_resolution must be > 0");
        }
    }

    private static void requireArrayLength(float[] values, int expectedLength, String fieldName) {
        if (values == null || values.length != expectedLength) {
            throw new IllegalArgumentException(fieldName + " must contain exactly " + expectedLength + " values");
        }
    }

    private static final class ConfigJson {
        @SerializedName("_class_name")
        String className;

        @SerializedName("_diffusers_version")
        String diffusersVersion;

        @SerializedName("coarse_means")
        float[] coarseMeans;

        @SerializedName("coarse_pooling")
        int coarsePooling;

        @SerializedName("coarse_stds")
        float[] coarseStds;

        @SerializedName("cond_snr")
        float[] condSnr;

        @SerializedName("drop_water_pct")
        float dropWaterPercent;

        @SerializedName("elev_coarse_pool_mode")
        String elevCoarsePoolMode;

        @SerializedName("frequency_mult")
        float[] frequencyMult;

        @SerializedName("histogram_raw")
        float[] histogramRaw;

        @SerializedName("latent_compression")
        int latentCompression;

        @SerializedName("native_resolution")
        float nativeResolution;

        @SerializedName("p5_coarse_pool_mode")
        String p5CoarsePoolMode;

        @SerializedName("residual_mean")
        float residualMean;

        @SerializedName("residual_std")
        float residualStd;
    }
}
