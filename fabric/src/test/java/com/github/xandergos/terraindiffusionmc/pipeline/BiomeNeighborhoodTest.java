package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.pipeline.BiomeNeighborhood.MacroOceanIsolationSnapshot;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.CoarseSample;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BiomeNeighborhoodTest {

    @Test
    void biomeElevationPaddingCoversCoastAndRiverRadii() {
        assertEquals(
                BiomeNeighborhood.COAST_RADIUS_BLOCKS + BiomeNeighborhood.RIVER_LAND_RADIUS_BLOCKS,
                BiomeNeighborhood.BIOME_ELEV_PAD);
        assertEquals(BiomeNeighborhood.BIOME_ELEV_PAD, LocalTerrainProvider.BIOME_ELEV_PAD);
    }

    @Test
    void isNearOceanRespectsRadiusElevationBandAndExcludesEnclosedChannels() {
        // Open ocean at x < 0, low dry land at x >= 0.
        BiomeNeighborhood.ElevationGrid openCoast = (lx, lz, dx, dz) -> (lx + dx < 0) ? (short) -10 : (short) 10;
        assertTrue(BiomeNeighborhood.isNearOcean(openCoast, (short) 10, BiomeNeighborhood.COAST_RADIUS_BLOCKS - 1, 0));
        assertFalse(BiomeNeighborhood.isNearOcean(openCoast, (short) 10, BiomeNeighborhood.COAST_RADIUS_BLOCKS, 0));
        assertFalse(BiomeNeighborhood.isNearOcean(
                openCoast, (short) (BiomeNeighborhood.COAST_MAX_ELEV_METERS + 1), 1, 0));

        // Narrow 16-block inland channel flanked by dry land must not mark its banks as coastal ocean.
        BiomeNeighborhood.ElevationGrid enclosedChannel = (lx, lz, dx, dz) -> {
            int mod = Math.floorMod(lx + dx, 64);
            return (mod < 16) ? (short) -20 : (short) 10;
        };
        assertFalse(BiomeNeighborhood.isNearOcean(enclosedChannel, (short) 10, 16, 0));
        assertFalse(BiomeNeighborhood.isNearOcean(enclosedChannel, (short) 10, 63, 0));

        BiomeNeighborhood.ElevationGrid deepChannel = (lx, lz, dx, dz) -> {
            int x = lx + dx;
            return x >= 0 && x < 16 ? (short) -100 : (short) 10;
        };
        assertTrue(BiomeNeighborhood.isNearOcean(deepChannel, (short) 10, 16, 0));
    }

    @Test
    void isRiverEnclosedRequiresShallowSubmergedColumnWithOpposingBanks() {
        BiomeNeighborhood.ElevationGrid channel = (lx, lz, dx, dz) -> {
            int x = lx + dx;
            return (x >= 0 && x < 16) ? (short) -20 : (short) 10;
        };
        assertTrue(BiomeNeighborhood.isRiverEnclosed(channel, (short) -20, 8, 0));
        assertFalse(BiomeNeighborhood.isRiverEnclosed(channel, (short) 10, 20, 0));
        assertFalse(BiomeNeighborhood.isRiverEnclosed(
                channel, (short) -(BiomeNeighborhood.RIVER_MAX_DEPTH_METERS + 1), 8, 0));

        BiomeNeighborhood.ElevationGrid openOcean = (lx, lz, dx, dz) -> (short) -20;
        assertFalse(BiomeNeighborhood.isRiverEnclosed(openOcean, (short) -20, 0, 0));
    }

    @Test
    void precomputedNeighborhoodMasksMatchOnDemandRules() {
        int width = 24;
        int height = 16;
        int pad = BiomeNeighborhood.BIOME_ELEV_PAD;
        int paddedWidth = width + 2 * pad;
        short[][] heightmap = new short[height][width];
        short[][] biomeIds = new short[height][width];
        short[] padded = new short[(height + 2 * pad) * paddedWidth];
        for (int z = -pad; z < height + pad; z++) {
            for (int x = -pad; x < width + pad; x++) {
                int worldX = x - 4;
                short elevation = Math.floorMod(worldX, 48) < 12 ? (short) -20 : (short) 10;
                if (x >= 0 && x < width && z >= 0 && z < height) {
                    heightmap[z][x] = elevation;
                }
                padded[(z + pad) * paddedWidth + (x + pad)] = elevation;
            }
        }

        LocalTerrainProvider.HeightmapData data = new LocalTerrainProvider.HeightmapData(
                heightmap, biomeIds, width, height, null, padded, pad);
        for (int z = 0; z < height; z++) {
            for (int x = 0; x < width; x++) {
                short elevation = heightmap[z][x];
                assertEquals(
                        BiomeNeighborhood.isNearOcean(data, elevation, x, z),
                        data.isNearOcean(x, z),
                        "near-ocean mismatch at " + x + "," + z);
                assertEquals(
                        BiomeNeighborhood.isRiverEnclosed(data, elevation, x, z),
                        data.isRiverEnclosed(x, z),
                        "river mismatch at " + x + "," + z);
            }
        }
    }

    @Test
    void precomputationAvoidsPerColumnDiskScansOnDryTiles() {
        int width = 32;
        int height = 32;
        AtomicInteger reads = new AtomicInteger();
        BiomeNeighborhood.ElevationGrid flatLand = (localX, localZ, dx, dz) -> {
            reads.incrementAndGet();
            return (short) 10;
        };

        BiomeNeighborhood.computeNeighborhoodMasks(flatLand, width, height);

        assertTrue(reads.get() < 32 * width * height,
                "Dry tile preprocessing should be linear rather than a radius scan per column");
    }

    @Test
    void biomeCellDrynessRequiresAllFourByFourColumns() {
        short[][] elevations = new short[4][4];
        for (short[] row : elevations) {
            java.util.Arrays.fill(row, (short) 10);
        }
        elevations[3][3] = -10;
        LocalTerrainProvider.HeightmapData data = new LocalTerrainProvider.HeightmapData(
                elevations, new short[4][4], 4, 4);

        assertFalse(data.isBiomeCellDry(0, 0));
        elevations[3][3] = 10;
        LocalTerrainProvider.HeightmapData dryData = new LocalTerrainProvider.HeightmapData(
                elevations, new short[4][4], 4, 4);
        assertTrue(dryData.isBiomeCellDry(0, 0));
    }

    @Test
    void computedCoarseSamplePopulatesIsolationRingButCacheOnlyDoesNot() {
        AtomicInteger computedSamples = new AtomicInteger();
        LocalTerrainProvider.setTestCoarseSupplier((ci, cj, allowCompute) -> {
            computedSamples.incrementAndGet();
            return new CoarseSample((short) -100, 14.0f, 900.0f);
        });
        try {
            CoarseSample sample = LocalTerrainProvider.sampleCoarseAtBlock(0, 0, true);
            assertEquals((short) -100, sample.elevMeters());
            assertEquals(9, computedSamples.get());
            int stride = LocalTerrainProvider.blocksPerCoarsePixel();
            assertEquals(Boolean.TRUE, BiomeNeighborhood.isMacroOceanIsolated(0, 0, (ci, cj) -> {
                CoarseSample neighbor = LocalTerrainProvider.getCachedCoarseSample(cj * stride, ci * stride);
                return neighbor != null ? neighbor.elevMeters() : null;
            }));
        } finally {
            LocalTerrainProvider.clearTestCoarseSupplier();
        }

        AtomicInteger cacheOnlySamples = new AtomicInteger();
        LocalTerrainProvider.setTestCoarseSupplier((ci, cj, allowCompute) -> {
            assertFalse(allowCompute);
            cacheOnlySamples.incrementAndGet();
            return new CoarseSample((short) -100, 14.0f, 900.0f);
        });
        try {
            assertNotNull(LocalTerrainProvider.sampleCoarseAtBlock(0, 0, false));
            assertEquals(1, cacheOnlySamples.get());
        } finally {
            LocalTerrainProvider.clearTestCoarseSupplier();
        }
    }

    @Test
    void providerSeedHasPrimitiveFallbackWithoutPipeline() {
        LocalTerrainProvider.clearTestHeightmapSupplier();
        assertEquals(0L, LocalTerrainProvider.getSeed());
    }

    @Test
    void isMacroOceanIsolatedRequiresFullRingAndMinimumOceanNeighbors() {
        // Missing one neighbor -> null.
        assertNull(BiomeNeighborhood.isMacroOceanIsolated(0, 0, (ci, cj) -> (ci == 1 && cj == 1) ? null : (short) -100));

        // Exactly 4 ocean neighbors -> false (requires >= 5).
        assertEquals(Boolean.FALSE, BiomeNeighborhood.isMacroOceanIsolated(
                0, 0, (ci, cj) -> (ci < 0 || (ci == 0 && cj == -1)) ? (short) -100 : (short) 50));

        // Exactly 5 ocean neighbors -> true.
        assertEquals(Boolean.TRUE, BiomeNeighborhood.isMacroOceanIsolated(
                0, 0, (ci, cj) -> (ci <= 0) ? (short) -100 : (short) 50));

        Map<Long, Short> snapshotMap = new HashMap<>();
        for (int dr = -1; dr <= 1; dr++) {
            for (int dc = -1; dc <= 1; dc++) {
                snapshotMap.put(BiomeNeighborhood.coarseCellKey(dr, dc), dr <= 0 ? (short) -100 : (short) 50);
            }
        }
        MacroOceanIsolationSnapshot snapshot = new MacroOceanIsolationSnapshot(snapshotMap, 128);
        assertEquals(Boolean.TRUE, snapshot.evaluate(0, 0));
        assertNull(snapshot.evaluate(1024, 1024));
    }

    @Test
    void computeLocalSlopeMatchesBetweenPaddedGridAndHeightmapInterior() {
        short[][] heightmap = {
                { 10, 20, 30 },
                { 10, 25, 40 },
                { 10, 30, 50 }
        };
        BiomeNeighborhood.ElevationGrid grid = (lx, lz, dx, dz) -> heightmap[lz + dz][lx + dx];
        float fromMap = BiomeNeighborhood.computeLocalSlope(heightmap, 3, 3, 1, 1, 2.0f);
        float fromGrid = BiomeNeighborhood.computeLocalSlope(grid, 1, 1, 2.0f);
        assertEquals(fromMap, fromGrid, 1e-6f);
        assertEquals((float) Math.hypot(15.0, 5.0) / 2.0f, fromGrid, 1e-6f);
    }
}
