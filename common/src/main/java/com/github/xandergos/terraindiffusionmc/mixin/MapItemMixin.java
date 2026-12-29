package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.pipeline.CoarseQueryContext;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MapItem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Routes {@link MapItem#renderBiomePreviewMap} through a bounded
 * {@link CoarseQueryContext} on Terrain Diffusion worlds so explorer map
 * coastline previews do not trigger synchronous 256x256 diffusion inference
 * across distant unloaded chunks on the server thread.
 */
@Mixin(MapItem.class)
public abstract class MapItemMixin {

    @Inject(method = "renderBiomePreviewMap", at = @At("HEAD"), cancellable = true)
    private static void renderBiomePreviewWithCoarseContext(
            ServerLevel serverLevel, ItemStack stack, CallbackInfo ci) {
        if (CoarseQueryContext.isActive()) {
            return;
        }
        if (!(serverLevel.getChunkSource().getGenerator().getBiomeSource() instanceof TerrainDiffusionBiomeSource)) {
            return;
        }
        try (CoarseQueryContext ignored = CoarseQueryContext.enterBiomePreview()) {
            MapItem.renderBiomePreviewMap(serverLevel, stack);
        }
        ci.cancel();
    }
}
