package com.github.xandergos.terraindiffusionmc.mixin.client;

import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import net.minecraft.client.renderer.DimensionSpecialEffects;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(DimensionSpecialEffects.class)
abstract class CloudMixin {
    @Inject(method = "getCloudHeight", at = @At("RETURN"), cancellable = true)
    private void terrainDiffusion$clouds(CallbackInfoReturnable<Float> cir) {
        int scale = WorldScaleManager.clientScale();
        if (scale > 0 && Float.isFinite(cir.getReturnValueF())) cir.setReturnValue(63f + 129.33f * scale);
    }
}
