package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.TerrainDiffusionLifecycle;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.pipeline.SpawnSelector;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.progress.ChunkProgressListener;

import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.ServerLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
public class MinecraftServerMixin {

    @Inject(method = "createLevels", at = @At("HEAD"))
    private void applyDatapackBiomeClimateOverrides(ChunkProgressListener progressListener, CallbackInfo ci) {
        TerrainDiffusionLifecycle.onServerLevelsCreating();
        MinecraftServer self = (MinecraftServer) (Object) this;
        TerrainDiffusionBiomeSource.applyDatapackMultiNoiseOverride(
                self.getResourceManager(), self.registryAccess());
    }

    @Inject(method = "halt", at = @At("HEAD"))
    private void cancelTerrainInferenceOnHalt(boolean waitForServer, CallbackInfo ci) {
        LocalTerrainProvider.beginShutdown();
    }

    @Inject(method = "setInitialSpawn", at = @At("HEAD"), cancellable = true)
    private static void overrideWorldSpawn(ServerLevel world, ServerLevelData worldProperties,
            boolean bonusChest, boolean debugWorld, CallbackInfo ci) {
        if (!world.dimension().equals(Level.OVERWORLD)) {
            return;
        }

        BlockPos spawnPos = SpawnSelector.findSpawnBlockPos();
        worldProperties.setSpawn(spawnPos, 0f);
        ci.cancel();
    }
}
