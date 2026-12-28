package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.world.TerrainCarving;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.carver.*;
import org.apache.commons.lang3.mutable.MutableBoolean;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.util.function.Function;

@Mixin(WorldCarver.class)
abstract class WorldCarverMixin {
    // Configured carvers run after density, aquifers and surface construction.
    // Keep the eleven solid layers protected by final_density and all water above.
    @Inject(method="carveBlock", at=@At("HEAD"), cancellable=true)
    private void terrainDiffusion$cover(CarvingContext context, CarverConfiguration config, ChunkAccess chunk,
            Function<BlockPos, Holder<Biome>> biomes, CarvingMask mask, BlockPos.MutableBlockPos pos,
            BlockPos.MutableBlockPos helper, Aquifer aquifer, MutableBoolean grass, CallbackInfoReturnable<Boolean> ci) {
        if (!((TerrainCarving)context).terrainDiffusion$usesTerrain() || !LocalTerrainProvider.isActive()) return;
        if (LocalTerrainProvider.getInstance().bedAt(pos.getX(),pos.getZ()) - pos.getY() < 12)
            ci.setReturnValue(false);
    }
}
