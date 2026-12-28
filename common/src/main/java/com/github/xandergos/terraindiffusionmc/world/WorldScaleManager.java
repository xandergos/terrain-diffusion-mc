package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.MinecraftApi;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;

/** The dimension type is serialized by Minecraft on both loaders, including servers. */
public final class WorldScaleManager {
    public static final int DEFAULT_SCALE = 2;
    public static final int MAX_SCALE = 6;
    private static volatile int scale = DEFAULT_SCALE;
    private WorldScaleManager() {}

    public static int clampScale(int value) { return Math.clamp(value, 1, MAX_SCALE); }
    public static int getCurrentScale() { return scale; }

    private static volatile int client;
    public static void setClientScale(int value) { client = value; }
    public static int clientScale() { return client; }
    public static int climateScale() {
        return com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.isActive() ? scale : client;
    }

    public static String variant(int scale, boolean deep) {
        return "terrain_diffusion_" + (deep ? "deep_" : "") + "scale_" + clampScale(scale);
    }

    public static String variant(int scale, boolean deep, boolean caves) {
        return variant(scale, deep) + (caves ? "" : "_solid");
    }

    public static int readScale(net.minecraft.core.Holder<net.minecraft.world.level.dimension.DimensionType> type) {
        var key = type.unwrapKey().orElse(null);
        if (ResourceKey.create(Registries.DIMENSION_TYPE, MinecraftApi.id("terrain_diffusion")).equals(key))
            return DEFAULT_SCALE;
        for (int i = 1; i <= MAX_SCALE; i++) {
            if (ResourceKey.create(Registries.DIMENSION_TYPE, MinecraftApi.id(variant(i, type.value().minY() == -192))).equals(key))
                return i;
        }
        return 0;
    }

    public static void initializeForWorld(ServerLevel world) {
        int selected = readScale(world.dimensionTypeRegistration());
        scale = clampScale(MinecraftApi.savedScale(world, selected == 0 ? DEFAULT_SCALE : selected));
    }
}
