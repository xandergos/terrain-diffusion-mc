package com.github.xandergos.terraindiffusionmc;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.explorer.ExplorerServer;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.pipeline.SpawnSelector;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.ServerLevelData;

import java.io.IOException;
import java.nio.file.Path;

/** Independent of the loader. Never touches client classes or ONNX during mod discovery. */
public final class TerrainDiffusionMc {
    public static final String NAMESPACE = "terrain-diffusion-mc";
    public static final String GENERATOR = "terrain_diffusion";

    private TerrainDiffusionMc() {}

    public static void initialize(Path config, Path game) {
        TerrainDiffusionConfig.initialize(config, game);
    }

    public static boolean load(ServerLevel level) {
        if (!Level.OVERWORLD.equals(level.dimension()) ||
                !(level.getChunkSource().getGenerator().getBiomeSource() instanceof TerrainDiffusionBiomeSource)) {
            return false;
        }
        if (!LocalTerrainProvider.isActive()) {
            WorldScaleManager.initializeForWorld(level);
            LocalTerrainProvider.init(level.getSeed(), level.getServer().getWorldPath(LevelResource.ROOT));
        }
        return true;
    }

    public static boolean chooseSpawn(ServerLevel level, ServerLevelData data, boolean debug) {
        if (debug || !load(level)) return false;
        BlockPos spawn = SpawnSelector.findSpawnBlockPos();
        MinecraftApi.setSpawn(data, spawn);
        return true;
    }

    public static void stopping() {
        LocalTerrainProvider.beginStopping();
        ExplorerServer.stop();
    }

    public static void stop() {
        stopping();
        LocalTerrainProvider.shutdown();
    }

    public static void commands(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("td-explore")
                .requires(source -> source.getServer() != null && (!source.getServer().isDedicatedServer() || MinecraftApi.canExplore(source)))
                .executes(ctx -> {
                    var source = ctx.getSource();
                    if (!LocalTerrainProvider.isActive()) {
                        source.sendFailure(Component.literal("Choose a Terrain Diffusion world preset first."));
                        return 0;
                    }
                    try {
                        var position = BlockPos.containing(source.getPosition());
                        String url = ExplorerServer.link(ExplorerServer.startIfNotRunning(),position.getX(),position.getZ());
                        source.sendSuccess(() -> MinecraftApi.link(url), false);
                        return 1;
                    } catch (IOException e) {
                        source.sendFailure(Component.literal("Terrain Explorer: " + e.getMessage()));
                        return 0;
                    }
                }));
    }
}
