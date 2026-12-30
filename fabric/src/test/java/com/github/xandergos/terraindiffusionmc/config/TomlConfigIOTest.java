package com.github.xandergos.terraindiffusionmc.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TomlConfigIOTest {
    @Test
    void roundTripsValuesAndPreservesComments(@TempDir Path tempDir) throws Exception {
        Path tomlPath = tempDir.resolve(TomlConfigIO.FILE_NAME);
        ConfigValues custom = new ConfigValues(
                InferenceDevice.CPU,
                false,
                false,
                20000,
                512,
                24,
                256,
                0.55
        );

        TomlConfigIO.write(tomlPath, custom);
        String raw = Files.readString(tomlPath);
        assertTrue(raw.contains("# Validate SHA-256"), "expected comments from default resource to be preserved");
        assertTrue(raw.contains("[inference]"));
        assertTrue(raw.contains("[explorer]"));
        assertTrue(raw.contains("[spawn_search]"));
        assertTrue(raw.contains("[terrain]"));
        assertTrue(raw.indexOf("validate_model") < raw.indexOf("[inference]"),
                "top-level keys must precede table headers");

        ConfigValues loaded = TomlConfigIO.read(tomlPath);
        assertEquals(custom, loaded);
    }

    @Test
    void missingAndInvalidEntriesFallBackToDefaults(@TempDir Path tempDir) throws Exception {
        Path tomlPath = tempDir.resolve(TomlConfigIO.FILE_NAME);
        Files.writeString(tomlPath, """
                tile_size = 300

                [inference]
                device = "tpu"

                [explorer]
                port = 99999
                """);

        ConfigValues loaded = TomlConfigIO.read(tomlPath);
        assertEquals(ConfigValues.DEFAULT_TILE_SIZE, loaded.tileSize());
        assertEquals(ConfigValues.DEFAULT_INFERENCE_DEVICE, loaded.inferenceDevice());
        assertEquals(ConfigValues.DEFAULT_EXPLORER_PORT, loaded.explorerPort());
        assertEquals(ConfigValues.DEFAULT_OFFLOAD_MODELS, loaded.offloadModels());
        assertEquals(ConfigValues.DEFAULT_VALIDATE_MODEL, loaded.validateModel());
        assertEquals(ConfigValues.DEFAULT_SPAWN_SEARCH_INITIAL_SIZE, loaded.spawnSearchInitialSize());
        assertEquals(ConfigValues.DEFAULT_SPAWN_SEARCH_MAX_SIZE, loaded.spawnSearchMaxSize());
        assertEquals(ConfigValues.DEFAULT_BASE_ELEVATION_SCALE, loaded.baseElevationScale());
    }

    @Test
    void parsesIntegerClampsOutOfRangeAndRejectsNonFiniteBaseElevationScale(@TempDir Path tempDir) throws Exception {
        Path tomlPath = tempDir.resolve(TomlConfigIO.FILE_NAME);

        Files.writeString(tomlPath, """
                [terrain]
                base_elevation_scale = 1
                """);
        assertEquals(1.0, TomlConfigIO.read(tomlPath).baseElevationScale());

        Files.writeString(tomlPath, """
                [terrain]
                base_elevation_scale = 0.05
                """);
        assertEquals(ConfigValues.MIN_BASE_ELEVATION_SCALE, TomlConfigIO.read(tomlPath).baseElevationScale());

        Files.writeString(tomlPath, """
                [terrain]
                base_elevation_scale = 1.5
                """);
        assertEquals(ConfigValues.MAX_BASE_ELEVATION_SCALE, TomlConfigIO.read(tomlPath).baseElevationScale());

        Files.writeString(tomlPath, """
                [terrain]
                base_elevation_scale = nan
                """);
        assertEquals(ConfigValues.DEFAULT_BASE_ELEVATION_SCALE, TomlConfigIO.read(tomlPath).baseElevationScale());

        Files.writeString(tomlPath, """
                [terrain]
                base_elevation_scale = inf
                """);
        assertEquals(ConfigValues.DEFAULT_BASE_ELEVATION_SCALE, TomlConfigIO.read(tomlPath).baseElevationScale());
    }

    @Test
    void parsesMalformedTomlAsDefaults(@TempDir Path tempDir) throws Exception {
        Path tomlPath = tempDir.resolve(TomlConfigIO.FILE_NAME);
        Files.writeString(tomlPath, "[inference\ndevice = \"broken");

        assertEquals(ConfigValues.defaults(), TomlConfigIO.read(tomlPath));
    }

    @Test
    void readsUppercaseEnumWrittenByNeoForge(@TempDir Path tempDir) throws Exception {
        Path tomlPath = tempDir.resolve(TomlConfigIO.FILE_NAME);
        Files.writeString(tomlPath, """
                [inference]
                device = "AUTO"
                """);

        ConfigValues loaded = TomlConfigIO.read(tomlPath);
        assertEquals(InferenceDevice.AUTO, loaded.inferenceDevice());
    }

    @Test
    void migratesLegacyPropertiesWithoutDeletingIt(@TempDir Path tempDir) throws Exception {
        Path legacyPath = tempDir.resolve(TomlConfigIO.LEGACY_FILE_NAME);
        Path tomlPath = tempDir.resolve(TomlConfigIO.FILE_NAME);
        Files.writeString(legacyPath, """
                inference.device=auto
                inference.offload_models=false
                validate_model=false
                explorer.port=19999
                tile_size=128
                spawn_search.initial_size=32
                spawn_search.max_size=192
                """);

        ConfigValues migrated = TomlConfigIO.migrateFromProperties(legacyPath, tomlPath);
        assertTrue(Files.exists(legacyPath), "legacy .properties file must remain untouched");
        assertTrue(Files.exists(tomlPath));
        assertEquals(new ConfigValues(InferenceDevice.AUTO, false, false, 19999, 128, 32, 192, 1.0), migrated);
        assertEquals(migrated, TomlConfigIO.read(tomlPath));
    }

    @Test
    void appliesStringOverridesAndClampsInvalidRanges() {
        ConfigValues updated = TomlConfigIO.applyStringOverrides(
                ConfigValues.defaults(),
                Map.of(
                        TomlConfigIO.KEY_INFERENCE_DEVICE, "cpu",
                        TomlConfigIO.KEY_INFERENCE_OFFLOAD_MODELS, "false",
                        TomlConfigIO.KEY_VALIDATE_MODEL, "false",
                        TomlConfigIO.KEY_EXPLORER_PORT, "21000",
                        TomlConfigIO.KEY_TILE_SIZE, "333",
                        TomlConfigIO.KEY_SPAWN_INITIAL_SIZE, "64",
                        TomlConfigIO.KEY_SPAWN_MAX_SIZE, "32",
                        TomlConfigIO.KEY_TERRAIN_BASE_ELEVATION_SCALE, "0.45"
                )
        );
        assertEquals(InferenceDevice.CPU, updated.inferenceDevice());
        assertFalse(updated.offloadModels());
        assertFalse(updated.validateModel());
        assertEquals(21000, updated.explorerPort());
        assertEquals(ConfigValues.DEFAULT_TILE_SIZE, updated.tileSize());
        assertEquals(64, updated.spawnSearchInitialSize());
        assertEquals(64, updated.spawnSearchMaxSize());
        assertEquals(0.45, updated.baseElevationScale());

        assertEquals(0.1, TomlConfigIO.applyStringOverrides(
                ConfigValues.defaults(),
                Map.of(TomlConfigIO.KEY_TERRAIN_BASE_ELEVATION_SCALE, "0.01")
        ).baseElevationScale());
        assertEquals(1.0, TomlConfigIO.applyStringOverrides(
                ConfigValues.defaults(),
                Map.of(TomlConfigIO.KEY_TERRAIN_BASE_ELEVATION_SCALE, "NaN")
        ).baseElevationScale());
    }
}
