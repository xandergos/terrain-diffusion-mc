package com.github.xandergos.terraindiffusionmc.explorer;

import com.github.xandergos.terraindiffusionmc.TerrainDiffusionLifecycle;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionDensityFunction;
import net.minecraft.SharedConstants;
import net.minecraft.commands.Commands;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.ReloadableServerResources;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackSelectionConfig;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.metadata.MetadataSectionSerializer;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.server.packs.resources.IoSupplier;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Bootstraps vanilla Minecraft worldgen registries and a {@link TerrainDiffusionBiomeSource}
 * without launching a {@code MinecraftServer}, so the explorer can run directly from the terminal.
 */
public final class StandaloneBiomeBootstrap {
    private static final Logger LOG = LoggerFactory.getLogger(StandaloneBiomeBootstrap.class);
    private static final Set<ResourceLocation> CODEC_DEPENDENT_RESOURCES = Set.of(
            ResourceLocation.fromNamespaceAndPath(TerrainDiffusionLifecycle.MOD_ID, "worldgen/world_preset/terrain_diffusion.json"),
            ResourceLocation.fromNamespaceAndPath(TerrainDiffusionLifecycle.MOD_ID, "worldgen/noise_settings/terrain_diffusion.json"));
    private static volatile boolean BOOTSTRAPPED = false;
    private static volatile boolean CODECS_REGISTERED = false;

    private StandaloneBiomeBootstrap() {
    }

    public static synchronized TerrainDiffusionBiomeSource createBiomeSource(List<Path> extraDatapacks) {
        ensureBootstrapped();

        List<PackResources> packs = new ArrayList<>();
        packs.add(ServerPacksSource.createVanillaPackSource());

        int idx = 0;
        Path commonResources = locateCommonResourcesRoot();
        if (commonResources != null && Files.isDirectory(commonResources)) {
            PackResources commonPack = openPathPack("explorer_common_" + (idx++), commonResources);
            packs.add(CODECS_REGISTERED ? commonPack : new SkippingPackResources(commonPack, CODEC_DEPENDENT_RESOURCES));
        } else {
            LOG.warn("Could not locate common resources directory; mod sparse biomes may be unavailable.");
        }
        if (extraDatapacks != null) {
            for (Path dp : extraDatapacks) {
                if (dp != null && Files.exists(dp)) {
                    packs.add(openPathPack("explorer_dp_" + (idx++), dp.toAbsolutePath().normalize()));
                } else if (dp != null) {
                    LOG.warn("Ignoring missing datapack path: {}", dp);
                }
            }
        }

        try (CloseableResourceManager resourceManager = new MultiPackResourceManager(PackType.SERVER_DATA, packs)) {
            LayeredRegistryAccess<RegistryLayer> layered = RegistryLayer.createRegistryAccess();
            RegistryAccess.Frozen worldgen = RegistryDataLoader.load(
                    resourceManager,
                    layered.getAccessForLoading(RegistryLayer.WORLDGEN),
                    RegistryDataLoader.WORLDGEN_REGISTRIES);
            LayeredRegistryAccess<RegistryLayer> withWorldgen = layered.replaceFrom(RegistryLayer.WORLDGEN, worldgen);
            ReloadableServerResources reloadable = ReloadableServerResources.loadResources(
                    resourceManager,
                    withWorldgen,
                    FeatureFlags.DEFAULT_FLAGS,
                    Commands.CommandSelection.DEDICATED,
                    2,
                    Runnable::run,
                    Runnable::run).join();
            reloadable.updateRegistryTags();
            RegistryAccess.Frozen registries = withWorldgen.compositeAccess();

            if (CODECS_REGISTERED) {
                WorldPreset tdPreset = registries.registryOrThrow(Registries.WORLD_PRESET).get(
                        ResourceLocation.fromNamespaceAndPath(TerrainDiffusionLifecycle.MOD_ID, "terrain_diffusion"));
                if (tdPreset != null) {
                    Optional<LevelStem> overworld = tdPreset.overworld();
                    if (overworld.isPresent()) {
                        BiomeSource bs = overworld.get().generator().getBiomeSource();
                        if (bs instanceof TerrainDiffusionBiomeSource tdbs) {
                            if (extraDatapacks != null && !extraDatapacks.isEmpty()) {
                                TerrainDiffusionBiomeSource.applyDatapackMultiNoiseOverride(resourceManager, registries);
                            }
                            LOG.info("Initialized standalone TerrainDiffusionBiomeSource from world preset ({} possible biomes)",
                                    tdbs.possibleBiomes().size());
                            return tdbs;
                        }
                    }
                }
            }

            TerrainDiffusionBiomeSource direct = new TerrainDiffusionBiomeSource(
                    registries.lookupOrThrow(Registries.BIOME),
                    registries.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST),
                    registries.lookupOrThrow(Registries.NOISE_SETTINGS));
            if (extraDatapacks != null && !extraDatapacks.isEmpty()) {
                TerrainDiffusionBiomeSource.applyDatapackMultiNoiseOverride(resourceManager, registries, direct);
            }
            LOG.info("Initialized standalone TerrainDiffusionBiomeSource directly from registries ({} possible biomes)",
                    direct.possibleBiomes().size());
            return direct;
        }
    }

    private static PackResources openPathPack(String id, Path root) {
        PackLocationInfo info = new PackLocationInfo(
                id,
                Component.literal("Explorer Pack"),
                PackSource.BUILT_IN,
                Optional.empty());
        Pack pack = Pack.readMetaAndCreate(
                info,
                new PathPackResources.PathResourcesSupplier(root),
                PackType.SERVER_DATA,
                new PackSelectionConfig(true, Pack.Position.TOP, false));
        return pack != null ? pack.open() : new PathPackResources(info, root);
    }

    private static void ensureBootstrapped() {
        if (BOOTSTRAPPED) {
            return;
        }
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        boolean registered = true;
        try {
            if (BuiltInRegistries.BIOME_SOURCE.get(TerrainDiffusionLifecycle.TERRAIN_DIFFUSION_ID) == null) {
                Registry.register(
                        BuiltInRegistries.BIOME_SOURCE,
                        TerrainDiffusionLifecycle.TERRAIN_DIFFUSION_ID,
                        TerrainDiffusionBiomeSource.CODEC);
            }
            if (BuiltInRegistries.DENSITY_FUNCTION_TYPE.get(TerrainDiffusionLifecycle.TERRAIN_DIFFUSION_ID) == null) {
                Registry.register(
                        BuiltInRegistries.DENSITY_FUNCTION_TYPE,
                        TerrainDiffusionLifecycle.TERRAIN_DIFFUSION_ID,
                        TerrainDiffusionDensityFunction.CODEC);
            }
        } catch (IllegalStateException frozen) {
            // Standalone JVM outside Fabric/NeoForge leaves BuiltInRegistries frozen after Bootstrap.bootStrap().
            // We construct TerrainDiffusionBiomeSource directly from loaded registries instead.
            LOG.info("BuiltInRegistries frozen after Bootstrap; constructing TerrainDiffusionBiomeSource directly without codec registration.");
            registered = false;
        }
        CODECS_REGISTERED = registered;
        BOOTSTRAPPED = true;
    }

    /** Wraps a {@link PackResources} to omit resources that require custom mod codecs. */
    private static final class SkippingPackResources implements PackResources {
        private final PackResources delegate;
        private final Set<ResourceLocation> skip;

        SkippingPackResources(PackResources delegate, Set<ResourceLocation> skip) {
            this.delegate = delegate;
            this.skip = skip;
        }

        @Override
        public IoSupplier<InputStream> getRootResource(String... elements) {
            return delegate.getRootResource(elements);
        }

        @Override
        public IoSupplier<InputStream> getResource(PackType type, ResourceLocation location) {
            return skip.contains(location) ? null : delegate.getResource(type, location);
        }

        @Override
        public void listResources(PackType type, String namespace, String path, ResourceOutput output) {
            delegate.listResources(type, namespace, path, (loc, supplier) -> {
                if (!skip.contains(loc)) {
                    output.accept(loc, supplier);
                }
            });
        }

        @Override
        public Set<String> getNamespaces(PackType type) {
            return delegate.getNamespaces(type);
        }

        @Override
        public <T> T getMetadataSection(MetadataSectionSerializer<T> deserializer) throws IOException {
            return delegate.getMetadataSection(deserializer);
        }

        @Override
        public PackLocationInfo location() {
            return delegate.location();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    private static Path locateCommonResourcesRoot() {
        String marker = "/data/terrain-diffusion-mc/worldgen/world_preset/terrain_diffusion.json";
        URL url = StandaloneBiomeBootstrap.class.getResource(marker);
        if (url != null && "file".equalsIgnoreCase(url.getProtocol())) {
            try {
                Path markerPath = Path.of(URI.create(url.toString()));
                // marker has 5 segments under resources root
                Path root = markerPath;
                for (int i = 0; i < 5; i++) {
                    root = root.getParent();
                }
                if (root != null && Files.isDirectory(root)) {
                    return root;
                }
            } catch (Exception ignored) {
            }
        }
        for (Path candidate : List.of(
                Path.of("common/src/main/resources"),
                Path.of("../common/src/main/resources"),
                Path.of("src/main/resources"))) {
            if (Files.exists(candidate.resolve("data/terrain-diffusion-mc/worldgen/world_preset/terrain_diffusion.json"))) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        return null;
    }
}
