package com.github.xandergos.terraindiffusionmc.config;

import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.core.file.CommentedFileConfig;
import com.electronwill.nightconfig.toml.TomlFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/**
 * NightConfig-backed reader/writer for {@code terrain-diffusion-mc.toml} and
 * one-time migrator from legacy {@code terrain-diffusion-mc.properties}.
 *
 * <p>
 * Uses explicit one-shot {@code load()}/{@code save()} calls with no autosave
 * watcher so it cannot race with NeoForge's own config file watcher.
 */
public final class TomlConfigIO {
    private static final Logger LOG = LoggerFactory.getLogger(TomlConfigIO.class);

    public static final String FILE_NAME = "terrain-diffusion-mc.toml";
    public static final String LEGACY_FILE_NAME = "terrain-diffusion-mc.properties";
    public static final String RESOURCE_PATH = "/" + FILE_NAME;

    public static final String KEY_VALIDATE_MODEL = "validate_model";
    public static final String KEY_TILE_SIZE = "tile_size";
    public static final String KEY_INFERENCE_DEVICE = "inference.device";
    public static final String KEY_INFERENCE_OFFLOAD_MODELS = "inference.offload_models";
    public static final String KEY_EXPLORER_PORT = "explorer.port";
    public static final String KEY_SPAWN_INITIAL_SIZE = "spawn_search.initial_size";
    public static final String KEY_SPAWN_MAX_SIZE = "spawn_search.max_size";
    public static final String KEY_TERRAIN_BASE_ELEVATION_SCALE = "terrain.base_elevation_scale";

    private TomlConfigIO() {
    }

    /**
     * Reads configuration values from {@code tomlPath}, falling back to defaults
     * for missing or invalid entries.
     */
    public static ConfigValues read(Path tomlPath) {
        if (tomlPath == null || !Files.exists(tomlPath)) {
            return ConfigValues.defaults();
        }
        try (CommentedFileConfig config = open(tomlPath)) {
            config.load();
            return fromConfig(config);
        } catch (RuntimeException e) {
            LOG.warn("Failed to parse config file '{}': {}. Using defaults.", tomlPath, e.getMessage());
            return ConfigValues.defaults();
        }
    }

    /**
     * Writes {@code values} to {@code tomlPath}. Copies the commented default TOML
     * resource first when creating a new file so comments and key ordering are
     * preserved.
     */
    public static void write(Path tomlPath, ConfigValues values) throws IOException {
        Path parent = tomlPath.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        if (!Files.exists(tomlPath)) {
            copyDefaultResource(tomlPath);
        }
        try (CommentedFileConfig config = open(tomlPath)) {
            if (Files.exists(tomlPath)) {
                config.load();
            }
            applyToConfig(config, values);
            config.save();
        }
    }

    /**
     * Copies the bundled default {@code terrain-diffusion-mc.toml} resource to
     * {@code tomlPath}.
     */
    public static void copyDefaultResource(Path tomlPath) throws IOException {
        Path parent = tomlPath.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        // getResourceAsStream is a method on Class<> objects that, when the input
        // starts with a "/", creates an input stream at the path relative to the
        // **source directory** of the project containing that class, both when the code
        // is running from the filesystem and from a packaged .jar.
        // Thus what this try clause does is get the default config located in the mod's
        // source and copy-paste it into a real TOML at `tomlPath`.
        try (InputStream in = TomlConfigIO.class.getResourceAsStream(RESOURCE_PATH)) {
            if (in != null) {
                Files.copy(in, tomlPath);
                return;
            }
        }
        try (CommentedFileConfig config = open(tomlPath)) {
            applyToConfig(config, ConfigValues.defaults());
            config.save();
        }
    }

    /**
     * Parses a legacy {@code terrain-diffusion-mc.properties} file into
     * {@link ConfigValues}.
     */
    public static ConfigValues readLegacyProperties(Path propertiesPath) throws IOException {
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(propertiesPath)) {
            props.load(in);
        }
        return fromProperties(props);
    }

    /**
     * Migrates settings from {@code propertiesPath} into {@code tomlPath}, leaving
     * the
     * legacy {@code .properties} file untouched for rollback safety.
     */
    public static ConfigValues migrateFromProperties(Path propertiesPath, Path tomlPath) throws IOException {
        ConfigValues migrated = readLegacyProperties(propertiesPath);
        write(tomlPath, migrated);
        LOG.info("Migrated legacy config '{}' to '{}' (legacy file left untouched).", propertiesPath, tomlPath);
        return migrated;
    }

    /**
     * Applies dotted-key string overrides (used by standalone CLIs) onto
     * {@code base}.
     */
    public static ConfigValues applyStringOverrides(ConfigValues base, Map<String, String> overrides) {
        if (overrides == null || overrides.isEmpty()) {
            return base;
        }
        InferenceDevice device = base.inferenceDevice();
        boolean offloadModels = base.offloadModels();
        boolean validateModel = base.validateModel();
        int explorerPort = base.explorerPort();
        int tileSize = base.tileSize();
        int spawnInitial = base.spawnSearchInitialSize();
        int spawnMax = base.spawnSearchMaxSize();
        double baseElevationScale = base.baseElevationScale();

        for (Map.Entry<String, String> entry : overrides.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (key == null || value == null) {
                continue;
            }
            switch (key) {
                case KEY_INFERENCE_DEVICE -> device = parseDevice(value, device);
                case KEY_INFERENCE_OFFLOAD_MODELS -> offloadModels = Boolean.parseBoolean(value.trim());
                case KEY_VALIDATE_MODEL -> validateModel = Boolean.parseBoolean(value.trim());
                case KEY_EXPLORER_PORT -> explorerPort = parseInt(key, value, explorerPort);
                case KEY_TILE_SIZE -> {
                    int parsed = parseInt(key, value, tileSize);
                    if (ConfigValues.isValidTileSize(parsed)) {
                        tileSize = parsed;
                    } else {
                        LOG.warn("Invalid tile_size: {}, keeping {}", parsed, tileSize);
                    }
                }
                case KEY_SPAWN_INITIAL_SIZE -> spawnInitial = parseInt(key, value, spawnInitial);
                case KEY_SPAWN_MAX_SIZE -> spawnMax = parseInt(key, value, spawnMax);
                case KEY_TERRAIN_BASE_ELEVATION_SCALE -> {
                    double parsed = parseDouble(key, value, ConfigValues.DEFAULT_BASE_ELEVATION_SCALE);
                    baseElevationScale = clampAndWarnBaseElevationScale(parsed);
                }
                default -> LOG.warn("Ignoring unknown config override key: {}", key);
            }
        }
        return new ConfigValues(
                device, offloadModels, validateModel, explorerPort, tileSize,
                spawnInitial, spawnMax, baseElevationScale);
    }

    private static CommentedFileConfig open(Path tomlPath) {
        return CommentedFileConfig.builder(tomlPath, TomlFormat.instance())
                .preserveInsertionOrder()
                .sync()
                .build();
    }

    private static ConfigValues fromConfig(Config config) {
        InferenceDevice device = readDevice(config, KEY_INFERENCE_DEVICE, ConfigValues.DEFAULT_INFERENCE_DEVICE);
        boolean offloadModels = readBoolean(config, KEY_INFERENCE_OFFLOAD_MODELS, ConfigValues.DEFAULT_OFFLOAD_MODELS);
        boolean validateModel = readBoolean(config, KEY_VALIDATE_MODEL, ConfigValues.DEFAULT_VALIDATE_MODEL);
        int explorerPort = readInt(config, KEY_EXPLORER_PORT, ConfigValues.DEFAULT_EXPLORER_PORT);
        if (!ConfigValues.isValidPort(explorerPort)) {
            LOG.warn("Invalid {}: {}, using default {}", KEY_EXPLORER_PORT, explorerPort,
                    ConfigValues.DEFAULT_EXPLORER_PORT);
            explorerPort = ConfigValues.DEFAULT_EXPLORER_PORT;
        }
        int tileSize = readInt(config, KEY_TILE_SIZE, ConfigValues.DEFAULT_TILE_SIZE);
        if (!ConfigValues.isValidTileSize(tileSize)) {
            LOG.warn("Invalid {}: {}, using default {}", KEY_TILE_SIZE, tileSize, ConfigValues.DEFAULT_TILE_SIZE);
            tileSize = ConfigValues.DEFAULT_TILE_SIZE;
        }
        int spawnInitial = readInt(config, KEY_SPAWN_INITIAL_SIZE, ConfigValues.DEFAULT_SPAWN_SEARCH_INITIAL_SIZE);
        int spawnMax = readInt(config, KEY_SPAWN_MAX_SIZE, ConfigValues.DEFAULT_SPAWN_SEARCH_MAX_SIZE);
        double rawScale = readDouble(config, KEY_TERRAIN_BASE_ELEVATION_SCALE, ConfigValues.DEFAULT_BASE_ELEVATION_SCALE);
        double baseElevationScale = clampAndWarnBaseElevationScale(rawScale);
        return new ConfigValues(
                device, offloadModels, validateModel, explorerPort, tileSize,
                spawnInitial, spawnMax, baseElevationScale);
    }

    private static void applyToConfig(Config config, ConfigValues values) {
        config.set(KEY_VALIDATE_MODEL, values.validateModel());
        config.set(KEY_TILE_SIZE, values.tileSize());
        config.set(KEY_INFERENCE_DEVICE, values.inferenceDevice().asConfigString());
        config.set(KEY_INFERENCE_OFFLOAD_MODELS, values.offloadModels());
        config.set(KEY_EXPLORER_PORT, values.explorerPort());
        config.set(KEY_SPAWN_INITIAL_SIZE, values.spawnSearchInitialSize());
        config.set(KEY_SPAWN_MAX_SIZE, values.spawnSearchMaxSize());
        config.set(KEY_TERRAIN_BASE_ELEVATION_SCALE, values.baseElevationScale());
    }

    private static ConfigValues fromProperties(Properties props) {
        InferenceDevice device = parseDevice(props.getProperty(KEY_INFERENCE_DEVICE),
                ConfigValues.DEFAULT_INFERENCE_DEVICE);
        boolean offloadModels = parseBoolean(props.getProperty(KEY_INFERENCE_OFFLOAD_MODELS),
                ConfigValues.DEFAULT_OFFLOAD_MODELS);
        boolean validateModel = parseBoolean(props.getProperty(KEY_VALIDATE_MODEL),
                ConfigValues.DEFAULT_VALIDATE_MODEL);
        int explorerPort = parseInt(KEY_EXPLORER_PORT, props.getProperty(KEY_EXPLORER_PORT),
                ConfigValues.DEFAULT_EXPLORER_PORT);
        int tileSize = parseInt(KEY_TILE_SIZE, props.getProperty(KEY_TILE_SIZE), ConfigValues.DEFAULT_TILE_SIZE);
        if (!ConfigValues.isValidTileSize(tileSize)) {
            LOG.warn("Invalid {}: {}, using default {}", KEY_TILE_SIZE, tileSize, ConfigValues.DEFAULT_TILE_SIZE);
            tileSize = ConfigValues.DEFAULT_TILE_SIZE;
        }
        int spawnInitial = parseInt(KEY_SPAWN_INITIAL_SIZE, props.getProperty(KEY_SPAWN_INITIAL_SIZE),
                ConfigValues.DEFAULT_SPAWN_SEARCH_INITIAL_SIZE);
        int spawnMax = parseInt(KEY_SPAWN_MAX_SIZE, props.getProperty(KEY_SPAWN_MAX_SIZE),
                ConfigValues.DEFAULT_SPAWN_SEARCH_MAX_SIZE);
        return new ConfigValues(
                device, offloadModels, validateModel, explorerPort, tileSize,
                spawnInitial, spawnMax, ConfigValues.DEFAULT_BASE_ELEVATION_SCALE);
    }

    private static InferenceDevice readDevice(Config config, String key, InferenceDevice defaultValue) {
        Object raw = config.get(key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof InferenceDevice device) {
            return device;
        }
        return parseDevice(raw.toString(), defaultValue);
    }

    private static InferenceDevice parseDevice(String raw, InferenceDevice defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        InferenceDevice parsed = InferenceDevice.parse(raw, null);
        if (parsed == null) {
            LOG.warn("Invalid {}: '{}', using '{}'", KEY_INFERENCE_DEVICE, raw, defaultValue.asConfigString());
            return defaultValue;
        }
        return parsed;
    }

    private static boolean readBoolean(Config config, String key, boolean defaultValue) {
        Object raw = config.get(key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        return parseBoolean(raw.toString(), defaultValue);
    }

    private static boolean parseBoolean(String raw, boolean defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(raw.trim());
    }

    private static int readInt(Config config, String key, int defaultValue) {
        Object raw = config.get(key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Number number) {
            return number.intValue();
        }
        return parseInt(key, raw.toString(), defaultValue);
    }

    private static int parseInt(String key, String raw, int defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            LOG.warn("Invalid int for {}: '{}', using {}", key, raw, defaultValue);
            return defaultValue;
        }
    }

    private static double readDouble(Config config, String key, double defaultValue) {
        Object raw = config.get(key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Number number) {
            return number.doubleValue();
        }
        return parseDouble(key, raw.toString(), defaultValue);
    }

    private static double parseDouble(String key, String raw, double defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            LOG.warn("Invalid double for {}: '{}', using default {}", key, raw, defaultValue);
            return defaultValue;
        }
    }

    private static double clampAndWarnBaseElevationScale(double value) {
        if (!ConfigValues.isValidBaseElevationScale(value)) {
            double clamped = ConfigValues.clampBaseElevationScale(value);
            LOG.warn("Out-of-range {}: {}, clamping to {}",
                    KEY_TERRAIN_BASE_ELEVATION_SCALE, value, clamped);
            return clamped;
        }
        return value;
    }
}
