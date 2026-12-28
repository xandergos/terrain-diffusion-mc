package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Feed vanilla's temperature calculation a scale-normalized elevation. This also
 * keys its cache by that elevation and keeps snow, rain and freezing consistent. */
@Mixin(Biome.class)
abstract class BiomeMixin {
    @ModifyVariable(method = "getTemperature", at = @At("HEAD"), argsOnly = true)
    private BlockPos terrainDiffusion$climate(BlockPos pos) {
        if (pos.getY() <= 63) return pos;
        int scale = WorldScaleManager.climateScale();
        return scale < 2 ? pos : pos.atY(63 + (pos.getY() - 63) / scale);
    }
}
