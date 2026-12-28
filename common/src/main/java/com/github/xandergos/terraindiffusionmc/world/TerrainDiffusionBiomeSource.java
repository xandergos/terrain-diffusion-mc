package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import com.mojang.datafixers.util.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelReader;
import java.util.function.Predicate;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import com.github.xandergos.terraindiffusionmc.MinecraftApi;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;

import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;

import java.util.Map;
import java.util.stream.Stream;

import com.github.xandergos.terraindiffusionmc.pipeline.biome.BiomeCatalog;
import net.minecraft.world.level.levelgen.DensityFunction;

public class TerrainDiffusionBiomeSource extends BiomeSource {
    public static final MapCodec<TerrainDiffusionBiomeSource> CODEC = RecordCodecBuilder.mapCodec((instance) ->
            instance.group(
                    RegistryOps.retrieveGetter(Registries.BIOME),
                    com.mojang.serialization.Codec.BOOL.optionalFieldOf("caves",true)
                            .forGetter(TerrainDiffusionBiomeSource::cavesEnabled)
            ).apply(instance, instance.stable(TerrainDiffusionBiomeSource::new)));


    private final HolderGetter<Biome> biomeLookup;
    private volatile Map<Short, Holder<Biome>> biomeIdMap;

    private final boolean caves;
    public boolean cavesEnabled() { return caves; }

    public TerrainDiffusionBiomeSource(HolderGetter<Biome> biomeLookup) {
        this(biomeLookup, true);
    }

    private TerrainDiffusionBiomeSource(HolderGetter<Biome> biomeLookup,boolean caves) {
        this.caves = caves;
        this.biomeLookup = biomeLookup;
    }

    @Override
    protected MapCodec<? extends BiomeSource> codec() {
        return CODEC;
    }

    private void requireBiomeIdMap() {
        if (biomeIdMap == null) {
            var resolved = new java.util.LinkedHashMap<Short, Holder<Biome>>();
            for (var entry : BiomeCatalog.ALL) {
                var id = entry.custom() ? MinecraftApi.id(entry.path()) : MinecraftApi.vanilla(entry.path());
                resolved.put(entry.id(), biomeLookup.getOrThrow(ResourceKey.create(Registries.BIOME, id)));
            }
            biomeIdMap = java.util.Collections.unmodifiableMap(resolved);
        }
    }

    @Override
    protected Stream<Holder<Biome>> collectPossibleBiomes() {
        requireBiomeIdMap();
        return biomeIdMap.values().stream();
    }

    @Override
    public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler noise) {
        requireBiomeIdMap();
        Holder<Biome> defaultEntry = biomeIdMap.get((short) 1);

        // Remote clients have chunk biome data, but no local model or world seed.
        if (!LocalTerrainProvider.isActive()) return defaultEntry;

        // x, y, z are in quart coordinates (block / 4)
        int blockX = QuartPos.toBlock(x);
        int blockZ = QuartPos.toBlock(z);

        var provider = LocalTerrainProvider.getInstance();
        int blockY = QuartPos.toBlock(y);
        short biome = provider.biomeAt(blockX, blockZ);
        if (caves && noise != null) {
            int depth = provider.heightAt(blockX, blockZ) - blockY;
            if (depth >= 24) {
                var pos = new DensityFunction.SinglePointContext(blockX, blockY, blockZ);
                double erosion = noise.erosion().compute(pos);
                double moisture = noise.humidity().compute(pos);
                if (depth >= 80 && erosion < -0.24) biome = 54;
                else if (moisture > 0.26) biome = 52;
                else if (moisture < -0.27) biome = 53;
            }
        }
        return biomeIdMap.getOrDefault(biome, defaultEntry);
    }

    /** Ring placement requests hundreds of unrelated regions at startup. Vanilla
     * retains the deterministic ring position when no biome relocation is supplied. */
    @Override
    public Pair<BlockPos, Holder<Biome>> findBiomeHorizontal(int x, int y, int z, int radius,
            Predicate<Holder<Biome>> predicate, RandomSource random, Climate.Sampler sampler) {
        if (radius >= 112 || !LocalTerrainProvider.isActive()) return null;
        return super.findBiomeHorizontal(x, y, z, radius, predicate, random, sampler);
    }

    /** Restrict explicit biome searches to decoded tiles,
     * so /locate cannot cause a server-wide inference backlog. */
    @Override
    public Pair<BlockPos, Holder<Biome>> findClosestBiome3d(BlockPos origin, int radius, int step,
            int verticalStep, Predicate<Holder<Biome>> predicate, Climate.Sampler sampler, LevelReader world) {
        if (!LocalTerrainProvider.isActive() || step <= 0) return null;
        requireBiomeIdMap();
        var provider = LocalTerrainProvider.getInstance();
        int size = TerrainDiffusionConfig.tileSize();
        long best = Long.MAX_VALUE;
        Pair<BlockPos, Holder<Biome>> found = null;
        for (var tile : provider.loadedTiles()) {
            int fromX = Math.max(origin.getX() - radius, tile.x());
            int fromZ = Math.max(origin.getZ() - radius, tile.z());
            int toX = Math.min(origin.getX() + radius, tile.x() + size - 1);
            int toZ = Math.min(origin.getZ() + radius, tile.z() + size - 1);
            for (int z = fromZ + Math.floorMod(origin.getZ() - fromZ, step); z <= toZ; z += step) {
                for (int x = fromX + Math.floorMod(origin.getX() - fromX, step); x <= toX; x += step) {
                    long dx = x - origin.getX(), dz = z - origin.getZ();
                    long distance = dx * dx + dz * dz;
                    if (distance >= best) continue;
                    short biomeId = tile.data().biomeIds[(z - tile.z()) & ~3][(x - tile.x()) & ~3];
                    var biome = biomeIdMap.get(biomeId);
                    if (biome != null && predicate.test(biome)) {
                        best = distance;
                        found = Pair.of(new BlockPos(x, origin.getY(), z), biome);
                    }
                }
            }
        }
        if (found != null || sampler == null) return found;
        if (!predicate.test(biomeIdMap.get((short)52)) && !predicate.test(biomeIdMap.get((short)53))
                && !predicate.test(biomeIdMap.get((short)54))) return null;
        for (var tile : provider.loadedTiles()) {
            for (int z = tile.z(); z < tile.z() + size; z += Math.max(step, 32)) {
                for (int x = tile.x(); x < tile.x() + size; x += Math.max(step, 32)) {
                    long dx = x - origin.getX(), dz = z - origin.getZ();
                    if (dx * dx + dz * dz > (long)radius * radius) continue;
                    int floor = world.dimensionType().minY() + 8;
                    for (int y = provider.heightAt(x,z) - 32; y >= floor; y -= Math.max(16, verticalStep)) {
                        var biome = getNoiseBiome(x >> 2, y >> 2, z >> 2, sampler);
                        if (predicate.test(biome)) return Pair.of(new BlockPos(x, y, z), biome);
                    }
                }
            }
        }
        return null;
    }
}
