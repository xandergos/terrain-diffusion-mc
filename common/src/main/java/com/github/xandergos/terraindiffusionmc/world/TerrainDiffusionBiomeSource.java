package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.pipeline.BiomeClassifier;
import com.github.xandergos.terraindiffusionmc.pipeline.BiomeNeighborhood;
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
 * {@link BiomeSource} backed by Terrain Diffusion heightmaps and climate outputs, mapping terrain
 * features into Minecraft's 6D multi-noise climate space so vanilla and datapack biomes both work.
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

    private static final FastNoiseLite TEMP_JITTER_NOISE = makeFnl(10101, 1f / 260f, 3);
    private static final FastNoiseLite HUMIDITY_NOISE = makeFnl(20202, 1f / 220f, 3);
    private static final FastNoiseLite CONTINENT_NOISE = makeFnl(30303, 1f / 320f, 3);
    private static final FastNoiseLite EROSION_NOISE = makeFnl(40404, 1f / 240f, 3);
    private static final FastNoiseLite WEIRDNESS_NOISE = makeFnl(50505, 1f / 300f, 3);
    private static final FastNoiseLite CAVE_NOISE = makeFnl(60606, 1f / 180f, 2);
    private static final FastNoiseLite CUSTOM_REGION_NOISE = makeFnl(70707, 1f / 320f, 3);
    private static final FastNoiseLite CUSTOM_PICK_NOISE = makeFnl(80808, 1f / 190f, 2);

    private static final float RIVER_WEIRDNESS_THRESHOLD = 0.085f;
    private static final float RIVER_MIN_C_NOISE = -0.05f;
    private static final float RIVER_CONTINENTALNESS = 0.02f;
    private static final float VALLEY_MIN_ABS_WEIRDNESS = 0.065f;

    private static final short MUSHROOM_MIN_ELEV_METERS = 1;
    private static final short MUSHROOM_MAX_ELEV_METERS = 180;
    private static final float MUSHROOM_NOISE_THRESHOLD = 0.20f;
    private static final float MUSHROOM_CONTINENTALNESS = -1.12f;

    private static final short DEEP_OCEAN_MAX_ELEV_METERS = -260;
    private static final short ALPINE_MIN_ELEV_METERS = 2000;
    private static final short HIGHLAND_MIN_ELEV_METERS = 650;
    private static final short SWAMP_MAX_ELEV_METERS = 170;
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
     * Precomputed neighborhood flags describing a block column's surrounding terrain context.
     *
     * <p>Grouping these flags prevents callers from passing unlabeled positional booleans.
     */
    public record NeighborhoodContext(
            boolean nearOcean,
            boolean riverEnclosed,
            boolean macroOceanIsolated,
            boolean dryBiomeCell) {

        /** Compatibility default used by pre-PR #7 overloads that omit neighborhood flags. */
        public static final NeighborhoodContext LEGACY_DEFAULT = new NeighborhoodContext(false, false, true, true);

        /** Reads all four neighborhood flags captured on a {@link HeightmapData} tile. */
        public static NeighborhoodContext fromHeightmap(HeightmapData data, int localX, int localZ) {
            return new NeighborhoodContext(
                    data.isNearOcean(localX, localZ),
                    data.isRiverEnclosed(localX, localZ),
                    data.isMacroOceanIsolated(localX, localZ),
                    data.isBiomeCellDry(localX, localZ));
        }

        /** Conservative context for coarse-only callers that lack local shoreline or channel geometry. */
        public static NeighborhoodContext coarseOnly(boolean macroOceanIsolated) {
            return new NeighborhoodContext(false, false, macroOceanIsolated, true);
        }
    }

    /**
     * Result of evaluating Terrain Diffusion inputs through {@link TerrainDiffusionBiomeSource}
     * at a single block position, including intermediate Minecraft multi-noise climate coordinates.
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
            boolean isMountain,
            boolean isRiver) {
    }

    private record ResolvedState(
            Climate.ParameterList<Holder<Biome>> overworldParameters,
            List<Holder<Biome>> possibleBiomes,
            Set<Holder<Biome>> possibleBiomeSet,
            List<CustomBiomeEntry> extraCustomBiomes,
            Holder<Biome> fallbackBiome,
            SurfaceRules.RuleSource overworldSurfaceRule) {
    }

    private record BaseClimate(float temperature, float humidity) {
    }

    private record TerrainShape(float continentalness, float erosion, float weirdness, boolean isRiver) {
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
    public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler noise) {
        ResolvedState state = ensureResolved();
        int blockX = QuartPos.toBlock(x);
        int blockY = QuartPos.toBlock(y);
        int blockZ = QuartPos.toBlock(z);

        int tileSize = TerrainDiffusionConfig.tileSize();
        int tileShift = Integer.numberOfTrailingZeros(tileSize);
        int blockStartX = (blockX >> tileShift) << tileShift;
        int blockStartZ = (blockZ >> tileShift) << tileShift;

        HeightmapData data = LocalTerrainProvider.getInstance()
                .fetchHeightmap(blockStartZ, blockStartX, blockStartZ + tileSize, blockStartX + tileSize);
        if (data == null || data.heightmap == null) {
            return state.fallbackBiome();
        }
        return classifyFromHeightmap(state, data, blockStartX, blockStartZ, blockX, blockY, blockZ);
    }

    // =========================================================================
    // Registry resolution & datapack override hooks
    // =========================================================================

    /**
     * Updates this biome source's explicit {@code multi_noise} parameter override.
     * Expected to run during server startup (at the head of {@code MinecraftServer.createLevels})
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
     * {@code dimension/overworld.json} (or {@code worldgen/world_preset/normal.json})
     * and applies them to {@link TerrainDiffusionBiomeSource} instances inside {@code registries}.
     */
    public static boolean applyDatapackMultiNoiseOverride(
            ResourceManager resourceManager,
            HolderLookup.Provider registries) {
        return DatapackMultiNoiseOverrideLoader.apply(resourceManager, registries, null);
    }

    /**
     * Reads explicit multi_noise biome parameter lists from a datapack and applies them to
     * {@code registries} (and optionally a directly constructed {@code target} source).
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

    private ResolvedState buildResolvedState(Climate.ParameterList<Holder<Biome>> override) {
        Climate.ParameterList<Holder<Biome>> params = resolveOverworldParameterList(override);
        Map<ResourceKey<Biome>, Holder<Biome>> possibleByKey = new LinkedHashMap<>();
        Set<ResourceKey<Biome>> paramKeys = new LinkedHashSet<>();

        for (Pair<Climate.ParameterPoint, Holder<Biome>> entry : params.values()) {
            Holder<Biome> holder = entry.getSecond();
            holder.unwrapKey().ifPresent(key -> {
                paramKeys.add(key);
                possibleByKey.putIfAbsent(key, holder);
            });
        }

        List<CustomBiomeEntry> extraCustom = collectExtraCustomBiomes(override, paramKeys, possibleByKey);
        for (ResourceKey<Biome> sparseKey : MOD_SPARSE_BIOMES) {
            biomeLookup.get(sparseKey).ifPresent(ref -> possibleByKey.putIfAbsent(sparseKey, ref));
        }

        Holder<Biome> fallback = biomeLookup.get(Biomes.PLAINS)
                .<Holder<Biome>>map(ref -> ref)
                .orElseGet(() -> possibleByKey.values().stream().findFirst().orElse(null));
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
            Optional<Holder.Reference<MultiNoiseBiomeSourceParameterList>> holder =
                    parameterListLookup.get(MultiNoiseBiomeSourceParameterLists.OVERWORLD);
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
                holder.is(BiomeTags.IS_MOUNTAIN),
                holder.is(BiomeTags.IS_RIVER));
    }

    private static float mapMcTempToMultiNoise(float mcTemp) {
        if (mcTemp < 0.05f) return -0.72f;
        if (mcTemp < 0.35f) return -0.30f;
        if (mcTemp < 0.75f) return 0.02f;
        if (mcTemp < 1.15f) return 0.38f;
        return 0.76f;
    }

    // =========================================================================
    // Public sampling API
    // =========================================================================

    /**
     * Evaluates the biome and intermediate 6D Minecraft multi-noise climate coordinates
     * at the given block position and terrain inputs using the exact worldgen logic.
     */
    public BiomeClimateSample sampleBiomeAndClimate(
            int blockX, int blockY, int blockZ,
            short elevMeters, short baseBiomeId, float slope,
            float tempC, float precip, boolean hasClimate,
            NeighborhoodContext neighborhood) {
        return sampleAtBlock(ensureResolved(), blockX, blockY, blockZ,
                elevMeters, baseBiomeId, slope, tempC, precip, hasClimate, neighborhood);
    }

    public BiomeClimateSample sampleBiomeAndClimate(
            int blockX, int blockY, int blockZ,
            short elevMeters, short baseBiomeId, float slope,
            float tempC, float precip, boolean hasClimate) {
        return sampleBiomeAndClimate(blockX, blockY, blockZ,
                elevMeters, baseBiomeId, slope, tempC, precip, hasClimate, NeighborhoodContext.LEGACY_DEFAULT);
    }

    /** Convenience helper evaluating {@link #sampleBiomeAndClimate} at the converted surface Y. */
    public BiomeClimateSample sampleSurfaceBiomeAndClimate(
            int blockX, int blockZ,
            short elevMeters, short baseBiomeId, float slope,
            float tempC, float precip, boolean hasClimate,
            NeighborhoodContext neighborhood) {
        int surfaceY = HeightConverter.convertToMinecraftHeight(elevMeters);
        return sampleAtBlock(ensureResolved(), blockX, surfaceY, blockZ,
                elevMeters, baseBiomeId, slope, tempC, precip, hasClimate, neighborhood);
    }

    public BiomeClimateSample sampleSurfaceBiomeAndClimate(
            int blockX, int blockZ,
            short elevMeters, short baseBiomeId, float slope,
            float tempC, float precip, boolean hasClimate) {
        return sampleSurfaceBiomeAndClimate(blockX, blockZ,
                elevMeters, baseBiomeId, slope, tempC, precip, hasClimate, NeighborhoodContext.LEGACY_DEFAULT);
    }

    /**
     * Computes local slope magnitude on an unpadded block-space heightmap using the same
     * central-difference formula as worldgen.
     */
    public static float computeLocalSlope(short[][] heightmap, int width, int height, int lx, int lz, float pixelSizeM) {
        return BiomeNeighborhood.computeLocalSlope(heightmap, width, height, lx, lz, pixelSizeM);
    }

    /**
     * Evaluates the cached 8-neighbor coarse-ocean ring around {@code (blockX, blockZ)}.
     * Returns {@code null} when the full neighborhood is not currently cached.
     */
    public static Boolean evaluateMacroOceanIsolation(int blockX, int blockZ) {
        int stride = LocalTerrainProvider.blocksPerCoarsePixel();
        int centerCi = Math.floorDiv(blockZ, stride);
        int centerCj = Math.floorDiv(blockX, stride);
        return BiomeNeighborhood.isMacroOceanIsolated(centerCi, centerCj, (ci, cj) -> {
            CoarseSample sample = LocalTerrainProvider.getCachedCoarseSample(cj * stride, ci * stride);
            return sample != null ? sample.elevMeters() : null;
        });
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
        short baseBiomeId = data.biomeIds != null ? data.biomeIds[localZ][localX] : BiomeClassifier.PLAINS;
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
        return sampleAtBlock(state, blockX, blockY, blockZ, elevMeters, baseBiomeId, slope,
                tempC, precip, hasClimate, NeighborhoodContext.fromHeightmap(data, localX, localZ)).biome();
    }

    private static BiomeClimateSample sampleAtBlock(
            ResolvedState state, int blockX, int blockY, int blockZ,
            short elevMeters, short baseBiomeId, float slope,
            float tempC, float precip, boolean hasClimate,
            NeighborhoodContext neighborhood) {
        int surfaceY = HeightConverter.convertToMinecraftHeight(elevMeters);
        BaseClimate baseClimate = resolveTemperatureAndHumidity(
                hasClimate, tempC, precip, baseBiomeId, elevMeters, blockX, blockZ);
        TerrainShape shape = computeTerrainShape(
                blockX, blockZ, elevMeters, baseBiomeId, slope, neighborhood);
        CaveAdjustedClimate caveClimate = applyCaveBiomeMapping(
                blockX, blockY, blockZ, surfaceY - blockY,
                baseClimate.humidity(), shape.continentalness(), shape.erosion());

        float clampedTemp = clamp(baseClimate.temperature(), -1.0f, 1.0f);
        float clampedHumid = clamp(caveClimate.humidity(), -1.0f, 1.0f);
        float clampedCont = clamp(caveClimate.continentalness(), -1.18f, 1.0f);
        float clampedErosion = clamp(caveClimate.erosion(), -1.0f, 1.0f);
        float clampedDepth = clamp(caveClimate.depth(), 0.0f, 1.1f);

        Climate.TargetPoint target = Climate.target(
                clampedTemp, clampedHumid, clampedCont, clampedErosion, clampedDepth, shape.weirdness());
        Holder<Biome> resolved = selectBiome(
                state, target, clampedDepth, baseClimate.temperature(), caveClimate.humidity(),
                elevMeters, slope, neighborhood.nearOcean(), shape.isRiver(), blockX, blockZ);
        ResourceLocation biomeId = resolved != null
                ? resolved.unwrapKey().map(ResourceKey::location).orElse(ResourceLocation.withDefaultNamespace("plains"))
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
            boolean hasClimate, float tempC, float precip, short baseBiomeId, short elevMeters,
            int blockX, int blockZ) {
        float tNoise = TEMP_JITTER_NOISE.GetNoise(blockX, blockZ);
        float hNoise = HUMIDITY_NOISE.GetNoise(blockX, blockZ);

        if (hasClimate) {
            // Map tempC (-10..30) -> [-0.95..0.95] and precip (50..2200) -> [-0.85..0.85]
            float mappedTemp = ((tempC - 10.0f) / 18.0f) + 0.50f * tNoise;
            float mappedHumid = ((precip - 950.0f) / 900.0f) + 0.75f * hNoise;
            return new BaseClimate(clamp(mappedTemp, -0.98f, 0.98f), clamp(mappedHumid, -0.98f, 0.98f));
        }

        // Fallback when only heightmap + coarse baseBiomeId are present (e.g., synthetic TestHeightmapSupplier).
        BaseClimate fallback = fallbackClimateForBaseBiome(baseBiomeId, elevMeters);
        return new BaseClimate(
                clamp(fallback.temperature() + 0.80f * tNoise, -0.98f, 0.98f),
                clamp(fallback.humidity() + 1.15f * hNoise, -0.98f, 0.98f));
    }

    private static BaseClimate fallbackClimateForBaseBiome(short baseBiomeId, short elevMeters) {
        return switch (baseBiomeId) {
            case BiomeClassifier.SNOWY_PLAINS, BiomeClassifier.SNOWY_TAIGA, BiomeClassifier.SNOWY_SLOPES,
                    BiomeClassifier.FROZEN_PEAKS, BiomeClassifier.FROZEN_OCEAN, BiomeClassifier.SNOWY_TAIGA_SPARSE ->
                    new BaseClimate(-0.68f, baseBiomeId == BiomeClassifier.SNOWY_PLAINS ? -0.30f : 0.25f);
            case BiomeClassifier.TAIGA, BiomeClassifier.COLD_OCEAN, BiomeClassifier.TAIGA_SPARSE ->
                    new BaseClimate(-0.28f, 0.25f);
            case BiomeClassifier.GROVE ->
                    new BaseClimate(elevMeters > 1500 ? -0.45f : 0.05f, -0.28f);
            case BiomeClassifier.FOREST, BiomeClassifier.FOREST_SPARSE, BiomeClassifier.MEADOW ->
                    new BaseClimate(0.06f, 0.25f);
            case BiomeClassifier.PLAINS, BiomeClassifier.WINDSWEPT_HILLS, BiomeClassifier.STONY_PEAKS,
                    BiomeClassifier.OCEAN ->
                    new BaseClimate(0.12f, 0.0f);
            case BiomeClassifier.SWAMP ->
                    new BaseClimate(0.25f, 0.45f);
            case BiomeClassifier.SAVANNA ->
                    new BaseClimate(0.42f, -0.35f);
            case BiomeClassifier.DESERT, BiomeClassifier.BADLANDS ->
                    new BaseClimate(0.72f, -0.52f);
            case BiomeClassifier.JUNGLE, BiomeClassifier.WARM_OCEAN ->
                    new BaseClimate(0.70f, 0.48f);
            default -> new BaseClimate(0.05f, 0.0f);
        };
    }

    private static TerrainShape computeTerrainShape(
            int blockX, int blockZ, short elevMeters, short baseBiomeId, float slope,
            NeighborhoodContext neighborhood) {
        float cNoise = CONTINENT_NOISE.GetNoise(blockX, blockZ);
        float eNoise = EROSION_NOISE.GetNoise(blockX, blockZ);
        float wNoise = WEIRDNESS_NOISE.GetNoise(blockX, blockZ);

        boolean mushroomIsland = isMushroomIsland(
                elevMeters, cNoise, neighborhood.macroOceanIsolated(), neighborhood.dryBiomeCell());
        float continentalness = computeContinentalness(elevMeters, cNoise, neighborhood.nearOcean(), mushroomIsland);
        float erosion = computeErosion(elevMeters, slope, baseBiomeId, eNoise, neighborhood.nearOcean(), mushroomIsland);
        float weirdness = clamp(wNoise * WEIRDNESS_SCALE, -WEIRDNESS_LIMIT, WEIRDNESS_LIMIT);

        // Rivers only occur where terrain is submerged below sea level AND enclosed by nearby land.
        boolean isRiver = isSubmergedRiverChannel(elevMeters, weirdness, cNoise, neighborhood.riverEnclosed());
        if (elevMeters >= 0) {
            if (Math.abs(weirdness) < VALLEY_MIN_ABS_WEIRDNESS) {
                weirdness = weirdness >= 0.0f ? VALLEY_MIN_ABS_WEIRDNESS : -VALLEY_MIN_ABS_WEIRDNESS;
            }
        } else if (isRiver) {
            continentalness = RIVER_CONTINENTALNESS;
            erosion = clamp(erosion, -0.35f, 0.40f);
            weirdness = 0.0f;
        }
        return new TerrainShape(continentalness, erosion, weirdness, isRiver);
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
            ResolvedState state, Climate.TargetPoint target, float clampedDepth,
            float temperature, float humidity, short elevMeters, float slope,
            boolean nearOcean, boolean isRiver, int blockX, int blockZ) {
        Holder<Biome> matched = null;
        if (clampedDepth < 0.1f && !state.extraCustomBiomes().isEmpty()
                && CUSTOM_REGION_NOISE.GetNoise(blockX, blockZ) > CUSTOM_REGION_NOISE_THRESHOLD) {
            matched = selectExtraCustomBiome(
                    state.extraCustomBiomes(), temperature, humidity, elevMeters, slope,
                    nearOcean, isRiver, blockX, blockZ);
        }
        if (matched == null) {
            matched = state.overworldParameters().findValue(target);
        }
        return matched != null ? matched : state.fallbackBiome();
    }

    private static boolean isCoastalZone(short elevMeters, boolean nearOcean) {
        return BiomeNeighborhood.isCoastalElevation(elevMeters) && nearOcean;
    }

    private static boolean isSubmergedRiverChannel(
            short elevMeters, float weirdness, float cNoise, boolean riverEnclosed) {
        return elevMeters < 0
                && elevMeters >= -BiomeNeighborhood.RIVER_MAX_DEPTH_METERS
                && riverEnclosed
                && Math.abs(weirdness) < RIVER_WEIRDNESS_THRESHOLD
                && cNoise > RIVER_MIN_C_NOISE;
    }

    private static boolean isMushroomIsland(
            short elevMeters, float cNoise, boolean macroOceanIsolated, boolean dryBiomeCell) {
        return elevMeters >= MUSHROOM_MIN_ELEV_METERS
                && elevMeters <= MUSHROOM_MAX_ELEV_METERS
                && cNoise > MUSHROOM_NOISE_THRESHOLD
                && macroOceanIsolated
                && dryBiomeCell;
    }

    private static float computeContinentalness(
            short elevMeters, float cNoise, boolean nearOcean, boolean mushroomIsland) {
        if (elevMeters < 0) {
            return elevMeters < DEEP_OCEAN_MAX_ELEV_METERS
                    ? clamp(-0.72f + 0.42f * cNoise, -1.03f, -0.47f)
                    : clamp(-0.32f + 0.28f * cNoise, -0.44f, -0.20f);
        }
        if (mushroomIsland) {
            return MUSHROOM_CONTINENTALNESS;
        }
        if (isCoastalZone(elevMeters, nearOcean)) {
            return COAST_CONTINENTALNESS;
        }
        if (elevMeters > ALPINE_MIN_ELEV_METERS) {
            return clamp(0.55f + 0.40f * cNoise, 0.32f, 0.95f);
        }
        // Inland: span nearInland (-0.11..0.03), midInland (0.03..0.30), farInland (0.30..1.0)
        float elevFactor = clamp((elevMeters - BiomeNeighborhood.COAST_MAX_ELEV_METERS) / 1400.0f, 0.0f, 0.72f);
        return clamp(0.05f + elevFactor + 0.88f * cNoise, -0.10f, 0.92f);
    }

    private static float computeErosion(
            short elevMeters, float slope, short baseBiomeId, float eNoise,
            boolean nearOcean, boolean mushroomIsland) {
        if (elevMeters < 0) {
            return clamp(0.10f + 0.75f * eNoise, -0.80f, 0.80f);
        }
        if (!mushroomIsland && isCoastalZone(elevMeters, nearOcean)) {
            // Steep coast -> stony_shore (erosion < -0.2225), gentle -> beach
            return (slope + 0.04f * eNoise > STONY_SHORE_SLOPE_THRESHOLD) ? -0.52f : 0.26f;
        }
        if (elevMeters > ALPINE_MIN_ELEV_METERS || slope > 0.68f) {
            return clamp(-0.74f + 0.55f * eNoise, -0.98f, -0.42f); // strictly E0/E1 peaks/slopes
        }
        if (elevMeters > HIGHLAND_MIN_ELEV_METERS || slope > 0.28f) {
            return clamp(-0.22f + 0.85f * eNoise, -0.75f, 0.56f); // plateaus / hills / meadows
        }
        if (baseBiomeId == BiomeClassifier.SWAMP || (elevMeters < SWAMP_MAX_ELEV_METERS && slope < 0.14f && eNoise > 0.14f)) {
            return clamp(0.68f + 0.35f * eNoise, 0.56f, 0.95f); // swamp / mangrove_swamp
        }
        if (elevMeters >= WINDSWEPT_MIN_ELEV_METERS && eNoise >= 0.08f && eNoise <= 0.22f) {
            return 0.50f; // erosion 5 ([0.45, 0.55]) band for windswept_savanna / windswept_gravelly_hills
        }
        // Lowland/midland: span flat (0.05..0.45), windswept (0.45..0.55), hills (-0.375..0.05), eroded (0.55..0.85)
        return clamp(0.18f + 1.35f * eNoise, -0.48f, 0.85f);
    }

    private static Holder<Biome> selectExtraCustomBiome(
            List<CustomBiomeEntry> customBiomes,
            float targetTemp, float targetHumid, short elevMeters, float slope,
            boolean nearOcean, boolean isRiver, int blockX, int blockZ) {
        boolean isOcean = elevMeters < 0;
        boolean isBeach = isCoastalZone(elevMeters, nearOcean);
        boolean isMountain = elevMeters > CUSTOM_MOUNTAIN_MIN_ELEV_METERS || slope > CUSTOM_MOUNTAIN_MIN_SLOPE;

        List<CustomBiomeEntry> candidates = new ArrayList<>();
        double bestScore = Double.MAX_VALUE;

        for (CustomBiomeEntry entry : customBiomes) {
            // Respect ocean/land tag; rivers bypass ocean check since they are also submerged.
            if (entry.isRiver() ? !isRiver : entry.isOcean() != isOcean) {
                continue;
            }
            if (entry.isBeach() && !isBeach) {
                continue;
            }
            double score = Math.abs(entry.targetTemp() - targetTemp) * 2.0;
            if (entry.isMountain() && !isMountain) score += 0.6;
            if (!entry.isMountain() && isMountain && entry.targetTemp() > -0.2f) score += 0.4;
            if (!entry.hasPrecipitation() && targetHumid > 0.35f) score += 0.5;
            if (entry.hasPrecipitation() && targetHumid < -0.55f) score += 0.5;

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
        float pick = CUSTOM_PICK_NOISE.GetNoise(blockX, blockZ);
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
            if (visited.size() >= maxTiles) {
                return false;
            }
            visited.add(key);
            return true;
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
        boolean allowComputeCoarse = bl || radius > 128 || blockCheckInterval > 1;
        return locate(x, z, new int[] { y }, radius, blockCheckInterval, predicate, noiseSampler, allowComputeCoarse);
    }

    /**
     * Bounded square-ring search for biome location.
     *
     * <p>When a synthetic {@code TestHeightmapSupplier} is installed (without a
     * {@code TestCoarseSupplier}), samples full-resolution {@link #getNoiseBiome} capped at
     * {@code LOCATE_MAX_TILES}. On the real ONNX {@code WorldPipeline}, uncached searches use
     * only the coarse pipeline stage; detailed terrain is classified only when its tile is
     * already cached so interactive location never blocks on 256x256 diffusion inference.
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
            BestMatch best = new BestMatch();
            int points = r == 0 ? 1 : (8 * r) / step;
            for (int k = 0; k < points; k++) {
                int[] delta = ringOffset(r, step, k);
                int dx = delta[0];
                int dz = delta[1];
                int bx = cx + dx;
                int bz = cz + dz;

                if (useHighResSupplier) {
                    sampleHighResAtPoint(highResBudget, tileShift, bx, bz, dx, dz, ys, predicate, sampler, best);
                } else {
                    sampleCachedOrCoarseAtPoint(state, coarseBudget, tileSize, tileShift, coarseStride,
                            allowComputeCoarse, bx, bz, dx, dz, ys, predicate, best);
                }
            }
            Pair<BlockPos, Holder<Biome>> found = best.toPair();
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private void sampleHighResAtPoint(
            TileBudget budget, int tileShift, int bx, int bz, int dx, int dz,
            int[] ys, Predicate<Holder<Biome>> predicate, Climate.Sampler sampler, BestMatch best) {
        if (!budget.tryAcquire(bx >> tileShift, bz >> tileShift)) {
            return;
        }
        int qx = QuartPos.fromBlock(bx);
        int qz = QuartPos.fromBlock(bz);
        tryMatchVerticalColumn(best, ys, bx, bz, dx, dz, predicate,
                y -> getNoiseBiome(qx, QuartPos.fromBlock(y), qz, sampler));
    }

    private void sampleCachedOrCoarseAtPoint(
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
            return;
        }

        int[] coarseCoords = LocalTerrainProvider.blockToCoarseCoords(bx, bz);
        if (allowComputeCoarse && !coarseBudget.tryAcquire(
                Math.floorDiv(coarseCoords[0], coarseStride), Math.floorDiv(coarseCoords[1], coarseStride))) {
            return;
        }
        CoarseSample sample = LocalTerrainProvider.sampleCoarseAtBlock(bx, bz, allowComputeCoarse);
        if (sample == null) {
            return;
        }
        NeighborhoodContext context = NeighborhoodContext.coarseOnly(
                Boolean.TRUE.equals(evaluateMacroOceanIsolation(bx, bz)));
        tryMatchVerticalColumn(best, ys, bx, bz, dx, dz, predicate,
                y -> sampleAtBlock(state, snappedX, snapToQuartBlock(y), snappedZ,
                        sample.elevMeters(), BiomeClassifier.PLAINS, 0.0f,
                        sample.tempC(), sample.precip(), true, context).biome());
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
            if (start - d >= minY) out.add(start - d);
            if (start + d <= maxY) out.add(start + d);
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
