package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.world.TerrainCarving;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.carver.CarvingContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(CarvingContext.class)
abstract class CarvingContextMixin implements TerrainCarving {
    @Unique private boolean terrainDiffusion$terrain;

    @Inject(method="<init>", at=@At("RETURN"))
    private void terrainDiffusion$generator(NoiseBasedChunkGenerator generator, RegistryAccess registry,
            LevelHeightAccessor bounds, NoiseChunk noise, RandomState state, SurfaceRules.RuleSource rules, CallbackInfo ci) {
        terrainDiffusion$terrain = generator.getBiomeSource() instanceof TerrainDiffusionBiomeSource;
    }

    @Override public boolean terrainDiffusion$usesTerrain() { return terrainDiffusion$terrain; }
}
