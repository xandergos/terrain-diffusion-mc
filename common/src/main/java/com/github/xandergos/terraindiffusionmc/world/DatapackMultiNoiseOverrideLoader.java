package com.github.xandergos.terraindiffusionmc.world;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.dimension.LevelStem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Loads explicit {@code multi_noise} biome parameter lists from datapacks (such
 * as WWOO)
 * and applies them to {@link TerrainDiffusionBiomeSource} instances inside
 * world registries.
 */
final class DatapackMultiNoiseOverrideLoader {
    private static final Logger LOG = LoggerFactory.getLogger(DatapackMultiNoiseOverrideLoader.class);

    private static final ResourceLocation OVERWORLD_DIMENSION_JSON = ResourceLocation
            .withDefaultNamespace("dimension/overworld.json");
    private static final ResourceLocation NORMAL_PRESET_JSON = ResourceLocation
            .withDefaultNamespace("worldgen/world_preset/normal.json");

    private DatapackMultiNoiseOverrideLoader() {
    }

    static boolean apply(
            ResourceManager resourceManager,
            HolderLookup.Provider registries,
            TerrainDiffusionBiomeSource target) {
        if (resourceManager == null || registries == null) {
            return false;
        }
        Climate.ParameterList<Holder<Biome>> parsed = parseFromResource(resourceManager, registries,
                OVERWORLD_DIMENSION_JSON, false);
        if (parsed == null) {
            parsed = parseFromResource(resourceManager, registries, NORMAL_PRESET_JSON, true);
        }
        applyToRegistrySources(registries, parsed);
        if (target != null) {
            target.setDatapackMultiNoiseOverride(parsed);
        }
        return parsed != null;
    }

    private static void applyToRegistrySources(
            HolderLookup.Provider registries,
            Climate.ParameterList<Holder<Biome>> override) {
        registries.lookup(Registries.LEVEL_STEM).ifPresent(levelStems -> levelStems.listElements().forEach(ref -> {
            if (ref.isBound() && ref.value().generator().getBiomeSource() instanceof TerrainDiffusionBiomeSource tdbs) {
                tdbs.setDatapackMultiNoiseOverride(override);
            }
        }));
        // Separate override accessed through the WorldPreset registry rather than
        // LevelStem. Under normal Minecraft loading, dimensions from WorldPresets are
        // 'baked' into the LevelStem registry, thus necessitating only the override in
        // LevelStem. However, since `StandaloneBiomeBootstrap` only loads the TD
        // WorldPreset without performing the 'bake' step, this override is needed to
        // ensure datapack biomes get in through that path as well.
        // TODO: take a second look at these code paths and see if they can be
        // refactored more intuitively.
        registries.lookup(Registries.WORLD_PRESET).ifPresent(presets -> presets.listElements().forEach(ref -> {
            if (!ref.isBound()) {
                return;
            }
            for (LevelStem stem : ref.value().createWorldDimensions().dimensions().values()) {
                if (stem.generator().getBiomeSource() instanceof TerrainDiffusionBiomeSource tdbs) {
                    tdbs.setDatapackMultiNoiseOverride(override);
                }
            }
        }));
    }

    private static Climate.ParameterList<Holder<Biome>> parseFromResource(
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
            if (!rootEl.isJsonObject()) {
                return null;
            }
            JsonObject biomeSourceObj = extractBiomeSourceObject(rootEl.getAsJsonObject(), isWorldPreset);
            if (biomeSourceObj == null || !isExplicitMultiNoise(biomeSourceObj, resourceId, isWorldPreset)) {
                return null;
            }
            Climate.ParameterList<Holder<Biome>> parsed = MultiNoiseBiomeSource.DIRECT_CODEC.codec()
                    .parse(RegistryOps.create(JsonOps.INSTANCE, registries), biomeSourceObj)
                    .result()
                    .filter(list -> !list.values().isEmpty())
                    .orElse(null);
            if (parsed != null) {
                LOG.info("Applied {} explicit multi_noise climate parameter entries from {}",
                        parsed.values().size(), resourceId);
            } else {
                LOG.warn("Failed to decode explicit multi_noise 'biomes' parameter list from {}", resourceId);
            }
            return parsed;
        } catch (Exception e) {
            LOG.warn("Failed reading {} for datapack multi_noise climate overrides: {}", resourceId, e.getMessage());
            return null;
        }
    }

    private static JsonObject extractBiomeSourceObject(JsonObject root, boolean isWorldPreset) {
        JsonObject stemObj = root;
        if (isWorldPreset) {
            JsonObject dims = getObject(root, "dimensions");
            stemObj = getObject(dims, "minecraft:overworld");
        }
        JsonObject generator = getObject(stemObj, "generator");
        return getObject(generator, "biome_source");
    }

    private static boolean isExplicitMultiNoise(
            JsonObject biomeSource, ResourceLocation resourceId, boolean isWorldPreset) {
        boolean hasType = biomeSource.has("type");
        boolean hasBiomesArray = biomeSource.has("biomes") && biomeSource.get("biomes").isJsonArray();
        if (!hasType || !hasBiomesArray) {
            if (!isWorldPreset) {
                LOG.warn(
                        "Ignoring {} biome_source (type={}, hasBiomesArray={}); only explicit multi_noise 'biomes' lists override Terrain Diffusion climate boxes",
                        resourceId, hasType ? biomeSource.get("type").getAsString() : "missing", hasBiomesArray);
            }
            return false;
        }
        String type = biomeSource.get("type").getAsString();
        if (!"minecraft:multi_noise".equals(type) && !"multi_noise".equals(type)) {
            if (!isWorldPreset) {
                LOG.warn("Ignoring {} non-multi_noise biome_source type={}", resourceId, type);
            }
            return false;
        }
        return true;
    }

    private static JsonObject getObject(JsonObject parent, String key) {
        if (parent == null || !parent.has(key) || !parent.get(key).isJsonObject()) {
            return null;
        }
        return parent.getAsJsonObject(key);
    }
}
