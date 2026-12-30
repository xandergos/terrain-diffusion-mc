package com.github.xandergos.terraindiffusionmc;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.explorer.ExplorerServer;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.platform.PlatformPaths;
import com.github.xandergos.terraindiffusionmc.pipeline.ModelAssetManager;
import com.github.xandergos.terraindiffusionmc.pipeline.PipelineModels;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionDensityFunction;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.levelgen.DensityFunction;
import com.mojang.serialization.MapCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Locale;

/**
 * Loader-neutral lifecycle and command logic for terrain-diffusion-mc.
 */
public final class TerrainDiffusionLifecycle {
    public static final String MOD_ID = "terrain-diffusion-mc";
    private static final Logger LOG = LoggerFactory.getLogger(TerrainDiffusionLifecycle.class);
    public static final ResourceLocation TERRAIN_DIFFUSION_ID = ResourceLocation.fromNamespaceAndPath(MOD_ID,
            "terrain_diffusion");
    private static boolean initialized;

    private TerrainDiffusionLifecycle() {
    }

    /**
     * Loader entrypoints call this once with their platform-provided runtime paths.
     */
    public static synchronized void bootstrap(Path configDir, Path gameDir) {
        PlatformPaths.configure(configDir, gameDir);
        initialize();
    }

    /**
     * Runs common mod initialization once per loader.
     * Downloads for diffusion models occur at this step, but only if system
     * property `skipModelInit` is `false`.
     */
    public static synchronized void initialize() {
        if (initialized) {
            return;
        }
        initialized = true;

        if (Boolean.getBoolean("terraindiffusion.skipModelInit")) {
            LOG.info("Skipping terrain-diffusion model asset download/load (terraindiffusion.skipModelInit=true)");
            return;
        }

        ModelAssetManager.ensureAssetsReady();
        PipelineModels.load();
    }

    /**
     * Registers the common biome source codec through the active loader's registry
     * hook.
     */
    public static void registerBiomeSourceCodecs(CodecRegistrar<MapCodec<? extends BiomeSource>> registrar) {
        registrar.register(TERRAIN_DIFFUSION_ID, TerrainDiffusionBiomeSource.CODEC);
    }

    /**
     * Registers the common density function codec through the active loader's
     * registry hook.
     */
    public static void registerDensityFunctionCodecs(CodecRegistrar<MapCodec<? extends DensityFunction>> registrar) {
        registrar.register(TERRAIN_DIFFUSION_ID, TerrainDiffusionDensityFunction.CODEC);
    }

    @FunctionalInterface
    public interface CodecRegistrar<T> {
        void register(ResourceLocation id, T value);
    }

    /**
     * Called at the head of {@code MinecraftServer.createLevels}, before
     * {@code onWorldLoad}, {@code SpawnSelector}, and spawn-area preparation run.
     */
    public static void onServerLevelsCreating() {
        LocalTerrainProvider.resetShutdown();
        LocalTerrainProvider.clearCache();
    }

    /**
     * Called by each loader when the server is starting.
     *
     * <p>
     * On NeoForge, {@code ServerStartingEvent} fires after {@code loadLevel()}
     * finishes spawn selection and spawn-area preparation, so stale caches are
     * cleared in {@link #onServerLevelsCreating()} and {@link #onServerStopping()}
     * instead of wiping freshly generated spawn tiles here.
     */
    public static void onServerStarting() {
        LocalTerrainProvider.resetShutdown();
    }

    /**
     * Called by each loader when a server level is loaded.
     */
    public static void onWorldLoad(ServerLevel world) {
        if (world.dimension() == Level.OVERWORLD) {
            LocalTerrainProvider.resetShutdown();
            WorldScaleManager.initializeForWorld(world);
            LOG.info(
                    "Loaded Overworld terrain settings: seed={}, scale={}, base_elevation_scale={} (global default={})",
                    world.getSeed(),
                    WorldScaleManager.getCurrentScale(),
                    WorldScaleManager.getCurrentBaseElevationScale(),
                    TerrainDiffusionConfig.baseElevationScale());
            LocalTerrainProvider.init(world.getSeed());
            if (world.getChunkSource().getGenerator().getBiomeSource() instanceof TerrainDiffusionBiomeSource tdbs) {
                ExplorerServer.setBiomeSource(tdbs);
            }
        }
    }

    /**
     * Called by each loader when the server is stopping.
     */
    public static void onServerStopping() {
        LocalTerrainProvider.beginShutdown();
        LocalTerrainProvider.clearCache();
        WorldScaleManager.resetWorldBaseElevationScale();
        ExplorerServer.setBiomeSource(null);
        ExplorerServer.stop();
    }

    /**
     * Registers common server commands on the loader-provided command dispatcher.
     */
    public static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("td-explore").executes(TerrainDiffusionLifecycle::executeExplore));
        dispatcher.register(Commands.literal("td-settings").executes(TerrainDiffusionLifecycle::executeSettings));
    }

    private static int executeSettings(CommandContext<CommandSourceStack> ctx) {
        int scale = WorldScaleManager.getCurrentScale();
        float worldElevScale = WorldScaleManager.getCurrentBaseElevationScale();
        double globalElevScale = TerrainDiffusionConfig.baseElevationScale();
        String msg = String.format(
                Locale.ROOT,
                "Terrain Diffusion world settings: scale=%d, base_elevation_scale=%.2f (global default for new worlds: %.2f)",
                scale, worldElevScale, globalElevScale);
        ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
        return 1;
    }

    private static int executeExplore(CommandContext<CommandSourceStack> ctx) {
        try {
            int port = ExplorerServer.startIfNotRunning();
            String url = "http://localhost:" + port;
            MutableComponent link = Component.literal(url)
                    .withStyle(s -> s.withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url))
                            .withUnderlined(true));
            ctx.getSource().sendSuccess(
                    () -> Component.literal("Terrain Explorer: ").append(link),
                    false);
        } catch (Exception e) {
            LOG.error("Failed to start terrain explorer", e);
            ctx.getSource().sendFailure(Component.literal("Failed to start terrain explorer: " + e.getMessage()));
        }
        return 1;
    }
}
