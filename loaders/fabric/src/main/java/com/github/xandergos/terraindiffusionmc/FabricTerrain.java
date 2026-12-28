package com.github.xandergos.terraindiffusionmc;

import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionDensityFunction;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;

public final class FabricTerrain implements ModInitializer {
    @Override public void onInitialize() {
        var loader = FabricLoader.getInstance();
        TerrainDiffusionMc.initialize(loader.getConfigDir(), loader.getGameDir());
        var id = MinecraftApi.id(TerrainDiffusionMc.GENERATOR);
        Registry.register(BuiltInRegistries.BIOME_SOURCE, id, TerrainDiffusionBiomeSource.CODEC);
        Registry.register(BuiltInRegistries.DENSITY_FUNCTION_TYPE, id, TerrainDiffusionDensityFunction.CODEC);
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, env) -> TerrainDiffusionMc.commands(dispatcher));
        FabricLevelHook.bind();
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> TerrainDiffusionMc.stopping());
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> TerrainDiffusionMc.stop());
    }
}
