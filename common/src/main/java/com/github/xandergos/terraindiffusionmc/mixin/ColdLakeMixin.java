package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.MinecraftApi;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.LakeFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LakeFeature.class)
abstract class ColdLakeMixin {
    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void terrainDiffusion$noColdLava(FeaturePlaceContext<LakeFeature.Configuration> ctx,
                                             CallbackInfoReturnable<Boolean> result) {
        if (!(ctx.chunkGenerator().getBiomeSource() instanceof TerrainDiffusionBiomeSource)
                || !LocalTerrainProvider.isActive()) return;
        if (!MinecraftApi.lavaLake(ctx)) return;
        var provider = LocalTerrainProvider.getInstance();
        // Check the entire feature footprint at biome resolution, including mountain surfaces.
        for (int dz = 0; dz < 16; dz += 4) for (int dx = 0; dx < 16; dx += 4) {
            var p = ctx.origin().offset(dx, 0, dz);
            var surface = p.atY(Math.max(63, provider.heightAt(p.getX(), p.getZ())));
            if (MinecraftApi.cold(ctx.level().getBiome(surface).value(), surface)
                    || MinecraftApi.cold(ctx.level().getBiome(p).value(), p)) {
                result.setReturnValue(false);
                return;
            }
        }
    }
}
