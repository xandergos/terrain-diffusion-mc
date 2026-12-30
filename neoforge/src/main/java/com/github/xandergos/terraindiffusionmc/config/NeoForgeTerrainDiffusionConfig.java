package com.github.xandergos.terraindiffusionmc.config;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * NeoForge {@link ModConfigSpec} matching the exact {@code terrain-diffusion-mc.toml}
 * schema shared with Fabric and the standalone CLI tools.
 */
public final class NeoForgeTerrainDiffusionConfig {
    public static final ModConfigSpec SPEC;

    public static final ModConfigSpec.BooleanValue VALIDATE_MODEL;
    public static final ModConfigSpec.ConfigValue<Integer> TILE_SIZE;
    public static final ModConfigSpec.EnumValue<InferenceDevice> INFERENCE_DEVICE;
    public static final ModConfigSpec.BooleanValue OFFLOAD_MODELS;
    public static final ModConfigSpec.IntValue EXPLORER_PORT;
    public static final ModConfigSpec.IntValue SPAWN_SEARCH_INITIAL_SIZE;
    public static final ModConfigSpec.IntValue SPAWN_SEARCH_MAX_SIZE;
    public static final ModConfigSpec.DoubleValue BASE_ELEVATION_SCALE;

    static {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();

        VALIDATE_MODEL = builder
                .comment(
                        "Validate SHA-256 for pre-existing files in .minecraft/terrain-diffusion-models.",
                        "Set to false to allow custom user-provided models/config without hash checks.",
                        "Requires game restart."
                )
                .translation("terrain-diffusion-mc.config.validate_model")
                .gameRestart()
                .define(TomlConfigIO.KEY_VALIDATE_MODEL, ConfigValues.DEFAULT_VALIDATE_MODEL);

        TILE_SIZE = builder
                .comment(
                        "Terrain generation region side length in blocks. Must be a positive power of 2.",
                        "Examples: 128, 256, 512, 1024.",
                        "Requires game restart."
                )
                .translation("terrain-diffusion-mc.config.tile_size")
                .gameRestart()
                .define(
                        TomlConfigIO.KEY_TILE_SIZE,
                        ConfigValues.DEFAULT_TILE_SIZE,
                        NeoForgeTerrainDiffusionConfig::isValidTileSizeObject
                );

        builder.comment("ONNX Runtime inference device and GPU memory settings.")
                .translation("terrain-diffusion-mc.config.inference")
                .push("inference");

        INFERENCE_DEVICE = builder
                .comment(
                        "Inference device: \"cpu\", \"gpu\", or \"auto\" (try GPU first then fall back to CPU).",
                        "Ignored for the CPU build (always treated as \"auto\").",
                        "Requires game restart."
                )
                .translation("terrain-diffusion-mc.config.inference.device")
                .gameRestart()
                .defineEnum("device", ConfigValues.DEFAULT_INFERENCE_DEVICE);

        OFFLOAD_MODELS = builder
                .comment(
                        "Offload inactive models from VRAM so only one model occupies the GPU at a time.",
                        "Requires game restart."
                )
                .translation("terrain-diffusion-mc.config.inference.offload_models")
                .gameRestart()
                .define("offload_models", ConfigValues.DEFAULT_OFFLOAD_MODELS);

        builder.pop();

        builder.comment("Settings for the local /td-explore web UI.")
                .translation("terrain-diffusion-mc.config.explorer")
                .push("explorer");

        EXPLORER_PORT = builder
                .comment(
                        "Port for the local terrain explorer web UI (started with /td-explore command).",
                        "Takes effect next time /td-explore starts."
                )
                .translation("terrain-diffusion-mc.config.explorer.port")
                .defineInRange("port", ConfigValues.DEFAULT_EXPLORER_PORT, ConfigValues.MIN_PORT, ConfigValues.MAX_PORT);

        builder.pop();

        builder.comment("Coarse-pixel region sizes for land detection near (0, 0).")
                .translation("terrain-diffusion-mc.config.spawn_search")
                .push("spawn_search");

        SPAWN_SEARCH_INITIAL_SIZE = builder
                .comment("Initial NxN coarse-pixel region size centered at (0, 0).")
                .translation("terrain-diffusion-mc.config.spawn_search.initial_size")
                .defineInRange(
                        "initial_size",
                        ConfigValues.DEFAULT_SPAWN_SEARCH_INITIAL_SIZE,
                        ConfigValues.MIN_SPAWN_SEARCH_SIZE,
                        ConfigValues.MAX_SPAWN_SEARCH_SIZE
                );

        SPAWN_SEARCH_MAX_SIZE = builder
                .comment("Maximum NxN coarse-pixel region size before falling back to (0, 64, 0).")
                .translation("terrain-diffusion-mc.config.spawn_search.max_size")
                .defineInRange(
                        "max_size",
                        ConfigValues.DEFAULT_SPAWN_SEARCH_MAX_SIZE,
                        ConfigValues.MIN_SPAWN_SEARCH_SIZE,
                        ConfigValues.MAX_SPAWN_SEARCH_SIZE
                );

        builder.pop();

        builder.comment("Elevation shaping defaults copied into newly created Terrain Diffusion worlds.")
                .translation("terrain-diffusion-mc.config.terrain")
                .push("terrain");

        BASE_ELEVATION_SCALE = builder
                .comment(
                        "Regional base elevation scale factor (0.1 to 1.0, default 1.0 = unmodified).",
                        "Lower values pull down broad mountain foothill aprons while keeping local peak relief.",
                        "Copied into each newly created world's save data without restarting Minecraft.",
                        "Changing this value later does not alter existing saves; run /td-settings in-game to inspect a world's stored value."
                )
                .translation("terrain-diffusion-mc.config.terrain.base_elevation_scale")
                .defineInRange(
                        "base_elevation_scale",
                        ConfigValues.DEFAULT_BASE_ELEVATION_SCALE,
                        ConfigValues.MIN_BASE_ELEVATION_SCALE,
                        ConfigValues.MAX_BASE_ELEVATION_SCALE
                );

        builder.pop();

        SPEC = builder.build();
    }

    private NeoForgeTerrainDiffusionConfig() {
    }

    /**
     * Builds an immutable {@link ConfigValues} snapshot from the currently loaded spec.
     * Caller must ensure {@code SPEC.isLoaded()} is {@code true}.
     */
    public static ConfigValues toConfigValues() {
        int rawTileSize = TILE_SIZE.get();
        int tileSize = ConfigValues.isValidTileSize(rawTileSize) ? rawTileSize : ConfigValues.DEFAULT_TILE_SIZE;
        return new ConfigValues(
                INFERENCE_DEVICE.get(),
                OFFLOAD_MODELS.get(),
                VALIDATE_MODEL.get(),
                EXPLORER_PORT.get(),
                tileSize,
                SPAWN_SEARCH_INITIAL_SIZE.get(),
                SPAWN_SEARCH_MAX_SIZE.get(),
                BASE_ELEVATION_SCALE.get()
        );
    }

    private static boolean isValidTileSizeObject(Object value) {
        if (value instanceof Number number) {
            return ConfigValues.isValidTileSize(number.intValue());
        }
        return false;
    }
}
