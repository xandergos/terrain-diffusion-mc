package com.github.xandergos.terraindiffusionmc.config;

import com.github.xandergos.terraindiffusionmc.platform.PlatformPaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class TerrainDiffusionConfigTest {
    @Test
    void reloadMigratesCreatesAndSavesToml(@TempDir Path tempDir) throws Exception {
        Path oldConfigDir = PlatformPaths.configDir();
        Path oldGameDir = PlatformPaths.gameDir();
        try {
            Path configDir = tempDir.resolve("config");
            PlatformPaths.configure(configDir, tempDir);

            // Creates default TOML when neither file exists.
            TerrainDiffusionConfig.reload();
            Path tomlPath = configDir.resolve(TomlConfigIO.FILE_NAME);
            assertTrue(Files.exists(tomlPath));
            assertEquals(ConfigValues.defaults(), TerrainDiffusionConfig.currentValues());

            // Persists changes via save().
            ConfigValues updated = new ConfigValues(InferenceDevice.CPU, false, false, 20202, 512, 24, 96, 0.6);
            TerrainDiffusionConfig.save(updated);
            assertEquals(updated, TerrainDiffusionConfig.currentValues());
            assertEquals(updated, TomlConfigIO.read(tomlPath));
            assertEquals(0.6, TerrainDiffusionConfig.baseElevationScale());

            // Reloads saved values from disk without mutating existing TOML files.
            String beforeReload = Files.readString(tomlPath);
            TerrainDiffusionConfig.applySnapshot(ConfigValues.defaults());
            TerrainDiffusionConfig.reload();
            assertEquals(updated, TerrainDiffusionConfig.currentValues());
            assertEquals(beforeReload, Files.readString(tomlPath));

            // Migrates legacy .properties when TOML is absent.
            Files.delete(tomlPath);
            Path legacyPath = configDir.resolve(TomlConfigIO.LEGACY_FILE_NAME);
            Files.writeString(legacyPath, "explorer.port=23456\ntile_size=128\n");
            TerrainDiffusionConfig.reload();
            assertTrue(Files.exists(legacyPath));
            assertTrue(Files.exists(tomlPath));
            assertEquals(23456, TerrainDiffusionConfig.explorerPort());
            assertEquals(128, TerrainDiffusionConfig.tileSize());
        } finally {
            PlatformPaths.configure(oldConfigDir, oldGameDir);
            TerrainDiffusionConfig.reload();
        }
    }

    @Test
    void appliesSnapshotAndValidatesPowerOfTwo() {
        ConfigValues original = TerrainDiffusionConfig.currentValues();
        try {
            ConfigValues snapshot = new ConfigValues(InferenceDevice.AUTO, false, false, 19802, 300, 16, 128, 0.02);
            TerrainDiffusionConfig.applySnapshot(snapshot);
            assertEquals(ConfigValues.DEFAULT_TILE_SIZE, TerrainDiffusionConfig.tileSize());
            assertEquals(19802, TerrainDiffusionConfig.explorerPort());
            assertFalse(TerrainDiffusionConfig.offloadModels());
            assertFalse(TerrainDiffusionConfig.validateModel());
            assertEquals(ConfigValues.MIN_BASE_ELEVATION_SCALE, TerrainDiffusionConfig.baseElevationScale());
        } finally {
            TerrainDiffusionConfig.applySnapshot(original);
        }
    }
}
