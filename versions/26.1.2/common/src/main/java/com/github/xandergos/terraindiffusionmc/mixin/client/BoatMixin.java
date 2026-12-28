package com.github.xandergos.terraindiffusionmc.mixin.client;

import com.github.xandergos.terraindiffusionmc.world.RiverNavigation;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(net.minecraft.world.entity.vehicle.boat.AbstractBoat.class)
abstract class BoatMixin {
    @Inject(method = "floatBoat", at = @At("TAIL"))
    private void terrainDiffusion$buoyancy(CallbackInfo ci) {
        RiverNavigation.floatUpstream((Entity)(Object)this);
    }
}
