package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.config.ConfigValues;
import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleSettingsState;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LocalTerrainProviderCacheTest {

    @Test
    void cacheKeyInvalidatesWhenActiveBaseElevationScaleChanges() {
        ConfigValues originalConfig = TerrainDiffusionConfig.currentValues();
        AtomicInteger calls = new AtomicInteger();
        try {
            WorldScaleManager.setBaseElevationScaleForTesting(1.0f);
            LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> {
                calls.incrementAndGet();
                short[][] hm = new short[i2 - i1][j2 - j1];
                return new HeightmapData(hm, j2 - j1, i2 - i1);
            });

            int tileSize = TerrainDiffusionConfig.tileSize();
            HeightmapData first = LocalTerrainProvider.getInstance().fetchHeightmap(0, 0, tileSize, tileSize);
            assertNotNull(first);
            assertEquals(1, calls.get());
            assertNotNull(LocalTerrainProvider.getCachedHeightmap(0, 0, tileSize, tileSize));
            assertTrue(LocalTerrainProvider.isBlockTileCached(0, 0));

            // Same scale hits cache
            assertSame(first, LocalTerrainProvider.getInstance().fetchHeightmap(0, 0, tileSize, tileSize));
            assertEquals(1, calls.get());

            // Switching world baseElevationScale misses cache and re-invokes supplier
            WorldScaleManager.setBaseElevationScaleForTesting(0.5f);
            assertNull(LocalTerrainProvider.getCachedHeightmap(0, 0, tileSize, tileSize));
            assertFalse(LocalTerrainProvider.isBlockTileCached(0, 0));

            HeightmapData second = LocalTerrainProvider.getInstance().fetchHeightmap(0, 0, tileSize, tileSize);
            assertNotNull(second);
            assertEquals(2, calls.get());
            assertTrue(LocalTerrainProvider.isBlockTileCached(0, 0));

            // Clearing world override falls back to global TerrainDiffusionConfig
            WorldScaleManager.resetWorldBaseElevationScale();
            assertFalse(WorldScaleManager.hasActiveWorldBaseElevationScale());
            ConfigValues customGlobal = new ConfigValues(
                    originalConfig.inferenceDevice(),
                    originalConfig.offloadModels(),
                    originalConfig.validateModel(),
                    originalConfig.explorerPort(),
                    originalConfig.tileSize(),
                    originalConfig.spawnSearchInitialSize(),
                    originalConfig.spawnSearchMaxSize(),
                    0.4);
            TerrainDiffusionConfig.applySnapshot(customGlobal);
            assertEquals(0.4f, WorldScaleManager.getCurrentBaseElevationScale(), 1e-6f);
            assertNull(LocalTerrainProvider.getCachedHeightmap(0, 0, tileSize, tileSize));
        } finally {
            WorldScaleManager.resetWorldBaseElevationScale();
            TerrainDiffusionConfig.applySnapshot(originalConfig);
            LocalTerrainProvider.clearTestHeightmapSupplier();
        }
    }

    @Test
    void worldScaleSettingsStateRoundTripsAndPreservesLegacyWorldMigrationSignal() {
        WorldScaleSettingsState fresh = WorldScaleSettingsState.createDefault();
        assertFalse(fresh.hasExplicitScale());
        assertFalse(fresh.hasExplicitBaseElevationScale());
        assertEquals(ConfigValues.DEFAULT_BASE_ELEVATION_SCALE, fresh.getBaseElevationScale());

        fresh.setScale(3);
        fresh.setBaseElevationScale(0.45);
        assertTrue(fresh.hasExplicitScale());
        assertTrue(fresh.hasExplicitBaseElevationScale());

        CompoundTag saved = fresh.save(new CompoundTag(), null);
        WorldScaleSettingsState loaded = WorldScaleSettingsState.fromNbt(saved, null);
        assertEquals(3, loaded.getScale());
        assertTrue(loaded.hasExplicitScale());
        assertEquals(0.45, loaded.getBaseElevationScale(), 1e-9);
        assertTrue(loaded.hasExplicitBaseElevationScale());

        // Legacy NBT written before base_elevation_scale existed
        CompoundTag legacyTag = new CompoundTag();
        legacyTag.putInt("scale", 2);
        legacyTag.putBoolean("explicit_scale", true);
        WorldScaleSettingsState legacyLoaded = WorldScaleSettingsState.fromNbt(legacyTag, null);
        assertEquals(2, legacyLoaded.getScale());
        assertTrue(legacyLoaded.hasExplicitScale());
        assertFalse(legacyLoaded.hasExplicitBaseElevationScale());
        assertEquals(ConfigValues.DEFAULT_BASE_ELEVATION_SCALE, legacyLoaded.getBaseElevationScale());

        // Out-of-range and non-finite NBT values sanitize safely
        CompoundTag badTag = new CompoundTag();
        badTag.putDouble("base_elevation_scale", 0.01);
        badTag.putBoolean("explicit_base_elevation_scale", true);
        assertEquals(ConfigValues.MIN_BASE_ELEVATION_SCALE,
                WorldScaleSettingsState.fromNbt(badTag, null).getBaseElevationScale(), 1e-9);

        CompoundTag nanTag = new CompoundTag();
        nanTag.putDouble("base_elevation_scale", Double.NaN);
        nanTag.putBoolean("explicit_base_elevation_scale", true);
        assertEquals(ConfigValues.DEFAULT_BASE_ELEVATION_SCALE,
                WorldScaleSettingsState.fromNbt(nanTag, null).getBaseElevationScale(), 1e-9);
    }
}
