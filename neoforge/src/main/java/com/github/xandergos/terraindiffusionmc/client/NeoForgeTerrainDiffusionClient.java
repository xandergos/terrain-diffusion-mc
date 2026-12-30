package com.github.xandergos.terraindiffusionmc.client;

import com.github.xandergos.terraindiffusionmc.TerrainDiffusionMc;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.gui.ConfigurationScreen;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;

/**
 * Client-only NeoForge entrypoint that exposes the built-in {@link ConfigurationScreen}
 * through {@code Mods > Config}.
 */
@Mod(value = TerrainDiffusionMc.FML_MOD_ID, dist = Dist.CLIENT)
public final class NeoForgeTerrainDiffusionClient {
    public NeoForgeTerrainDiffusionClient(ModContainer modContainer) {
        modContainer.registerExtensionPoint(IConfigScreenFactory.class, ConfigurationScreen::new);
    }
}
