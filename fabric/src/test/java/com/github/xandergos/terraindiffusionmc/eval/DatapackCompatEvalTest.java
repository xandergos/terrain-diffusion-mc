package com.github.xandergos.terraindiffusionmc.eval;

import com.github.xandergos.terraindiffusionmc.TerrainDiffusionLifecycle;
import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import com.github.xandergos.terraindiffusionmc.infinitetensor.InfiniteTensor;
import com.github.xandergos.terraindiffusionmc.infinitetensor.MemoryTileStore;
import com.github.xandergos.terraindiffusionmc.infinitetensor.TensorWindow;
import com.github.xandergos.terraindiffusionmc.pipeline.BiomeClassifier;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.CoarseSample;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionDensityFunction;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.serialization.Lifecycle;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.LayeredRegistryAccess;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.QuartPos;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.Bootstrap;
import net.minecraft.commands.Commands;
import net.minecraft.server.ReloadableServerResources;
import net.minecraft.server.RegistryLayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackResources;
import net.minecraft.server.packs.PackSelectionConfig;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.CloseableResourceManager;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import com.github.xandergos.terraindiffusionmc.world.HeightConverter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.presets.WorldPreset;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.ticks.BlackholeTickAccess;
import net.minecraft.world.ticks.LevelTickAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.stream.Stream;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Baseline evaluation & guardrail suite for Minecraft 1.21.1 datapack
 * compatibility
 * (Biomes, Placed/Configured Features, and Structures) on Terrain Diffusion.
 */
public class DatapackCompatEvalTest {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    /**
     * Primed by ChunkStatusTasks.generateFeatures before applyBiomeDecoration;
     * OCEAN_FLOOR-based placements read them.
     */
    private static final EnumSet<Heightmap.Types> FEATURE_HEIGHTMAPS = EnumSet.of(
            Heightmap.Types.MOTION_BLOCKING, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
            Heightmap.Types.OCEAN_FLOOR, Heightmap.Types.WORLD_SURFACE);
    private static final int FEATURE_CANDIDATE_RADIUS_CHUNKS = 96;
    private static final long FEATURE_PROBE_SEED = 20261217L;
    private static final int MAX_FEATURE_CHUNK_BUILDS = 80;
    private static final int MAX_CHUNKS_PER_FEATURE = 8;
    private static final int DRAWS_PER_CHUNK = 32;
    private static final long[] FEATURE_ROBUSTNESS_SEEDS = { 7L, 1234567L };
    private static final int POWER_CHUNKS = 6;
    private static final int POWER_DRAWS_PER_CHUNK = 32;
    private static final int POWER_SCAN_LIMIT = 60;
    private static final List<ResourceLocation> FEATURES_TO_TEST = List.of(
            ResourceLocation.withDefaultNamespace("trees_birch_and_oak"),
            ResourceLocation.withDefaultNamespace("trees_plains"),
            ResourceLocation.withDefaultNamespace("trees_taiga"),
            ResourceLocation.withDefaultNamespace("patch_grass_forest"),
            ResourceLocation.withDefaultNamespace("ore_iron_middle"),
            ResourceLocation.withDefaultNamespace("ore_diamond"),
            ResourceLocation.withDefaultNamespace("disk_sand"),
            ResourceLocation.withDefaultNamespace("freeze_top_layer"),
            ResourceLocation.fromNamespaceAndPath("testpack", "custom_oak_tree"),
            ResourceLocation.fromNamespaceAndPath("testpack", "custom_boulder"));
    private static boolean bootstrapped = false;

    @BeforeAll
    static void initMinecraft() {
        if (!bootstrapped) {
            SharedConstants.tryDetectVersion();
            Bootstrap.bootStrap();
            if (BuiltInRegistries.BIOME_SOURCE
                    .get(TerrainDiffusionLifecycle.TERRAIN_DIFFUSION_ID) == null) {
                Registry.register(
                        BuiltInRegistries.BIOME_SOURCE,
                        TerrainDiffusionLifecycle.TERRAIN_DIFFUSION_ID,
                        TerrainDiffusionBiomeSource.CODEC);
            }
            if (BuiltInRegistries.DENSITY_FUNCTION_TYPE
                    .get(TerrainDiffusionLifecycle.TERRAIN_DIFFUSION_ID) == null) {
                Registry.register(
                        BuiltInRegistries.DENSITY_FUNCTION_TYPE,
                        TerrainDiffusionLifecycle.TERRAIN_DIFFUSION_ID,
                        TerrainDiffusionDensityFunction.CODEC);
            }
            bootstrapped = true;
        }
    }

    @AfterEach
    void cleanupTestProvider() {
        LocalTerrainProvider.clearTestHeightmapSupplier();
    }

    @Test
    void heightConverterPhase2OceanDepthAndLandRounding() {
        // Ocean drops decisively away from sea level without the +10 flattening offset
        assertEquals(61, HeightConverter.convertToMinecraftHeight((short) -1, 2));
        assertEquals(60, HeightConverter.convertToMinecraftHeight((short) -4, 2));
        assertEquals(59, HeightConverter.convertToMinecraftHeight((short) -9, 2));
        assertEquals(-38, HeightConverter.convertToMinecraftHeight((short) -10_000, 2));
        assertTrue(HeightConverter.convertToMinecraftHeight((short) -10_000, 2) > -55,
                "Deepest ocean floor must remain above bedrock");

        // Land rounds to nearest block instead of truncating [0, 14] m completely flat at scale 2
        assertEquals(63, HeightConverter.convertToMinecraftHeight((short) 0, 2));
        assertEquals(63, HeightConverter.convertToMinecraftHeight((short) 7, 2));
        assertEquals(64, HeightConverter.convertToMinecraftHeight((short) 8, 2));
        assertEquals(64, HeightConverter.convertToMinecraftHeight((short) 14, 2));
    }

    @Test
    void phase1BiomeQualitativesGuardrails() throws Exception {
        int previousScale = WorldScaleManager.getCurrentScale();
        WorldScaleManager.setScaleForTesting(WorldScaleManager.DEFAULT_SCALE);
        LoadedPacks loaded = null;
        try {
            loaded = loadRegistriesWithPacks(List.of(locateCommonResourcesRoot()));
            WorldPreset preset = loaded.registries.registryOrThrow(Registries.WORLD_PRESET).get(
                    ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc",
                            "terrain_diffusion"));
            BiomeSource source = preset.overworld().orElseThrow().generator().getBiomeSource();
            Climate.Sampler sampler = Climate.empty();

            assertOpenOceanExcludesMushroomAndRiver(source, sampler);
            assertMushroomRequiresCapturedIsolation(source, sampler);
            assertNarrowChannelAllowsRiversAndBlocksCoastalBanks(source, sampler);
            assertInlandLowlandExcludesCoastalBiomes(source, sampler);
            assertFlatCoastExcludesStonyShore(source, sampler);
            assertSteepCoastAllowsStonyShore(source, sampler);
            assertTileEdgeCliffRetainsSteepSlope(source, sampler);
        } finally {
            if (loaded != null) {
                loaded.resourceManager.close();
            }
            WorldScaleManager.setScaleForTesting(previousScale);
            LocalTerrainProvider.clearTestCoarseSupplier();
            LocalTerrainProvider.clearTestHeightmapSupplier();
        }
    }

    private static void assertOpenOceanExcludesMushroomAndRiver(BiomeSource source, Climate.Sampler sampler) {
        for (short oceanElev : new short[] { -6000, -500, -50 }) {
            LocalTerrainProvider.setTestHeightmapSupplier(
                    (i1, j1, i2, j2) -> uniformTile(i2 - i1, j2 - j1, oceanElev, 12.0f, 900.0f));
            for (int x = -1024; x <= 1024; x += 32) {
                for (int z = -1024; z <= 1024; z += 32) {
                    Holder<Biome> b = source.getNoiseBiome(
                            QuartPos.fromBlock(x), QuartPos.fromBlock(64), QuartPos.fromBlock(z), sampler);
                    assertFalse(b.is(Biomes.MUSHROOM_FIELDS),
                            "Submerged ocean (" + oceanElev + "m) must never classify as mushroom_fields at " + x + "," + z);
                    assertFalse(b.is(Biomes.RIVER) || b.is(Biomes.FROZEN_RIVER),
                            "Open ocean (" + oceanElev + "m) must never classify as river at " + x + "," + z);
                }
            }
        }
    }

    private static void assertMushroomRequiresCapturedIsolation(BiomeSource source, Climate.Sampler sampler) {
        LocalTerrainProvider.setTestCoarseSupplier((ci, cj, allowCompute) -> new CoarseSample((short) 200, 14.0f, 900.0f));
        LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> uniformTile(
                i2 - i1, j2 - j1, (short) 50, 14.0f, 900.0f,
                Boolean.TRUE.equals(TerrainDiffusionBiomeSource.evaluateMacroOceanIsolation(j1, i1))));
        int inlandMushroom = countBiome(source, sampler, -2048, 2048, 32, h -> h.is(Biomes.MUSHROOM_FIELDS));
        assertEquals(0, inlandMushroom,
                "Land surrounded by continental coarse neighbors must not emit mushroom_fields");

        LocalTerrainProvider.setTestCoarseSupplier((ci, cj, allowCompute) -> new CoarseSample((short) -500, 14.0f, 900.0f));
        Holder<Biome> cachedInlandBiome = source.getNoiseBiome(
                QuartPos.fromBlock(2048), QuartPos.fromBlock(64), QuartPos.fromBlock(2048), sampler);
        assertFalse(cachedInlandBiome.is(Biomes.MUSHROOM_FIELDS),
                "Changing coarse cache residency must not change an already captured terrain tile");

        LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> uniformTile(
                i2 - i1, j2 - j1, (short) 50, 14.0f, 900.0f,
                Boolean.TRUE.equals(TerrainDiffusionBiomeSource.evaluateMacroOceanIsolation(j1, i1))));
        int islandMushroom = countBiome(source, sampler, -2048, 2048, 32, h -> h.is(Biomes.MUSHROOM_FIELDS));
        assertTrue(islandMushroom > 0,
                "Dry land surrounded by ocean coarse neighbors should be able to emit mushroom_fields");

        TerrainDiffusionBiomeSource terrainSource = (TerrainDiffusionBiomeSource) source;
        boolean verifiedBiomeCellGuard = false;
        for (int x = -2048; x <= 2048 && !verifiedBiomeCellGuard; x += 16) {
            var dryCell = terrainSource.sampleSurfaceBiomeAndClimate(
                    x, 0, (short) 50, BiomeClassifier.PLAINS, 0.0f, 14.0f, 900.0f, true,
                    new TerrainDiffusionBiomeSource.NeighborhoodContext(false, false, true, true));
            if (dryCell.biome().is(Biomes.MUSHROOM_FIELDS)) {
                var wetCell = terrainSource.sampleSurfaceBiomeAndClimate(
                        x, 0, (short) 50, BiomeClassifier.PLAINS, 0.0f, 14.0f, 900.0f, true,
                        new TerrainDiffusionBiomeSource.NeighborhoodContext(false, false, true, false));
                assertFalse(wetCell.biome().is(Biomes.MUSHROOM_FIELDS),
                        "A 4x4 biome cell containing submerged terrain must not be mushroom_fields");
                verifiedBiomeCellGuard = true;
            }
        }
        assertTrue(verifiedBiomeCellGuard, "Expected at least one mushroom-eligible sampled cell");
        LocalTerrainProvider.clearTestCoarseSupplier();
    }

    private static void assertNarrowChannelAllowsRiversAndBlocksCoastalBanks(
            BiomeSource source, Climate.Sampler sampler) {
        LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> syntheticTileByX(
                i2 - i1, j2 - j1, j1, LocalTerrainProvider.BIOME_ELEV_PAD,
                x -> Math.floorMod(x, 64) < 16 ? -20 : 10));
        int channelRivers = 0;
        for (int z = -2048; z <= 2048; z += 16) {
            for (int x = 8; x <= 2048; x += 64) {
                Holder<Biome> b = source.getNoiseBiome(
                        QuartPos.fromBlock(x), QuartPos.fromBlock(60), QuartPos.fromBlock(z), sampler);
                if (b.is(Biomes.RIVER) || b.is(Biomes.FROZEN_RIVER)) {
                    channelRivers++;
                }
            }
        }
        assertTrue(channelRivers > 0,
                "Narrow submerged channel flanked by dry land should still produce river columns");
        for (int z = -1024; z <= 1024; z += 16) {
            for (int x = 80; x <= 2048; x += 64) {
                Holder<Biome> b = source.getNoiseBiome(
                        QuartPos.fromBlock(x), QuartPos.fromBlock(64), QuartPos.fromBlock(z), sampler);
                assertFalse(b.is(Biomes.BEACH) || b.is(Biomes.SNOWY_BEACH) || b.is(Biomes.STONY_SHORE),
                        "Banks beside enclosed inland channels must not receive coastal biomes at " + x + "," + z);
            }
        }
    }

    private static void assertInlandLowlandExcludesCoastalBiomes(BiomeSource source, Climate.Sampler sampler) {
        LocalTerrainProvider.setTestHeightmapSupplier(
                (i1, j1, i2, j2) -> uniformTile(i2 - i1, j2 - j1, (short) 10, 14.0f, 900.0f));
        for (int x = -1024; x <= 1024; x += 32) {
            for (int z = -1024; z <= 1024; z += 32) {
                Holder<Biome> b = source.getNoiseBiome(
                        QuartPos.fromBlock(x), QuartPos.fromBlock(64), QuartPos.fromBlock(z), sampler);
                assertFalse(b.is(Biomes.BEACH) || b.is(Biomes.SNOWY_BEACH) || b.is(Biomes.STONY_SHORE),
                        "Inland 10m terrain without nearby ocean must not emit coastal biome " + b + " at " + x + "," + z);
            }
        }
    }

    private static void assertFlatCoastExcludesStonyShore(BiomeSource source, Climate.Sampler sampler) {
        LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> syntheticTileByX(
                i2 - i1, j2 - j1, j1, 0, x -> x < 128 ? -10 : 10));
        int beachSeen = 0;
        for (int z = -1024; z <= 1024; z += 16) {
            Holder<Biome> b = source.getNoiseBiome(
                    QuartPos.fromBlock(132), QuartPos.fromBlock(64), QuartPos.fromBlock(z), sampler);
            assertFalse(b.is(Biomes.STONY_SHORE),
                    "Flat coastal terrain (slope=0) must not emit stony_shore at x=132, z=" + z);
            if (b.is(Biomes.BEACH) || b.is(Biomes.SNOWY_BEACH)) {
                beachSeen++;
            }
        }
        assertTrue(beachSeen > 0, "Flat coastline within COAST_RADIUS_BLOCKS should still emit beach");
    }

    private static void assertSteepCoastAllowsStonyShore(BiomeSource source, Climate.Sampler sampler) {
        LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> syntheticTileByX(
                i2 - i1, j2 - j1, j1, 0, x -> x < 128 ? -10 : (x == 128 ? 10 : 60)));
        int stonyShoreSeen = 0;
        for (int z = -1024; z <= 1024; z += 16) {
            Holder<Biome> b = source.getNoiseBiome(
                    QuartPos.fromBlock(128), QuartPos.fromBlock(64), QuartPos.fromBlock(z), sampler);
            if (b.is(Biomes.STONY_SHORE)) {
                stonyShoreSeen++;
            }
        }
        assertTrue(stonyShoreSeen > 0, "Steep coastal cliff next to water should still emit stony_shore");
    }

    private static void assertTileEdgeCliffRetainsSteepSlope(BiomeSource source, Climate.Sampler sampler) {
        LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> syntheticTileByX(
                i2 - i1, j2 - j1, j1, LocalTerrainProvider.BIOME_ELEV_PAD, x -> x < 0 ? -100 : 20));
        Holder<Biome> edgeCliff = source.getNoiseBiome(
                QuartPos.fromBlock(0), QuartPos.fromBlock(64), QuartPos.fromBlock(0), sampler);
        assertTrue(edgeCliff.is(Biomes.STONY_SHORE),
                "A cliff across the tile boundary must retain its steep slope at the edge");
    }

    private static int countBiome(
            BiomeSource source, Climate.Sampler sampler, int minCoord, int maxCoord, int step,
            java.util.function.Predicate<Holder<Biome>> matcher) {
        int count = 0;
        for (int x = minCoord; x <= maxCoord; x += step) {
            for (int z = minCoord; z <= maxCoord; z += step) {
                Holder<Biome> b = source.getNoiseBiome(
                        QuartPos.fromBlock(x), QuartPos.fromBlock(64), QuartPos.fromBlock(z), sampler);
                if (matcher.test(b)) {
                    count++;
                }
            }
        }
        return count;
    }

    private static HeightmapData syntheticTileByX(
            int h, int w, int j1, int pad, java.util.function.IntUnaryOperator elevByX) {
        short[][] hm = new short[h][w];
        short[][] bm = new short[h][w];
        float[] clim = new float[5 * h * w];
        int plane = h * w;
        for (int r = 0; r < h; r++) {
            for (int c = 0; c < w; c++) {
                short elev = (short) elevByX.applyAsInt(j1 + c);
                hm[r][c] = elev;
                bm[r][c] = elev < 0 ? (short) 44 : (short) 1;
                int idx = r * w + c;
                clim[idx] = 14.0f;
                clim[plane + idx] = 450.0f;
                clim[2 * plane + idx] = 900.0f;
                clim[3 * plane + idx] = 45.0f;
                clim[4 * plane + idx] = -0.006f;
            }
        }
        if (pad <= 0) {
            return new HeightmapData(hm, bm, w, h, clim);
        }
        int paddedW = w + 2 * pad;
        short[] padded = new short[(h + 2 * pad) * paddedW];
        for (int r = 0; r < h + 2 * pad; r++) {
            for (int c = 0; c < paddedW; c++) {
                padded[r * paddedW + c] = (short) elevByX.applyAsInt(j1 + c - pad);
            }
        }
        return new HeightmapData(hm, bm, w, h, clim, padded, pad);
    }

    private static HeightmapData uniformTile(int h, int w, short elev, float tempC, float precip) {
        return uniformTile(h, w, elev, tempC, precip, true);
    }

    private static HeightmapData uniformTile(
            int h, int w, short elev, float tempC, float precip, boolean macroOceanIsolated) {
        short[][] hm = new short[h][w];
        short[][] bm = new short[h][w];
        float[] clim = new float[5 * h * w];
        boolean[] macroIsolation = new boolean[h * w];
        Arrays.fill(macroIsolation, macroOceanIsolated);
        int plane = h * w;
        short bid = elev < 0 ? (short) 44 : (short) 1;
        for (int r = 0; r < h; r++) {
            for (int c = 0; c < w; c++) {
                hm[r][c] = elev;
                bm[r][c] = bid;
                int idx = r * w + c;
                clim[idx] = tempC;
                clim[plane + idx] = 450.0f;
                clim[2 * plane + idx] = precip;
                clim[3 * plane + idx] = 45.0f;
                clim[4 * plane + idx] = -0.006f;
            }
        }
        return new HeightmapData(hm, bm, w, h, clim, null, 0, macroIsolation);
    }

    private static String vanillaSampleMissing(Set<ResourceLocation> found) {
        return List.of("beach", "snowy_beach", "stony_shore", "river", "frozen_river",
                "mushroom_fields", "swamp", "mangrove_swamp", "sunflower_plains", "savanna_plateau",
                "windswept_savanna", "windswept_hills", "windswept_gravelly_hills", "wooded_badlands",
                "eroded_badlands", "badlands", "cherry_grove", "meadow", "grove", "ice_spikes")
                .stream()
                .filter(name -> !found.contains(ResourceLocation.withDefaultNamespace(name)))
                .toList().toString();
    }

    @Test
    void scale6DensityClampAppliesToComputeAndFillArray() {
        LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> {
            int height = i2 - i1;
            int width = j2 - j1;
            short[][] heights = new short[height][width];
            short[][] biomeIds = new short[height][width];
            for (short[] row : heights) {
                Arrays.fill(row, (short) 10_000);
            }
            return new HeightmapData(heights, biomeIds, width, height);
        });
        WorldScaleManager.setScaleForTesting(6);
        try {
            TerrainDiffusionDensityFunction density = new TerrainDiffusionDensityFunction();
            assertEquals(1.0, density.compute(new FixedDensityContext(0, 2031, 0)), 0.0,
                    "The last legal scale-6 block should have positive density");
            assertEquals(0.0, density.compute(new FixedDensityContext(0, 2032, 0)), 0.0,
                    "Density should be zero at the exclusive scale-6 top");

            double[] values = new double[2];
            DensityFunction.ContextProvider contexts = new DensityFunction.ContextProvider() {
                @Override
                public DensityFunction.FunctionContext forIndex(int index) {
                    return new FixedDensityContext(0, index == 0 ? 2031 : 2032, 0);
                }

                @Override
                public void fillAllDirectly(double[] out, DensityFunction function) {
                    for (int i = 0; i < out.length; i++) {
                        out[i] = function.compute(forIndex(i));
                    }
                }
            };
            density.fillArray(values, contexts);
            assertArrayEquals(new double[] { 1.0, 0.0 }, values,
                    "fillArray must apply the same scale-6 cap as compute");
        } finally {
            WorldScaleManager.setScaleForTesting(WorldScaleManager.DEFAULT_SCALE);
            LocalTerrainProvider.clearTestHeightmapSupplier();
        }
    }

    @Test
    void biomeLocateStopsAtDistinctTileBudget() throws Exception {
        int previousScale = WorldScaleManager.getCurrentScale();
        int tileSize = TerrainDiffusionConfig.tileSize();
        int tileBudget = Integer.getInteger("terraindiffusion.locateMaxTiles", 256);
        Set<String> suppliedTileOrigins = new HashSet<>();
        short[][] heights = new short[tileSize][tileSize];
        short[][] biomeIds = new short[tileSize][tileSize];
        for (short[] row : heights)
            Arrays.fill(row, (short) 100);
        for (short[] row : biomeIds)
            Arrays.fill(row, (short) 1);
        HeightmapData flatTile = new HeightmapData(heights, biomeIds, tileSize, tileSize);

        LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> {
            suppliedTileOrigins.add(i1 + ":" + j1);
            return flatTile;
        });
        WorldScaleManager.setScaleForTesting(WorldScaleManager.DEFAULT_SCALE);
        LoadedPacks loaded = null;
        try {
            loaded = loadRegistriesWithPacks(List.of(locateCommonResourcesRoot()));
            WorldPreset preset = loaded.registries.registryOrThrow(Registries.WORLD_PRESET).get(
                    ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc",
                            "terrain_diffusion"));
            BiomeSource source = preset.overworld().orElseThrow().generator().getBiomeSource();
            int searchRadius = tileSize * ((int) Math.ceil(Math.sqrt(tileBudget)) + 2);

            var found = source.findBiomeHorizontal(
                    0, 100, 0, searchRadius, tileSize, h -> false,
                    RandomSource.create(123L), true, Climate.empty());

            assertNull(found,
                    "An impossible biome predicate must exhaust the bounded search without a hit");
            assertEquals(tileBudget, suppliedTileOrigins.size(),
                    "Biome location must not request more distinct terrain tiles than its configured budget");
        } finally {
            if (loaded != null)
                loaded.resourceManager.close();
            WorldScaleManager.setScaleForTesting(previousScale);
            LocalTerrainProvider.clearTestHeightmapSupplier();
        }
    }

    @Test
    void strongholdRingAndCoarseLocateDoNotTriggerUncachedHighResTiles() throws Exception {
        int previousScale = WorldScaleManager.getCurrentScale();
        int tileSize = TerrainDiffusionConfig.tileSize();
        short[][] heights = new short[tileSize][tileSize];
        short[][] biomeIds = new short[tileSize][tileSize];
        for (short[] row : heights)
            Arrays.fill(row, (short) 100);
        for (short[] row : biomeIds)
            Arrays.fill(row, (short) 1);
        HeightmapData cachedSpawnTile = new HeightmapData(heights, biomeIds, tileSize, tileSize);
        HeightmapData desertTile = uniformTile(tileSize, tileSize, (short) 120, 28.0f, 120.0f, false);

        java.util.concurrent.atomic.AtomicInteger highResFetches = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger uncachedCoarseComputes = new java.util.concurrent.atomic.AtomicInteger();

        LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2, j2) -> {
            highResFetches.incrementAndGet();
            return j1 >= 9 * LocalTerrainProvider.blocksPerCoarsePixel()
                    ? desertTile
                    : cachedSpawnTile;
        });
        LocalTerrainProvider.setTestCoarseSupplier((ci, cj, allowCompute) -> {
            boolean inPrewarmedCenter = ci >= -8 && ci < 8 && cj >= -8 && cj < 8;
            if (!inPrewarmedCenter) {
                if (!allowCompute) {
                    return null;
                }
                uncachedCoarseComputes.incrementAndGet();
            }
            // Place hot arid desert outside the pre-warmed center so findClosestBiome3d
            // must cross coarse tiles
            if (cj >= 9) {
                return new CoarseSample((short) 120, 28.0f, 120.0f);
            }
            return new CoarseSample((short) 120, 12.0f, 900.0f);
        });
        WorldScaleManager.setScaleForTesting(WorldScaleManager.DEFAULT_SCALE);
        LoadedPacks loaded = null;
        try {
            loaded = loadRegistriesWithPacks(List.of(locateCommonResourcesRoot()));
            WorldPreset preset = loaded.registries.registryOrThrow(Registries.WORLD_PRESET).get(
                    ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc",
                            "terrain_diffusion"));
            LevelStem stem = preset.overworld().orElseThrow();
            NoiseBasedChunkGenerator generator = (NoiseBasedChunkGenerator) stem.generator();
            BiomeSource source = generator.getBiomeSource();

            // Prime only the spawn tile (0, 0) into LocalTerrainProvider.CACHE
            source.getNoiseBiome(0, 16, 0, Climate.empty());
            assertEquals(1, highResFetches.get());
            highResFetches.set(0);

            // 1. Stronghold ring placement across [-24000, +24000] must trigger 0 high-res
            // tiles and 0 uncached coarse tiles
            NoiseGeneratorSettings tdNoise = loaded.registries.registryOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(
                            ResourceKey.create(Registries.NOISE_SETTINGS,
                                    ResourceLocation.fromNamespaceAndPath(
                                            "terrain-diffusion-mc",
                                            "terrain_diffusion")));
            RandomState randomState = RandomState.create(tdNoise,
                    loaded.registries.lookupOrThrow(Registries.NOISE), 12345L);
            ChunkGeneratorStructureState structureState = ChunkGeneratorStructureState.createForNormal(
                    randomState, 12345L, source,
                    loaded.registries.lookupOrThrow(Registries.STRUCTURE_SET));
            structureState.ensureStructuresGenerated();

            Holder<StructureSet> strongholdSet = loaded.registries.registryOrThrow(Registries.STRUCTURE_SET)
                    .getHolderOrThrow(
                            ResourceKey.create(Registries.STRUCTURE_SET, ResourceLocation
                                    .withDefaultNamespace("strongholds")));
            ConcentricRingsStructurePlacement rings = (ConcentricRingsStructurePlacement) strongholdSet
                    .value().placement();
            List<ChunkPos> ringPositions = structureState.getRingPositionsFor(rings);

            assertNotNull(ringPositions);
            assertEquals(128, ringPositions.size(),
                    "All 128 stronghold ring positions must resolve without stalling");
            assertEquals(0, highResFetches.get(),
                    "Stronghold ring placement must never trigger uncached 256x256 diffusion tile inference");
            assertEquals(0, uncachedCoarseComputes.get(),
                    "Stronghold ring placement must not trigger uncached coarse ONNX inference");

            // 2. Cached spawn tile is still queried cleanly with 0 fetches
            var foundPlains = source.findBiomeHorizontal(
                    0, 80, 0, 112, 1, h -> h.is(Biomes.PLAINS), RandomSource.create(42L), false,
                    Climate.empty());
            assertNotNull(foundPlains, "Already-cached spawn tile should satisfy horizontal locate");
            assertEquals(0, highResFetches.get());

            // 3. /locate biome uses a nonblocking coarse fallback when tiles aren't cached.
            var foundDesert = source.findClosestBiome3d(
                    new BlockPos(0, 80, 0), 8192, 512, 64, h -> h.is(Biomes.DESERT),
                    Climate.empty(), null);
            assertNotNull(foundDesert,
                    "Coarse locate should find desert without detailed terrain inference");
            assertEquals(0, highResFetches.get(),
                    "Interactive /locate must not trigger uncached high-resolution terrain inference");
            assertTrue(uncachedCoarseComputes.get() > 0,
                    "Interactive 3D biome locate should sample coarse tiles when searching beyond pre-warmed area");

            // 4. Verify InfiniteTensor.isRangeCached mirrors MemoryTileStore coarse window
            // bounds accurately
            MemoryTileStore tileStore = new MemoryTileStore();
            TensorWindow coarseWindow = new TensorWindow(new int[] { 7, 64, 64 }, new int[] { 7, 48, 48 });
            InfiniteTensor mockCoarse = tileStore.getOrCreate(
                    "base_coarse_map", new Integer[] { 7, null, null },
                    (wi, args) -> new FloatTensor(new int[] { 7, 64, 64 }),
                    coarseWindow, new InfiniteTensor[0], new TensorWindow[0], 100L * 1024L * 1024L);
            mockCoarse.getSlice(new int[] { 0, -8, -8 }, new int[] { 7, 8, 8 });
            assertTrue(mockCoarse.isRangeCached(new int[] { 0, -32, -32 }, new int[] { 7, 48, 48 }),
                    "[-32, 48) interior must be fully cached by windows [-1..0, -1..0]");
            assertFalse(mockCoarse.isRangeCached(new int[] { 0, -48, -48 }, new int[] { 7, -47, -47 }),
                    "-48 overlaps window -2 which has not been computed");
            tileStore.clearAllCaches();
            assertFalse(mockCoarse.isRangeCached(new int[] { 0, -32, -32 }, new int[] { 7, 48, 48 }),
                    "Clearing MemoryTileStore must clear thread-safe cached-range visibility");
        } finally {
            if (loaded != null)
                loaded.resourceManager.close();
            WorldScaleManager.setScaleForTesting(previousScale);
            LocalTerrainProvider.clearTestCoarseSupplier();
            LocalTerrainProvider.clearTestHeightmapSupplier();
        }
    }

    @Test
    void evaluateDatapackCompatibility() throws Exception {
        LocalTerrainProvider.setTestHeightmapSupplier(DatapackCompatEvalTest::syntheticTerrainTile);

        Path modResourcesRoot = locateCommonResourcesRoot();
        Path syntheticDatapackRoot = createSyntheticTestDatapack();
        Path tempLevelRoot = null;
        LoadedPacks loaded = loadRegistriesWithPacks(List.of(modResourcesRoot, syntheticDatapackRoot));
        LevelStorageSource.LevelStorageAccess levelAccess = null;
        try {
            RegistryAccess.Frozen registries = loaded.registries;

            // Guardrail 1: mod world preset & noise settings must load cleanly
            Registry<WorldPreset> worldPresets = registries.registryOrThrow(Registries.WORLD_PRESET);
            WorldPreset tdPreset = worldPresets.get(
                    ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc",
                            "terrain_diffusion"));
            assertNotNull(tdPreset, "terrain-diffusion-mc:terrain_diffusion world preset must load");

            Registry<NoiseGeneratorSettings> noiseSettingsReg = registries
                    .registryOrThrow(Registries.NOISE_SETTINGS);
            Holder<NoiseGeneratorSettings> tdNoiseSettings = noiseSettingsReg.getHolderOrThrow(
                    ResourceKey.create(Registries.NOISE_SETTINGS,
                            ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc",
                                    "terrain_diffusion")));

            Registry<Biome> biomeRegistry = registries.registryOrThrow(Registries.BIOME);
            Registry<MultiNoiseBiomeSourceParameterList> paramListReg = registries
                    .registryOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST);
            MultiNoiseBiomeSourceParameterList overworldParams = paramListReg
                    .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD);

            Set<ResourceLocation> vanillaOverworldBiomes = new HashSet<>();
            for (var entry : overworldParams.parameters().values()) {
                entry.getSecond().unwrapKey().ifPresent(k -> {
                    if ("minecraft".equals(k.location().getNamespace())) {
                        vanillaOverworldBiomes.add(k.location());
                    }
                });
            }
            assertTrue(vanillaOverworldBiomes.size() >= 45,
                    "Expected >=45 vanilla overworld biomes, got " + vanillaOverworldBiomes.size());

            LevelStem overworldStem = tdPreset.overworld().orElseThrow();
            BiomeSource biomeSource = overworldStem.generator().getBiomeSource();
            assertInstanceOf(TerrainDiffusionBiomeSource.class, biomeSource,
                    "Overworld generator must use TerrainDiffusionBiomeSource");

            // --- METRIC 1: Biome Compatibility ---
            Set<ResourceLocation> possibleBiomeIds = new HashSet<>();
            for (Holder<Biome> h : biomeSource.possibleBiomes()) {
                h.unwrapKey().ifPresent(k -> possibleBiomeIds.add(k.location()));
            }

            Climate.Sampler climateSampler = Climate.empty();
            Set<ResourceLocation> generatedBiomeIds = new HashSet<>();
            int[] testYs = { -32, 16, 64, 140, 260 };
            for (int gx = -2048; gx < 2048; gx += 64) {
                for (int gz = -2048; gz < 2048; gz += 64) {
                    for (int y : testYs) {
                        Holder<Biome> b = biomeSource.getNoiseBiome(
                                QuartPos.fromBlock(gx), QuartPos.fromBlock(y),
                                QuartPos.fromBlock(gz), climateSampler);
                        if (b != null) {
                            b.unwrapKey().ifPresent(
                                    k -> generatedBiomeIds.add(k.location()));
                        }
                    }
                }
            }

            long vanillaInPossible = vanillaOverworldBiomes.stream().filter(possibleBiomeIds::contains)
                    .count();
            long vanillaGenerated = vanillaOverworldBiomes.stream().filter(generatedBiomeIds::contains)
                    .count();
            List<ResourceLocation> missingVanilla = vanillaOverworldBiomes.stream()
                    .filter(id -> !generatedBiomeIds.contains(id))
                    .sorted()
                    .toList();
            System.out.println("BIOMES_NOT_GENERATED " + missingVanilla);
            System.out.println("BIOMES_NOT_POSSIBLE " + vanillaOverworldBiomes.stream()
                    .filter(b -> !possibleBiomeIds.contains(b)).sorted().toList());
            System.out.println("MISSING_VANILLA_BIOMES=" + missingVanilla);
            double biomeVanillaPossibleCov = (double) vanillaInPossible / vanillaOverworldBiomes.size();
            double biomeVanillaGenCov = (double) vanillaGenerated / vanillaOverworldBiomes.size();

            List<ResourceLocation> customBiomes = List.of(
                    ResourceLocation.fromNamespaceAndPath("testpack", "alpine_tundra"),
                    ResourceLocation.fromNamespaceAndPath("testpack", "redwood_forest"),
                    ResourceLocation.fromNamespaceAndPath("testpack", "tropical_atoll"));
            long customInPossible = customBiomes.stream().filter(possibleBiomeIds::contains).count();
            long customGenerated = customBiomes.stream().filter(generatedBiomeIds::contains).count();
            double biomeCustomScore = 0.5 * ((double) customInPossible / customBiomes.size())
                    + 0.5 * ((double) customGenerated / customBiomes.size());

            // Check vanilla biome overrides:
            // 1) testpack overrides minecraft:plains temperature=0.95 & sky_color=1234567
            // 2) vanilla minecraft:grove should NOT be shadowed by a mod override breaking
            // vanilla grove properties
            Biome overriddenPlains = biomeRegistry.get(Biomes.PLAINS);
            boolean overridePlainsApplied = overriddenPlains != null
                    && Math.abs(overriddenPlains.getBaseTemperature() - 0.95f) < 1e-3f;
            Biome groveBiome = biomeRegistry.get(Biomes.GROVE);
            boolean grovePreserved = groveBiome != null && groveBiome.hasPrecipitation()
                    && groveBiome.getBaseTemperature() < 0.5f;
            double biomeOverrideScore = ((overridePlainsApplied ? 1.0 : 0.0) + (grovePreserved ? 1.0 : 0.0))
                    / 2.0;

            Holder<Biome> customHolder = biomeRegistry.getHolderOrThrow(
                    ResourceKey.create(Registries.BIOME, customBiomes.get(0)));
            var foundPlains = biomeSource.findBiomeHorizontal(
                    0, 64, 0, 2048, 32, h -> h.is(Biomes.PLAINS), RandomSource.create(42L), true,
                    climateSampler);
            var foundDesert = biomeSource.findBiomeHorizontal(
                    0, 64, 0, 2048, 32, h -> h.is(Biomes.DESERT), RandomSource.create(42L), true,
                    climateSampler);
            var foundCustom = biomeSource.findBiomeHorizontal(
                    0, 64, 0, 2048, 32, h -> h.equals(customHolder), RandomSource.create(42L), true,
                    climateSampler);
            var found3d = biomeSource.findClosestBiome3d(
                    new BlockPos(0, 64, 0), 1024, 32, 32, h -> h.is(Biomes.DESERT), climateSampler,
                    null);
            double biomeLocateScore = ((foundPlains != null ? 1.0 : 0.0)
                    + (foundDesert != null ? 1.0 : 0.0)
                    + (foundCustom != null ? 1.0 : 0.0)
                    + (found3d != null ? 1.0 : 0.0)) / 4.0;

            // --- Guardrail 2: DensityFunction & Chunk Noise ---
            NoiseBasedChunkGenerator generator = (NoiseBasedChunkGenerator) overworldStem.generator();
            RandomState randomState = RandomState.create(
                    tdNoiseSettings.value(), registries.lookupOrThrow(Registries.NOISE), 12345L);
            LevelHeightAccessor heightAccessor = LevelHeightAccessor.create(
                    overworldStem.type().value().minY(), overworldStem.type().value().height());

            int baseHeight = generator.getBaseHeight(100, 100, Heightmap.Types.WORLD_SURFACE_WG,
                    heightAccessor, randomState);
            assertTrue(baseHeight > 63 && baseHeight < 450,
                    "Expected positive terrain baseHeight at (100, 100), got " + baseHeight);

            NoiseColumn col = generator.getBaseColumn(100, 100, heightAccessor, randomState);
            assertNotNull(col);
            assertFalse(col.getBlock(overworldStem.type().value().minY() + 1).isAir(),
                    "Expected solid block near bottom of column");

            // --- Guardrail 3: world scales 1..6 (dimension types + getBaseHeight vs
            // HeightConverter) ---
            int scalesOk = 0;
            Registry<DimensionType> dimTypeReg = registries.registryOrThrow(Registries.DIMENSION_TYPE);
            int[][] scaleProbes = { { 100, 100 }, { -300, 450 }, { 1200, -50 }, { -1500, -1500 } };
            try {
                for (int scale = 1; scale <= 6; scale++) {
                    WorldScaleManager.setScaleForTesting(scale);
                    DimensionType dt = dimTypeReg.get(ResourceLocation.fromNamespaceAndPath(
                            "terrain-diffusion-mc", "terrain_diffusion_scale_" + scale));
                    if (dt == null) {
                        System.out.println("SCALE_CHECK scale=" + scale
                                + " dimension_type missing");
                        continue;
                    }
                    LevelHeightAccessor acc = LevelHeightAccessor.create(dt.minY(), dt.height());
                    boolean ok = true;
                    for (int[] pr : scaleProbes) {
                        int bh = generator.getBaseHeight(pr[0], pr[1],
                                Heightmap.Types.WORLD_SURFACE_WG, acc, randomState);
                        int expected = HeightConverter.convertToMinecraftHeight(
                                syntheticTerrainTile(pr[1], pr[0], pr[1] + 1,
                                        pr[0] + 1).heightmap[0][0],
                                scale) + 1;
                        expected = Math.max(expected, generator.getSeaLevel());
                        boolean inRange = bh > dt.minY() && bh <= dt.minY() + dt.height();
                        if (!inRange || Math.abs(bh - expected) > 1) {
                            System.out.println("SCALE_CHECK scale=" + scale + " at " + pr[0]
                                    + "," + pr[1]
                                    + " baseHeight=" + bh + " expected=" + expected
                                    + " range=" + dt.minY() + ".."
                                    + (dt.minY() + dt.height()));
                            ok = false;
                        }
                    }
                    if (ok)
                        scalesOk++;
                }
            } finally {
                WorldScaleManager.setScaleForTesting(WorldScaleManager.DEFAULT_SCALE);
            }
            System.out.println("SCALE_CHECK scales_ok=" + scalesOk + "/6");

            // Vanilla 1.21.1 DimensionType hard cap: min_y + height <= 2032 (max build Y
            // 2031).
            final int vanillaDimensionTopCap = 2032;
            int scale6HeadroomBlocks = 0;
            for (int scale = 1; scale <= 6; scale++) {
                DimensionType dt = dimTypeReg.get(ResourceLocation.fromNamespaceAndPath(
                        "terrain-diffusion-mc", "terrain_diffusion_scale_" + scale));
                assertNotNull(dt, "dimension type scale " + scale + " must be registered");
                int top = dt.minY() + dt.height();
                assertTrue(top <= vanillaDimensionTopCap,
                        "scale " + scale + " dimension top " + top + " exceeds vanilla cap "
                                + vanillaDimensionTopCap);
                int maxGeneratedY = HeightConverter.getMaxGeneratedYForScale(scale);
                int headroom = top - 1 - maxGeneratedY;
                System.out.println("SCALE_HEADROOM scale=" + scale + " max_generated_y=" + maxGeneratedY
                        + " dimension_top_exclusive=" + top + " headroom_blocks=" + headroom);
                if (scale <= 5) {
                    assertTrue(headroom >= 0, "scale " + scale
                            + " dimension type clips generated terrain by " + (-headroom));
                } else {
                    scale6HeadroomBlocks = headroom; // documented blocker: negative, cannot be
                                                     // fixed within the vanilla cap
                }
            }

            DimensionType scale6Type = dimTypeReg.get(ResourceLocation.fromNamespaceAndPath(
                    "terrain-diffusion-mc", "terrain_diffusion_scale_6"));
            assertNotNull(scale6Type, "Scale 6 dimension type must be registered");
            int scale6TopExclusive = scale6Type.minY() + scale6Type.height();
            short maxPipelineMeters = 10_000;
            int rawScale6MaxY = HeightConverter.getMaxGeneratedYForScale(6);
            int effectiveScale6SurfaceY = Math.min(
                    HeightConverter.convertToMinecraftHeight(maxPipelineMeters, 6),
                    TerrainDiffusionDensityFunction.MAX_Y_1_21_1);
            assertTrue(rawScale6MaxY > scale6TopExclusive - 1,
                    "Test must exercise the scale-6 legal height cap");
            assertEquals(scale6TopExclusive, effectiveScale6SurfaceY,
                    "Scale 6 must clamp only its effective surface threshold to the legal exclusive top");
            assertTrue(TerrainDiffusionDensityFunction.densityForScale(
                    maxPipelineMeters, scale6TopExclusive - 1, 6) > 0.0,
                    "The last legal block should remain solid at the maximum pipeline height");
            assertEquals(0.0, TerrainDiffusionDensityFunction.densityForScale(
                    maxPipelineMeters, scale6TopExclusive, 6),
                    "Density must not extend above the legal scale-6 top");
            for (int scale = 1; scale < 6; scale++) {
                assertEquals(HeightConverter.getMaxGeneratedYForScale(scale),
                        Math.min(
                                HeightConverter.convertToMinecraftHeight(maxPipelineMeters, scale),
                                TerrainDiffusionDensityFunction.MAX_Y_1_21_1),
                        "Scale " + scale + " conversion must remain unclamped");
            }
            System.out.println("SCALE6_CLAMP raw_max_y=" + rawScale6MaxY
                    + " effective_surface_top=" + effectiveScale6SurfaceY
                    + " dimension_top_exclusive=" + scale6TopExclusive);

            // --- METRIC 2: Surface Rules & Placed/Configured Feature Compatibility ---
            // Real ChunkGenerator.applyBiomeDecoration + PlacedFeature.placeWithBiomeCheck
            // on surface chunks.
            // A feature passes if some chunk whose surface biome lists it places it on one
            // of DRAWS_PER_CHUNK draws.
            List<SurfaceCandidate> candidates = findSurfaceCandidates(
                    generator, biomeSource, randomState, heightAccessor, climateSampler,
                    FEATURE_PROBE_SEED);
            FeatureRun primary = runFeatureReachability(generator, biomeSource, randomState, heightAccessor,
                    registries, overworldStem, FEATURE_PROBE_SEED, 12345L, true, candidates);
            Map<ResourceLocation, Boolean> featureResults = primary.placed();
            int chunkBuilds = primary.chunkBuilds();
            int surfaceChecks = primary.surfaceChecks();
            int surfacePassed = primary.surfacePassed();
            // Independent surface-rule audit across up to 36 distinct biomes so
            // surface_checks >= 130
            // regardless of how few chunks the feature reachability loop needed to build.
            Set<ResourceLocation> auditedSurfaceBiomes = new HashSet<>();
            for (SurfaceCandidate candidate : candidates) {
                if (auditedSurfaceBiomes.size() >= 36)
                    break;
                ResourceLocation bId = candidate.biome().unwrapKey().map(ResourceKey::location)
                        .orElse(null);
                if (bId == null || !auditedSurfaceBiomes.add(bId))
                    continue;
                ChunkPos cp = candidate.pos();
                ProtoChunk surfChunk = buildSurfaceProtoChunk(
                        generator, randomState, registries, heightAccessor,
                        overworldStem.type().value(), biomeSource, cp)
                        .chunk();
                int[] res = auditChunkSurfaces(generator, randomState, cp, surfChunk, heightAccessor,
                        false);
                surfaceChecks += res[0];
                surfacePassed += res[1];
            }

            int featuresPlacedSuccess = (int) featureResults.values().stream().filter(Boolean::booleanValue)
                    .count();
            double featurePlacementScore = (double) featuresPlacedSuccess / FEATURES_TO_TEST.size();
            int decoratedDenominator = chunkBuilds - primary.decorationHarnessLimits();
            double chunkDecorationScore = decoratedDenominator <= 0 ? 0.0
                    : (double) primary.chunksDecoratedCleanly() / decoratedDenominator;
            double featureScore = 0.7 * featurePlacementScore + 0.3 * chunkDecorationScore;

            List<FeatureRun> robustness = new ArrayList<>();
            for (long seed : FEATURE_ROBUSTNESS_SEEDS) {
                List<SurfaceCandidate> seedCandidates = findSurfaceCandidates(
                        generator, biomeSource, randomState, heightAccessor, climateSampler,
                        seed);
                robustness.add(runFeatureReachability(generator, biomeSource, randomState,
                        heightAccessor,
                        registries, overworldStem, seed, 12345L + seed, false, seedCandidates));
            }
            Map<ResourceLocation, long[]> stageReport = diagnosePlacementStages(
                    generator, biomeSource, randomState, heightAccessor, registries, overworldStem,
                    candidates);

            // --- METRIC 3: Structure Compatibility ---
            Registry<Structure> structureReg = registries.registryOrThrow(Registries.STRUCTURE);
            Registry<StructureSet> structureSetReg = registries.registryOrThrow(Registries.STRUCTURE_SET);
            ChunkGeneratorStructureState structureState = generator.createState(
                    registries.lookupOrThrow(Registries.STRUCTURE_SET), randomState, 12345L);
            structureState.ensureStructuresGenerated();

            Set<ResourceLocation> scheduledStructures = new HashSet<>();
            for (Holder<StructureSet> ssHolder : structureState.possibleStructureSets()) {
                for (StructureSet.StructureSelectionEntry entry : ssHolder.value().structures()) {
                    entry.structure().unwrapKey()
                            .ifPresent(k -> scheduledStructures.add(k.location()));
                }
            }
            System.out.println("SCHEDULED_STRUCTURES_COUNT=" + scheduledStructures.size() + " sample="
                    + scheduledStructures.stream().limit(10).toList());
            System.out.println("POSSIBLE_BIOMES_COUNT=" + possibleBiomeIds.size() + " hasPlains="
                    + possibleBiomeIds.contains(ResourceLocation.withDefaultNamespace("plains")));

            List<ResourceLocation> targetStructures = List.of(
                    ResourceLocation.withDefaultNamespace("village_plains"),
                    ResourceLocation.withDefaultNamespace("pillager_outpost"),
                    ResourceLocation.withDefaultNamespace("ruined_portal"),
                    ResourceLocation.withDefaultNamespace("stronghold"),
                    ResourceLocation.withDefaultNamespace("desert_pyramid"),
                    ResourceLocation.withDefaultNamespace("igloo"),
                    ResourceLocation.withDefaultNamespace("ancient_city"),
                    ResourceLocation.withDefaultNamespace("trail_ruins"),
                    ResourceLocation.fromNamespaceAndPath("testpack", "custom_watchtower"));

            {
                Map<String, Integer> dbg = new TreeMap<>();
                for (int bx = -384; bx <= 384; bx += 16)
                    for (int bz = -384; bz <= 384; bz += 16) {
                        Holder<Biome> hb = biomeSource.getNoiseBiome(QuartPos.fromBlock(bx),
                                QuartPos.fromBlock(100), QuartPos.fromBlock(bz),
                                climateSampler);
                        dbg.merge(hb.unwrapKey().get().location().toString(), 1, Integer::sum);
                    }
                System.out.println("PROBE_AREA_BIOMES " + dbg);
            }
            tempLevelRoot = Files.createTempDirectory("td-eval-level");
            levelAccess = LevelStorageSource.createDefault(tempLevelRoot).createAccess("eval");
            StructureTemplateManager templateManager = new StructureTemplateManager(
                    loaded.resourceManager,
                    levelAccess,
                    DataFixers.getDataFixer(),
                    registries.lookupOrThrow(Registries.BLOCK));

            int structuresScheduled = 0;
            int structuresGenerated = 0;
            for (ResourceLocation structId : targetStructures) {
                if (scheduledStructures.contains(structId)) {
                    structuresScheduled++;
                } else {
                    System.out.println("STRUCT_NOT_SCHEDULED " + structId);
                }
                Structure struct = structureReg.get(structId);
                System.out.println("STRUCT_DEBUG " + structId + " registered=" + (struct != null));
                if (struct != null) {
                    boolean generated = false;
                    Exception lastGenError = null;
                    for (int cx = -24; cx <= 24 && !generated; cx += 6) {
                        for (int cz = -24; cz <= 24 && !generated; cz += 6) {
                            ChunkPos cp = new ChunkPos(cx, cz);
                            try {
                                StructureStart start = struct.generate(
                                        registries,
                                        generator,
                                        biomeSource,
                                        randomState,
                                        templateManager,
                                        12345L,
                                        cp,
                                        0,
                                        heightAccessor,
                                        b -> struct.biomes().contains(b));
                                if (start != null && start.isValid()
                                        && !start.getPieces().isEmpty()) {
                                    generated = true;
                                }
                            } catch (Exception ex) {
                                if (lastGenError == null)
                                    lastGenError = ex;
                            }
                        }
                    }
                    if (generated) {
                        structuresGenerated++;
                    } else {
                        System.out.println("STRUCT_NOT_GENERATED " + structId + " err="
                                + lastGenError);
                    }
                }
            }

            boolean strongholdRingFound = false;
            Holder<StructureSet> strongholdSet = structureSetReg.getHolderOrThrow(
                    ResourceKey.create(Registries.STRUCTURE_SET,
                            ResourceLocation.withDefaultNamespace("strongholds")));
            if (strongholdSet.value().placement() instanceof ConcentricRingsStructurePlacement rings) {
                List<ChunkPos> ringPositions = structureState.getRingPositionsFor(rings);
                strongholdRingFound = ringPositions != null && !ringPositions.isEmpty();
            }

            double structureScheduleScore = (double) structuresScheduled / targetStructures.size();
            double structureGenerateScore = (double) structuresGenerated / targetStructures.size();
            double structureScore = 0.4 * structureScheduleScore + 0.5 * structureGenerateScore
                    + 0.1 * (strongholdRingFound ? 1.0 : 0.0);

            double biomeScore = 0.35 * biomeVanillaGenCov
                    + 0.25 * biomeCustomScore
                    + 0.20 * biomeLocateScore
                    + 0.20 * biomeOverrideScore;

            double overallScore = 0.40 * biomeScore + 0.25 * featureScore + 0.35 * structureScore;

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("overall_compat_score", round4(overallScore));
            metrics.put("scales_ok", scalesOk);
            metrics.put("scale6_height_headroom_blocks", scale6HeadroomBlocks);
            metrics.put("scale6_effective_surface_top", effectiveScale6SurfaceY);
            metrics.put("surface_checks", surfaceChecks);
            metrics.put("surface_score",
                    surfaceChecks == 0 ? 0.0 : round4((double) surfacePassed / surfaceChecks));
            metrics.put("biome_score", round4(biomeScore));
            metrics.put("biome_vanilla_possible_cov", round4(biomeVanillaPossibleCov));
            metrics.put("biome_vanilla_gen_cov", round4(biomeVanillaGenCov));
            metrics.put("biome_custom_score", round4(biomeCustomScore));
            metrics.put("biome_locate_score", round4(biomeLocateScore));
            metrics.put("biome_override_score", round4(biomeOverrideScore));
            metrics.put("feature_score", round4(featureScore));
            metrics.put("structure_score", round4(structureScore));
            metrics.put("structure_schedule_score", round4(structureScheduleScore));
            metrics.put("structure_generate_score", round4(structureGenerateScore));
            metrics.put("stronghold_ring_found", strongholdRingFound ? 1 : 0);
            metrics.put("vanilla_overworld_total", vanillaOverworldBiomes.size());
            metrics.put("vanilla_possible_count", vanillaInPossible);
            metrics.put("vanilla_generated_count", vanillaGenerated);
            metrics.put("custom_possible_count", customInPossible);
            metrics.put("custom_generated_count", customGenerated);
            metrics.put("features_placed_count", featuresPlacedSuccess);
            metrics.put("structures_scheduled_count", structuresScheduled);
            metrics.put("structures_generated_count", structuresGenerated);
            metrics.put("feature_candidates_scanned", primary.candidatesScanned());
            metrics.put("feature_chunks_built", chunkBuilds);
            metrics.put("decoration_harness_limit_chunks", primary.decorationHarnessLimits());
            for (ResourceLocation f : FEATURES_TO_TEST) {
                String key = f.toString().replace(':', '_');
                metrics.put("feature_placed_" + key, featureResults.get(f) ? 1 : 0);
                metrics.put("feature_biome_probe_count_" + key, primary.chunksTried().get(f));
                metrics.put("feature_draw_count_" + key, primary.draws().get(f));
            }
            int robustMin = featuresPlacedSuccess;
            for (int k = 0; k < robustness.size(); k++) {
                FeatureRun seedRun = robustness.get(k);
                int placedCount = (int) seedRun.placed().values().stream().filter(Boolean::booleanValue)
                        .count();
                robustMin = Math.min(robustMin, placedCount);
                metrics.put("feature_seed" + k + "_placed_count", placedCount);
                metrics.put("feature_seed" + k + "_chunks_built", seedRun.chunkBuilds());
                for (ResourceLocation f : FEATURES_TO_TEST) {
                    metrics.put("feature_seed" + k + "_placed_" + f.toString().replace(':', '_'),
                            seedRun.placed().get(f) ? 1 : 0);
                }
            }
            metrics.put("feature_robust_min_placed_count", robustMin);
            for (ResourceLocation f : FEATURES_TO_TEST) {
                boolean everySeed = featureResults.get(f)
                        && robustness.stream().allMatch(seedRun -> seedRun.placed().get(f));
                metrics.put("feature_robust_all_seeds_" + f.toString().replace(':', '_'),
                        everySeed ? 1 : 0);
            }

            for (ResourceLocation f : FEATURES_TO_TEST) {
                String key = f.toString().replace(':', '_');
                long[] s = stageReport.get(f);
                metrics.put("stage_placed_" + key, s[0]);
                metrics.put("stage_draws_" + key, s[1]);
                metrics.put("stage_chunks_" + key, s[2]);
            }
            Path metricsOut = Path.of("build/eval-metrics.json");
            Files.createDirectories(metricsOut.getParent());
            Files.writeString(metricsOut, GSON.toJson(metrics), StandardCharsets.UTF_8);
            System.out.println("EVAL_METRICS_JSON=" + GSON.toJson(metrics).replace("\n", " "));
        } finally {
            if (levelAccess != null)
                levelAccess.close();
            loaded.resourceManager.close();
            deleteTree(tempLevelRoot);
            deleteTree(syntheticDatapackRoot);
        }
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    /**
     * Vanilla surface rules gate grass/mycelium/sand-by-biome on being above water,
     * so submerged columns only get a sanity check.
     */
    private static boolean surfaceExpectationSubmergedOk(String top) {
        return !(top.equals("grass_block") || top.equals("mycelium") || top.equals("podzol"));
    }

    /**
     * Expected top-block families for biomes whose vanilla surface rule is
     * distinctive; null = no expectation.
     */
    private static Boolean surfaceExpectationOk(String biomeId, String top) {
        String b = biomeId.contains(":") ? biomeId.substring(biomeId.indexOf(':') + 1) : biomeId;
        boolean sandy = top.equals("sand") || top.equals("red_sand") || top.contains("sandstone");
        if (b.equals("desert"))
            return sandy;
        if (b.equals("beach") || b.equals("snowy_beach"))
            return sandy || top.equals("snow_block") || top.equals("gravel");
        if (b.equals("mushroom_fields"))
            return top.equals("mycelium");
        if (b.equals("mangrove_swamp")) {
            // The composed vanilla Overworld steep rule legitimately wins with stone on
            // steep columns.
            return top.equals("mud") || top.equals("grass_block") || top.equals("dirt")
                    || top.equals("stone");
        }
        if (b.equals("badlands") || b.equals("eroded_badlands") || b.equals("wooded_badlands")) {
            return top.contains("terracotta") || top.equals("red_sand") || top.equals("sand")
                    || top.equals("coarse_dirt") || top.equals("grass_block")
                    || top.equals("stone");
        }
        if (b.endsWith("ocean")) {
            return !(top.equals("grass_block") || top.equals("mycelium") || top.equals("podzol")
                    || (top.equals("snow_block") && !b.contains("frozen")));
        }
        if (b.equals("river") || b.equals("frozen_river")) {
            return false; // rivers must only classify submerged (water-filled) terrain, never dry land
        }
        if (b.equals("plains") || b.equals("sunflower_plains") || b.equals("forest")
                || b.equals("flower_forest")
                || b.equals("birch_forest") || b.equals("meadow") || b.equals("swamp")
                || b.equals("jungle")
                || b.equals("savanna") || b.equals("dark_forest") || b.equals("cherry_grove")) {
            return top.equals("grass_block") || top.equals("dirt") || top.equals("stone")
                    || top.equals("coarse_dirt") || top.equals("podzol") || top.equals("snow_block")
                    || top.equals("gravel") || top.equals("sand");
        }
        if (b.equals("stony_shore"))
            return top.contains("stone") || top.equals("gravel");
        return null;
    }

    private record BuiltSurfaceChunk(ProtoChunk chunk, ChunkWorldGenLevel worldGenLevel,
            StructureManager structureManager) {
    }

    private static BuiltSurfaceChunk buildSurfaceProtoChunk(
            NoiseBasedChunkGenerator generator,
            RandomState randomState,
            RegistryAccess registries,
            LevelHeightAccessor heightAccessor,
            DimensionType dimensionType,
            BiomeSource biomeSource,
            ChunkPos cp) {
        ProtoChunk chunk = new ProtoChunk(
                cp, UpgradeData.EMPTY, heightAccessor, registries.registryOrThrow(Registries.BIOME),
                null);
        ChunkWorldGenLevel wgl = new ChunkWorldGenLevel(
                chunk, registries, dimensionType, biomeSource, 12345L, generator.getSeaLevel());
        StructureManager noStructures = new StructureManager(
                wgl, new WorldOptions(12345L, false, false), null);
        populateSurfaceChunk(generator, randomState, registries, heightAccessor, noStructures, chunk);
        return new BuiltSurfaceChunk(chunk, wgl, noStructures);
    }

    private static int[] auditChunkSurfaces(
            NoiseBasedChunkGenerator generator,
            RandomState randomState,
            ChunkPos cp,
            ProtoChunk chunk,
            LevelHeightAccessor heightAccessor,
            boolean includeManagerDebug) {
        int checks = 0;
        int passed = 0;
        for (int[] sc : new int[][] { { 2, 2 }, { 8, 8 }, { 13, 3 }, { 3, 13 }, { 13, 13 } }) {
            int topY = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, sc[0], sc[1]);
            if (topY <= heightAccessor.getMinBuildHeight())
                continue;
            String topBlock = BuiltInRegistries.BLOCK.getKey(
                    chunk.getBlockState(new BlockPos(sc[0], topY, sc[1])).getBlock()).getPath();
            Holder<Biome> colBiome = chunk.getNoiseBiome(sc[0] >> 2, topY >> 2, sc[1] >> 2);
            String biomeId = colBiome.unwrapKey().map(k -> k.location().toString()).orElse("?");
            Boolean ok = hasFluidAboveSurface(
                    chunk, sc[0], topY, sc[1], generator.getSeaLevel())
                    ? Boolean.valueOf(!biomeId.endsWith("mushroom_fields")
                            && surfaceExpectationSubmergedOk(topBlock))
                    : surfaceExpectationOk(biomeId, topBlock);
            if (ok == null)
                continue;
            checks++;
            if (ok) {
                passed++;
            } else if (includeManagerDebug) {
                BiomeManager dbgBm = new BiomeManager(
                        (qx, qy, qz) -> generator.getBiomeSource().getNoiseBiome(qx, qy, qz,
                                randomState.sampler()),
                        12345L);
                StringBuilder dbg = new StringBuilder();
                for (int dy = 0; dy <= 3; dy++) {
                    BlockPos dp = new BlockPos(cp.getMinBlockX() + sc[0], topY + dy,
                            cp.getMinBlockZ() + sc[1]);
                    dbg.append(" y+" + dy + "=" + dbgBm.getBiome(dp).unwrapKey()
                            .map(k -> k.location().getPath()).orElse("?"));
                }
                System.out.println("SURFACE_MISMATCH biome=" + biomeId + " topBlock=" + topBlock
                        + " chunk=" + cp + " topY=" + topY
                        + " below1="
                        + BuiltInRegistries.BLOCK.getKey(chunk
                                .getBlockState(new BlockPos(sc[0], topY - 1, sc[1]))
                                .getBlock()).getPath()
                        + " managerBiomes:" + dbg);
            } else {
                System.out.println("SURFACE_MISMATCH biome=" + biomeId + " topBlock=" + topBlock
                        + " chunk=" + cp + " topY=" + topY);
            }
        }
        return new int[] { checks, passed };
    }

    private static boolean hasFluidAboveSurface(ProtoChunk chunk, int x, int topY, int z, int seaLevel) {
        for (int y = topY; y < seaLevel; y++) {
            if (!chunk.getBlockState(new BlockPos(x, y, z)).getFluidState().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static void populateSurfaceChunk(
            NoiseBasedChunkGenerator generator,
            RandomState randomState,
            RegistryAccess registries,
            LevelHeightAccessor heightAccessor,
            StructureManager structureManager,
            ProtoChunk chunk) {
        generator.createBiomes(randomState, Blender.empty(), structureManager, chunk).join();
        generator.fillFromNoise(Blender.empty(), randomState, structureManager, chunk).join();
        BiomeManager biomeManager = new BiomeManager(
                (qx, qy, qz) -> generator.getBiomeSource().getNoiseBiome(qx, qy, qz,
                        randomState.sampler()),
                12345L);
        generator.buildSurface(
                chunk,
                new WorldGenerationContext(generator, heightAccessor),
                randomState,
                structureManager,
                biomeManager,
                registries.registryOrThrow(Registries.BIOME),
                Blender.empty());
        Heightmap.primeHeightmaps(chunk, ChunkStatus.SURFACE.heightmapsAfter());
        chunk.setPersistedStatus(ChunkStatus.SURFACE);
    }

    /**
     * Minimal WorldGenLevel backed by a single ProtoChunk for fast feature
     * placement verification.
     */
    private static final class ChunkWorldGenLevel implements WorldGenLevel {
        private final ProtoChunk chunk;
        private final Map<ChunkPos, ProtoChunk> chunkCache = new HashMap<>();
        private final RegistryAccess registries;
        private final DimensionType dimensionType;
        private final BiomeManager biomeManager;
        private final long seed;
        private final int seaLevel;

        private final LevelLightEngine lightEngine;
        private final LevelData levelData;

        ChunkWorldGenLevel(
                ProtoChunk chunk,
                RegistryAccess registries,
                DimensionType dimensionType,
                BiomeSource biomeSource,
                long seed,
                int seaLevel) {
            this.chunk = chunk;
            this.chunkCache.put(chunk.getPos(), chunk);
            this.registries = registries;
            this.dimensionType = dimensionType;
            this.biomeManager = new BiomeManager(
                    (qx, qy, qz) -> biomeSource.getNoiseBiome(qx, qy, qz, Climate.empty()), seed);
            this.seed = seed;
            this.seaLevel = seaLevel;
            this.lightEngine = new LevelLightEngine(new LightChunkGetter() {
                @Override
                public LightChunk getChunkForLighting(int x, int z) {
                    return chunkFor(x, z);
                }

                @Override
                public BlockGetter getLevel() {
                    return ChunkWorldGenLevel.this;
                }
            }, false, false);
            GameRules rules = new GameRules();
            this.levelData = new LevelData() {
                @Override
                public BlockPos getSpawnPos() {
                    return BlockPos.ZERO;
                }

                @Override
                public float getSpawnAngle() {
                    return 0f;
                }

                @Override
                public long getGameTime() {
                    return 0L;
                }

                @Override
                public long getDayTime() {
                    return 0L;
                }

                @Override
                public boolean isThundering() {
                    return false;
                }

                @Override
                public boolean isRaining() {
                    return false;
                }

                @Override
                public void setRaining(boolean r) {
                }

                @Override
                public boolean isHardcore() {
                    return false;
                }

                @Override
                public GameRules getGameRules() {
                    return rules;
                }

                @Override
                public Difficulty getDifficulty() {
                    return Difficulty.NORMAL;
                }

                @Override
                public boolean isDifficultyLocked() {
                    return false;
                }
            };
        }

        private ProtoChunk chunkFor(int cx, int cz) {
            ChunkPos pos = new ChunkPos(cx, cz);
            return chunkCache.computeIfAbsent(pos, p -> {
                ProtoChunk neighbor = new ProtoChunk(
                        p, UpgradeData.EMPTY, chunk,
                        registries.registryOrThrow(Registries.BIOME), null);
                neighbor.fillBiomesFromNoise(
                        (qx, qy, qz, s) -> biomeManager.getNoiseBiomeAtQuart(qx, qy, qz),
                        Climate.empty());
                neighbor.setPersistedStatus(ChunkStatus.SURFACE);
                return neighbor;
            });
        }

        @Override
        public long getSeed() {
            return seed;
        }

        @Override
        public int getSeaLevel() {
            return seaLevel;
        }

        @Override
        public DimensionType dimensionType() {
            return dimensionType;
        }

        @Override
        public RegistryAccess registryAccess() {
            return registries;
        }

        @Override
        public FeatureFlagSet enabledFeatures() {
            return FeatureFlags.DEFAULT_FLAGS;
        }

        @Override
        public int getMinBuildHeight() {
            return chunk.getMinBuildHeight();
        }

        @Override
        public int getHeight() {
            return chunk.getHeight();
        }

        @Override
        public boolean isClientSide() {
            return false;
        }

        @Override
        public BiomeManager getBiomeManager() {
            return biomeManager;
        }

        @Override
        public Holder<Biome> getUncachedNoiseBiome(int qx, int qy, int qz) {
            return biomeManager.getNoiseBiomeAtQuart(qx, qy, qz);
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            if (pos.getY() < getMinBuildHeight() || pos.getY() >= getMaxBuildHeight()) {
                return Blocks.AIR.defaultBlockState();
            }
            return chunkFor(pos.getX() >> 4, pos.getZ() >> 4).getBlockState(pos);
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursionLeft) {
            if (pos.getY() < getMinBuildHeight() || pos.getY() >= getMaxBuildHeight())
                return false;
            chunkFor(pos.getX() >> 4, pos.getZ() >> 4).setBlockState(pos, state, false);
            return true;
        }

        @Override
        public boolean removeBlock(BlockPos pos, boolean isMoving) {
            return setBlock(pos, Blocks.AIR.defaultBlockState(), 3, 512);
        }

        @Override
        public boolean destroyBlock(BlockPos pos, boolean dropBlock, Entity entity, int recursionLeft) {
            return removeBlock(pos, false);
        }

        @Override
        public int getHeight(Heightmap.Types type, int x, int z) {
            if ((x >> 4) == chunk.getPos().x && (z >> 4) == chunk.getPos().z) {
                return chunk.getHeight(type, x & 15, z & 15) + 1;
            }
            return seaLevel + 1;
        }

        @Override
        public boolean ensureCanWrite(BlockPos pos) {
            return true;
        }

        @Override
        public boolean isStateAtPosition(BlockPos pos, Predicate<BlockState> p) {
            return p.test(getBlockState(pos));
        }

        @Override
        public boolean isFluidAtPosition(BlockPos pos, Predicate<FluidState> p) {
            return p.test(getFluidState(pos));
        }

        @Override
        public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean nonnull) {
            return chunkFor(x, z);
        }

        @Override
        public boolean hasChunk(int x, int z) {
            return Math.abs(x - chunk.getPos().x) <= 2 && Math.abs(z - chunk.getPos().z) <= 2;
        }

        @Override
        public ChunkSource getChunkSource() {
            return null;
        }

        @Override
        public ServerLevel getLevel() {
            return null;
        }

        @Override
        public MinecraftServer getServer() {
            return null;
        }

        @Override
        public LevelData getLevelData() {
            return levelData;
        }

        @Override
        public DifficultyInstance getCurrentDifficultyAt(BlockPos pos) {
            return new DifficultyInstance(Difficulty.NORMAL, 0L, 0L, 0f);
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return lightEngine;
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public WorldBorder getWorldBorder() {
            return new WorldBorder();
        }

        @Override
        public RandomSource getRandom() {
            return RandomSource.create(seed);
        }

        @Override
        public LevelTickAccess<Block> getBlockTicks() {
            return BlackholeTickAccess.emptyLevelList();
        }

        @Override
        public LevelTickAccess<Fluid> getFluidTicks() {
            return BlackholeTickAccess.emptyLevelList();
        }

        @Override
        public float getShade(Direction dir, boolean shade) {
            return 1.0f;
        }

        @Override
        public int getSkyDarken() {
            return 0;
        }

        @Override
        public boolean addFreshEntity(Entity entity) {
            return true;
        }

        @Override
        public void playSound(Player p, BlockPos pos, SoundEvent s, SoundSource src, float v, float pitch) {
        }

        @Override
        public void addParticle(ParticleOptions p, double x, double y, double z, double vx, double vy,
                double vz) {
        }

        @Override
        public void levelEvent(Player p, int type, BlockPos pos, int data) {
        }

        @Override
        public void gameEvent(Holder<GameEvent> e, Vec3 pos, GameEvent.Context ctx) {
        }

        @Override
        public <T extends Entity> List<T> getEntities(EntityTypeTest<Entity, T> t, AABB box,
                Predicate<? super T> p) {
            return List.of();
        }

        @Override
        public List<Entity> getEntities(Entity except, AABB box, Predicate<? super Entity> p) {
            return List.of();
        }

        @Override
        public List<Player> players() {
            return List.of();
        }

        @Override
        public long nextSubTickCount() {
            return 0;
        }
    }

    /**
     * Deterministic synthetic terrain tile covering oceans, beaches, plains,
     * forests,
     * deserts, badlands, jungles, swamps, snowy plains, taiga, and alpine peaks.
     */
    private static HeightmapData syntheticTerrainTile(int i1, int j1, int i2, int j2) {
        int H = i2 - i1;
        int W = j2 - j1;
        float[] elev = new float[H * W];
        float[] elevPadded = new float[(H + 2) * (W + 2)];
        float[] climate = new float[5 * H * W];

        for (int r = -1; r <= H; r++) {
            for (int c = -1; c <= W; c++) {
                int z = i1 + r;
                int x = j1 + c;
                float e = (float) (400.0 * Math.sin(x / 600.0) + 400.0 * Math.cos(z / 600.0));
                if (x > 900 || z > 900) {
                    e += 2600.0f;
                } else if (x < -900) {
                    e -= 600.0f;
                }
                // Carve two narrow land-flanked river channels (strictly inside 256-block tiles
                // and away from scaleProbes) aligned to both step-64 and bx=cx*16+8 sample grids.
                if (e > 0.0f && ((x >= 58 && x <= 76) || (x >= -454 && x <= -436))) {
                    e = -20.0f;
                }
                elevPadded[(r + 1) * (W + 2) + (c + 1)] = e;
                if (r >= 0 && r < H && c >= 0 && c < W) {
                    int idx = r * W + c;
                    elev[idx] = e;
                    float temp = (float) (10.0 + 22.0 * Math.sin(x / 500.0));
                    float tSeason = (float) (450.0 + 300.0 * Math.cos(z / 700.0));
                    float precip = (float) Math.max(20.0, 1000.0 + 1100.0 * Math.sin(z / 450.0));
                    float pCv = 45.0f;
                    climate[idx] = temp;
                    climate[H * W + idx] = tSeason;
                    climate[2 * H * W + idx] = precip;
                    climate[3 * H * W + idx] = pCv;
                    climate[4 * H * W + idx] = -0.006f;
                }
            }
        }

        short[] biomeFlat = BiomeClassifier.classify(elev, climate, i1, j1, elevPadded, H, W, 15.0f);
        short[][] hm = new short[H][W];
        short[][] bm = new short[H][W];
        for (int r = 0; r < H; r++) {
            for (int c = 0; c < W; c++) {
                hm[r][c] = (short) Math.max(-32768, Math.min(32767, (int) Math.floor(elev[r * W + c])));
                bm[r][c] = biomeFlat[r * W + c];
            }
        }
        return new HeightmapData(hm, bm, W, H, climate);
    }

    private static Path locateCommonResourcesRoot() {
        List<Path> candidates = List.of(
                Path.of("../common/src/main/resources"),
                Path.of("common/src/main/resources"));
        for (Path p : candidates) {
            if (Files.isDirectory(p.resolve("data/terrain-diffusion-mc"))) {
                return p.toAbsolutePath().normalize();
            }
        }
        throw new IllegalStateException(
                "Could not locate common/src/main/resources from " + Path.of("").toAbsolutePath());
    }

    private static Path createSyntheticTestDatapack() throws IOException {
        Path root = Files.createTempDirectory("td-test-datapack");
        writeJson(root.resolve("pack.mcmeta"), """
                {
                  "pack": {
                    "pack_format": 48,
                    "description": "Synthetic 1.21.1 compatibility test datapack"
                  }
                }
                """);

        writeJson(root.resolve("data/minecraft/worldgen/biome/plains.json"), """
                {
                  "has_precipitation": true,
                  "temperature": 0.95,
                  "downfall": 0.4,
                  "effects": {
                    "sky_color": 1234567,
                    "fog_color": 12638463,
                    "water_color": 4159204,
                    "water_fog_color": 329011
                  },
                  "carvers": {},
                  "features": [
                    [], [], [], [], [], [], [], [], [],
                    ["testpack:custom_oak_tree", "testpack:custom_boulder"]
                  ],
                  "spawners": {},
                  "spawn_costs": {}
                }
                """);

        for (String[] spec : new String[][] {
                { "alpine_tundra", "false", "-0.6", "0.2" },
                { "redwood_forest", "true", "0.55", "0.85" },
                { "tropical_atoll", "true", "1.4", "0.9" }
        }) {
            writeJson(root.resolve("data/testpack/worldgen/biome/" + spec[0] + ".json"), String.format("""
                    {
                      "has_precipitation": %s,
                      "temperature": %s,
                      "downfall": %s,
                      "effects": {
                        "sky_color": 7907327,
                        "fog_color": 12638463,
                        "water_color": 4159204,
                        "water_fog_color": 329011
                      },
                      "carvers": {},
                      "features": [
                        [], [], [], [], [], [], [], [], [],
                        ["testpack:custom_oak_tree", "testpack:custom_boulder"]
                      ],
                      "spawners": {},
                      "spawn_costs": {}
                    }
                    """, spec[1], spec[2], spec[3]));
        }

        writeJson(root.resolve("data/minecraft/tags/worldgen/biome/is_overworld.json"), """
                {
                  "replace": false,
                  "values": [
                    "testpack:alpine_tundra",
                    "testpack:redwood_forest",
                    "testpack:tropical_atoll"
                  ]
                }
                """);
        writeJson(root.resolve("data/testpack/tags/worldgen/biome/has_watchtower.json"), """
                {
                  "values": [
                    "minecraft:plains",
                    "testpack:alpine_tundra",
                    "testpack:redwood_forest"
                  ]
                }
                """);

        writeJson(root.resolve("data/testpack/worldgen/configured_feature/custom_oak_tree.json"),
                """
                        {
                          "type": "minecraft:tree",
                          "config": {
                            "ignore_vines": true,
                            "force_dirt": false,
                            "minimum_size": {"type": "minecraft:two_layers_feature_size", "limit": 1, "lower_size": 0, "upper_size": 1},
                            "dirt_provider": {"type": "minecraft:simple_state_provider", "state": {"Name": "minecraft:dirt"}},
                            "trunk_provider": {"type": "minecraft:simple_state_provider", "state": {"Name": "minecraft:oak_log", "Properties": {"axis": "y"}}},
                            "foliage_provider": {"type": "minecraft:simple_state_provider", "state": {"Name": "minecraft:oak_leaves", "Properties": {"distance": "7", "persistent": "false", "waterlogged": "false"}}},
                            "trunk_placer": {"type": "minecraft:straight_trunk_placer", "base_height": 4, "height_rand_a": 2, "height_rand_b": 0},
                            "foliage_placer": {"type": "minecraft:blob_foliage_placer", "radius": 2, "offset": 0, "height": 3},
                            "decorators": []
                          }
                        }
                        """);
        writeJson(root.resolve("data/testpack/worldgen/placed_feature/custom_oak_tree.json"), """
                {
                  "feature": "testpack:custom_oak_tree",
                  "placement": [
                    {"type": "minecraft:count", "count": 2},
                    {"type": "minecraft:in_square"},
                    {"type": "minecraft:surface_water_depth_filter", "max_water_depth": 0},
                    {"type": "minecraft:heightmap", "heightmap": "OCEAN_FLOOR"},
                    {"type": "minecraft:biome"}
                  ]
                }
                """);
        writeJson(root.resolve("data/testpack/worldgen/configured_feature/custom_boulder.json"), """
                {
                  "type": "minecraft:forest_rock",
                  "config": {
                    "state": {"Name": "minecraft:mossy_cobblestone"}
                  }
                }
                """);
        writeJson(root.resolve("data/testpack/worldgen/placed_feature/custom_boulder.json"), """
                {
                  "feature": "testpack:custom_boulder",
                  "placement": [
                    {"type": "minecraft:rarity_filter", "chance": 2},
                    {"type": "minecraft:in_square"},
                    {"type": "minecraft:heightmap", "heightmap": "WORLD_SURFACE_WG"},
                    {"type": "minecraft:biome"}
                  ]
                }
                """);

        writeJson(root.resolve("data/testpack/worldgen/template_pool/watchtower.json"), """
                {
                  "fallback": "minecraft:empty",
                  "elements": [
                    {
                      "weight": 1,
                      "element": {
                        "element_type": "minecraft:single_pool_element",
                        "projection": "rigid",
                        "location": "minecraft:village/plains/houses/plains_small_house_1",
                        "processors": "minecraft:empty"
                      }
                    }
                  ]
                }
                """);
        writeJson(root.resolve("data/testpack/worldgen/structure/custom_watchtower.json"), """
                {
                  "type": "minecraft:jigsaw",
                  "biomes": "#testpack:has_watchtower",
                  "step": "surface_structures",
                  "spawn_overrides": {},
                  "terrain_adaptation": "beard_thin",
                  "start_pool": "testpack:watchtower",
                  "size": 1,
                  "start_height": {"absolute": 0},
                  "project_start_to_heightmap": "WORLD_SURFACE_WG",
                  "max_distance_from_center": 64,
                  "use_expansion_hack": false
                }
                """);
        writeJson(root.resolve("data/testpack/worldgen/structure_set/custom_watchtowers.json"), """
                {
                  "structures": [
                    {"structure": "testpack:custom_watchtower", "weight": 1}
                  ],
                  "placement": {
                    "type": "minecraft:random_spread",
                    "salt": 987654321,
                    "spacing": 12,
                    "separation": 4
                  }
                }
                """);

        return root;
    }

    private static void writeJson(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    private record LoadedPacks(RegistryAccess.Frozen registries, CloseableResourceManager resourceManager) {
    }

    private record FixedDensityContext(int blockX, int blockY, int blockZ)
            implements DensityFunction.FunctionContext {
    }

    private record SurfaceCandidate(ChunkPos pos, Holder<Biome> biome, int floorY) {
    }

    private record FeatureRun(
            Map<ResourceLocation, Boolean> placed,
            Map<ResourceLocation, Integer> chunksTried,
            Map<ResourceLocation, Integer> draws,
            int candidatesScanned,
            int chunkBuilds,
            int chunksDecoratedCleanly,
            int surfaceChecks,
            int surfacePassed,
            int decorationHarnessLimits) {
    }

    private static FeatureRun runFeatureReachability(
            NoiseBasedChunkGenerator generator,
            BiomeSource biomeSource,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            RegistryAccess.Frozen registries,
            LevelStem overworldStem,
            long shuffleSeed,
            long drawBase,
            boolean checkSurfaces,
            List<SurfaceCandidate> candidates) {
        int chunkBuilds = 0;
        int chunksDecoratedCleanly = 0;
        int decorationHarnessLimits = 0;
        int surfaceChecks = 0;
        int surfacePassed = 0;
        Map<ResourceLocation, Boolean> featureResults = new LinkedHashMap<>();
        Map<ResourceLocation, Integer> featureChunksTried = new LinkedHashMap<>();
        Map<ResourceLocation, Integer> featureDraws = new LinkedHashMap<>();
        for (ResourceLocation f : FEATURES_TO_TEST) {
            featureResults.put(f, false);
            featureChunksTried.put(f, 0);
            featureDraws.put(f, 0);
        }
        Registry<PlacedFeature> placedFeatureReg = registries.registryOrThrow(Registries.PLACED_FEATURE);
        for (SurfaceCandidate candidate : candidates) {
            if (chunkBuilds >= MAX_FEATURE_CHUNK_BUILDS)
                break;
            ChunkPos cp = candidate.pos();
            List<ResourceLocation> todo = new ArrayList<>();
            for (ResourceLocation featId : FEATURES_TO_TEST) {
                if (Boolean.TRUE.equals(featureResults.get(featId)))
                    continue;
                if (featureChunksTried.get(featId) >= MAX_CHUNKS_PER_FEATURE)
                    continue;
                if (featId.getPath().equals("disk_sand")
                        && candidate.floorY() >= generator.getSeaLevel())
                    continue;
                PlacedFeature pf = placedFeatureReg.get(featId);
                if (pf != null && biomeListsFeature(candidate.biome(), pf))
                    todo.add(featId);
            }
            if (todo.isEmpty())
                continue;
            chunkBuilds++;
            BuiltSurfaceChunk built = buildSurfaceProtoChunk(
                    generator, randomState, registries, heightAccessor,
                    overworldStem.type().value(), biomeSource, cp);
            ProtoChunk testChunk = built.chunk();
            ChunkWorldGenLevel worldGenLevel = built.worldGenLevel();
            StructureManager noStructures = built.structureManager();

            if (checkSurfaces) {
                int[] res = auditChunkSurfaces(generator, randomState, cp, testChunk, heightAccessor,
                        true);
                surfaceChecks += res[0];
                surfacePassed += res[1];
            }

            Heightmap.primeHeightmaps(testChunk, FEATURE_HEIGHTMAPS);
            System.out.println("FEATURE_HEIGHTS chunk=" + cp
                    + " OCEAN_FLOOR=" + testChunk.getHeight(Heightmap.Types.OCEAN_FLOOR, 8, 8)
                    + " WORLD_SURFACE=" + testChunk.getHeight(Heightmap.Types.WORLD_SURFACE, 8, 8)
                    + " WORLD_SURFACE_WG="
                    + testChunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, 8, 8)
                    + " MOTION_BLOCKING="
                    + testChunk.getHeight(Heightmap.Types.MOTION_BLOCKING, 8, 8));
            try {
                generator.applyBiomeDecoration(worldGenLevel, testChunk, noStructures);
                chunksDecoratedCleanly++;
            } catch (Exception e) {
                if (isFossilHarnessLimit(e)) {
                    decorationHarnessLimits++;
                    System.out.println("DECORATION_HARNESS_LIMIT chunk=" + cp + " cause="
                            + rootCauseSummary(e));
                } else {
                    System.out.println("DECORATION_ERR chunk=" + cp + " err=" + e);
                }
            }

            BlockPos origin = cp.getWorldPosition();
            for (ResourceLocation featId : todo) {
                PlacedFeature pf = placedFeatureReg.get(featId);
                featureChunksTried.merge(featId, 1, Integer::sum);
                boolean placed = false;
                for (int draw = 0; draw < DRAWS_PER_CHUNK && !placed; draw++) {
                    featureDraws.merge(featId, 1, Integer::sum);
                    try {
                        placed = pf.placeWithBiomeCheck(worldGenLevel, generator,
                                RandomSource.create(drawBase + featId.hashCode() * 31L
                                        + cp.toLong() * 7L + draw * 1009L),
                                origin);
                    } catch (Exception e) {
                        System.out.println("FEATURE_ERR " + featId + " err=" + e);
                        break;
                    }
                }
                System.out.println("FEATURE_DIAG seed=" + shuffleSeed + " " + featId + " chunk=" + cp
                        + " biome="
                        + candidate.biome().unwrapKey().map(k -> k.location().toString())
                                .orElse("?")
                        + " placed=" + placed);
                if (placed) {
                    featureResults.put(featId, true);
                }
            }
        }
        return new FeatureRun(featureResults, featureChunksTried, featureDraws,
                candidates.size(), chunkBuilds, chunksDecoratedCleanly, surfaceChecks, surfacePassed,
                decorationHarnessLimits);
    }

    private static Map<ResourceLocation, long[]> diagnosePlacementStages(
            NoiseBasedChunkGenerator generator,
            BiomeSource biomeSource,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            RegistryAccess.Frozen registries,
            LevelStem overworldStem,
            List<SurfaceCandidate> candidates) {
        Registry<PlacedFeature> placedFeatureReg = registries.registryOrThrow(Registries.PLACED_FEATURE);
        Map<ResourceLocation, long[]> report = new LinkedHashMap<>();
        for (ResourceLocation featId : FEATURES_TO_TEST) {
            PlacedFeature pf = placedFeatureReg.get(featId);
            int modifierCount = pf == null ? 0 : pf.placement().size();
            long[] stats = new long[4 + modifierCount];
            report.put(featId, stats);
            if (pf == null)
                continue;
            int chunksUsed = 0;
            int scanned = 0;
            for (SurfaceCandidate candidate : candidates) {
                if (chunksUsed >= POWER_CHUNKS || scanned >= POWER_SCAN_LIMIT)
                    break;
                if (!biomeListsFeature(candidate.biome(), pf))
                    continue;
                scanned++;
                ChunkPos cp = candidate.pos();
                BuiltSurfaceChunk built = buildSurfaceProtoChunk(
                        generator, randomState, registries, heightAccessor,
                        overworldStem.type().value(), biomeSource, cp);
                ProtoChunk bare = built.chunk();
                ChunkWorldGenLevel level = built.worldGenLevel();
                Heightmap.primeHeightmaps(bare, FEATURE_HEIGHTMAPS);
                if (featId.getPath().equals("disk_sand")
                        && bare.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, 8, 8) >= generator
                                .getSeaLevel()) {
                    continue;
                }
                chunksUsed++;
                PlacementContext ctx = new PlacementContext(level, generator, Optional.of(pf));
                BlockPos origin = cp.getWorldPosition();
                for (int draw = 0; draw < POWER_DRAWS_PER_CHUNK; draw++) {
                    stats[1]++;
                    RandomSource rnd = RandomSource.create(
                            4242L + featId.hashCode() * 13L + cp.toLong() * 3L
                                    + draw * 101L);
                    stats[3]++;
                    List<BlockPos> positions = List.of(origin);
                    int stage = 0;
                    for (PlacementModifier modifier : pf.placement()) {
                        List<BlockPos> next = new ArrayList<>();
                        for (BlockPos pos : positions) {
                            modifier.getPositions(ctx, rnd, pos).forEach(next::add);
                        }
                        positions = next;
                        stats[4 + stage] += positions.size();
                        stage++;
                    }
                    boolean detail = featId.getPath().equals("trees_plains") && draw < 3;
                    for (BlockPos pos : positions) {
                        if (detail) {
                            System.out.println("PLANTS_DRAW chunk=" + cp + " pos=" + pos
                                    + " below="
                                    + BuiltInRegistries.BLOCK.getKey(
                                            level.getBlockState(pos.below())
                                                    .getBlock())
                                            .getPath()
                                    + " at="
                                    + BuiltInRegistries.BLOCK
                                            .getKey(level.getBlockState(pos)
                                                    .getBlock())
                                            .getPath()
                                    + " oceanFloorY="
                                    + bare.getHeight(Heightmap.Types.OCEAN_FLOOR,
                                            pos.getX() & 15,
                                            pos.getZ() & 15)
                                    + " biome="
                                    + level.getBiome(pos).unwrapKey().map(
                                            k -> k.location().getPath())
                                            .orElse("?"));
                        }
                        try {
                            boolean ok = pf.feature().value().place(level, generator, rnd,
                                    pos);
                            if (ok)
                                stats[0]++;
                            if (detail)
                                System.out.println("PLANTS_DRAW_RESULT pos=" + pos
                                        + " placed=" + ok);
                        } catch (Exception e) {
                            if (isBeehiveHarnessLimit(e)) {
                                System.out.println("STAGE_HARNESS_LIMIT " + featId
                                        + " cause=" + rootCauseSummary(e));
                            } else {
                                System.out.println("STAGE_ERR " + featId + " err=" + e);
                            }
                        }
                    }
                }
            }
            stats[2] = chunksUsed;
            System.out.println("STAGES " + featId + " chunks=" + stats[2] + " draws=" + stats[1]
                    + " origin=" + stats[3] + " afterModifiers="
                    + Arrays.toString(Arrays.copyOfRange(stats, 4, stats.length))
                    + " placed=" + stats[0]);
        }
        return report;
    }

    private static boolean isFossilHarnessLimit(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof NullPointerException && cur.getMessage() != null
                    && cur.getMessage().contains("WorldGenLevel.getLevel()")
                    && hasFrame(cur, "FossilFeature")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBeehiveHarnessLimit(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof IndexOutOfBoundsException && hasFrame(cur, "BeehiveDecorator")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasFrame(Throwable t, String classFragment) {
        for (StackTraceElement ste : t.getStackTrace()) {
            if (ste.getClassName().contains(classFragment))
                return true;
        }
        return false;
    }

    private static String rootCauseSummary(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null)
            cur = cur.getCause();
        StackTraceElement[] st = cur.getStackTrace();
        String top = st.length > 0 ? st[0].getClassName() + ":" + st[0].getLineNumber() : "?";
        return cur.getClass().getSimpleName() + "@" + top;
    }

    private static List<SurfaceCandidate> findSurfaceCandidates(
            NoiseBasedChunkGenerator generator,
            BiomeSource biomeSource,
            RandomState randomState,
            LevelHeightAccessor heightAccessor,
            Climate.Sampler sampler,
            long shuffleSeed) {
        List<SurfaceCandidate> candidates = new ArrayList<>();
        int r = FEATURE_CANDIDATE_RADIUS_CHUNKS;
        for (int cx = -r; cx <= r; cx += 4) {
            for (int cz = -r; cz <= r; cz += 4) {
                int x = cx * 16 + 8;
                int z = cz * 16 + 8;
                int surfaceY = generator.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG,
                        heightAccessor, randomState);
                Holder<Biome> biome = biomeSource.getNoiseBiome(
                        QuartPos.fromBlock(x), QuartPos.fromBlock(surfaceY),
                        QuartPos.fromBlock(z), sampler);
                int floorY = generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG,
                        heightAccessor, randomState);
                candidates.add(new SurfaceCandidate(new ChunkPos(cx, cz), biome, floorY));
            }
        }
        Collections.shuffle(candidates, new Random(shuffleSeed));
        return candidates;
    }

    private static boolean biomeListsFeature(Holder<Biome> biome, PlacedFeature pf) {
        return biome.value().getGenerationSettings().features().stream()
                .anyMatch(step -> step.stream().anyMatch(h -> h.value() == pf));
    }

    private static void deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir))
            return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static LoadedPacks loadRegistriesWithPacks(List<Path> extraPackRoots) {
        List<PackResources> packs = new ArrayList<>();
        packs.add(ServerPacksSource.createVanillaPackSource());
        int i = 0;
        for (Path root : extraPackRoots) {
            PackLocationInfo info = new PackLocationInfo(
                    "extra_" + (i++), Component.literal("Extra"), PackSource.BUILT_IN,
                    Optional.empty());
            Pack pack = Pack.readMetaAndCreate(
                    info,
                    new PathPackResources.PathResourcesSupplier(root),
                    PackType.SERVER_DATA,
                    new PackSelectionConfig(true, Pack.Position.TOP, false));
            packs.add(pack != null ? pack.open() : new PathPackResources(info, root));
        }

        CloseableResourceManager resourceManager = new MultiPackResourceManager(PackType.SERVER_DATA, packs);
        LayeredRegistryAccess<RegistryLayer> layered = RegistryLayer.createRegistryAccess();
        RegistryAccess.Frozen worldgen = RegistryDataLoader.load(
                resourceManager,
                layered.getAccessForLoading(RegistryLayer.WORLDGEN),
                RegistryDataLoader.WORLDGEN_REGISTRIES);
        LayeredRegistryAccess<RegistryLayer> withWorldgen = layered.replaceFrom(RegistryLayer.WORLDGEN,
                worldgen);
        ReloadableServerResources reloadable = ReloadableServerResources.loadResources(
                resourceManager,
                withWorldgen,
                FeatureFlags.DEFAULT_FLAGS,
                Commands.CommandSelection.DEDICATED,
                2,
                Runnable::run,
                Runnable::run).join();
        reloadable.updateRegistryTags();
        RegistryAccess.Frozen full = withWorldgen.compositeAccess();
        return new LoadedPacks(full, resourceManager);
    }

    @Test
    void verifySurfaceRulesOverlaysAndWwooPatterns() throws Exception {
        LocalTerrainProvider.setTestHeightmapSupplier(DatapackCompatEvalTest::syntheticTerrainTile);

        Path modResourcesRoot = locateCommonResourcesRoot();
        Path syntheticDatapackRoot = createSyntheticTestDatapack();

        // 1. Verify surface rules on non-13 vanilla biomes + custom cold biome
        LoadedPacks loaded = loadRegistriesWithPacks(List.of(modResourcesRoot, syntheticDatapackRoot));
        try {
            RegistryAccess.Frozen registries = loaded.registries;
            WorldPreset tdPreset = registries.registryOrThrow(Registries.WORLD_PRESET).get(
                    ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc",
                            "terrain_diffusion"));
            assertNotNull(tdPreset);
            LevelStem overworldStem = tdPreset.overworld().orElseThrow();
            NoiseBasedChunkGenerator generator = (NoiseBasedChunkGenerator) overworldStem.generator();
            BiomeSource biomeSource = generator.getBiomeSource();
            NoiseGeneratorSettings tdNoise = registries.registryOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(
                            ResourceKey.create(Registries.NOISE_SETTINGS,
                                    ResourceLocation.fromNamespaceAndPath(
                                            "terrain-diffusion-mc",
                                            "terrain_diffusion")));
            RandomState randomState = RandomState.create(tdNoise,
                    registries.lookupOrThrow(Registries.NOISE), 12345L);
            LevelHeightAccessor heightAccessor = LevelHeightAccessor.create(
                    overworldStem.type().value().minY(), overworldStem.type().value().height());

            Map<ResourceKey<Biome>, Predicate<BlockState>> expectedSurfaces = Map.of(
                    Biomes.DESERT, st -> st.is(Blocks.SAND) || st.is(Blocks.SANDSTONE),
                    Biomes.MUSHROOM_FIELDS, st -> st.is(Blocks.MYCELIUM),
                    Biomes.MANGROVE_SWAMP, st -> st.is(Blocks.MUD),
                    Biomes.OLD_GROWTH_PINE_TAIGA, st -> st.is(Blocks.PODZOL),
                    Biomes.BADLANDS, st -> st.is(Blocks.RED_SAND) || st.is(Blocks.TERRACOTTA)
                            || st.is(Blocks.ORANGE_TERRACOTTA)
                            || st.is(Blocks.YELLOW_TERRACOTTA)
                            || st.is(Blocks.WHITE_TERRACOTTA)
                            || st.is(Blocks.BROWN_TERRACOTTA)
                            || st.is(Blocks.LIGHT_GRAY_TERRACOTTA)
                            || st.is(Blocks.RED_TERRACOTTA));
            Map<ResourceKey<Biome>, Boolean> verifiedSurfaces = new LinkedHashMap<>();
            for (ResourceKey<Biome> key : expectedSurfaces.keySet()) {
                verifiedSurfaces.put(key, false);
            }

            for (int cx = -128; cx <= 128 && verifiedSurfaces.containsValue(false); cx += 4) {
                for (int cz = -128; cz <= 128 && verifiedSurfaces.containsValue(false); cz += 4) {
                    int bx = cx * 16 + 8;
                    int bz = cz * 16 + 8;
                    int surfaceY = generator.getBaseHeight(bx, bz, Heightmap.Types.OCEAN_FLOOR_WG,
                            heightAccessor, randomState);
                    Holder<Biome> b = biomeSource.getNoiseBiome(
                            QuartPos.fromBlock(bx), QuartPos.fromBlock(surfaceY),
                            QuartPos.fromBlock(bz), randomState.sampler());
                    for (var entry : expectedSurfaces.entrySet()) {
                        if (Boolean.TRUE.equals(verifiedSurfaces.get(entry.getKey())))
                            continue;
                        if (!b.is(entry.getKey()))
                            continue;

                        ChunkPos cp = new ChunkPos(cx, cz);
                        ProtoChunk chunk = buildSurfaceProtoChunk(
                                generator, randomState, registries, heightAccessor,
                                overworldStem.type().value(), biomeSource, cp)
                                .chunk();

                        int topY = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, 8, 8);
                        BlockState topState = chunk.getBlockState(new BlockPos(bx, topY, bz));
                        BlockState subState = chunk
                                .getBlockState(new BlockPos(bx, topY - 1, bz));
                        if (entry.getValue().test(topState)
                                || entry.getValue().test(subState)) {
                            verifiedSurfaces.put(entry.getKey(), true);
                        }
                    }
                }
            }
            for (var entry : verifiedSurfaces.entrySet()) {
                assertTrue(entry.getValue(),
                        "Expected valid surface blocks for biome " + entry.getKey().location());
            }

            // River water guardrail: river / frozen_river must never appear on dry land
            // (surfaceY >= seaLevel)
            // and river columns must be filled with water below sea level.
            boolean verifiedWaterFilledRiver = false;
            for (int cx = -128; cx <= 128; cx += 4) {
                for (int cz = -128; cz <= 128; cz += 4) {
                    int bx = cx * 16 + 8;
                    int bz = cz * 16 + 8;
                    int floorY = generator.getBaseHeight(bx, bz, Heightmap.Types.OCEAN_FLOOR_WG,
                            heightAccessor, randomState);
                    Holder<Biome> b = biomeSource.getNoiseBiome(
                            QuartPos.fromBlock(bx), QuartPos.fromBlock(floorY),
                            QuartPos.fromBlock(bz), randomState.sampler());
                    if (b.is(Biomes.RIVER) || b.is(Biomes.FROZEN_RIVER)) {
                        assertTrue(floorY < generator.getSeaLevel(),
                                "River biome must only appear below sea level so it fills with water (found floorY="
                                        + floorY + " at " + bx + "," + bz
                                        + ")");
                        if (!verifiedWaterFilledRiver) {
                            ChunkPos cp = new ChunkPos(cx, cz);
                            ProtoChunk riverChunk = buildSurfaceProtoChunk(
                                    generator, randomState, registries,
                                    heightAccessor, overworldStem.type().value(),
                                    biomeSource, cp)
                                    .chunk();
                            assertTrue(riverChunk.getBlockState(new BlockPos(bx,
                                    generator.getSeaLevel() - 1, bz))
                                    .is(Blocks.WATER),
                                    "River chunk must contain water at y="
                                            + (generator.getSeaLevel()
                                                    - 1));
                            verifiedWaterFilledRiver = true;
                        }
                    }
                }
            }
            assertTrue(verifiedWaterFilledRiver,
                    "Expected at least one submerged water-filled river chunk");

            // High-altitude precipitation guardrail (BiomeMixin):
            // windswept_hills (baseTemp=0.2) and meadow (baseTemp=0.5) drop below 0.15 at
            // Y=380 in vanilla
            // (so vanilla would return SNOW), whereas BiomeMixin forces RAIN; snowy_plains
            // (baseTemp=0.0) stays SNOW.
            Biome windsweptHills = registries.registryOrThrow(Registries.BIOME)
                    .getOrThrow(Biomes.WINDSWEPT_HILLS);
            Biome meadow = registries.registryOrThrow(Registries.BIOME).getOrThrow(Biomes.MEADOW);
            Biome snowyPlains = registries.registryOrThrow(Registries.BIOME)
                    .getOrThrow(Biomes.SNOWY_PLAINS);
            assertEquals(Biome.Precipitation.RAIN,
                    windsweptHills.getPrecipitationAt(new BlockPos(0, 380, 0)),
                    "BiomeMixin must prevent high-altitude snow in windswept_hills");
            assertEquals(Biome.Precipitation.RAIN, meadow.getPrecipitationAt(new BlockPos(0, 380, 0)),
                    "BiomeMixin must prevent high-altitude snow in meadow");
            assertEquals(Biome.Precipitation.SNOW, snowyPlains.getPrecipitationAt(new BlockPos(0, 380, 0)),
                    "BiomeMixin must preserve snow in snowy_plains");

            // Disjoint second-seed synthetic terrain robustness check (phase-shifted &
            // varied climate)
            LocalTerrainProvider.setTestHeightmapSupplier((i1, j1, i2,
                    j2) -> syntheticTerrainTile(i1 + 1777, j1 - 1333, i2 + 1777, j2 - 1333));
            Set<ResourceLocation> seed2Biomes = new HashSet<>();
            for (int gx = -2048; gx < 2048; gx += 16) {
                for (int gz = -2048; gz < 2048; gz += 16) {
                    for (int y : new int[] { -32, 64, 140, 260 }) {
                        Holder<Biome> b = biomeSource.getNoiseBiome(
                                QuartPos.fromBlock(gx), QuartPos.fromBlock(y),
                                QuartPos.fromBlock(gz), randomState.sampler());
                        if (b != null)
                            b.unwrapKey().ifPresent(k -> seed2Biomes.add(k.location()));
                    }
                }
            }
            long seed2Vanilla = seed2Biomes.stream().filter(id -> "minecraft".equals(id.getNamespace()))
                    .count();
            assertTrue(seed2Vanilla >= 50,
                    "Expected >=50 vanilla biomes on disjoint seed, got " + seed2Vanilla
                            + " (sample missing: " + vanillaSampleMissing(seed2Biomes) + ")");
            assertTrue(seed2Biomes
                    .contains(ResourceLocation.fromNamespaceAndPath("testpack", "alpine_tundra")));
            assertTrue(seed2Biomes
                    .contains(ResourceLocation.fromNamespaceAndPath("testpack", "redwood_forest")));
            assertTrue(seed2Biomes
                    .contains(ResourceLocation.fromNamespaceAndPath("testpack", "tropical_atoll")));
            LocalTerrainProvider.setTestHeightmapSupplier(DatapackCompatEvalTest::syntheticTerrainTile);
        } finally {
            loaded.resourceManager.close();
            deleteTree(syntheticDatapackRoot);
        }

        // 2. Verify WWOO-pattern 1-21-overlay pack.mcmeta + overworld.json biome &
        // surface_rule composition
        Path wwooPack = Files.createTempDirectory("td-wwoo-overlay-pack");
        writeJson(wwooPack.resolve("pack.mcmeta"), """
                {
                  "pack": {
                    "pack_format": 48,
                    "description": "WWOO overlay test pack"
                  },
                  "overlays": {
                    "entries": [
                      {
                        "formats": {"min_inclusive": 48, "max_inclusive": 48},
                        "directory": "1-21-overlay"
                      }
                    ]
                  }
                }
                """);
        writeJson(wwooPack.resolve("1-21-overlay/data/wwootest/worldgen/biome/canyon_mesa.json"), """
                {
                  "has_precipitation": false,
                  "temperature": 1.5,
                  "downfall": 0.0,
                  "effects": {
                    "sky_color": 7907327,
                    "fog_color": 12638463,
                    "water_color": 4159204,
                    "water_fog_color": 329011
                  },
                  "carvers": {},
                  "features": [[], [], [], [], [], [], [], [], [], []],
                  "spawners": {},
                  "spawn_costs": {}
                }
                """);
        writeJson(wwooPack.resolve(
                "1-21-overlay/data/minecraft/worldgen/multi_noise_biome_source_parameter_list/overworld.json"),
                """
                        {
                          "preset": "minecraft:overworld"
                        }
                        """);
        // Add wwootest:canyon_mesa via #minecraft:is_overworld AND custom surface rule
        // via minecraft:overworld noise_settings
        writeJson(wwooPack.resolve("1-21-overlay/data/minecraft/tags/worldgen/biome/is_overworld.json"), """
                {
                  "replace": false,
                  "values": ["wwootest:canyon_mesa"]
                }
                """);
        writeJson(wwooPack.resolve("1-21-overlay/data/minecraft/worldgen/noise_settings/overworld.json"),
                """
                        {
                          "sea_level": 63,
                          "disable_mob_generation": false,
                          "aquifers_enabled": true,
                          "ore_veins_enabled": true,
                          "legacy_random_source": false,
                          "default_block": {"Name": "minecraft:stone"},
                          "default_fluid": {"Name": "minecraft:water", "Properties": {"level": "0"}},
                          "noise": {"min_y": -64, "height": 384, "size_horizontal": 1, "size_vertical": 2},
                          "noise_router": {
                            "barrier": 0, "fluid_level_floodedness": 0, "fluid_level_spread": 0, "lava": 0,
                            "temperature": 0, "vegetation": 0, "continents": 0, "erosion": 0,
                            "depth": 0, "ridges": 0, "initial_density_without_jaggedness": 0, "final_density": 0,
                            "vein_toggle": 0, "vein_ridged": 0, "vein_gap": 0
                          },
                          "spawn_target": [],
                          "surface_rule": {
                            "type": "minecraft:condition",
                            "if_true": {"type": "minecraft:above_preliminary_surface"},
                            "then_run": {
                              "type": "minecraft:condition",
                              "if_true": {
                                "type": "minecraft:stone_depth",
                                "offset": 0,
                                "surface_type": "floor",
                                "add_surface_depth": false,
                                "secondary_depth_range": 0
                              },
                              "then_run": {
                                "type": "minecraft:condition",
                                "if_true": {
                                  "type": "minecraft:biome",
                                  "biome_is": ["wwootest:canyon_mesa"]
                                },
                                "then_run": {
                                  "type": "minecraft:block",
                                  "result_state": {"Name": "minecraft:orange_terracotta"}
                                }
                              }
                            }
                          }
                        }
                        """);
        writeJson(wwooPack.resolve("1-21-overlay/data/wwootest/worldgen/template_pool/canyon_shrine.json"), """
                {
                  "fallback": "minecraft:empty",
                  "elements": [
                    {
                      "weight": 1,
                      "element": {
                        "element_type": "minecraft:single_pool_element",
                        "projection": "rigid",
                        "location": "minecraft:village/desert/houses/desert_small_house_1",
                        "processors": "minecraft:empty"
                      }
                    }
                  ]
                }
                """);
        writeJson(wwooPack.resolve("1-21-overlay/data/wwootest/worldgen/structure/canyon_shrine.json"), """
                {
                  "type": "minecraft:jigsaw",
                  "biomes": ["wwootest:canyon_mesa"],
                  "step": "surface_structures",
                  "spawn_overrides": {},
                  "terrain_adaptation": "beard_thin",
                  "start_pool": "wwootest:canyon_shrine",
                  "size": 1,
                  "start_height": {"absolute": 0},
                  "project_start_to_heightmap": "WORLD_SURFACE_WG",
                  "max_distance_from_center": 64,
                  "use_expansion_hack": false
                }
                """);
        writeJson(wwooPack.resolve("1-21-overlay/data/wwootest/worldgen/structure_set/canyon_shrines.json"), """
                {
                  "structures": [
                    {"structure": "wwootest:canyon_shrine", "weight": 1}
                  ],
                  "placement": {
                    "type": "minecraft:random_spread",
                    "salt": 24681357,
                    "spacing": 10,
                    "separation": 3
                  }
                }
                """);

        LoadedPacks wwooLoaded = loadRegistriesWithPacks(List.of(modResourcesRoot, wwooPack));
        try {
            RegistryAccess.Frozen regs = wwooLoaded.registries;
            ResourceLocation canyonId = ResourceLocation.fromNamespaceAndPath("wwootest", "canyon_mesa");
            ResourceKey<Biome> canyonKey = ResourceKey.create(Registries.BIOME, canyonId);
            assertNotNull(regs.registryOrThrow(Registries.BIOME).get(canyonKey),
                    "1-21-overlay biome wwootest:canyon_mesa must load");

            WorldPreset tdPreset = regs.registryOrThrow(Registries.WORLD_PRESET).get(
                    ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc",
                            "terrain_diffusion"));
            LevelStem overworldStem = tdPreset.overworld().orElseThrow();
            NoiseBasedChunkGenerator generator = (NoiseBasedChunkGenerator) overworldStem.generator();
            BiomeSource biomeSource = generator.getBiomeSource();
            assertTrue(biomeSource.possibleBiomes().stream().anyMatch(h -> h.is(canyonKey)),
                    "Overlay biome must appear in possibleBiomes()");

            NoiseGeneratorSettings tdNoise = regs.registryOrThrow(Registries.NOISE_SETTINGS).getOrThrow(
                    ResourceKey.create(Registries.NOISE_SETTINGS,
                            ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc",
                                    "terrain_diffusion")));
            RandomState randomState = RandomState.create(tdNoise, regs.lookupOrThrow(Registries.NOISE),
                    12345L);
            LevelHeightAccessor heightAccessor = LevelHeightAccessor.create(
                    overworldStem.type().value().minY(), overworldStem.type().value().height());

            var foundCanyon = biomeSource.findBiomeHorizontal(
                    0, 80, 0, 2048, 32, h -> h.is(canyonKey), RandomSource.create(42L), true,
                    randomState.sampler());
            assertNotNull(foundCanyon, "Overlay custom biome wwootest:canyon_mesa must be located");

            BlockPos canyonPos = foundCanyon.getFirst();
            ChunkPos cp = new ChunkPos(canyonPos);
            ProtoChunk chunk = buildSurfaceProtoChunk(
                    generator, randomState, regs, heightAccessor, overworldStem.type().value(),
                    biomeSource, cp)
                    .chunk();

            boolean foundOrangeTerracotta = false;
            for (int lx = 0; lx < 16 && !foundOrangeTerracotta; lx++) {
                for (int lz = 0; lz < 16 && !foundOrangeTerracotta; lz++) {
                    int topY = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, lx, lz);
                    if (chunk.getBlockState(new BlockPos(cp.getMinBlockX() + lx, topY,
                            cp.getMinBlockZ() + lz))
                            .is(Blocks.ORANGE_TERRACOTTA)) {
                        foundOrangeTerracotta = true;
                    }
                }
            }
            assertTrue(foundOrangeTerracotta,
                    "NoiseBasedChunkGeneratorMixin must compose minecraft:overworld surface_rule onto wwootest:canyon_mesa");

            // Verify 1-21-overlay Structure + StructureSet scheduling & generation on
            // wwootest:canyon_mesa
            ChunkGeneratorStructureState wwooStructState = generator.createState(
                    regs.lookupOrThrow(Registries.STRUCTURE_SET), randomState, 12345L);
            wwooStructState.ensureStructuresGenerated();
            ResourceLocation shrineId = ResourceLocation.fromNamespaceAndPath("wwootest", "canyon_shrine");
            boolean shrineScheduled = wwooStructState.possibleStructureSets().stream()
                    .flatMap(ss -> ss.value().structures().stream())
                    .anyMatch(e -> e.structure().unwrapKey().map(k -> k.location().equals(shrineId))
                            .orElse(false));
            assertTrue(shrineScheduled, "1-21-overlay StructureSet wwootest:canyon_shrines must schedule");

            Structure shrine = regs.registryOrThrow(Registries.STRUCTURE).get(shrineId);
            assertNotNull(shrine, "1-21-overlay Structure wwootest:canyon_shrine must register");
            Path tmpLevel = Files.createTempDirectory("td-wwoo-struct");
            LevelStorageSource.LevelStorageAccess lvlAccess = LevelStorageSource.createDefault(tmpLevel)
                    .createAccess("wwoo");
            StructureTemplateManager tm = new StructureTemplateManager(
                    wwooLoaded.resourceManager, lvlAccess, DataFixers.getDataFixer(),
                    regs.lookupOrThrow(Registries.BLOCK));
            try {
                boolean shrineGenerated = false;
                for (int dx = -1; dx <= 1 && !shrineGenerated; dx++) {
                    for (int dz = -1; dz <= 1 && !shrineGenerated; dz++) {
                        StructureStart shrineStart = shrine.generate(
                                regs, generator, biomeSource, randomState, tm, 12345L,
                                new ChunkPos(cp.x + dx, cp.z + dz), 0, heightAccessor,
                                b -> shrine.biomes().contains(b));
                        if (shrineStart != null && shrineStart.isValid()
                                && !shrineStart.getPieces().isEmpty()) {
                            shrineGenerated = true;
                        }
                    }
                }
                assertTrue(shrineGenerated,
                        "1-21-overlay Structure wwootest:canyon_shrine must generate on wwootest:canyon_mesa");
            } finally {
                lvlAccess.close();
                deleteTree(tmpLevel);
            }
        } finally {
            wwooLoaded.resourceManager.close();
            deleteTree(wwooPack);
        }

        // 3. Verify explicit WWOO-style dimension/overworld.json multi_noise parameter
        // boxes (without #minecraft:is_overworld)
        Path wwooDimPack = Files.createTempDirectory("td-wwoo-dim-multinoise");
        writeJson(wwooDimPack.resolve("pack.mcmeta"), """
                {
                  "pack": {
                    "pack_format": 48,
                    "description": "WWOO dimension/overworld.json explicit multi_noise test"
                  },
                  "overlays": {
                    "entries": [
                      {
                        "formats": {"min_inclusive": 48, "max_inclusive": 48},
                        "directory": "1-21-overlay"
                      }
                    ]
                  }
                }
                """);
        writeJson(wwooDimPack.resolve("1-21-overlay/data/wwootest/worldgen/biome/obsidian_badlands.json"), """
                {
                  "has_precipitation": false,
                  "temperature": 1.6,
                  "downfall": 0.0,
                  "effects": {
                    "sky_color": 7907327,
                    "fog_color": 12638463,
                    "water_color": 4159204,
                    "water_fog_color": 329011
                  },
                  "carvers": {},
                  "features": [[], [], [], [], [], [], [], [], [], []],
                  "spawners": {},
                  "spawn_costs": {}
                }
                """);
        writeJson(wwooDimPack.resolve("1-21-overlay/data/minecraft/dimension/overworld.json"), """
                {
                  "type": "minecraft:overworld",
                  "generator": {
                    "type": "minecraft:noise",
                    "settings": "minecraft:overworld",
                    "biome_source": {
                      "type": "minecraft:multi_noise",
                      "biomes": [
                        {
                          "biome": "wwootest:obsidian_badlands",
                          "parameters": {
                            "temperature": [0.35, 1.0],
                            "humidity": [-1.0, 1.0],
                            "continentalness": [-1.2, 1.0],
                            "erosion": [-1.0, 1.0],
                            "weirdness": [-1.0, 1.0],
                            "depth": 0.0,
                            "offset": 0.0
                          }
                        },
                        {
                          "biome": "minecraft:plains",
                          "parameters": {
                            "temperature": [-1.0, 0.35],
                            "humidity": [-1.0, 1.0],
                            "continentalness": [-1.2, 1.0],
                            "erosion": [-1.0, 1.0],
                            "weirdness": [-1.0, 1.0],
                            "depth": 0.0,
                            "offset": 0.0
                          }
                        }
                      ]
                    }
                  }
                }
                """);
        writeJson(wwooDimPack.resolve("1-21-overlay/data/minecraft/worldgen/noise_settings/overworld.json"),
                """
                        {
                          "sea_level": 63,
                          "disable_mob_generation": false,
                          "aquifers_enabled": true,
                          "ore_veins_enabled": true,
                          "legacy_random_source": false,
                          "default_block": {"Name": "minecraft:stone"},
                          "default_fluid": {"Name": "minecraft:water", "Properties": {"level": "0"}},
                          "noise": {"min_y": -64, "height": 384, "size_horizontal": 1, "size_vertical": 2},
                          "noise_router": {
                            "barrier": 0, "fluid_level_floodedness": 0, "fluid_level_spread": 0, "lava": 0,
                            "temperature": 0, "vegetation": 0, "continents": 0, "erosion": 0,
                            "depth": 0, "ridges": 0, "initial_density_without_jaggedness": 0, "final_density": 0,
                            "vein_toggle": 0, "vein_ridged": 0, "vein_gap": 0
                          },
                          "spawn_target": [],
                          "surface_rule": {
                            "type": "minecraft:condition",
                            "if_true": {"type": "minecraft:above_preliminary_surface"},
                            "then_run": {
                              "type": "minecraft:condition",
                              "if_true": {
                                "type": "minecraft:stone_depth",
                                "offset": 0,
                                "surface_type": "floor",
                                "add_surface_depth": false,
                                "secondary_depth_range": 0
                              },
                              "then_run": {
                                "type": "minecraft:condition",
                                "if_true": {
                                  "type": "minecraft:biome",
                                  "biome_is": ["wwootest:obsidian_badlands"]
                                },
                                "then_run": {
                                  "type": "minecraft:block",
                                  "result_state": {"Name": "minecraft:black_terracotta"}
                                }
                              }
                            }
                          }
                        }
                        """);

        // A second explicit pack reverses the temperature boxes, so the same probe must
        // resolve to plains in world B while remaining obsidian_badlands in world A.
        Path secondExplicitPack = Files.createTempDirectory("td-wwoo-dim-multinoise-second");
        Files.copy(wwooDimPack.resolve("pack.mcmeta"), secondExplicitPack.resolve("pack.mcmeta"));
        Path secondBiomeFile = secondExplicitPack.resolve(
                "1-21-overlay/data/wwootest/worldgen/biome/obsidian_badlands.json");
        Files.createDirectories(secondBiomeFile.getParent());
        Files.copy(wwooDimPack.resolve("1-21-overlay/data/wwootest/worldgen/biome/obsidian_badlands.json"),
                secondBiomeFile);
        Path secondDimensionFile = secondExplicitPack.resolve(
                "1-21-overlay/data/minecraft/dimension/overworld.json");
        Files.createDirectories(secondDimensionFile.getParent());
        String secondDimensionJson = Files.readString(
                wwooDimPack.resolve("1-21-overlay/data/minecraft/dimension/overworld.json"))
                .replace("\"temperature\": [0.35, 1.0]", "\"temperature\": [-1.0, 0.0]")
                .replace("\"temperature\": [-1.0, 0.35]", "\"temperature\": [0.0, 1.0]");
        Files.writeString(secondDimensionFile, secondDimensionJson, StandardCharsets.UTF_8);

        LoadedPacks obsLoaded = loadRegistriesWithPacks(List.of(modResourcesRoot, wwooDimPack));
        try {
            // Verify MinecraftServerMixin (@Inject createLevels) transformed
            // MinecraftServer cleanly under Fabric Mixin
            boolean hasCreateLevelsInject = Arrays.stream(MinecraftServer.class.getDeclaredMethods())
                    .anyMatch(m -> m.getName().contains("applyDatapackBiomeClimateOverrides"));
            assertTrue(hasCreateLevelsInject,
                    "MinecraftServerMixin must inject applyDatapackBiomeClimateOverrides onto MinecraftServer.createLevels");

            assertTrue(TerrainDiffusionBiomeSource.applyDatapackMultiNoiseOverride(
                    obsLoaded.resourceManager, obsLoaded.registries),
                    "applyDatapackMultiNoiseOverride must parse 1-21-overlay dimension/overworld.json");

            RegistryAccess.Frozen regs = obsLoaded.registries;
            ResourceKey<Biome> obsKey = ResourceKey.create(
                    Registries.BIOME,
                    ResourceLocation.fromNamespaceAndPath("wwootest", "obsidian_badlands"));
            WorldPreset tdPreset = regs.registryOrThrow(Registries.WORLD_PRESET).get(
                    ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc",
                            "terrain_diffusion"));
            LevelStem overworldStem = tdPreset.overworld().orElseThrow();
            NoiseBasedChunkGenerator generator = (NoiseBasedChunkGenerator) overworldStem.generator();
            BiomeSource biomeSource = generator.getBiomeSource();
            assertTrue(biomeSource.possibleBiomes().stream().anyMatch(h -> h.is(obsKey)),
                    "dimension/overworld.json biome wwootest:obsidian_badlands must enter possibleBiomes() without #is_overworld");

            NoiseGeneratorSettings tdNoise = regs.registryOrThrow(Registries.NOISE_SETTINGS).getOrThrow(
                    ResourceKey.create(Registries.NOISE_SETTINGS,
                            ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc",
                                    "terrain_diffusion")));
            RandomState randomState = RandomState.create(tdNoise, regs.lookupOrThrow(Registries.NOISE),
                    12345L);
            LevelHeightAccessor heightAccessor = LevelHeightAccessor.create(
                    overworldStem.type().value().minY(), overworldStem.type().value().height());

            var foundObs = biomeSource.findBiomeHorizontal(
                    0, 80, 0, 2048, 32, h -> h.is(obsKey), RandomSource.create(42L), true,
                    randomState.sampler());
            assertNotNull(foundObs,
                    "wwootest:obsidian_badlands must be located via explicit multi_noise parameters");

            ChunkPos cp = new ChunkPos(foundObs.getFirst());
            ProtoChunk chunk = buildSurfaceProtoChunk(
                    generator, randomState, regs, heightAccessor, overworldStem.type().value(),
                    biomeSource, cp)
                    .chunk();

            boolean foundBlackTerracotta = false;
            for (int lx = 0; lx < 16 && !foundBlackTerracotta; lx++) {
                for (int lz = 0; lz < 16 && !foundBlackTerracotta; lz++) {
                    int topY = chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, lx, lz);
                    if (chunk.getBlockState(new BlockPos(cp.getMinBlockX() + lx, topY,
                            cp.getMinBlockZ() + lz))
                            .is(Blocks.BLACK_TERRACOTTA)) {
                        foundBlackTerracotta = true;
                    }
                }
            }
            assertTrue(foundBlackTerracotta,
                    "dimension/overworld.json custom biome must receive composed black_terracotta surface");

            // A later live world without explicit climate boxes must neither inherit the
            // prior pack's
            // override nor disturb the first live world's per-instance override.
            LoadedPacks cleanLoaded = loadRegistriesWithPacks(List.of(modResourcesRoot));
            try {
                assertFalse(TerrainDiffusionBiomeSource.applyDatapackMultiNoiseOverride(
                        cleanLoaded.resourceManager, cleanLoaded.registries),
                        "A clean world must not inherit the previous pack's explicit multi_noise override");
                WorldPreset cleanPreset = cleanLoaded.registries
                        .registryOrThrow(Registries.WORLD_PRESET).get(
                                ResourceLocation.fromNamespaceAndPath(
                                        "terrain-diffusion-mc",
                                        "terrain_diffusion"));
                BiomeSource cleanBiomeSource = cleanPreset.overworld().orElseThrow().generator()
                        .getBiomeSource();
                assertFalse(cleanBiomeSource.possibleBiomes().stream()
                        .anyMatch(h -> h.unwrapKey()
                                .map(k -> k.location().equals(obsKey.location()))
                                .orElse(false)),
                        "The previous world's explicit biome must not leak into a clean world's possibleBiomes()");

                Holder<Biome> firstWorldBiomeAfterCleanApply = biomeSource.getNoiseBiome(
                        QuartPos.fromBlock(foundObs.getFirst().getX()),
                        QuartPos.fromBlock(foundObs.getFirst().getY()),
                        QuartPos.fromBlock(foundObs.getFirst().getZ()),
                        randomState.sampler());
                boolean firstWorldLostExplicitBiome = !firstWorldBiomeAfterCleanApply.is(obsKey);
                System.out.println("MULTI_WORLD_OVERRIDE_CROSS_TALK first_world_lost_explicit_biome="
                        + firstWorldLostExplicitBiome);
                assertFalse(firstWorldLostExplicitBiome,
                        "Applying a clean pack to a second live world must not strip the first world's explicit multi_noise override");
            } finally {
                cleanLoaded.resourceManager.close();
            }

            LoadedPacks secondExplicitLoaded = loadRegistriesWithPacks(
                    List.of(modResourcesRoot, secondExplicitPack));
            try {
                assertTrue(TerrainDiffusionBiomeSource.applyDatapackMultiNoiseOverride(
                        secondExplicitLoaded.resourceManager, secondExplicitLoaded.registries),
                        "The second live world must load its own explicit multi_noise boxes");
                RegistryAccess.Frozen secondRegs = secondExplicitLoaded.registries;
                ResourceKey<Biome> secondObsKey = ResourceKey.create(
                        Registries.BIOME,
                        ResourceLocation.fromNamespaceAndPath("wwootest", "obsidian_badlands"));
                WorldPreset secondPreset = secondRegs.registryOrThrow(Registries.WORLD_PRESET).get(
                        ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc",
                                "terrain_diffusion"));
                BiomeSource secondBiomeSource = secondPreset.overworld().orElseThrow().generator()
                        .getBiomeSource();
                assertTrue(secondBiomeSource.possibleBiomes().stream()
                        .anyMatch(h -> h.is(secondObsKey)),
                        "The second world must expose the custom biome from its own explicit list");

                NoiseGeneratorSettings secondNoise = secondRegs
                        .registryOrThrow(Registries.NOISE_SETTINGS).getOrThrow(
                                ResourceKey.create(Registries.NOISE_SETTINGS,
                                        ResourceLocation.fromNamespaceAndPath(
                                                "terrain-diffusion-mc",
                                                "terrain_diffusion")));
                RandomState secondRandomState = RandomState.create(
                        secondNoise, secondRegs.lookupOrThrow(Registries.NOISE), 12345L);
                int probeQx = QuartPos.fromBlock(foundObs.getFirst().getX());
                int probeQy = QuartPos.fromBlock(foundObs.getFirst().getY());
                int probeQz = QuartPos.fromBlock(foundObs.getFirst().getZ());
                Holder<Biome> firstAfterSecondExplicit = biomeSource.getNoiseBiome(
                        probeQx, probeQy, probeQz, randomState.sampler());
                Holder<Biome> secondAtFirstProbe = secondBiomeSource.getNoiseBiome(
                        probeQx, probeQy, probeQz, secondRandomState.sampler());
                assertTrue(firstAfterSecondExplicit.is(obsKey),
                        "Applying a second explicit list must not replace the first world's biome parameters");
                assertTrue(secondAtFirstProbe.is(Biomes.PLAINS),
                        "The same warm coordinate must follow the second world's reversed explicit boxes");
                System.out.println(
                        "MULTI_WORLD_EXPLICIT_OVERRIDE_ISOLATION first_world=obsidian_badlands"
                                + " second_world="
                                + secondAtFirstProbe.unwrapKey()
                                        .map(k -> k.location().toString())
                                        .orElse("unbound"));
            } finally {
                secondExplicitLoaded.resourceManager.close();
            }

            // Verify Registries.LEVEL_STEM alone (without WORLD_PRESET, matching
            // MinecraftServer.createLevels)
            // receives per-instance multi_noise overrides.
            TerrainDiffusionBiomeSource stemSource = new TerrainDiffusionBiomeSource(
                    regs.lookupOrThrow(Registries.BIOME),
                    regs.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST),
                    regs.lookupOrThrow(Registries.NOISE_SETTINGS));
            assertFalse(stemSource.possibleBiomes().stream().anyMatch(h -> h.is(obsKey)),
                    "Fresh LEVEL_STEM biome source must not carry any prior explicit override");
            Holder<NoiseGeneratorSettings> tdNoiseHolder = regs.registryOrThrow(Registries.NOISE_SETTINGS)
                    .getHolderOrThrow(ResourceKey.create(Registries.NOISE_SETTINGS,
                            ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc",
                                    "terrain_diffusion")));
            MappedRegistry<LevelStem> stemRegistry = new MappedRegistry<>(Registries.LEVEL_STEM,
                    Lifecycle.stable());
            stemRegistry.register(LevelStem.OVERWORLD,
                    new LevelStem(overworldStem.type(),
                            new NoiseBasedChunkGenerator(stemSource, tdNoiseHolder)),
                    RegistrationInfo.BUILT_IN);
            stemRegistry.freeze();
            RegistryAccess.Frozen stemOnlyAccess = new RegistryAccess.ImmutableRegistryAccess(
                    Stream.concat(
                            regs.registries().filter(e -> !e.key()
                                    .equals(Registries.LEVEL_STEM)
                                    && !e.key().equals(Registries.WORLD_PRESET)),
                            Stream.of(new RegistryAccess.RegistryEntry<>(
                                    Registries.LEVEL_STEM, stemRegistry))))
                    .freeze();
            assertTrue(TerrainDiffusionBiomeSource.applyDatapackMultiNoiseOverride(
                    obsLoaded.resourceManager, stemOnlyAccess),
                    "applyDatapackMultiNoiseOverride must apply to Registries.LEVEL_STEM entries");
            assertTrue(stemSource.possibleBiomes().stream().anyMatch(h -> h.is(obsKey)),
                    "LEVEL_STEM biome source must receive wwootest:obsidian_badlands without WORLD_PRESET");
        } finally {
            obsLoaded.resourceManager.close();
            deleteTree(wwooDimPack);
            deleteTree(secondExplicitPack);
        }
    }
}
