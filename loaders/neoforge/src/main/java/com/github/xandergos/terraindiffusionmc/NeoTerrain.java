package com.github.xandergos.terraindiffusionmc;

import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionDensityFunction;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.registries.RegisterEvent;

// NeoForge mod ids require underscores. Data and registry keys stay compatible with Fabric.
@Mod("terrain_diffusion_mc")
public final class NeoTerrain {
    public NeoTerrain(IEventBus modBus) {
        TerrainDiffusionMc.initialize(FMLPaths.CONFIGDIR.get(), FMLPaths.GAMEDIR.get());
        modBus.addListener(this::register);
        NeoForge.EVENT_BUS.addListener(this::commands);
        NeoForge.EVENT_BUS.addListener(this::loaded);
        NeoForge.EVENT_BUS.addListener(this::stopping);
        NeoForge.EVENT_BUS.addListener(this::stopped);
    }

    private void register(RegisterEvent event) {
        var key = MinecraftApi.id(TerrainDiffusionMc.GENERATOR);
        event.register(Registries.BIOME_SOURCE, key, () -> TerrainDiffusionBiomeSource.CODEC);
        event.register(Registries.DENSITY_FUNCTION_TYPE, key, () -> TerrainDiffusionDensityFunction.CODEC);
    }

    private void commands(RegisterCommandsEvent event) { TerrainDiffusionMc.commands(event.getDispatcher()); }
    private void stopping(ServerStoppingEvent event) { TerrainDiffusionMc.stopping(); }
    private void stopped(ServerStoppedEvent event) { TerrainDiffusionMc.stop(); }
    private void loaded(LevelEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level) TerrainDiffusionMc.load(level);
    }
}
