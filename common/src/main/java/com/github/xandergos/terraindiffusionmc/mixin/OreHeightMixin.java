package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.util.stream.Stream;

/** Keep the vanilla ores, placement distributions, vein sizes and random draws. */
@Mixin(HeightRangePlacement.class)
abstract class OreHeightMixin {
    @Inject(method = "getPositions", at = @At("RETURN"), cancellable = true)
    private void terrainDiffusion$ore(PlacementContext context, RandomSource random, BlockPos origin,
                                      CallbackInfoReturnable<Stream<BlockPos>> result) {
        var top = context.topFeature().orElse(null);
        if (top == null) return;
        var feature = top.feature().value().feature();
        if (feature != Feature.ORE && feature != Feature.SCATTERED_ORE) return;
        if (!(context.getLevel().getLevel().getChunkSource().getGenerator().getBiomeSource()
                instanceof TerrainDiffusionBiomeSource)) return;
        int scale = WorldScaleManager.getCurrentScale();
        int bottom = context.getMinGenY();
        int topY = bottom + context.getGenDepth();
        result.setReturnValue(result.getReturnValue().map(pos -> {
            int y = pos.getY();
            // The engine has already resolved above_bottom anchors. Do not shift them a second time.
            if (y > 63) y = 63 + (y - 63) * scale;
            else if (bottom < -64 && y >= -64 && y < 0) y = Math.round(y * (bottom / -64f));
            return pos.atY(y);
        }).filter(pos -> pos.getY() >= bottom + 5 && pos.getY() < topY));
    }
}
