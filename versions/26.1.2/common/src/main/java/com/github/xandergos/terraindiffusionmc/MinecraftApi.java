package com.github.xandergos.terraindiffusionmc;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.ServerLevelData;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelData;
import java.net.URI;

/** Only names and signatures specific to this Minecraft API live here. */
public final class MinecraftApi {
    private MinecraftApi() {}

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(TerrainDiffusionMc.NAMESPACE, path);
    }

    public static boolean canExplore(CommandSourceStack source) {
        return source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
    }

    public static Component link(String url) {
        var event = new ClickEvent.OpenUrl(URI.create(url));
        return Component.literal("Terrain Explorer: " + url).withStyle(style -> style.withClickEvent(event).withUnderlined(true));
    }

    public static void setSpawn(ServerLevelData data, BlockPos position) {
        data.setSpawn(LevelData.RespawnData.of(Level.OVERWORLD, position, 0.0F, 0.0F));
    }

    public static int savedScale(ServerLevel level, int selected) {
        // New worlds carry their scale in the dimension type. No loader-specific saved data.
        return selected;
    }

    public static Identifier vanilla(String path) {
        return Identifier.fromNamespaceAndPath("minecraft", path);
    }

    public static boolean cold(net.minecraft.world.level.biome.Biome biome, BlockPos pos) {
        return biome.coldEnoughToSnow(pos, 63);
    }

    public static final boolean HAS_PALE_GARDEN = true;

    public static boolean lavaLake(net.minecraft.world.level.levelgen.feature.FeaturePlaceContext<
            net.minecraft.world.level.levelgen.feature.LakeFeature.Configuration> ctx) {
        return ctx.config().fluid().getState(ctx.level(), net.minecraft.util.RandomSource.create(0), ctx.origin())
                .is(net.minecraft.world.level.block.Blocks.LAVA);
    }
}
