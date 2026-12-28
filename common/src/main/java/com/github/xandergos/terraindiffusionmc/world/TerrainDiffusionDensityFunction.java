package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.mojang.serialization.MapCodec;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;


public class TerrainDiffusionDensityFunction implements DensityFunction {

    public static final MapCodec<TerrainDiffusionDensityFunction> CODEC =
            MapCodec.unit(TerrainDiffusionDensityFunction::new);

    public static final TerrainDiffusionDensityFunction INSTANCE =
            new TerrainDiffusionDensityFunction();

    @Override
    public double compute(DensityFunction.FunctionContext pos) {
        return LocalTerrainProvider.getInstance().bedAt(pos.blockX(), pos.blockZ()) - pos.blockY();
    }

    @Override
    public void fillArray(double[] densities, DensityFunction.ContextProvider applier) {
        if (densities.length == 0) return;
        var provider = LocalTerrainProvider.getInstance();
        for (int i = 0; i < densities.length; i++) {
            var pos = applier.forIndex(i);
            densities[i] = provider.bedAt(pos.blockX(), pos.blockZ()) - pos.blockY();
        }
    }

    @Override
    public DensityFunction mapAll(DensityFunction.Visitor visitor) {
        return visitor.apply(this);
    }

    @Override
    public double minValue() {
        return -16384;
    }

    @Override
    public double maxValue() {
        return 16384;
    }

    @Override
    public KeyDispatchDataCodec<? extends DensityFunction> codec() {
        return KeyDispatchDataCodec.of(CODEC);
    }
}
