package com.github.xandergos.terraindiffusionmc;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.ServerLevelData;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleSettingsState;

/** Only names and signatures specific to this Minecraft API live here. */
public final class MinecraftApi {
    private MinecraftApi() {}

    public static ResourceLocation id(String path) {
        return ResourceLocation.fromNamespaceAndPath(TerrainDiffusionMc.NAMESPACE, path);
    }

    public static boolean canExplore(CommandSourceStack source) {
        return source.hasPermission(2);
    }

    public static Component link(String url) {
        var event = new ClickEvent(ClickEvent.Action.OPEN_URL, url);
        return Component.literal("Terrain Explorer: " + url).withStyle(style -> style.withClickEvent(event).withUnderlined(true));
    }

    public static void setSpawn(ServerLevelData data, BlockPos position) {
        data.setSpawn(position, 0.0F);
    }

    public static int savedScale(ServerLevel level, int selected) {
        var old = level.getDataStorage().get(WorldScaleSettingsState.TYPE, "terrain_diffusion_world_settings");
        return old != null && old.hasExplicitScale() ? old.getScale() : selected;
    }

    public static ResourceLocation vanilla(String path) {
        return ResourceLocation.fromNamespaceAndPath("minecraft", path);
    }

    public static boolean cold(net.minecraft.world.level.biome.Biome biome, BlockPos pos) {
        return biome.coldEnoughToSnow(pos);
    }

    public static final boolean HAS_PALE_GARDEN = false;

    public static boolean lavaLake(net.minecraft.world.level.levelgen.feature.FeaturePlaceContext<
            net.minecraft.world.level.levelgen.feature.LakeFeature.Configuration> ctx) {
        return ctx.config().fluid().getState(net.minecraft.util.RandomSource.create(0), ctx.origin())
                .is(net.minecraft.world.level.block.Blocks.LAVA);
    }
}
