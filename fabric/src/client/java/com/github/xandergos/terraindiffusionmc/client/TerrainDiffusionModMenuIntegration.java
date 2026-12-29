package com.github.xandergos.terraindiffusionmc.client;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Optional Mod Menu integration. Exposes a Cloth Config screen only when
 * {@code cloth-config} is installed; neither Mod Menu nor Cloth Config is a
 * runtime dependency.
 */
public final class TerrainDiffusionModMenuIntegration implements ModMenuApi {
    private static final String CLOTH_CONFIG_MOD_ID = "cloth-config";

    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        if (FabricLoader.getInstance().isModLoaded(CLOTH_CONFIG_MOD_ID)) {
            return ClothConfigScreenFactory::create;
        }
        return parent -> null;
    }
}
