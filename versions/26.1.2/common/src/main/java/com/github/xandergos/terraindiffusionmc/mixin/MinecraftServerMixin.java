package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.TerrainDiffusionMc;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.ServerLevelData;
import net.minecraft.server.level.progress.LevelLoadListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
abstract class MinecraftServerMixin {
    @Inject(method = "setInitialSpawn", at = @At("HEAD"), cancellable = true)
    private static void terrainDiffusion$spawn(ServerLevel level, ServerLevelData data, boolean bonusChest,
                                                boolean debug, LevelLoadListener progress, CallbackInfo ci) {
        if (TerrainDiffusionMc.chooseSpawn(level, data, debug)) ci.cancel();
    }
}
