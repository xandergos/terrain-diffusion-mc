package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.pipeline.FastNoiseLite;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.CoarseSample;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.github.xandergos.terraindiffusionmc.pipeline.WorldPipeline;
import com.github.xandergos.terraindiffusionmc.pipeline.WorldPipelineModelConfig;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.JsonOps;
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
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.tags.BiomeTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.SurfaceRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

public class TerrainDiffusionBiomeSource extends BiomeSource {
    private static final Logger LOG = LoggerFactory.getLogger(TerrainDiffusionBiomeSource.class);
    private static final ResourceKey<Biome> FOREST_SPARSE = ResourceKey.create(
            Registries.BIOME, ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc", "forest_sparse"));
    private static final ResourceKey<Biome> TAIGA_SPARSE = ResourceKey.create(
            Registries.BIOME, ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc", "taiga_sparse"));
    private static final ResourceKey<Biome> SNOWY_TAIGA_SPARSE = ResourceKey.create(
            Registries.BIOME, ResourceLocation.fromNamespaceAndPath("terrain-diffusion-mc", "snowy_taiga_sparse"));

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

    public SurfaceRules.RuleSource getOverworldSurfaceRule() {
        return ensureResolved().overworldSurfaceRule();
    }

    @Override
    protected MapCodec<? extends BiomeSource> codec() {
        return CODEC;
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

            List<CustomBiomeEntry> extraCustom = new ArrayList<>();
            Optional<HolderSet.Named<Biome>> overworldTag = biomeLookup.get(BiomeTags.IS_OVERWORLD);
            if (overworldTag.isPresent()) {
                for (Holder<Biome> holder : overworldTag.get()) {
                    Optional<ResourceKey<Biome>> keyOpt = holder.unwrapKey();
                    if (keyOpt.isPresent()) {
                        ResourceKey<Biome> key = keyOpt.get();
                        possibleByKey.putIfAbsent(key, holder);
                        if (override == null && !paramKeys.contains(key) && !isModSparseBiome(key)) {
                            extraCustom.add(toCustomEntry(holder));
                        }
                    }
                }
            }

            for (ResourceKey<Biome> sparseKey : List.of(FOREST_SPARSE, TAIGA_SPARSE, SNOWY_TAIGA_SPARSE)) {
                biomeLookup.get(sparseKey).ifPresent(ref -> possibleByKey.putIfAbsent(sparseKey, ref));
            }

            Holder<Biome> fallback = biomeLookup.get(Biomes.PLAINS)
                    .<Holder<Biome>>map(ref -> ref)
                    .orElseGet(() -> possibleByKey.values().stream().findFirst().orElse(null));

            SurfaceRules.RuleSource overworldRule = null;
            if (noiseSettingsLookup != null) {
                overworldRule = noiseSettingsLookup.get(NoiseGeneratorSettings.OVERWORLD)
                        .map(ref -> ref.value().surfaceRule())
                        .orElse(null);
            }

            List<Holder<Biome>> possibleList = List.copyOf(possibleByKey.values());
            state = new ResolvedState(
                    params,
                    possibleList,
                    Set.copyOf(possibleList),
                    List.copyOf(extraCustom),
                    fallback,
                    overworldRule);
            this.lastAppliedOverride = override;
            this.resolvedState = state;
            return state;
        }
    }

    @Override
    public Set<Holder<Biome>> possibleBiomes() {
        return ensureResolved().possibleBiomeSet();
    }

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
     * so packs like WWOO that supply custom 6D climate parameter boxes apply to the
     * {@link TerrainDiffusionBiomeSource} instances inside {@code registries}.
     */
    public static boolean applyDatapackMultiNoiseOverride(
            ResourceManager resourceManager,
            HolderLookup.Provider registries) {
        return applyDatapackMultiNoiseOverride(resourceManager, registries, null);
    }

    /**
     * Reads explicit multi_noise biome parameter lists from a datapack and applies them to
     * {@code registries} (and optionally a directly-constructed {@code target} source).
     */
    public static boolean applyDatapackMultiNoiseOverride(
            ResourceManager resourceManager,
            HolderLookup.Provider registries,
            TerrainDiffusionBiomeSource target) {
        if (resourceManager == null || registries == null) {
            return false;
        }
        Climate.ParameterList<Holder<Biome>> parsed = parseMultiNoiseFromDimensionJson(resourceManager, registries,
                ResourceLocation.withDefaultNamespace("dimension/overworld.json"), false);
        if (parsed == null) {
            parsed = parseMultiNoiseFromDimensionJson(resourceManager, registries,
                    ResourceLocation.withDefaultNamespace("worldgen/world_preset/normal.json"), true);
        }
        applyOverrideToRegistrySources(registries, parsed);
        if (target != null) {
            target.setDatapackMultiNoiseOverride(parsed);
        }
        return parsed != null;
    }

    private static void applyOverrideToRegistrySources(
            HolderLookup.Provider registries,
            Climate.ParameterList<Holder<Biome>> override) {
        registries.lookup(Registries.LEVEL_STEM).ifPresent(levelStems -> levelStems.listElements().forEach(ref -> {
            if (ref.isBound() && ref.value().generator().getBiomeSource() instanceof TerrainDiffusionBiomeSource tdbs) {
                tdbs.setDatapackMultiNoiseOverride(override);
            }
        }));
        registries.lookup(Registries.WORLD_PRESET).ifPresent(presets -> presets.listElements().forEach(ref -> {
            if (ref.isBound()) {
                for (LevelStem stem : ref.value().createWorldDimensions().dimensions().values()) {
                    if (stem.generator().getBiomeSource() instanceof TerrainDiffusionBiomeSource tdbs) {
                        tdbs.setDatapackMultiNoiseOverride(override);
                    }
                }
            }
        }));
    }

    private static Climate.ParameterList<Holder<Biome>> parseMultiNoiseFromDimensionJson(
            ResourceManager resourceManager,
            HolderLookup.Provider registries,
            ResourceLocation resourceId,
            boolean isWorldPreset) {
        Optional<Resource> resOpt = resourceManager.getResource(resourceId);
        if (resOpt.isEmpty()) {
            return null;
        }
        try (var reader = new InputStreamReader(resOpt.get().open(), StandardCharsets.UTF_8)) {
            JsonElement rootEl = JsonParser.parseReader(reader);
            if (!rootEl.isJsonObject())
                return null;
            JsonObject root = rootEl.getAsJsonObject();
            JsonObject stemObj = root;
            if (isWorldPreset) {
                if (!root.has("dimensions") || !root.get("dimensions").isJsonObject())
                    return null;
                JsonObject dims = root.getAsJsonObject("dimensions");
                if (!dims.has("minecraft:overworld") || !dims.get("minecraft:overworld").isJsonObject())
                    return null;
                stemObj = dims.getAsJsonObject("minecraft:overworld");
            }
            if (!stemObj.has("generator") || !stemObj.get("generator").isJsonObject())
                return null;
            JsonObject gen = stemObj.getAsJsonObject("generator");
            if (!gen.has("biome_source") || !gen.get("biome_source").isJsonObject())
                return null;
            JsonObject bs = gen.getAsJsonObject("biome_source");
            if (!bs.has("type") || !bs.has("biomes") || !bs.get("biomes").isJsonArray()) {
                if (!isWorldPreset) {
                    LOG.warn(
                            "Ignoring {} biome_source (type={}, hasBiomesArray={}); only explicit multi_noise 'biomes' lists override Terrain Diffusion climate boxes",
                            resourceId, bs.has("type") ? bs.get("type").getAsString() : "missing",
                            bs.has("biomes") && bs.get("biomes").isJsonArray());
                }
                return null;
            }
            String bsType = bs.get("type").getAsString();
            if (!"minecraft:multi_noise".equals(bsType) && !"multi_noise".equals(bsType)) {
                if (!isWorldPreset) {
                    LOG.warn("Ignoring {} non-multi_noise biome_source type={}", resourceId, bsType);
                }
                return null;
            }

            Climate.ParameterList<Holder<Biome>> parsed = MultiNoiseBiomeSource.DIRECT_CODEC.codec()
                    .parse(RegistryOps.create(JsonOps.INSTANCE, registries), bs)
                    .result()
                    .filter(list -> !list.values().isEmpty())
                    .orElse(null);
            if (parsed != null) {
                LOG.info("Applied {} explicit multi_noise climate parameter entries from {}", parsed.values().size(),
                        resourceId);
            } else {
                LOG.warn("Failed to decode explicit multi_noise 'biomes' parameter list from {}", resourceId);
            }
            return parsed;
        } catch (Exception e) {
            LOG.warn("Failed reading {} for datapack multi_noise climate overrides: {}", resourceId, e.getMessage());
            return null;
        }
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

    private static boolean isModSparseBiome(ResourceKey<Biome> key) {
        return key.equals(FOREST_SPARSE) || key.equals(TAIGA_SPARSE) || key.equals(SNOWY_TAIGA_SPARSE);
    }

    private static CustomBiomeEntry toCustomEntry(Holder<Biome> holder) {
        Biome biome = holder.value();
        float mcTemp = biome.getBaseTemperature();
        return new CustomBiomeEntry(
                holder,
                mapMcTempToMultiNoise(mcTemp),
                biome.hasPrecipitation(),
                holder.is(BiomeTags.IS_OCEAN) || holder.is(BiomeTags.IS_DEEP_OCEAN),
                holder.is(BiomeTags.IS_BEACH),
                holder.is(BiomeTags.IS_MOUNTAIN),
                holder.is(BiomeTags.IS_RIVER));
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

    @Override
    protected Stream<Holder<Biome>> collectPossibleBiomes() {
        return ensureResolved().possibleBiomes().stream();
    }

    @Override
    public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler noise) {
        ResolvedState state = ensureResolved();
        Holder<Biome> defaultEntry = state.fallbackBiome();

        int blockX = QuartPos.toBlock(x);
        int blockY = QuartPos.toBlock(y);
        int blockZ = QuartPos.toBlock(z);

        int tileSize = TerrainDiffusionConfig.tileSize();
        int tileShift = Integer.numberOfTrailingZeros(tileSize);

        int tileX = blockX >> tileShift;
        int tileZ = blockZ >> tileShift;

        int blockStartX = tileX << tileShift;
        int blockStartZ = tileZ << tileShift;
        int blockEndX = blockStartX + tileSize;
        int blockEndZ = blockStartZ + tileSize;

        HeightmapData data = LocalTerrainProvider.getInstance()
                .fetchHeightmap(blockStartZ, blockStartX, blockEndZ, blockEndX);
        if (data == null || data.heightmap == null) {
            return defaultEntry;
        }
        return classifyFromHeightmap(state, data, blockStartX, blockStartZ, blockX, blockY, blockZ);
    }

    private static Holder<Biome> classifyFromHeightmap(
            ResolvedState state, HeightmapData data, int blockStartX, int blockStartZ,
            int blockX, int blockY, int blockZ) {
        int localX = Math.max(0, Math.min(data.width - 1, blockX - blockStartX));
        int localZ = Math.max(0, Math.min(data.height - 1, blockZ - blockStartZ));

        short elevMeters = data.heightmap[localZ][localX];
        short baseBiomeId = data.biomeIds != null ? data.biomeIds[localZ][localX] : (short) 1;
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
        return classifyAtBlock(state, blockX, blockY, blockZ, elevMeters, baseBiomeId, slope, tempC, precip,
                hasClimate);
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

    /**
     * Evaluates the biome and intermediate 6D Minecraft multi-noise climate coordinates
     * at the given block position and terrain inputs. Uses the exact same logic as worldgen.
     */
    public BiomeClimateSample sampleBiomeAndClimate(
            int blockX, int blockY, int blockZ,
            short elevMeters, short baseBiomeId, float slope,
            float tempC, float precip, boolean hasClimate) {
        return sampleAtBlock(ensureResolved(), blockX, blockY, blockZ,
                elevMeters, baseBiomeId, slope, tempC, precip, hasClimate);
    }

    /**
     * Convenience helper that evaluates {@link #sampleBiomeAndClimate} at the converted surface Y.
     */
    public BiomeClimateSample sampleSurfaceBiomeAndClimate(
            int blockX, int blockZ,
            short elevMeters, short baseBiomeId, float slope,
            float tempC, float precip, boolean hasClimate) {
        int surfaceY = HeightConverter.convertToMinecraftHeight(elevMeters);
        return sampleAtBlock(ensureResolved(), blockX, surfaceY, blockZ,
                elevMeters, baseBiomeId, slope, tempC, precip, hasClimate);
    }

    /**
     * Computes local slope magnitude using the same central-difference formula as
     * {@link #computeLocalSlope(HeightmapData, int, int)}.
     */
    public static float computeSlopeFromElevation(float[] elev, int height, int width, int localX, int localZ,
                                                  float pixelSizeM) {
        int x0 = Math.max(0, localX - 1);
        int x1 = Math.min(width - 1, localX + 1);
        int z0 = Math.max(0, localZ - 1);
        int z1 = Math.min(height - 1, localZ + 1);
        float dx = (elev[localZ * width + x1] - elev[localZ * width + x0]) / (float) Math.max(1, x1 - x0);
        float dz = (elev[z1 * width + localX] - elev[z0 * width + localX]) / (float) Math.max(1, z1 - z0);
        return (float) Math.sqrt(dx * dx + dz * dz) / Math.max(1.0f, pixelSizeM);
    }

    private static Holder<Biome> classifyAtBlock(
            ResolvedState state, int blockX, int blockY, int blockZ,
            short elevMeters, short baseBiomeId, float slope,
            float tempC, float precip, boolean hasClimate) {
        return sampleAtBlock(state, blockX, blockY, blockZ,
                elevMeters, baseBiomeId, slope, tempC, precip, hasClimate).biome();
    }

    private static BiomeClimateSample sampleAtBlock(
            ResolvedState state, int blockX, int blockY, int blockZ,
            short elevMeters, short baseBiomeId, float slope,
            float tempC, float precip, boolean hasClimate) {
        Holder<Biome> defaultEntry = state.fallbackBiome();
        int surfaceY = HeightConverter.convertToMinecraftHeight(elevMeters);
        int belowSurface = surfaceY - blockY;

        float[] tempHumid = resolveTemperatureAndHumidity(
                hasClimate, tempC, precip, baseBiomeId, elevMeters, blockX, blockZ);
        float temperature = tempHumid[0];
        float humidity = tempHumid[1];

        float cNoise = CONTINENT_NOISE.GetNoise(blockX, blockZ);
        float eNoise = EROSION_NOISE.GetNoise(blockX, blockZ);
        float wNoise = WEIRDNESS_NOISE.GetNoise(blockX, blockZ);

        float continentalness = computeContinentalness(elevMeters, cNoise);
        float erosion = computeErosion(elevMeters, slope, baseBiomeId, eNoise);
        float weirdness = clamp(wNoise * 2.35f, -0.95f, 0.95f);
        float depth = 0.0f;

        // Rivers ONLY occur where terrain is genuinely submerged below sea level
        // (elevMeters < 0 -> y < 63),
        // because TerrainDiffusionDensityFunction follows the ONNX heightmap and does
        // not carve water
        // channels above sea level. Dry land (elevMeters >= 0) must stay outside the
        // [-0.05, 0.05] valley band.
        if (elevMeters >= 0) {
            if (Math.abs(weirdness) < 0.065f) {
                weirdness = weirdness >= 0.0f ? 0.065f : -0.065f;
            }
        } else if (elevMeters >= -160 && Math.abs(weirdness) < 0.085f && cNoise > -0.05f) {
            continentalness = 0.02f;
            erosion = clamp(erosion, -0.35f, 0.40f);
            weirdness = 0.0f;
        }

        // 3D underground cave biome depth mapping
        if (belowSurface >= 24 && blockY <= 52) {
            float caveSelector = CAVE_NOISE.GetNoise(blockX, blockZ);
            if (blockY <= -16 && belowSurface >= 40 && (caveSelector > 0.08f || erosion < -0.35f)) {
                depth = 1.1f;
                erosion = -0.58f;
                continentalness = Math.max(continentalness, 0.45f);
            } else {
                depth = clamp((belowSurface - 16.0f) / 64.0f, 0.28f, 0.85f);
                if (caveSelector < -0.05f) {
                    continentalness = 0.88f;
                } else {
                    humidity = Math.max(humidity, 0.82f);
                }
            }
        }

        float clampedTemp = clamp(temperature, -1.0f, 1.0f);
        float clampedHumid = clamp(humidity, -1.0f, 1.0f);
        float clampedCont = clamp(continentalness, -1.18f, 1.0f);
        float clampedErosion = clamp(erosion, -1.0f, 1.0f);
        float clampedDepth = clamp(depth, 0.0f, 1.1f);

        // Surface custom datapack biomes added via #minecraft:is_overworld (not in
        // overworld.json)
        Holder<Biome> matched = null;
        if (clampedDepth < 0.1f && !state.extraCustomBiomes().isEmpty()) {
            float customPocket = CUSTOM_REGION_NOISE.GetNoise(blockX, blockZ);
            if (customPocket > 0.18f) {
                matched = selectExtraCustomBiome(
                        state.extraCustomBiomes(), temperature, humidity, elevMeters, slope, weirdness, blockX, blockZ);
            }
        }

        if (matched == null) {
            Climate.TargetPoint target = Climate.target(
                    clampedTemp, clampedHumid, clampedCont, clampedErosion, clampedDepth, weirdness);
            matched = state.overworldParameters().findValue(target);
        }
        Holder<Biome> resolved = matched != null ? matched : defaultEntry;
        ResourceLocation biomeId = resolved != null
                ? resolved.unwrapKey().map(ResourceKey::location).orElse(ResourceLocation.withDefaultNamespace("plains"))
                : ResourceLocation.withDefaultNamespace("plains");

        return new BiomeClimateSample(
                resolved, biomeId, surfaceY,
                clampedTemp, clampedHumid, clampedCont, clampedErosion, clampedDepth, weirdness,
                slope, tempC, precip, elevMeters, hasClimate);
    }

    private static float computeLocalSlope(HeightmapData data, int lx, int lz) {
        int x0 = Math.max(0, lx - 1);
        int x1 = Math.min(data.width - 1, lx + 1);
        int z0 = Math.max(0, lz - 1);
        int z1 = Math.min(data.height - 1, lz + 1);
        float dx = (data.heightmap[lz][x1] - data.heightmap[lz][x0]) / (float) Math.max(1, x1 - x0);
        float dz = (data.heightmap[z1][lx] - data.heightmap[z0][lx]) / (float) Math.max(1, z1 - z0);
        float pixelSizeM = WorldPipelineModelConfig.nativeResolution() / WorldScaleManager.getCurrentScale();
        return (float) Math.sqrt(dx * dx + dz * dz) / Math.max(1.0f, pixelSizeM);
    }

    private static float[] resolveTemperatureAndHumidity(
            boolean hasClimate, float tempC, float precip, short baseBiomeId, short elevMeters, int blockX,
            int blockZ) {
        float tNoise = TEMP_JITTER_NOISE.GetNoise(blockX, blockZ);
        float hNoise = HUMIDITY_NOISE.GetNoise(blockX, blockZ);

        if (hasClimate) {
            // Map tempC (-10..30) -> [-0.95..0.95] and precip (50..2200) -> [-0.85..0.85]
            float mappedTemp = ((tempC - 10.0f) / 18.0f) + 0.50f * tNoise;
            float mappedHumid = ((precip - 950.0f) / 900.0f) + 0.75f * hNoise;
            return new float[] { clamp(mappedTemp, -0.98f, 0.98f), clamp(mappedHumid, -0.98f, 0.98f) };
        }

        // Fallback when only heightmap + coarse baseBiomeId are present (e.g.,
        // synthetic TestHeightmapSupplier)
        float baseTemp;
        float baseHumid;
        switch (baseBiomeId) {
            case 3, 16, 32, 33, 48, 116 -> { // SNOWY_PLAINS, SNOWY_TAIGA, SNOWY_SLOPES, FROZEN_PEAKS, FROZEN_OCEAN,
                                             // SNOWY_TAIGA_SPARSE
                baseTemp = -0.68f;
                baseHumid = (baseBiomeId == 3) ? -0.30f : 0.25f;
            }
            case 15, 46, 115 -> { // TAIGA, COLD_OCEAN, TAIGA_SPARSE
                baseTemp = -0.28f;
                baseHumid = 0.25f;
            }
            case 31 -> { // GROVE (used for dry/cool or snowy-mountain transition in BiomeClassifier)
                baseTemp = elevMeters > 1500 ? -0.45f : 0.05f;
                baseHumid = -0.28f;
            }
            case 8, 108, 29 -> { // FOREST, FOREST_SPARSE, MEADOW
                baseTemp = 0.06f;
                baseHumid = 0.25f;
            }
            case 1, 19, 35, 44 -> { // PLAINS, WINDSWEPT_HILLS, STONY_PEAKS, OCEAN
                baseTemp = 0.12f;
                baseHumid = 0.0f;
            }
            case 6 -> { // SWAMP
                baseTemp = 0.25f;
                baseHumid = 0.45f;
            }
            case 17 -> { // SAVANNA
                baseTemp = 0.42f;
                baseHumid = -0.35f;
            }
            case 5, 26 -> { // DESERT, BADLANDS
                baseTemp = 0.72f;
                baseHumid = -0.52f;
            }
            case 23, 41 -> { // JUNGLE, WARM_OCEAN
                baseTemp = 0.70f;
                baseHumid = 0.48f;
            }
            default -> {
                baseTemp = 0.05f;
                baseHumid = 0.0f;
            }
        }

        float temp = baseTemp + 0.80f * tNoise;
        float humid = baseHumid + 1.15f * hNoise;
        return new float[] { clamp(temp, -0.98f, 0.98f), clamp(humid, -0.98f, 0.98f) };
    }

    private static float computeContinentalness(short elevMeters, float cNoise) {
        if (elevMeters < 0) {
            if (elevMeters < -420 && cNoise > 0.0f) {
                return -1.12f; // mushroom_fields pocket in deep isolated ocean
            }
            if (elevMeters < -260) {
                return clamp(-0.72f + 0.42f * cNoise, -1.03f, -0.47f); // deep oceans
            }
            return clamp(-0.32f + 0.28f * cNoise, -0.44f, -0.20f); // shallow oceans
        }
        if (elevMeters >= 5 && elevMeters <= 180 && cNoise > 0.36f) {
            return -1.12f; // above-water mushroom island pocket
        }
        if (elevMeters <= 32) {
            return -0.15f; // coast (beach / snowy_beach / stony_shore)
        }
        if (elevMeters > 2000) {
            return clamp(0.55f + 0.40f * cNoise, 0.32f, 0.95f); // strictly farInland for high alpine peaks
        }
        // Inland: span nearInland (-0.11..0.03), midInland (0.03..0.30), farInland
        // (0.30..1.0)
        float elevFactor = clamp((elevMeters - 32.0f) / 1400.0f, 0.0f, 0.72f);
        return clamp(0.05f + elevFactor + 0.88f * cNoise, -0.10f, 0.92f);
    }

    private static float computeErosion(short elevMeters, float slope, short baseBiomeId, float eNoise) {
        if (elevMeters < 0) {
            return clamp(0.10f + 0.75f * eNoise, -0.80f, 0.80f);
        }
        if (elevMeters <= 32) {
            // Steep coast -> stony_shore (erosion < -0.2225), gentle -> beach
            return (slope > 0.22f || eNoise < -0.05f) ? -0.52f : 0.26f;
        }
        if (elevMeters > 2000 || slope > 0.68f) {
            return clamp(-0.74f + 0.55f * eNoise, -0.98f, -0.42f); // strictly E0/E1 peaks/slopes
        }
        if (elevMeters > 650 || slope > 0.28f) {
            return clamp(-0.22f + 0.85f * eNoise, -0.75f, 0.56f); // plateaus / hills / meadows
        }
        if (baseBiomeId == 6 || (elevMeters < 170 && slope < 0.14f && eNoise > 0.14f)) {
            return clamp(0.68f + 0.35f * eNoise, 0.56f, 0.95f); // swamp / mangrove_swamp
        }
        if (elevMeters >= 150 && eNoise >= 0.08f && eNoise <= 0.22f) {
            return 0.50f; // erosion 5 ([0.45, 0.55]) band for windswept_savanna /
                          // windswept_gravelly_hills
        }
        // Lowland/midland: span flat (0.05..0.45), windswept (0.45..0.55), hills
        // (-0.375..0.05), eroded (0.55..0.85)
        return clamp(0.18f + 1.35f * eNoise, -0.48f, 0.85f);
    }

    private static Holder<Biome> selectExtraCustomBiome(
            List<CustomBiomeEntry> customBiomes,
            float targetTemp,
            float targetHumid,
            short elevMeters,
            float slope,
            float weirdness,
            int blockX,
            int blockZ) {
        boolean isOcean = elevMeters < 0;
        boolean isBeach = elevMeters >= 0 && elevMeters <= 32;
        boolean isMountain = elevMeters > 1200 || slope > 0.45f;
        boolean isRiver = elevMeters < 0 && elevMeters >= -160 && Math.abs(weirdness) < 0.085f;

        List<CustomBiomeEntry> candidates = new ArrayList<>();
        double bestScore = Double.MAX_VALUE;

        for (CustomBiomeEntry entry : customBiomes) {
            // Respect ocean/land tag if custom biome is explicitly tagged as ocean. Let
            // rivers bypass this check (because they are also submerged) unless tag doesn't
            // match elevation
            if (entry.isRiver() ? !isRiver : entry.isOcean() != isOcean) {
                continue;
            }
            if (entry.isBeach() && !isBeach && elevMeters > 60) {
                continue;
            }
            double score = Math.abs(entry.targetTemp() - targetTemp) * 2.0;
            if (entry.isMountain() && !isMountain)
                score += 0.6;
            if (!entry.isMountain() && isMountain && entry.targetTemp() > -0.2f)
                score += 0.4;
            if (entry.isRiver() && !isRiver)
                score += 0.8;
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
            return candidates.get(0).holder();
        }
        float pick = CUSTOM_PICK_NOISE.GetNoise(blockX, blockZ);
        int idx = Math.floorMod((int) Math.floor((pick + 0.6f) * candidates.size() / 1.2f), candidates.size());
        return candidates.get(idx).holder();
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    private static final int LOCATE_MAX_TILES = Integer.getInteger("terraindiffusion.locateMaxTiles", 256);
    private static final int LOCATE_MAX_COARSE_TILES = Integer.getInteger("terraindiffusion.locateMaxCoarseTiles", 9);
    private static final int LOCATE_MIN_Y = -64;
    private static final int LOCATE_MAX_Y = 320;

    @Override
    public Pair<BlockPos, Holder<Biome>> findClosestBiome3d(BlockPos origin, int radius,
            int horizontalBlockCheckInterval, int verticalBlockCheckInterval, Predicate<Holder<Biome>> predicate,
            Climate.Sampler noiseSampler, LevelReader world) {
        if (possibleBiomes().stream().noneMatch(predicate)) {
            return null;
        }

        int minY = world != null ? world.getMinBuildHeight() : LOCATE_MIN_Y;
        int maxY = world != null ? world.getMaxBuildHeight() - 1 : LOCATE_MAX_Y;
        int vStep = Math.max(4, verticalBlockCheckInterval);
        int[] ys = verticalOffsets(origin.getY(), minY, maxY, vStep);
        return locate(origin.getX(), origin.getZ(), ys, radius, horizontalBlockCheckInterval, predicate, noiseSampler,
                true);
    }

    @Override
    public Pair<BlockPos, Holder<Biome>> findBiomeHorizontal(int x, int y, int z, int radius, int blockCheckInterval,
            Predicate<Holder<Biome>> predicate, RandomSource random, boolean bl, Climate.Sampler noiseSampler) {
        boolean allowComputeCoarse = bl || radius > 128 || blockCheckInterval > 1;
        return locate(x, z, new int[] { y }, radius, blockCheckInterval, predicate, noiseSampler, allowComputeCoarse);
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

    /**
     * Bounded square-ring search for biome location.
     *
     * <p>
     * When a synthetic {@code TestHeightmapSupplier} is installed (without a
     * {@code TestCoarseSupplier}), samples full-resolution {@link #getNoiseBiome}
     * capped at {@code LOCATE_MAX_TILES}. On the real ONNX {@code WorldPipeline},
     * never triggers uncached high-resolution 256x256 tile inference: uses
     * already-cached
     * tiles first and otherwise samples the cheap coarse pipeline stage (with
     * {@code allowComputeCoarse == false} during stronghold ring placement so
     * spawn chunk generation never stalls on out-of-range tiles).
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
        Set<Long> tiles = new HashSet<>();
        Set<Long> coarseTiles = new HashSet<>();

        for (int r = 0; r <= radius; r += step) {
            long bestDist = Long.MAX_VALUE;
            BlockPos bestPos = null;
            Holder<Biome> bestBiome = null;
            int points = r == 0 ? 1 : (8 * r) / step;
            for (int k = 0; k < points; k++) {
                int dx, dz;
                if (r == 0) {
                    dx = 0;
                    dz = 0;
                } else {
                    int side = 2 * r / step;
                    int s = k / side;
                    int o = (k % side) * step - r;
                    switch (s) {
                        case 0 -> {
                            dx = o;
                            dz = -r;
                        }
                        case 1 -> {
                            dx = r;
                            dz = o;
                        }
                        case 2 -> {
                            dx = -o;
                            dz = r;
                        }
                        default -> {
                            dx = -r;
                            dz = -o;
                        }
                    }
                }
                int bx = cx + dx, bz = cz + dz;
                if (useHighResSupplier) {
                    long tileKey = (((long) (bx >> tileShift)) << 32) ^ ((bz >> tileShift) & 0xffffffffL);
                    if (!tiles.contains(tileKey)) {
                        if (tiles.size() >= LOCATE_MAX_TILES)
                            continue;
                        tiles.add(tileKey);
                    }
                    for (int y : ys) {
                        Holder<Biome> b = getNoiseBiome(QuartPos.fromBlock(bx), QuartPos.fromBlock(y),
                                QuartPos.fromBlock(bz), sampler);
                        if (b != null && predicate.test(b)) {
                            long d = (long) dx * dx + (long) dz * dz + (long) (y - ys[0]) * (y - ys[0]);
                            if (d < bestDist) {
                                bestDist = d;
                                bestPos = new BlockPos(bx, y, bz);
                                bestBiome = b;
                            }
                            break;
                        }
                    }
                } else {
                    int blockStartX = (bx >> tileShift) << tileShift;
                    int blockStartZ = (bz >> tileShift) << tileShift;
                    HeightmapData cachedData = LocalTerrainProvider.getCachedHeightmap(
                            blockStartZ, blockStartX, blockStartZ + tileSize, blockStartX + tileSize);
                    if (cachedData != null && cachedData.heightmap != null) {
                        for (int y : ys) {
                            Holder<Biome> b = classifyFromHeightmap(
                                    state, cachedData, blockStartX, blockStartZ,
                                    QuartPos.toBlock(QuartPos.fromBlock(bx)),
                                    QuartPos.toBlock(QuartPos.fromBlock(y)),
                                    QuartPos.toBlock(QuartPos.fromBlock(bz)));
                            if (b != null && predicate.test(b)) {
                                long d = (long) dx * dx + (long) dz * dz + (long) (y - ys[0]) * (y - ys[0]);
                                if (d < bestDist) {
                                    bestDist = d;
                                    bestPos = new BlockPos(bx, y, bz);
                                    bestBiome = b;
                                }
                                break;
                            }
                        }
                        continue;
                    }

                    int[] coarseCoords = LocalTerrainProvider.blockToCoarseCoords(bx, bz);
                    long coarseTileKey = (((long) Math.floorDiv(coarseCoords[0], coarseStride)) << 32)
                            ^ (Math.floorDiv(coarseCoords[1], coarseStride) & 0xffffffffL);
                    if (allowComputeCoarse && !coarseTiles.contains(coarseTileKey)) {
                        if (coarseTiles.size() >= LOCATE_MAX_COARSE_TILES)
                            continue;
                        coarseTiles.add(coarseTileKey);
                    }

                    CoarseSample sample = LocalTerrainProvider.sampleCoarseAtBlock(bx, bz, allowComputeCoarse);
                    if (sample == null)
                        continue;

                    for (int y : ys) {
                        Holder<Biome> b = classifyAtBlock(
                                state,
                                QuartPos.toBlock(QuartPos.fromBlock(bx)),
                                QuartPos.toBlock(QuartPos.fromBlock(y)),
                                QuartPos.toBlock(QuartPos.fromBlock(bz)),
                                sample.elevMeters,
                                (short) 1,
                                0.0f,
                                sample.tempC,
                                sample.precip,
                                true);
                        if (b != null && predicate.test(b)) {
                            long d = (long) dx * dx + (long) dz * dz + (long) (y - ys[0]) * (y - ys[0]);
                            if (d < bestDist) {
                                bestDist = d;
                                bestPos = new BlockPos(bx, y, bz);
                                bestBiome = b;
                            }
                            break;
                        }
                    }
                }
            }
            if (bestPos != null)
                return Pair.of(bestPos, bestBiome);
        }
        return null;
    }
}
