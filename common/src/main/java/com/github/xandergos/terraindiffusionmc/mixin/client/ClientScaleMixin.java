package com.github.xandergos.terraindiffusionmc.mixin.client;

import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class ClientScaleMixin {
    @Inject(method = "setLevel", at = @At("TAIL"))
    private void terrainDiffusion$level(CallbackInfo callback) {
        var level = ((Minecraft)(Object)this).level;
        WorldScaleManager.setClientScale(level == null ? 0 : WorldScaleManager.readScale(level.dimensionTypeRegistration()));
    }

    @Inject(method = "disconnect(Lnet/minecraft/client/gui/screens/Screen;Z)V", at = @At("HEAD"))
    private void terrainDiffusion$leave(CallbackInfo callback) { WorldScaleManager.setClientScale(0); }
}
