package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.WeakHashMap;

@Mixin(ServerLevel.class)
abstract class TravelMixin {
    @Unique private final Map<ServerPlayer, BlockPos> terrainDiffusion$positions = new WeakHashMap<>();

    @Inject(method = "tick", at = @At("TAIL"))
    private void terrainDiffusion$ahead(CallbackInfo ci) {
        ServerLevel level = (ServerLevel)(Object)this;
        if (level.getGameTime() % 40L != 0 || !LocalTerrainProvider.isActive()
                || !(level.getChunkSource().getGenerator().getBiomeSource() instanceof TerrainDiffusionBiomeSource)
                || !TerrainDiffusionConfig.prefetch()) return;
        int view = level.getServer().getPlayerList().getViewDistance() * 16;
        boolean started = false;
        for (var player : level.players()) {
            var pos = player.blockPosition();
            var previous = terrainDiffusion$positions.put(player, pos);
            if (started || previous == null) continue;
            int dx = pos.getX() - previous.getX(), dz = pos.getZ() - previous.getZ();
            int movement = Math.max(Math.abs(dx), Math.abs(dz));
            // Skip idle or teleported players. Never wait for a future on the server tick.
            if (movement < 5 || movement > 160) continue;
            int distance = view + Math.clamp(movement * 4, 48, 144);
            started = LocalTerrainProvider.prefetch(pos.getX() + dx * distance / movement,
                                                    pos.getZ() + dz * distance / movement);
        }
    }
}
