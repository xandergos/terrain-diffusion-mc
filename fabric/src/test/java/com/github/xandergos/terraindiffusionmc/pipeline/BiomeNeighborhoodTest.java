package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.CoarseSample;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BiomeNeighborhoodTest {

    @Test
    void biomeElevationPaddingCoversCoastRadius() {
        assertEquals(BiomeNeighborhood.COAST_RADIUS_BLOCKS, BiomeNeighborhood.BIOME_ELEV_PAD);
        assertEquals(BiomeNeighborhood.BIOME_ELEV_PAD, LocalTerrainProvider.BIOME_ELEV_PAD);
    }

    @Test
    void isNearOceanRespectsRadiusAndElevationBand() {
        // Open ocean at x < 0, low dry land at x >= 0.
        BiomeNeighborhood.ElevationGrid openCoast = (lx, lz, dx, dz) -> (lx + dx < 0) ? (short) -10 : (short) 10;
        assertTrue(BiomeNeighborhood.isNearOcean(openCoast, (short) 10, BiomeNeighborhood.COAST_RADIUS_BLOCKS - 1, 0));
        assertFalse(BiomeNeighborhood.isNearOcean(openCoast, (short) 10, BiomeNeighborhood.COAST_RADIUS_BLOCKS, 0));
        assertFalse(BiomeNeighborhood.isNearOcean(
                openCoast, (short) (BiomeNeighborhood.COAST_MAX_ELEV_METERS + 1), 1, 0));

        BiomeNeighborhood.ElevationGrid deepChannel = (lx, lz, dx, dz) -> {
            int x = lx + dx;
            return x >= 0 && x < 16 ? (short) -100 : (short) 10;
        };
        assertTrue(BiomeNeighborhood.isNearOcean(deepChannel, (short) 10, 16, 0));
    }

    @Test
    void precomputedNeighborhoodMasksMatchOnDemandRules() {
        int width = 24;
        int height = 16;
        int pad = BiomeNeighborhood.BIOME_ELEV_PAD;
        int paddedWidth = width + 2 * pad;
        short[][] heightmap = new short[height][width];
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
                heightmap, width, height, null, padded, pad);
        for (int z = 0; z < height; z++) {
            for (int x = 0; x < width; x++) {
                short elevation = heightmap[z][x];
                assertEquals(
                        BiomeNeighborhood.isNearOcean(data, elevation, x, z),
                        data.isNearOcean(x, z),
                        "near-ocean mismatch at " + x + "," + z);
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

        BiomeNeighborhood.computeNearOceanMask(flatLand, width, height);

        assertTrue(reads.get() < 32 * width * height,
                "Dry tile preprocessing should be linear rather than a radius scan per column");
    }

    @Test
    void computedCoarseSamplePopulatesSingleCellOnly() {
        AtomicInteger computedSamples = new AtomicInteger();
        LocalTerrainProvider.setTestCoarseSupplier((ci, cj, allowCompute) -> {
            computedSamples.incrementAndGet();
            return new CoarseSample((short) -100, 14.0f, 900.0f);
        });
        try {
            CoarseSample sample = LocalTerrainProvider.sampleCoarseAtBlock(0, 0, true);
            assertEquals((short) -100, sample.elevMeters());
            assertEquals(1, computedSamples.get());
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
