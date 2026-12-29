package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.TerrainDiffusionLifecycle;
import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.explorer.StandaloneBiomeBootstrap;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.CoarseSample;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionDensityFunction;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class CoarseQueryAndShutdownTest {

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @AfterEach
    void cleanup() {
        LocalTerrainProvider.resetShutdown();
        LocalTerrainProvider.clearTestHeightmapSupplier();
        LocalTerrainProvider.clearTestCoarseSupplier();
        WorldScaleManager.setScaleForTesting(WorldScaleManager.DEFAULT_SCALE);
        assertFalse(CoarseQueryContext.isActive(), "No CoarseQueryContext should leak after test");
    }

    @Test
    void coarseContextRoutesDensityFunctionWithoutHighResFetches() {
        int tileSize = TerrainDiffusionConfig.tileSize();
        HeightmapData cachedTile = flatTile(tileSize, (short) 100);
        AtomicInteger highResFetches = new AtomicInteger();
        AtomicInteger coarseCalls = new AtomicInteger();

        LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> {
            highResFetches.incrementAndGet();
            return cachedTile;
        });
        LocalTerrainProvider.setTestCoarseSupplier((ci, cj, allowCompute) -> {
            if (!allowCompute) {
                return null;
            }
            coarseCalls.incrementAndGet();
            return new CoarseSample((short) 500, 14.0f, 900.0f);
        });
        WorldScaleManager.setScaleForTesting(WorldScaleManager.DEFAULT_SCALE);

        // Prime tile (0, 0) into CACHE.
        LocalTerrainProvider.getInstance().fetchHeightmap(0, 0, tileSize, tileSize);
        assertEquals(1, highResFetches.get());
        highResFetches.set(0);

        TerrainDiffusionDensityFunction densityFn = TerrainDiffusionDensityFunction.INSTANCE;
        double expectedCached = TerrainDiffusionDensityFunction.densityForScale(
                (short) 100, 64, WorldScaleManager.DEFAULT_SCALE);
        double expectedCoarse = TerrainDiffusionDensityFunction.densityForScale(
                (short) 500, 64, WorldScaleManager.DEFAULT_SCALE);

        try (CoarseQueryContext ignored = CoarseQueryContext.enterStructureLocate()) {
            // Cached tile uses exact heightmap with 0 high-res fetches and 0 coarse computes.
            assertEquals(expectedCached,
                    densityFn.compute(new DensityFunction.SinglePointContext(16, 64, 16)), 1e-6);
            assertEquals(0, highResFetches.get());
            assertEquals(0, coarseCalls.get());

            // Uncached distant coordinates use coarse elevation with 0 high-res fetches.
            assertEquals(expectedCoarse,
                    densityFn.compute(new DensityFunction.SinglePointContext(4096, 64, 4096)), 1e-6);
            assertEquals(0, highResFetches.get());
            assertEquals(1, coarseCalls.get());

            // fillArray also stays on cached/coarse paths without triggering fetchHeightmap.
            double[] densities = new double[2];
            DensityFunction.FunctionContext[] points = {
                    new DensityFunction.SinglePointContext(16, 64, 16),
                    new DensityFunction.SinglePointContext(4096, 64, 4096)
            };
            densityFn.fillArray(densities, new DensityFunction.ContextProvider() {
                @Override
                public DensityFunction.FunctionContext forIndex(int index) {
                    return points[index];
                }

                @Override
                public void fillAllDirectly(double[] values, DensityFunction function) {
                    for (int i = 0; i < values.length; i++) {
                        values[i] = function.compute(forIndex(i));
                    }
                }
            });
            assertEquals(expectedCached, densities[0], 1e-6);
            assertEquals(expectedCoarse, densities[1], 1e-6);
            assertEquals(0, highResFetches.get());
        }

        // Outside the context, normal full-res fetch resumes.
        assertEquals(expectedCached,
                densityFn.compute(new DensityFunction.SinglePointContext(4096, 64, 4096)), 1e-6);
        assertEquals(1, highResFetches.get());
    }

    @Test
    void coarseContextRoutesBiomeSourceAndGetBiomesWithinWithoutHighResFetches() {
        int tileSize = TerrainDiffusionConfig.tileSize();
        HeightmapData landTile = flatTile(tileSize, (short) 100);
        AtomicInteger highResFetches = new AtomicInteger();

        LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> {
            highResFetches.incrementAndGet();
            return landTile;
        });
        LocalTerrainProvider.setTestCoarseSupplier((ci, cj, allowCompute) -> {
            if (!allowCompute) {
                return null;
            }
            // Deep ocean at coarse coordinates so OceanMonument's getBiomesWithin check matches deep ocean.
            return new CoarseSample((short) -450, 12.0f, 900.0f);
        });
        WorldScaleManager.setScaleForTesting(WorldScaleManager.DEFAULT_SCALE);

        TerrainDiffusionBiomeSource biomeSource = StandaloneBiomeBootstrap.createBiomeSource(List.of());

        try (CoarseQueryContext ignored = CoarseQueryContext.enterBiomePreview()) {
            Holder<Biome> single = biomeSource.getNoiseBiome(
                    QuartPos.fromBlock(-2000), QuartPos.fromBlock(64), QuartPos.fromBlock(2000), Climate.empty());
            assertNotNull(single);
            assertTrue(single.is(BiomeTags.IS_DEEP_OCEAN),
                    "Deep ocean coarse sample should resolve to a deep ocean biome");

            Set<Holder<Biome>> within = biomeSource.getBiomesWithin(-2000, 63, 2000, 29, Climate.empty());
            assertFalse(within.isEmpty());
            assertTrue(within.stream().allMatch(b -> b.is(BiomeTags.IS_DEEP_OCEAN)),
                    "getBiomesWithin in coarse mode should classify deep ocean without high-res tiles");
            assertEquals(0, highResFetches.get(),
                    "Coarse biome preview and getBiomesWithin must trigger 0 high-res 256x256 fetches");
        }
    }

    @Test
    void coarseContextEnforcesCoarseTileAndCandidateCheckBudgets() {
        int strideBlocks = WorldPipeline.coarseTileStride() * LocalTerrainProvider.blocksPerCoarsePixel();
        AtomicInteger coarseComputes = new AtomicInteger();

        LocalTerrainProvider.setTestCoarseSupplier((ci, cj, allowCompute) -> {
            if (!allowCompute) {
                return null;
            }
            coarseComputes.incrementAndGet();
            return new CoarseSample((short) 150, 15.0f, 900.0f);
        });

        try (CoarseQueryContext ctx = CoarseQueryContext.enterStructureLocate(2, 100)) {
            assertNotNull(ctx.sampleCoarseAtBlock(0, 0));
            assertNotNull(ctx.sampleCoarseAtBlock(strideBlocks, 0));
            assertEquals(2, ctx.computedCoarseTileCount());
            assertFalse(ctx.isCoarseBudgetExhausted());

            // Third distinct coarse stride tile exceeds budget and marks scope exhausted.
            assertNull(ctx.sampleCoarseAtBlock(2 * strideBlocks, 0));
            assertTrue(ctx.isCoarseBudgetExhausted());
            assertTrue(ctx.isExhausted());
            assertEquals(2, coarseComputes.get());
        }

        try (CoarseQueryContext ctx = CoarseQueryContext.enterStructureLocate(9, 2)) {
            assertTrue(ctx.consumeCandidateCheck());
            assertTrue(ctx.consumeCandidateCheck());
            assertFalse(ctx.consumeCandidateCheck());
            assertTrue(ctx.isExhausted());
            assertEquals(2, ctx.checksPerformed());
        }
    }

    @Test
    void shutdownFastFailsUncachedFetchesWhilePreservingCachedReads() {
        int tileSize = TerrainDiffusionConfig.tileSize();
        HeightmapData tile = flatTile(tileSize, (short) 80);
        AtomicInteger highResFetches = new AtomicInteger();
        AtomicInteger coarseComputes = new AtomicInteger();

        LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> {
            highResFetches.incrementAndGet();
            return tile;
        });
        LocalTerrainProvider.setTestCoarseSupplier((ci, cj, allowCompute) -> {
            if (!allowCompute) {
                return null;
            }
            coarseComputes.incrementAndGet();
            return new CoarseSample((short) 80, 12.0f, 800.0f);
        });

        // Prime tile (0, 0).
        assertNotNull(LocalTerrainProvider.getInstance().fetchHeightmap(0, 0, tileSize, tileSize));
        assertEquals(1, highResFetches.get());

        LocalTerrainProvider.beginShutdown();
        assertTrue(LocalTerrainProvider.isShuttingDown());

        // Cached tile still readable during shutdown (e.g. saving chunks).
        assertNotNull(LocalTerrainProvider.getInstance().fetchHeightmap(0, 0, tileSize, tileSize));

        // Uncached tiles and coarse computes fast-fail to null without invoking suppliers.
        assertNull(LocalTerrainProvider.getInstance().fetchHeightmap(tileSize, tileSize, 2 * tileSize, 2 * tileSize));
        assertNull(LocalTerrainProvider.sampleCoarseAtBlock(10_000, 10_000, true));
        assertEquals(1, highResFetches.get());
        assertEquals(0, coarseComputes.get());

        try (CoarseQueryContext ctx = CoarseQueryContext.enterStructureLocate()) {
            assertTrue(ctx.isExhausted());
            assertFalse(ctx.consumeCandidateCheck());
        }

        LocalTerrainProvider.resetShutdown();
        assertFalse(LocalTerrainProvider.isShuttingDown());
        assertNotNull(LocalTerrainProvider.getInstance().fetchHeightmap(tileSize, tileSize, 2 * tileSize, 2 * tileSize));
        assertEquals(2, highResFetches.get());
    }

    @Test
    void lifecycleCacheClearOrderingPreservesSpawnTilesAcrossServerStarting() {
        int tileSize = TerrainDiffusionConfig.tileSize();
        HeightmapData tile = flatTile(tileSize, (short) 90);
        LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> tile);

        // Simulate createLevels HEAD -> prepareLevels populates spawn tile -> NeoForge ServerStartingEvent.
        TerrainDiffusionLifecycle.onServerLevelsCreating();
        LocalTerrainProvider.getInstance().fetchHeightmap(0, 0, tileSize, tileSize);
        assertTrue(LocalTerrainProvider.isBlockTileCached(16, 16));
        assertTrue(LocalTerrainProvider.isChunkAreaTileCached(16, 16, 48, 48));

        TerrainDiffusionLifecycle.onServerStarting();
        assertTrue(LocalTerrainProvider.isBlockTileCached(16, 16),
                "onServerStarting must not wipe spawn tiles freshly generated during loadLevel()");

        TerrainDiffusionLifecycle.onServerStopping();
        assertTrue(LocalTerrainProvider.isShuttingDown());
        assertFalse(LocalTerrainProvider.isBlockTileCached(16, 16));
    }

    @Test
    void nestedCoarseQueryContextsRestoreOuterScopeOnClose() {
        assertNull(CoarseQueryContext.current());
        try (CoarseQueryContext outer = CoarseQueryContext.enterStructureLocate()) {
            assertSame(outer, CoarseQueryContext.current());
            assertTrue(CoarseQueryContext.isStructureLocateActive());
            try (CoarseQueryContext inner = CoarseQueryContext.enterBiomePreview()) {
                assertSame(inner, CoarseQueryContext.current());
                assertFalse(CoarseQueryContext.isStructureLocateActive());
            }
            assertSame(outer, CoarseQueryContext.current());
            assertTrue(CoarseQueryContext.isStructureLocateActive());
        }
        assertNull(CoarseQueryContext.current());
    }

    @Test
    void structureAndMapPreviewAndServerMixinsApplyCleanly() {
        // Loading the target Minecraft classes in Fabric's Knot classloader triggers
        // Mixin application with defaultRequire=1, failing immediately on any
        // signature or descriptor mismatch.
        assertNotNull(ChunkGenerator.class.getName());
        assertNotNull(MapItem.class.getName());
        assertNotNull(MinecraftServer.class.getName());
    }

    private static HeightmapData flatTile(int tileSize, short elevMeters) {
        short[][] heights = new short[tileSize][tileSize];
        for (short[] row : heights) {
            Arrays.fill(row, elevMeters);
        }
        return new HeightmapData(heights, tileSize, tileSize);
    }
}
