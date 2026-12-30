package com.github.xandergos.terraindiffusionmc.config;

import com.github.xandergos.terraindiffusionmc.platform.PlatformPaths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Properties;

public final class TerrainDiffusionConfig {
    private static final Logger LOG = LoggerFactory.getLogger(TerrainDiffusionConfig.class);
    private static final String BUILD_VARIANT = readBuildVariant();

    private static volatile ConfigValues currentValues = ConfigValues.defaults();

    static {
        reload();
    }

    private TerrainDiffusionConfig() {
    }

    /** Returns the active immutable configuration snapshot. */
    public static ConfigValues currentValues() {
        return currentValues;
    }

    /**
     * Reloads configuration from {@code config/terrain-diffusion-mc.toml}, migrating
     * from legacy {@code terrain-diffusion-mc.properties} if present or creating the
     * default TOML file otherwise.
     */
    public static synchronized void reload() {
        Path configDir = resolveConfigDir();
        if (configDir == null) {
            currentValues = ConfigValues.defaults();
            return;
        }
        Path tomlPath = configDir.resolve(TomlConfigIO.FILE_NAME);
        Path legacyPath = configDir.resolve(TomlConfigIO.LEGACY_FILE_NAME);
        try {
            Files.createDirectories(configDir);
            if (Files.exists(tomlPath)) {
                currentValues = TomlConfigIO.read(tomlPath);
            } else if (Files.exists(legacyPath)) {
                currentValues = TomlConfigIO.migrateFromProperties(legacyPath, tomlPath);
            } else {
                TomlConfigIO.copyDefaultResource(tomlPath);
                currentValues = ConfigValues.defaults();
            }
        } catch (IOException e) {
            LOG.warn("Failed to load config file '{}': {}. Using defaults.", tomlPath, e.getMessage());
            currentValues = ConfigValues.defaults();
        }
    }

    /**
     * Persists {@code values} to {@code config/terrain-diffusion-mc.toml} and updates
     * the in-memory snapshot immediately.
     */
    public static synchronized void save(ConfigValues values) {
        Objects.requireNonNull(values, "values");
        currentValues = values;
        Path configDir = resolveConfigDir();
        if (configDir == null) {
            return;
        }
        Path tomlPath = configDir.resolve(TomlConfigIO.FILE_NAME);
        try {
            TomlConfigIO.write(tomlPath, values);
        } catch (IOException e) {
            LOG.warn("Failed to write config file '{}': {}", tomlPath, e.getMessage());
        }
    }

    /**
     * Replaces the in-memory snapshot without writing to disk. Used by NeoForge to
     * sync loaded/reloaded {@code ModConfigSpec} values into {@code common}.
     */
    public static void applySnapshot(ConfigValues values) {
        currentValues = Objects.requireNonNull(values, "values");
    }

    /** Inference device: "cpu", "gpu", or "auto" (try GPU then fall back to CPU). */
    public static String inferenceDevice() {
        // On the CPU build "gpu" is meaningless (no dedicated GPU provider), so treat it as "auto":
        // tries CoreML on macOS, falls back to CPU elsewhere.
        if ("cpu".equals(BUILD_VARIANT)) {
            return InferenceDevice.AUTO.asConfigString();
        }
        return currentValues.inferenceDevice().asConfigString();
    }

    /** Whether to offload inactive models from VRAM between pipeline stages. */
    public static boolean offloadModels() {
        return currentValues.offloadModels();
    }

    /** TCP port for the local terrain explorer HTTP server. */
    public static int explorerPort() {
        return currentValues.explorerPort();
    }

    /** Whether to validate SHA-256 for pre-existing local model files before use. */
    public static boolean validateModel() {
        return currentValues.validateModel();
    }

    /** Initial coarse-pixel radius for spawn land search (NxN region centered at origin). */
    public static int spawnSearchInitialSize() {
        return currentValues.spawnSearchInitialSize();
    }

    /** Maximum coarse-pixel region size for spawn land search before giving up. */
    public static int spawnSearchMaxSize() {
        return currentValues.spawnSearchMaxSize();
    }

    /** Region side length in blocks. Must be a positive power of 2 (128, 256, 512, ...). */
    public static int tileSize() {
        return currentValues.tileSize();
    }

    /** Regional base elevation scale factor in [0.1, 1.0] (1.0 = unmodified; copied into new worlds). */
    public static double baseElevationScale() {
        return currentValues.baseElevationScale();
    }

    private static Path resolveConfigDir() {
        try {
            return PlatformPaths.configDir();
        } catch (RuntimeException e) {
            LOG.warn("Loader config directory unavailable: {}", e.getMessage());
            return null;
        }
    }

    private static String readBuildVariant() {
        try (InputStream in = TerrainDiffusionConfig.class.getResourceAsStream("/build-variant.properties")) {
            if (in == null) {
                return "unknown";
            }
            Properties props = new Properties();
            props.load(in);
            return props.getProperty("build.variant", "unknown");
        } catch (IOException e) {
            return "unknown";
        }
    }
}
