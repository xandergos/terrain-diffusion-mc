package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.pipeline.CoarseQueryContext;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.CoarseSample;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.mojang.serialization.MapCodec;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;

public class TerrainDiffusionDensityFunction implements DensityFunction {

    public static final int MAX_Y_1_21_1 = 2032;

    public static final MapCodec<TerrainDiffusionDensityFunction> CODEC = MapCodec
            .unit(TerrainDiffusionDensityFunction::new);

    public static final TerrainDiffusionDensityFunction INSTANCE = new TerrainDiffusionDensityFunction();

    @Override
    public double compute(DensityFunction.FunctionContext pos) {
        int x = pos.blockX();
        int z = pos.blockZ();
        int y = pos.blockY();

        int tileSize = TerrainDiffusionConfig.tileSize();
        int tileShift = Integer.numberOfTrailingZeros(tileSize);

        int tileX = x >> tileShift;
        int tileZ = z >> tileShift;

        int blockStartX = tileX << tileShift;
        int blockStartZ = tileZ << tileShift;

        int blockEndX = blockStartX + tileSize;
        int blockEndZ = blockStartZ + tileSize;

        CoarseQueryContext coarseCtx = CoarseQueryContext.current();
        if (coarseCtx != null) {
            return computeCoarseOrCached(coarseCtx, x, y, z, blockStartX, blockStartZ, blockEndX, blockEndZ);
        }

        HeightmapData data = LocalTerrainProvider.getInstance()
                .fetchHeightmap(blockStartZ, blockStartX, blockEndZ, blockEndX);

        if (data == null || data.heightmap == null) {
            return 0.0;
        }

        int localX = Math.max(0, Math.min(data.width - 1, x - blockStartX));
        int localZ = Math.max(0, Math.min(data.height - 1, z - blockStartZ));

        return densityForScale(data.heightmap[localZ][localX], y, WorldScaleManager.getCurrentScale());
    }

    private static double computeCoarseOrCached(
            CoarseQueryContext coarseCtx, int x, int y, int z,
            int blockStartX, int blockStartZ, int blockEndX, int blockEndZ) {
        int scale = WorldScaleManager.getCurrentScale();
        HeightmapData cached = LocalTerrainProvider.getCachedHeightmap(
                blockStartZ, blockStartX, blockEndZ, blockEndX);
        if (cached != null && cached.heightmap != null) {
            int localX = Math.max(0, Math.min(cached.width - 1, x - blockStartX));
            int localZ = Math.max(0, Math.min(cached.height - 1, z - blockStartZ));
            return densityForScale(cached.heightmap[localZ][localX], y, scale);
        }
        CoarseSample sample = coarseCtx.sampleCoarseAtBlock(x, z);
        short elevMeters = sample != null ? sample.elevMeters() : 0;
        return densityForScale(elevMeters, y, scale);
    }

    /**
     * Converts a pipeline height into the surface threshold used by terrain
     * density.
     * Minecraft 1.21.1 cannot build above y=2031, so only scale 6 saturates at
     * that legal exclusive top; HeightConverter itself retains the raw model range.
     */
    public static double densityForScale(short meters, int blockY, int configuredScale) {
        return Math.min(HeightConverter.convertToMinecraftHeight(meters, configuredScale), MAX_Y_1_21_1) - blockY;
    }

    private static final class FillContext {
        int blockStartX, blockStartZ, blockEndX, blockEndZ;
        HeightmapData data;

        void update(int x, int z) {
            if (x < blockStartX || x >= blockEndX || z < blockStartZ || z >= blockEndZ) {
                this.init(x, z);
            }
        }

        void init(int x, int z) {
            int tileSize = TerrainDiffusionConfig.tileSize();
            int tileShift = Integer.numberOfTrailingZeros(tileSize);

            int tileX = x >> tileShift;
            int tileZ = z >> tileShift;

            this.blockStartX = tileX << tileShift;
            this.blockStartZ = tileZ << tileShift;
            this.blockEndX = blockStartX + tileSize;
            this.blockEndZ = blockStartZ + tileSize;

            this.data = LocalTerrainProvider.getInstance()
                    .fetchHeightmap(blockStartZ, blockStartX, blockEndZ, blockEndX);
        }
    }

    @Override
    public void fillArray(double[] densities, DensityFunction.ContextProvider applier) {
        if (densities.length == 0)
            return;

        CoarseQueryContext coarseCtx = CoarseQueryContext.current();
        if (coarseCtx != null) {
            int tileSize = TerrainDiffusionConfig.tileSize();
            int tileShift = Integer.numberOfTrailingZeros(tileSize);
            for (int i = 0; i < densities.length; i++) {
                DensityFunction.FunctionContext pos = applier.forIndex(i);
                int x = pos.blockX();
                int z = pos.blockZ();
                int y = pos.blockY();
                int blockStartX = (x >> tileShift) << tileShift;
                int blockStartZ = (z >> tileShift) << tileShift;
                densities[i] = computeCoarseOrCached(
                        coarseCtx, x, y, z, blockStartX, blockStartZ,
                        blockStartX + tileSize, blockStartZ + tileSize);
            }
            return;
        }

        FillContext ctx = new FillContext();
        DensityFunction.FunctionContext pos = applier.forIndex(0);
        int x = pos.blockX();
        int z = pos.blockZ();
        int y = pos.blockY();
        ctx.init(x, z);

        for (int i = 0; i < densities.length; i++) {
            pos = applier.forIndex(i);
            x = pos.blockX();
            z = pos.blockZ();
            y = pos.blockY();
            ctx.update(x, z);

            HeightmapData data = ctx.data;
            if (data == null || data.heightmap == null) {
                densities[i] = -y;
                continue;
            }

            int localX = Math.max(0, Math.min(data.width - 1, x - ctx.blockStartX));
            int localZ = Math.max(0, Math.min(data.height - 1, z - ctx.blockStartZ));

            densities[i] = densityForScale(
                    data.heightmap[localZ][localX], y, WorldScaleManager.getCurrentScale());
        }
    }

    @Override
    public DensityFunction mapAll(DensityFunction.Visitor visitor) {
        return visitor.apply(this);
    }

    @Override
    public double minValue() {
        return -2048;
    }

    @Override
    public double maxValue() {
        return 4096;
    }

    @Override
    public KeyDispatchDataCodec<? extends DensityFunction> codec() {
        return KeyDispatchDataCodec.of(CODEC);
    }
}
