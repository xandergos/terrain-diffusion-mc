package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.pipeline.BiomeNeighborhood;
import com.github.xandergos.terraindiffusionmc.pipeline.CoarseQueryContext;
import com.github.xandergos.terraindiffusionmc.pipeline.FastNoiseLite;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.CoarseSample;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.github.xandergos.terraindiffusionmc.pipeline.WorldPipeline;
import com.github.xandergos.terraindiffusionmc.pipeline.WorldPipelineModelConfig;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.tags.BiomeTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.SurfaceRules;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * {@link BiomeSource} backed by Terrain Diffusion heightmaps and climate
 * outputs, mapping terrain
 * features into Minecraft's 6D multi-noise climate space so vanilla and
 * datapack biomes both work.
 */
public class TerrainDiffusionBiomeSource extends BiomeSource {

    // =========================================================================
    // Constants: biome keys, codec, noise generators & thresholds
    // =========================================================================

    private static final ResourceKey<Biome> FOREST_SPARSE = ResourceKey.create(
            Registries.BIOME, ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc", "forest_sparse"));
    private static final ResourceKey<Biome> TAIGA_SPARSE = ResourceKey.create(
            Registries.BIOME, ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc", "taiga_sparse"));
    private static final ResourceKey<Biome> SNOWY_TAIGA_SPARSE = ResourceKey.create(
            Registries.BIOME, ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc", "snowy_taiga_sparse"));
    private static final List<ResourceKey<Biome>> MOD_SPARSE_BIOMES = List.of(
            FOREST_SPARSE, TAIGA_SPARSE, SNOWY_TAIGA_SPARSE);

    public static final MapCodec<TerrainDiffusionBiomeSource> CODEC = RecordCodecBuilder.mapCodec((instance) -> instance
            .group(
                    RegistryOps.retrieveGetter(Registries.BIOME),
                    RegistryOps.retrieveGetter(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST),
                    RegistryOps.retrieveGetter(Registries.NOISE_SETTINGS))
            .apply(instance, instance.stable(TerrainDiffusionBiomeSource::new)));

    // Climate noise profiles matching vanilla 1.21.1 NoiseData + NoiseRouterData
    // effective
    // block-space base frequencies: xz_scale (0.25) * 2^firstOctave =
    // 2^(firstOctave - 2).
    // - scale == 1: vanilla Normal preset (temp -10 -> 1/4096, veg -8 -> 1/1024,
    // cont -9 -> 1/2048, erosion -9 -> 1/2048, ridge/weirdness -7 -> 1/512).
    // - scale >= 2: vanilla Large Biomes preset (firstOctave shifted by -2, i.e. 4x
    // wavelength
    // for temp/veg/cont/erosion).
    // Note (mod-specific deviations from vanilla at scale >= 2):
    // - Vanilla does NOT scale RIDGE in Large Biomes, but keeping weirdness at
    // 1/512 produces
    // narrow highland PV rings in upsampled worlds; we scale weirdness 2x to 1/1024
    // at scale >= 2.
    // - Vanilla has no extra custom-biome selector noises; customRegion/customPick
    // are scaled
    // 4x at scale >= 2 so datapack biomes added outside multi_noise do not fragment
    // into micro-patches.
    private static final ClimateNoiseProfile NORMAL_NOISE_PROFILE = new ClimateNoiseProfile(
            makeFnl(10101, 1f / 4096f, 3),
            makeFnl(20202, 1f / 1024f, 2),
            makeFnl(30303, 1f / 2048f, 3),
            makeFnl(40404, 1f / 2048f, 3),
            makeFnl(50505, 1f / 512f, 3),
            makeFnl(70707, 1f / 1024f, 3),
            makeFnl(80808, 1f / 512f, 2));
    private static final ClimateNoiseProfile LARGE_BIOMES_NOISE_PROFILE = new ClimateNoiseProfile(
            makeFnl(10101, 1f / 16384f, 3),
            makeFnl(20202, 1f / 4096f, 2),
            makeFnl(30303, 1f / 8192f, 3),
            makeFnl(40404, 1f / 8192f, 3),
            makeFnl(50505, 1f / 1024f, 3),
            makeFnl(70707, 1f / 4096f, 3),
            makeFnl(80808, 1f / 2048f, 2));
    private static final FastNoiseLite CAVE_NOISE = makeFnl(60606, 1f / 180f, 2);

    private static final float VALLEY_MIN_ABS_WEIRDNESS = 0.065f;

    private static final short DEEP_OCEAN_MAX_ELEV_METERS = -260;
    private static final short ALPINE_MIN_ELEV_METERS = 2000;
    private static final short HIGHLAND_MIN_ELEV_METERS = 650;
    private static final short SWAMP_MAX_ELEV_METERS = 170;
    private static final float SWAMP_MAX_SLOPE = 0.14f;
    private static final float SWAMP_MIN_TEMP = -0.45f;
    private static final float SWAMP_MIN_HUMIDITY = 0.10f;
    private static final float SWAMP_HUMID_BOOST_THRESHOLD = 0.35f;
    private static final float NO_CLIMATE_SEA_LEVEL_TEMP = 0.12f;
    private static final short NO_CLIMATE_LAPSE_START_ELEV_METERS = 100;
    private static final float NO_CLIMATE_LAPSE_SPAN_METERS = 2400.0f;
    private static final float NO_CLIMATE_LAPSE_DROP = 0.85f;
    private static final short WINDSWEPT_MIN_ELEV_METERS = 150;
    private static final float COAST_CONTINENTALNESS = -0.15f;
    private static final float STONY_SHORE_SLOPE_THRESHOLD = 0.22f;
    private static final float WEIRDNESS_SCALE = 2.35f;
    private static final float WEIRDNESS_LIMIT = 0.95f;

    private static final int CAVE_MIN_BELOW_SURFACE = 24;
    private static final int CAVE_MAX_Y = 52;
    private static final int DEEP_DARK_MAX_Y = -16;
    private static final int DEEP_DARK_MIN_BELOW_SURFACE = 40;
    private static final float DEEP_DARK_CAVE_NOISE_THRESHOLD = 0.08f;
    private static final float DEEP_DARK_EROSION_THRESHOLD = -0.35f;

    private static final float CUSTOM_REGION_NOISE_THRESHOLD = 0.18f;
    private static final short CUSTOM_MOUNTAIN_MIN_ELEV_METERS = 1200;
    private static final float CUSTOM_MOUNTAIN_MIN_SLOPE = 0.45f;

    private static final int LOCATE_MAX_TILES = Integer.getInteger("terraindiffusion.locateMaxTiles", 256);
    private static final int LOCATE_MAX_COARSE_TILES = Integer.getInteger("terraindiffusion.locateMaxCoarseTiles", 9);
    private static final int LOCATE_MIN_Y = -64;
    private static final int LOCATE_MAX_Y = 320;

    // =========================================================================
    // Public & internal value types
    // =========================================================================

    /**
     * Result of evaluating Terrain Diffusion inputs through
     * {@link TerrainDiffusionBiomeSource}
     * at a single block position, including intermediate Minecraft multi-noise
     * climate coordinates.
     */
    public record BiomeClimateSample(
            Holder<Biome> biome,
            ResourceLocation biomeId,
            int surfaceY,
            float temperature,
            float humidity,
            float continentalness,
            float erosion,
            float depth,
            float weirdness,
            float slope,
            float tempC,
            float precip,
            short elevMeters,
            boolean hasClimate) {
    }

    private record CustomBiomeEntry(
            Holder<Biome> holder,
            float targetTemp,
            boolean hasPrecipitation,
            boolean isOcean,
            boolean isBeach,
            boolean isMountain) {
    }

    private record ResolvedState(
            Climate.ParameterList<Holder<Biome>> overworldParameters,
            List<Holder<Biome>> possibleBiomes,
            Set<Holder<Biome>> possibleBiomeSet,
            List<CustomBiomeEntry> extraCustomBiomes,
            Holder<Biome> fallbackBiome,
            SurfaceRules.RuleSource overworldSurfaceRule) {
    }

    private record ClimateNoiseProfile(
            FastNoiseLite tempJitter,
            FastNoiseLite humidity,
            FastNoiseLite continent,
            FastNoiseLite erosion,
            FastNoiseLite weirdness,
            FastNoiseLite customRegion,
            FastNoiseLite customPick) {
    }

    private record BaseClimate(float temperature, float humidity) {
    }

    private record TerrainShape(float continentalness, float erosion, float weirdness) {
    }

    private record CaveAdjustedClimate(float humidity, float continentalness, float erosion, float depth) {
    }

    // =========================================================================
    // Fields & constructors
    // =========================================================================

    private final HolderGetter<Biome> biomeLookup;
    private final HolderGetter<MultiNoiseBiomeSourceParameterList> parameterListLookup;
    private final HolderGetter<NoiseGeneratorSettings> noiseSettingsLookup;
    private volatile Climate.ParameterList<Holder<Biome>> datapackOverworldOverride;
    private volatile ResolvedState resolvedState;
    private volatile Climate.ParameterList<Holder<Biome>> lastAppliedOverride;

    public TerrainDiffusionBiomeSource(HolderGetter<Biome> biomeLookup) {
        this(biomeLookup, null, null);
    }

    public TerrainDiffusionBiomeSource(
            HolderGetter<Biome> biomeLookup,
            HolderGetter<MultiNoiseBiomeSourceParameterList> parameterListLookup) {
        this(biomeLookup, parameterListLookup, null);
    }

    public TerrainDiffusionBiomeSource(
            HolderGetter<Biome> biomeLookup,
            HolderGetter<MultiNoiseBiomeSourceParameterList> parameterListLookup,
            HolderGetter<NoiseGeneratorSettings> noiseSettingsLookup) {
        this.biomeLookup = biomeLookup;
        this.parameterListLookup = parameterListLookup;
        this.noiseSettingsLookup = noiseSettingsLookup;
    }

    // =========================================================================
    // BiomeSource contract
    // =========================================================================

    @Override
    protected MapCodec<? extends BiomeSource> codec() {
        return CODEC;
    }

    public SurfaceRules.RuleSource getOverworldSurfaceRule() {
        return ensureResolved().overworldSurfaceRule();
    }

    @Override
    public Set<Holder<Biome>> possibleBiomes() {
        return ensureResolved().possibleBiomeSet();
    }

    @Override
    protected Stream<Holder<Biome>> collectPossibleBiomes() {
        return ensureResolved().possibleBiomes().stream();
    }

    @Override
    public Set<Holder<Biome>> getBiomesWithin(int x, int y, int z, int radius, Climate.Sampler sampler) {
        if (!CoarseQueryContext.isActive()) {
            return super.getBiomesWithin(x, y, z, radius, sampler);
        }
        int minQx = QuartPos.fromBlock(x - radius);
        int minQy = QuartPos.fromBlock(y - radius);
        int minQz = QuartPos.fromBlock(z - radius);
        int maxQx = QuartPos.fromBlock(x + radius);
        int maxQy = QuartPos.fromBlock(y + radius);
        int maxQz = QuartPos.fromBlock(z + radius);
        int step = Math.max(1, Math.min(4, Math.max(maxQx - minQx, maxQz - minQz)));
        Set<Holder<Biome>> result = new HashSet<>();
        for (int qz = minQz; qz <= maxQz; qz += step) {
            for (int qx = minQx; qx <= maxQx; qx += step) {
                for (int qy = minQy; qy <= maxQy; qy += step) {
                    result.add(this.getNoiseBiome(qx, qy, qz, sampler));
                }
            }
        }
        result.add(this.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(y), QuartPos.fromBlock(z), sampler));
        return result;
    }

    @Override
    public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler noise) {
        ResolvedState state = ensureResolved();
        int blockX = QuartPos.toBlock(x);
        int blockY = QuartPos.toBlock(y);
        int blockZ = QuartPos.toBlock(z);

        int tileSize = TerrainDiffusionConfig.tileSize();
        int tileShift = Integer.numberOfTrailingZeros(tileSize);
        int blockStartX = (blockX >> tileShift) << tileShift;
        int blockStartZ = (blockZ >> tileShift) << tileShift;

        CoarseQueryContext coarseCtx = CoarseQueryContext.current();
        if (coarseCtx != null) {
            HeightmapData cached = LocalTerrainProvider.getCachedHeightmap(
                    blockStartZ, blockStartX, blockStartZ + tileSize, blockStartX + tileSize);
            if (cached != null && cached.heightmap != null) {
                return classifyFromHeightmap(state, cached, blockStartX, blockStartZ, blockX, blockY, blockZ);
            }
            CoarseSample sample = coarseCtx.sampleCoarseAtBlock(blockX, blockZ);
            if (sample == null) {
                return state.fallbackBiome();
            }
            return classifyFromCoarse(state, blockX, blockY, blockZ, sample);
        }

        HeightmapData data = LocalTerrainProvider.getInstance()
                .fetchHeightmap(blockStartZ, blockStartX, blockStartZ + tileSize, blockStartX + tileSize);
        if (data == null || data.heightmap == null) {
            return state.fallbackBiome();
        }
        return classifyFromHeightmap(state, data, blockStartX, blockStartZ, blockX, blockY, blockZ);
    }

    private static Holder<Biome> classifyFromCoarse(
            ResolvedState state, int blockX, int blockY, int blockZ, CoarseSample sample) {
        boolean nearOcean = isCoarseNearOcean(blockX, blockZ, sample.elevMeters());
        return sampleAtBlock(state, blockX, blockY, blockZ,
                sample.elevMeters(), 0.0f,
                sample.tempC(), sample.precip(), true, nearOcean).biome();
    }

    private static boolean isCoarseNearOcean(int blockX, int blockZ, short elevMeters) {
        if (!BiomeNeighborhood.isCoastalElevation(elevMeters)) {
            return false;
        }
        int[] coarseCoords = LocalTerrainProvider.blockToCoarseCoords(blockX, blockZ);
        int ci = coarseCoords[0];
        int cj = coarseCoords[1];
        return isCachedCoarseOcean(ci - 1, cj)
                || isCachedCoarseOcean(ci + 1, cj)
                || isCachedCoarseOcean(ci, cj - 1)
                || isCachedCoarseOcean(ci, cj + 1);
    }

    private static boolean isCachedCoarseOcean(int ci, int cj) {
        CoarseSample neighbor = LocalTerrainProvider.getCachedCoarseSample(ci, cj);
        return neighbor != null && neighbor.elevMeters() < 0;
    }

    // =========================================================================
    // Registry resolution & datapack override hooks
    // =========================================================================

    /**
     * Updates this biome source's explicit {@code multi_noise} parameter override.
     * Expected to run during server startup (at the head of
     * {@code MinecraftServer.createLevels})
     * before worldgen worker threads begin querying {@link #getNoiseBiome}.
     */
    public void setDatapackMultiNoiseOverride(Climate.ParameterList<Holder<Biome>> override) {
        synchronized (this) {
            this.datapackOverworldOverride = override;
            this.resolvedState = null;
            this.lastAppliedOverride = null;
        }
    }

    /**
     * Reads explicit multi_noise biome parameter lists from a datapack's
     * {@code dimension/overworld.json} (or
     * {@code worldgen/world_preset/normal.json})
     * and applies them to {@link TerrainDiffusionBiomeSource} instances inside
     * {@code registries}.
     */
    public static boolean applyDatapackMultiNoiseOverride(
            ResourceManager resourceManager,
            HolderLookup.Provider registries) {
        return DatapackMultiNoiseOverrideLoader.apply(resourceManager, registries, null);
    }

    /**
     * Reads explicit multi_noise biome parameter lists from a datapack and applies
     * them to
     * {@code registries} (and optionally a directly constructed {@code target}
     * source).
     */
    public static boolean applyDatapackMultiNoiseOverride(
            ResourceManager resourceManager,
            HolderLookup.Provider registries,
            TerrainDiffusionBiomeSource target) {
        return DatapackMultiNoiseOverrideLoader.apply(resourceManager, registries, target);
    }

    private ResolvedState ensureResolved() {
        Climate.ParameterList<Holder<Biome>> override = datapackOverworldOverride;
        ResolvedState state = this.resolvedState;
        if (state != null && this.lastAppliedOverride == override) {
            return state;
        }
        synchronized (this) {
            override = datapackOverworldOverride;
            state = this.resolvedState;
            if (state != null && this.lastAppliedOverride == override) {
                return state;
            }
            state = buildResolvedState(override);
            this.lastAppliedOverride = override;
            this.resolvedState = state;
            return state;
        }
    }

    private static boolean isExcludedBiome(Holder<Biome> holder) {
        return holder != null && (holder.is(Biomes.RIVER)
                || holder.is(Biomes.FROZEN_RIVER)
                || holder.is(Biomes.MUSHROOM_FIELDS)
                || holder.is(BiomeTags.IS_RIVER));
    }

    private ResolvedState buildResolvedState(Climate.ParameterList<Holder<Biome>> override) {
        Climate.ParameterList<Holder<Biome>> rawParams = resolveOverworldParameterList(override);
        List<Pair<Climate.ParameterPoint, Holder<Biome>>> filteredEntries = new ArrayList<>();
        Map<ResourceKey<Biome>, Holder<Biome>> possibleByKey = new LinkedHashMap<>();
        Set<ResourceKey<Biome>> paramKeys = new LinkedHashSet<>();

        for (Pair<Climate.ParameterPoint, Holder<Biome>> entry : rawParams.values()) {
            Holder<Biome> holder = entry.getSecond();
            if (isExcludedBiome(holder)) {
                continue;
            }
            filteredEntries.add(entry);
            holder.unwrapKey().ifPresent(key -> {
                paramKeys.add(key);
                possibleByKey.putIfAbsent(key, holder);
            });
        }

        List<CustomBiomeEntry> extraCustom = collectExtraCustomBiomes(override, paramKeys, possibleByKey);
        for (ResourceKey<Biome> sparseKey : MOD_SPARSE_BIOMES) {
            biomeLookup.get(sparseKey)
                    .filter(ref -> !isExcludedBiome(ref))
                    .ifPresent(ref -> possibleByKey.putIfAbsent(sparseKey, ref));
        }

        Holder<Biome> fallback = biomeLookup.get(Biomes.PLAINS)
                .filter(ref -> !isExcludedBiome(ref))
                .<Holder<Biome>>map(ref -> ref)
                .orElseGet(() -> possibleByKey.values().stream().findFirst().orElse(null));

        Climate.ParameterList<Holder<Biome>> params;
        if (!filteredEntries.isEmpty()) {
            params = new Climate.ParameterList<>(filteredEntries);
        } else {
            if (fallback == null) {
                throw new IllegalStateException("No non-excluded overworld biomes available");
            }
            fallback.unwrapKey().ifPresent(key -> possibleByKey.putIfAbsent(key, fallback));
            Climate.Parameter fullRange = Climate.Parameter.span(-2.0f, 2.0f);
            Climate.ParameterPoint fullPoint = Climate.parameters(
                    fullRange, fullRange, fullRange, fullRange, fullRange, fullRange, 0.0f);
            params = new Climate.ParameterList<>(List.of(Pair.of(fullPoint, fallback)));
        }

        SurfaceRules.RuleSource overworldRule = noiseSettingsLookup != null
                ? noiseSettingsLookup.get(NoiseGeneratorSettings.OVERWORLD)
                        .map(ref -> ref.value().surfaceRule())
                        .orElse(null)
                : null;

        List<Holder<Biome>> possibleList = List.copyOf(possibleByKey.values());
        return new ResolvedState(
                params, possibleList, Set.copyOf(possibleList), List.copyOf(extraCustom), fallback, overworldRule);
    }

    private List<CustomBiomeEntry> collectExtraCustomBiomes(
            Climate.ParameterList<Holder<Biome>> override,
            Set<ResourceKey<Biome>> paramKeys,
            Map<ResourceKey<Biome>, Holder<Biome>> possibleByKey) {
        List<CustomBiomeEntry> extraCustom = new ArrayList<>();
        Optional<HolderSet.Named<Biome>> overworldTag = biomeLookup.get(BiomeTags.IS_OVERWORLD);
        if (overworldTag.isEmpty()) {
            return extraCustom;
        }
        for (Holder<Biome> holder : overworldTag.get()) {
            if (isExcludedBiome(holder)) {
                continue;
            }
            Optional<ResourceKey<Biome>> keyOpt = holder.unwrapKey();
            if (keyOpt.isEmpty()) {
                continue;
            }
            ResourceKey<Biome> key = keyOpt.get();
            possibleByKey.putIfAbsent(key, holder);
            if (override == null && !paramKeys.contains(key) && !MOD_SPARSE_BIOMES.contains(key)) {
                extraCustom.add(toCustomEntry(holder));
            }
        }
        return extraCustom;
    }

    private Climate.ParameterList<Holder<Biome>> resolveOverworldParameterList(
            Climate.ParameterList<Holder<Biome>> override) {
        if (override != null) {
            return override;
        }
        if (parameterListLookup != null) {
            Optional<Holder.Reference<MultiNoiseBiomeSourceParameterList>> holder = parameterListLookup
                    .get(MultiNoiseBiomeSourceParameterLists.OVERWORLD);
            if (holder.isPresent()) {
                return holder.get().value().parameters();
            }
        }
        return new MultiNoiseBiomeSourceParameterList(
                MultiNoiseBiomeSourceParameterList.Preset.OVERWORLD, biomeLookup).parameters();
    }

    private static CustomBiomeEntry toCustomEntry(Holder<Biome> holder) {
        Biome biome = holder.value();
        return new CustomBiomeEntry(
                holder,
                mapMcTempToMultiNoise(biome.getBaseTemperature()),
                biome.hasPrecipitation(),
                holder.is(BiomeTags.IS_OCEAN) || holder.is(BiomeTags.IS_DEEP_OCEAN),
                holder.is(BiomeTags.IS_BEACH),
                holder.is(BiomeTags.IS_MOUNTAIN));
    }

    private static float mapMcTempToMultiNoise(float mcTemp) {
        if (mcTemp < 0.05f)
            return -0.72f;
        if (mcTemp < 0.35f)
            return -0.30f;
        if (mcTemp < 0.75f)
            return 0.02f;
        if (mcTemp < 1.15f)
            return 0.38f;
        return 0.76f;
    }

    // =========================================================================
    // Public sampling API
    // =========================================================================

    /**
     * Evaluates the biome and intermediate 6D Minecraft multi-noise climate
     * coordinates
     * at the given block position and terrain inputs using the exact worldgen
     * logic.
     */
    public BiomeClimateSample sampleBiomeAndClimate(
            int blockX, int blockY, int blockZ,
            short elevMeters, float slope,
            float tempC, float precip, boolean hasClimate,
            boolean nearOcean) {
        return sampleAtBlock(ensureResolved(), blockX, blockY, blockZ,
                elevMeters, slope, tempC, precip, hasClimate, nearOcean);
    }

    public BiomeClimateSample sampleBiomeAndClimate(
            int blockX, int blockY, int blockZ,
            short elevMeters, float slope,
            float tempC, float precip, boolean hasClimate) {
        return sampleBiomeAndClimate(blockX, blockY, blockZ,
                elevMeters, slope, tempC, precip, hasClimate, false);
    }

    /**
     * Convenience helper evaluating {@link #sampleBiomeAndClimate} at the converted
     * surface Y.
     */
    public BiomeClimateSample sampleSurfaceBiomeAndClimate(
            int blockX, int blockZ,
            short elevMeters, float slope,
            float tempC, float precip, boolean hasClimate,
            boolean nearOcean) {
        int surfaceY = HeightConverter.convertToMinecraftHeight(elevMeters);
        return sampleAtBlock(ensureResolved(), blockX, surfaceY, blockZ,
                elevMeters, slope, tempC, precip, hasClimate, nearOcean);
    }

    public BiomeClimateSample sampleSurfaceBiomeAndClimate(
            int blockX, int blockZ,
            short elevMeters, float slope,
            float tempC, float precip, boolean hasClimate) {
        return sampleSurfaceBiomeAndClimate(blockX, blockZ,
                elevMeters, slope, tempC, precip, hasClimate, false);
    }

    /**
     * Computes local slope magnitude on an unpadded block-space heightmap using the
     * same
     * central-difference formula as worldgen.
     */
    public static float computeLocalSlope(short[][] heightmap, int width, int height, int lx, int lz,
            float pixelSizeM) {
        return BiomeNeighborhood.computeLocalSlope(heightmap, width, height, lx, lz, pixelSizeM);
    }

    // =========================================================================
    // Block classification pipeline
    // =========================================================================

    private static Holder<Biome> classifyFromHeightmap(
            ResolvedState state, HeightmapData data, int blockStartX, int blockStartZ,
            int blockX, int blockY, int blockZ) {
        int localX = Math.max(0, Math.min(data.width - 1, blockX - blockStartX));
        int localZ = Math.max(0, Math.min(data.height - 1, blockZ - blockStartZ));

        short elevMeters = data.heightmap[localZ][localX];
        float slope = computeLocalSlope(data, localX, localZ);
        boolean hasClimate = data.climate != null && data.climate.length >= 4 * data.width * data.height;
        float tempC = 0.0f;
        float precip = 0.0f;
        if (hasClimate) {
            int plane = data.width * data.height;
            int idx = localZ * data.width + localX;
            tempC = data.climate[idx];
            precip = Math.max(0.0f, data.climate[2 * plane + idx]);
        }
        return sampleAtBlock(state, blockX, blockY, blockZ, elevMeters, slope,
                tempC, precip, hasClimate, data.isNearOcean(localX, localZ)).biome();
    }

    private static ClimateNoiseProfile activeNoiseProfile() {
        return WorldScaleManager.getCurrentScale() <= 1 ? NORMAL_NOISE_PROFILE : LARGE_BIOMES_NOISE_PROFILE;
    }

    private static BiomeClimateSample sampleAtBlock(
            ResolvedState state, int blockX, int blockY, int blockZ,
            short elevMeters, float slope,
            float tempC, float precip, boolean hasClimate,
            boolean nearOcean) {
        ClimateNoiseProfile noise = activeNoiseProfile();
        int surfaceY = HeightConverter.convertToMinecraftHeight(elevMeters);
        BaseClimate baseClimate = resolveTemperatureAndHumidity(
                noise, hasClimate, tempC, precip, elevMeters, blockX, blockZ);
        TerrainShape shape = computeTerrainShape(
                noise, blockX, blockZ, elevMeters, slope, baseClimate.temperature(), baseClimate.humidity(), nearOcean);
        CaveAdjustedClimate caveClimate = applyCaveBiomeMapping(
                blockX, blockY, blockZ, surfaceY - blockY,
                baseClimate.humidity(), shape.continentalness(), shape.erosion());

        float clampedTemp = clamp(baseClimate.temperature(), -1.0f, 1.0f);
        float clampedHumid = clamp(caveClimate.humidity(), -1.0f, 1.0f);
        float clampedCont = clamp(caveClimate.continentalness(), -1.05f, 1.0f);
        float clampedErosion = clamp(caveClimate.erosion(), -1.0f, 1.0f);
        float clampedDepth = clamp(caveClimate.depth(), 0.0f, 1.1f);

        Climate.TargetPoint target = Climate.target(
                clampedTemp, clampedHumid, clampedCont, clampedErosion, clampedDepth, shape.weirdness());
        Holder<Biome> resolved = selectBiome(
                state, noise, target, clampedDepth, baseClimate.temperature(), caveClimate.humidity(),
                elevMeters, slope, nearOcean, blockX, blockZ);
        ResourceLocation biomeId = resolved != null
                ? resolved.unwrapKey().map(ResourceKey::location)
                        .orElse(ResourceLocation.withDefaultNamespace("plains"))
                : ResourceLocation.withDefaultNamespace("plains");

        return new BiomeClimateSample(
                resolved, biomeId, surfaceY,
                clampedTemp, clampedHumid, clampedCont, clampedErosion, clampedDepth, shape.weirdness(),
                slope, tempC, precip, elevMeters, hasClimate);
    }

    private static float computeLocalSlope(HeightmapData data, int lx, int lz) {
        float pixelSizeM = WorldPipelineModelConfig.nativeResolution() / WorldScaleManager.getCurrentScale();
        if (data.elevPadded != null && data.elevPad > 0) {
            return BiomeNeighborhood.computeLocalSlope(data, lx, lz, pixelSizeM);
        }
        return BiomeNeighborhood.computeLocalSlope(data.heightmap, data.width, data.height, lx, lz, pixelSizeM);
    }

    private static BaseClimate resolveTemperatureAndHumidity(
            ClimateNoiseProfile noise, boolean hasClimate, float tempC, float precip, short elevMeters,
            int blockX, int blockZ) {
        float tNoise = noise.tempJitter().GetNoise(blockX, blockZ);
        float hNoise = noise.humidity().GetNoise(blockX, blockZ);

        if (hasClimate) {
            // Map tempC (-10..30) -> [-0.95..0.95] and precip (50..2200) -> [-0.85..0.85]
            float mappedTemp = ((tempC - 10.0f) / 18.0f) + 0.50f * tNoise;
            float mappedHumid = ((precip - 950.0f) / 900.0f) + 0.75f * hNoise;
            return new BaseClimate(clamp(mappedTemp, -0.98f, 0.98f), clamp(mappedHumid, -0.98f, 0.98f));
        }

        // Fallback when climate channels are absent (e.g., synthetic
        // TestHeightmapSupplier):
        // lapse temperature smoothly with elevation from temperate lowland to frozen
        // alpine peaks.
        float lapse = clamp(
                (elevMeters - NO_CLIMATE_LAPSE_START_ELEV_METERS) / NO_CLIMATE_LAPSE_SPAN_METERS,
                0.0f, 1.0f);
        float baseTemp = NO_CLIMATE_SEA_LEVEL_TEMP - NO_CLIMATE_LAPSE_DROP * lapse;
        return new BaseClimate(
                clamp(baseTemp + 0.80f * tNoise, -0.98f, 0.98f),
                clamp(1.15f * hNoise, -0.98f, 0.98f));
    }

    private static TerrainShape computeTerrainShape(
            ClimateNoiseProfile noise, int blockX, int blockZ, short elevMeters, float slope,
            float temperature, float humidity, boolean nearOcean) {
        float cNoise = noise.continent().GetNoise(blockX, blockZ);
        float eNoise = noise.erosion().GetNoise(blockX, blockZ);
        float wNoise = noise.weirdness().GetNoise(blockX, blockZ);

        float continentalness = computeContinentalness(elevMeters, cNoise, nearOcean);
        float erosion = computeErosion(elevMeters, slope, temperature, humidity, eNoise, nearOcean);
        float weirdness = clamp(wNoise * WEIRDNESS_SCALE, -WEIRDNESS_LIMIT, WEIRDNESS_LIMIT);

        // Keep dry land outside the vacated [-0.05, 0.05] river weirdness gap so 6D
        // nearest-neighbor
        // lookup does not leak inland columns into coastal beaches or arid lowlands
        // into swamps.
        if (elevMeters >= 0 && Math.abs(weirdness) < VALLEY_MIN_ABS_WEIRDNESS) {
            weirdness = weirdness >= 0.0f ? VALLEY_MIN_ABS_WEIRDNESS : -VALLEY_MIN_ABS_WEIRDNESS;
        }
        return new TerrainShape(continentalness, erosion, weirdness);
    }

    private static CaveAdjustedClimate applyCaveBiomeMapping(
            int blockX, int blockY, int blockZ, int belowSurface,
            float humidity, float continentalness, float erosion) {
        if (belowSurface < CAVE_MIN_BELOW_SURFACE || blockY > CAVE_MAX_Y) {
            return new CaveAdjustedClimate(humidity, continentalness, erosion, 0.0f);
        }
        float caveSelector = CAVE_NOISE.GetNoise(blockX, blockZ);
        if (blockY <= DEEP_DARK_MAX_Y && belowSurface >= DEEP_DARK_MIN_BELOW_SURFACE
                && (caveSelector > DEEP_DARK_CAVE_NOISE_THRESHOLD || erosion < DEEP_DARK_EROSION_THRESHOLD)) {
            return new CaveAdjustedClimate(humidity, Math.max(continentalness, 0.45f), -0.58f, 1.1f);
        }
        float depth = clamp((belowSurface - 16.0f) / 64.0f, 0.28f, 0.85f);
        if (caveSelector < -0.05f) {
            return new CaveAdjustedClimate(humidity, 0.88f, erosion, depth);
        }
        return new CaveAdjustedClimate(Math.max(humidity, 0.82f), continentalness, erosion, depth);
    }

    private static Holder<Biome> selectBiome(
            ResolvedState state, ClimateNoiseProfile noise, Climate.TargetPoint target, float clampedDepth,
            float temperature, float humidity, short elevMeters, float slope,
            boolean nearOcean, int blockX, int blockZ) {
        Holder<Biome> matched = null;
        if (clampedDepth < 0.1f && !state.extraCustomBiomes().isEmpty()
                && noise.customRegion().GetNoise(blockX, blockZ) > CUSTOM_REGION_NOISE_THRESHOLD) {
            matched = selectExtraCustomBiome(
                    state.extraCustomBiomes(), noise, temperature, humidity, elevMeters, slope,
                    nearOcean, blockX, blockZ);
        }
        if (matched == null) {
            matched = state.overworldParameters().findValue(target);
        }
        return matched != null ? matched : state.fallbackBiome();
    }

    private static boolean isCoastalZone(short elevMeters, boolean nearOcean) {
        return BiomeNeighborhood.isCoastalElevation(elevMeters) && nearOcean;
    }

    private static float computeContinentalness(short elevMeters, float cNoise, boolean nearOcean) {
        if (elevMeters < 0) {
            return elevMeters < DEEP_OCEAN_MAX_ELEV_METERS
                    ? clamp(-0.72f + 0.42f * cNoise, -1.03f, -0.47f)
                    : clamp(-0.32f + 0.28f * cNoise, -0.44f, -0.20f);
        }
        if (isCoastalZone(elevMeters, nearOcean)) {
            return COAST_CONTINENTALNESS;
        }
        if (elevMeters > ALPINE_MIN_ELEV_METERS) {
            return clamp(0.55f + 0.40f * cNoise, 0.32f, 0.95f);
        }
        // Inland: span nearInland (-0.11..0.03), midInland (0.03..0.30), farInland
        // (0.30..1.0)
        float elevFactor = clamp((elevMeters - BiomeNeighborhood.COAST_MAX_ELEV_METERS) / 1400.0f, 0.0f, 0.72f);
        return clamp(0.05f + elevFactor + 0.88f * cNoise, -0.10f, 0.92f);
    }

    private static float computeErosion(
            short elevMeters, float slope, float temperature, float humidity, float eNoise,
            boolean nearOcean) {
        if (elevMeters < 0) {
            return clamp(0.10f + 0.75f * eNoise, -0.80f, 0.80f);
        }
        if (isCoastalZone(elevMeters, nearOcean)) {
            // Steep coast -> stony_shore (erosion < -0.2225), gentle -> beach
            return (slope + 0.04f * eNoise > STONY_SHORE_SLOPE_THRESHOLD) ? -0.52f : 0.26f;
        }
        if (elevMeters > ALPINE_MIN_ELEV_METERS || slope > 0.68f) {
            return clamp(-0.74f + 0.55f * eNoise, -0.98f, -0.42f); // strictly E0/E1 peaks/slopes
        }
        if (elevMeters > HIGHLAND_MIN_ELEV_METERS || slope > 0.28f) {
            return clamp(-0.22f + 0.85f * eNoise, -0.75f, 0.56f); // plateaus / hills / meadows
        }
        if (isSwampLowland(elevMeters, slope, temperature, humidity, eNoise)) {
            return clamp(0.68f + 0.35f * eNoise, 0.56f, 0.95f); // swamp / mangrove_swamp
        }
        if (elevMeters >= WINDSWEPT_MIN_ELEV_METERS && eNoise >= 0.08f && eNoise <= 0.22f) {
            return 0.50f; // erosion 5 ([0.45, 0.55]) band for windswept_savanna /
                          // windswept_gravelly_hills
        }
        // Lowland/midland: span flat (0.05..0.45), windswept (0.45..0.55), hills
        // (-0.375..0.05), eroded (0.55..0.85).
        // Vanilla selects swamp/mangrove_swamp in E6 ([0.55, 1.0]) regardless of
        // humidity, so cap arid
        // non-freezing lowlands just below 0.55 to keep swamps grounded in humid
        // regions.
        float maxLowlandErosion = (temperature >= SWAMP_MIN_TEMP && humidity < SWAMP_MIN_HUMIDITY) ? 0.54f : 0.85f;
        return clamp(0.18f + 1.35f * eNoise, -0.48f, maxLowlandErosion);
    }

    private static boolean isSwampLowland(
            short elevMeters, float slope, float temperature, float humidity, float eNoise) {
        if (elevMeters >= SWAMP_MAX_ELEV_METERS || slope >= SWAMP_MAX_SLOPE
                || temperature < SWAMP_MIN_TEMP || humidity < SWAMP_MIN_HUMIDITY) {
            return false;
        }
        return humidity >= SWAMP_HUMID_BOOST_THRESHOLD || eNoise > 0.14f;
    }

    private static Holder<Biome> selectExtraCustomBiome(
            List<CustomBiomeEntry> customBiomes,
            ClimateNoiseProfile noise,
            float targetTemp, float targetHumid, short elevMeters, float slope,
            boolean nearOcean, int blockX, int blockZ) {
        boolean isOcean = elevMeters < 0;
        boolean isBeach = isCoastalZone(elevMeters, nearOcean);
        boolean isMountain = elevMeters > CUSTOM_MOUNTAIN_MIN_ELEV_METERS || slope > CUSTOM_MOUNTAIN_MIN_SLOPE;

        List<CustomBiomeEntry> candidates = new ArrayList<>();
        double bestScore = Double.MAX_VALUE;

        for (CustomBiomeEntry entry : customBiomes) {
            if (entry.isOcean() != isOcean) {
                continue;
            }
            if (entry.isBeach() && !isBeach) {
                continue;
            }
            double score = Math.abs(entry.targetTemp() - targetTemp) * 2.0;
            if (entry.isMountain() && !isMountain)
                score += 0.6;
            if (!entry.isMountain() && isMountain && entry.targetTemp() > -0.2f)
                score += 0.4;
            if (!entry.hasPrecipitation() && targetHumid > 0.35f)
                score += 0.5;
            if (entry.hasPrecipitation() && targetHumid < -0.55f)
                score += 0.5;

            if (score < bestScore - 0.15) {
                bestScore = score;
                candidates.clear();
                candidates.add(entry);
            } else if (Math.abs(score - bestScore) <= 0.15) {
                candidates.add(entry);
            }
        }

        if (candidates.isEmpty()) {
            return null;
        }
        if (candidates.size() == 1) {
            return candidates.getFirst().holder();
        }
        float pick = noise.customPick().GetNoise(blockX, blockZ);
        int idx = Math.floorMod((int) Math.floor((pick + 0.6f) * candidates.size() / 1.2f), candidates.size());
        return candidates.get(idx).holder();
    }

    // =========================================================================
    // Biome location
    // =========================================================================

    private static final class TileBudget {
        private final Set<Long> visited = new HashSet<>();
        private final int maxTiles;

        TileBudget(int maxTiles) {
            this.maxTiles = maxTiles;
        }

        boolean tryAcquire(int row, int col) {
            long key = BiomeNeighborhood.coarseCellKey(row, col);
            if (visited.contains(key)) {
                return true;
            }
            if (this.isExhausted()) {
                return false;
            }
            visited.add(key);
            return true;
        }

        boolean isExhausted() {
            return visited.size() >= maxTiles;
        }
    }

    private static final class BestMatch {
        long bestDist = Long.MAX_VALUE;
        BlockPos pos;
        Holder<Biome> biome;

        void record(int bx, int y, int bz, int dx, int dz, int baseY, Holder<Biome> candidate) {
            long dy = y - baseY;
            long dist = (long) dx * dx + (long) dz * dz + dy * dy;
            if (dist < bestDist) {
                bestDist = dist;
                pos = new BlockPos(bx, y, bz);
                biome = candidate;
            }
        }

        Pair<BlockPos, Holder<Biome>> toPair() {
            return pos != null ? Pair.of(pos, biome) : null;
        }
    }

    @Override
    public Pair<BlockPos, Holder<Biome>> findClosestBiome3d(BlockPos origin, int radius,
            int horizontalBlockCheckInterval, int verticalBlockCheckInterval, Predicate<Holder<Biome>> predicate,
            Climate.Sampler noiseSampler, LevelReader world) {
        if (possibleBiomes().stream().noneMatch(predicate)) {
            return null;
        }
        int minY = world != null ? world.getMinBuildHeight() : LOCATE_MIN_Y;
        int maxY = world != null ? world.getMaxBuildHeight() - 1 : LOCATE_MAX_Y;
        int[] ys = verticalOffsets(origin.getY(), minY, maxY, Math.max(4, verticalBlockCheckInterval));
        return locate(origin.getX(), origin.getZ(), ys, radius, horizontalBlockCheckInterval,
                predicate, noiseSampler, true);
    }

    @Override
    public Pair<BlockPos, Holder<Biome>> findBiomeHorizontal(int x, int y, int z, int radius, int blockCheckInterval,
            Predicate<Holder<Biome>> predicate, RandomSource random, boolean bl, Climate.Sampler noiseSampler) {
        if (possibleBiomes().stream().noneMatch(predicate)) {
            return null;
        }
        boolean allowComputeCoarse = bl || radius > 128 || blockCheckInterval > 1;
        return locate(x, z, new int[] { y }, radius, blockCheckInterval, predicate, noiseSampler, allowComputeCoarse);
    }

    /**
     * Bounded square-ring search for biome location.
     *
     * <p>
     * When a synthetic {@code TestHeightmapSupplier} is installed (without a
     * {@code TestCoarseSupplier}), samples full-resolution {@link #getNoiseBiome}
     * capped at
     * {@code LOCATE_MAX_TILES}. On the real ONNX {@code WorldPipeline}, uncached
     * searches use
     * only the coarse pipeline stage; detailed terrain is classified only when its
     * tile is
     * already cached so interactive location never blocks on 256x256 diffusion
     * inference.
     */
    private Pair<BlockPos, Holder<Biome>> locate(int cx, int cz, int[] ys, int radius, int interval,
            Predicate<Holder<Biome>> predicate, Climate.Sampler sampler, boolean allowComputeCoarse) {
        int step = Math.max(4, interval);
        int tileSize = TerrainDiffusionConfig.tileSize();
        int tileShift = Integer.numberOfTrailingZeros(tileSize);
        int coarseStride = WorldPipeline.coarseTileStride();
        boolean useHighResSupplier = LocalTerrainProvider.hasTestSupplier()
                && !LocalTerrainProvider.hasTestCoarseSupplier();
        ResolvedState state = useHighResSupplier ? null : ensureResolved();
        TileBudget highResBudget = new TileBudget(LOCATE_MAX_TILES);
        TileBudget coarseBudget = new TileBudget(LOCATE_MAX_COARSE_TILES);

        for (int r = 0; r <= radius; r += step) {
            if (LocalTerrainProvider.isShuttingDown() || Thread.currentThread().isInterrupted()) {
                return null;
            }
            BestMatch best = new BestMatch();
            boolean evaluatedAnyInRing = false;
            int points = r == 0 ? 1 : (8 * r) / step;
            for (int k = 0; k < points; k++) {
                int[] delta = ringOffset(r, step, k);
                int dx = delta[0];
                int dz = delta[1];
                int bx = cx + dx;
                int bz = cz + dz;

                if (useHighResSupplier) {
                    if (sampleHighResAtPoint(highResBudget, tileShift, bx, bz, dx, dz, ys, predicate, sampler, best)) {
                        evaluatedAnyInRing = true;
                    }
                } else {
                    if (sampleCachedOrCoarseAtPoint(state, coarseBudget, tileSize, tileShift, coarseStride,
                            allowComputeCoarse, bx, bz, dx, dz, ys, predicate, best)) {
                        evaluatedAnyInRing = true;
                    }
                }
            }
            Pair<BlockPos, Holder<Biome>> found = best.toPair();
            if (found != null) {
                return found;
            }
            if (!evaluatedAnyInRing) {
                if (useHighResSupplier ? highResBudget.isExhausted()
                        : (allowComputeCoarse && coarseBudget.isExhausted())) {
                    return null;
                }
            }
        }
        return null;
    }

    private boolean sampleHighResAtPoint(
            TileBudget budget, int tileShift, int bx, int bz, int dx, int dz,
            int[] ys, Predicate<Holder<Biome>> predicate, Climate.Sampler sampler, BestMatch best) {
        if (!budget.tryAcquire(bx >> tileShift, bz >> tileShift)) {
            return false;
        }
        int qx = QuartPos.fromBlock(bx);
        int qz = QuartPos.fromBlock(bz);
        tryMatchVerticalColumn(best, ys, bx, bz, dx, dz, predicate,
                y -> getNoiseBiome(qx, QuartPos.fromBlock(y), qz, sampler));
        return true;
    }

    private boolean sampleCachedOrCoarseAtPoint(
            ResolvedState state, TileBudget coarseBudget, int tileSize, int tileShift, int coarseStride,
            boolean allowComputeCoarse, int bx, int bz, int dx, int dz,
            int[] ys, Predicate<Holder<Biome>> predicate, BestMatch best) {
        int blockStartX = (bx >> tileShift) << tileShift;
        int blockStartZ = (bz >> tileShift) << tileShift;
        int snappedX = snapToQuartBlock(bx);
        int snappedZ = snapToQuartBlock(bz);

        HeightmapData cachedData = LocalTerrainProvider.getCachedHeightmap(
                blockStartZ, blockStartX, blockStartZ + tileSize, blockStartX + tileSize);
        if (cachedData != null && cachedData.heightmap != null) {
            tryMatchVerticalColumn(best, ys, bx, bz, dx, dz, predicate,
                    y -> classifyFromHeightmap(state, cachedData, blockStartX, blockStartZ,
                            snappedX, snapToQuartBlock(y), snappedZ));
            return true;
        }

        int[] coarseCoords = LocalTerrainProvider.blockToCoarseCoords(bx, bz);
        if (allowComputeCoarse && !coarseBudget.tryAcquire(
                Math.floorDiv(coarseCoords[0], coarseStride), Math.floorDiv(coarseCoords[1], coarseStride))) {
            return false;
        }
        CoarseSample sample = LocalTerrainProvider.sampleCoarseAtBlock(bx, bz, allowComputeCoarse);
        if (sample == null) {
            return false;
        }
        tryMatchVerticalColumn(best, ys, bx, bz, dx, dz, predicate,
                y -> classifyFromCoarse(state, snappedX, snapToQuartBlock(y), snappedZ, sample));
        return true;
    }

    private static void tryMatchVerticalColumn(
            BestMatch best, int[] ys, int bx, int bz, int dx, int dz,
            Predicate<Holder<Biome>> predicate, IntFunction<Holder<Biome>> biomeAtY) {
        for (int y : ys) {
            Holder<Biome> candidate = biomeAtY.apply(y);
            if (candidate != null && predicate.test(candidate)) {
                best.record(bx, y, bz, dx, dz, ys[0], candidate);
                break;
            }
        }
    }

    private static int[] ringOffset(int radius, int step, int pointIndex) {
        if (radius == 0) {
            return new int[] { 0, 0 };
        }
        int side = (2 * radius) / step;
        int segment = pointIndex / side;
        int offset = (pointIndex % side) * step - radius;
        return switch (segment) {
            case 0 -> new int[] { offset, -radius };
            case 1 -> new int[] { radius, offset };
            case 2 -> new int[] { -offset, radius };
            default -> new int[] { -radius, -offset };
        };
    }

    private static int[] verticalOffsets(int originY, int minY, int maxY, int step) {
        List<Integer> out = new ArrayList<>();
        int start = Math.max(minY, Math.min(maxY, originY));
        out.add(start);
        for (int d = step; start - d >= minY || start + d <= maxY; d += step) {
            if (start - d >= minY)
                out.add(start - d);
            if (start + d <= maxY)
                out.add(start + d);
        }
        return out.stream().mapToInt(Integer::intValue).toArray();
    }

    // =========================================================================
    // Pure utilities
    // =========================================================================

    private static int snapToQuartBlock(int blockCoord) {
        return QuartPos.toBlock(QuartPos.fromBlock(blockCoord));
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static FastNoiseLite makeFnl(int seed, float freq, int octaves) {
        FastNoiseLite fnl = new FastNoiseLite(seed);
        fnl.SetNoiseType(FastNoiseLite.NoiseType.Perlin);
        fnl.SetFrequency(freq);
        fnl.SetFractalType(FastNoiseLite.FractalType.FBm);
        fnl.SetFractalOctaves(octaves);
        fnl.SetFractalLacunarity(2.0f);
        fnl.SetFractalGain(0.5f);
        return fnl;
    }
}
