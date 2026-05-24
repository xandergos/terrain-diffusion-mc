package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.RegistryOps;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;

import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Stream;

import com.github.xandergos.terraindiffusionmc.biome.BiomePalette;

public class TerrainDiffusionBiomeSource extends BiomeSource {
    public static final MapCodec<TerrainDiffusionBiomeSource> CODEC = RecordCodecBuilder.mapCodec((instance) ->
            instance.group(
                    RegistryOps.retrieveGetter(Registries.BIOME)
            ).apply(instance, instance.stable(TerrainDiffusionBiomeSource::new)));

    private static final int CAVE_SURFACE_MARGIN = 18;
    private static final int CAVE_MAX_Y = 56;
    private static final int DEEP_DARK_MAX_Y = -24;

    private HolderGetter<Biome> biomeLookup;
    private Map<Short, Holder<Biome>> biomeIdMap = null;

    public TerrainDiffusionBiomeSource(HolderGetter<Biome> biomeLookup) {
        this.biomeLookup = biomeLookup;
    }

    @Override
    protected MapCodec<? extends BiomeSource> codec() {
        return CODEC;
    }

    private void requireBiomeIdMap() {
        if (biomeIdMap == null) {
            biomeIdMap = BiomePalette.buildHolderMap(this.biomeLookup);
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
        Holder<Biome> defaultEntry = biomeIdMap.get(BiomePalette.DEFAULT);

        // x, y, z are in quart coordinates (block / 4)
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

        HeightmapData data = LocalTerrainProvider.getInstance().fetchHeightmap(blockStartZ, blockStartX, blockEndZ, blockEndX);
        if (data != null && data.biomeIds != null) {
            int localX = Math.max(0, Math.min(data.width  - 1, blockX - blockStartX));
            int localZ = Math.max(0, Math.min(data.height - 1, blockZ - blockStartZ));
            short surfaceBiome = data.biomeIds[localZ][localX];

            if (data.heightmap != null) {
                int surfaceY = HeightConverter.convertToMinecraftHeight(data.heightmap[localZ][localX]);
                short undergroundBiome = selectUndergroundBiome(surfaceBiome, blockX, blockY, blockZ, surfaceY);
                Holder<Biome> undergroundEntry = biomeIdMap.get(undergroundBiome);
                if (undergroundEntry != null) return undergroundEntry;
            }

            Holder<Biome> entry = biomeIdMap.get(surfaceBiome);
            if (entry != null) return entry;
        }

        return defaultEntry;
    }

    private static short selectUndergroundBiome(short surfaceBiome, int blockX, int blockY, int blockZ, int surfaceY) {
        int depth = surfaceY - blockY;
        if (depth < CAVE_SURFACE_MARGIN || blockY > CAVE_MAX_Y || blockY < -64) {
            return surfaceBiome;
        }

        float broad = valueNoise01(blockX, blockZ, 112, 0x5EED_CA7E);
        float medium = valueNoise01(blockX, blockZ, 48, 0x51A7_EC0D);
        float fine = valueNoise01(blockX, blockZ, 22, 0x0D15_EA5E);
        float cavePatch = 0.55f * broad + 0.30f * medium + 0.15f * fine;

        if (blockY <= DEEP_DARK_MAX_Y && depth > 42) {
            float deepPatch = 0.70f * valueNoise01(blockX, blockZ, 140, 0xD33B_DA2C)
                    + 0.30f * valueNoise01(blockX, blockZ, 52, 0xA11C_0DE5);
            if (deepPatch > 0.76f) {
                return BiomePalette.DEEP_DARK;
            }
        }

        if (blockY >= -24 && blockY <= 48) {
            float lushScore = cavePatch
                    + (isLushSurface(surfaceBiome) ? 0.22f : 0f)
                    - (isDrySurface(surfaceBiome) ? 0.18f : 0f)
                    + (surfaceY > 95 ? 0.05f : 0f);
            if (lushScore > 0.78f) {
                return BiomePalette.LUSH_CAVES;
            }
        }

        if (blockY >= -54 && blockY <= 52) {
            float dripstoneScore = (1.0f - cavePatch)
                    + (isDrySurface(surfaceBiome) ? 0.25f : 0f)
                    + (isStonySurface(surfaceBiome) ? 0.12f : 0f)
                    - (isLushSurface(surfaceBiome) ? 0.12f : 0f);
            if (dripstoneScore > 0.82f) {
                return BiomePalette.DRIPSTONE_CAVES;
            }
        }

        return surfaceBiome;
    }

    private static boolean isLushSurface(short biome) {
        return biome == BiomePalette.JUNGLE
                || biome == BiomePalette.SPARSE_JUNGLE
                || biome == BiomePalette.BAMBOO_JUNGLE
                || biome == BiomePalette.SWAMP
                || biome == BiomePalette.MANGROVE_SWAMP
                || biome == BiomePalette.DARK_FOREST
                || biome == BiomePalette.FLOWER_FOREST
                || biome == BiomePalette.CHERRY_GROVE
                || biome == BiomePalette.OLD_GROWTH_BIRCH_FOREST;
    }

    private static boolean isDrySurface(short biome) {
        return biome == BiomePalette.DESERT
                || biome == BiomePalette.SAVANNA
                || biome == BiomePalette.SAVANNA_PLATEAU
                || biome == BiomePalette.WINDSWEPT_SAVANNA
                || biome == BiomePalette.BADLANDS
                || biome == BiomePalette.ERODED_BADLANDS
                || biome == BiomePalette.WOODED_BADLANDS;
    }

    private static boolean isStonySurface(short biome) {
        return biome == BiomePalette.STONY_PEAKS
                || biome == BiomePalette.WINDSWEPT_HILLS
                || biome == BiomePalette.WINDSWEPT_GRAVELLY_HILLS
                || biome == BiomePalette.JAGGED_PEAKS;
    }

    private static float valueNoise01(int blockX, int blockZ, int scale, int salt) {
        int x0 = Math.floorDiv(blockX, scale);
        int z0 = Math.floorDiv(blockZ, scale);
        float fx = Math.floorMod(blockX, scale) / (float) scale;
        float fz = Math.floorMod(blockZ, scale) / (float) scale;
        float sx = smoothstep(fx);
        float sz = smoothstep(fz);

        float a = hash01(x0,     z0,     salt);
        float b = hash01(x0 + 1, z0,     salt);
        float c = hash01(x0,     z0 + 1, salt);
        float d = hash01(x0 + 1, z0 + 1, salt);
        float ab = lerp(a, b, sx);
        float cd = lerp(c, d, sx);
        return lerp(ab, cd, sz);
    }

    private static float hash01(int x, int z, int salt) {
        int h = salt;
        h ^= x * 0x632BE5AB;
        h = Integer.rotateLeft(h, 13);
        h ^= z * 0x85157AF5;
        h ^= h >>> 16;
        h *= 0x7FEB352D;
        h ^= h >>> 15;
        return (h & 0x00FFFFFF) / (float) 0x01000000;
    }

    private static float smoothstep(float t) {
        return t * t * (3f - 2f * t);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    @Override
    public Pair<BlockPos, Holder<Biome>> findClosestBiome3d(BlockPos origin, int radius, int horizontalBlockCheckInterval, int verticalBlockCheckInterval, Predicate<Holder<Biome>> predicate, Climate.Sampler noiseSampler, LevelReader world) {
        return null;
    }

    @Override
    public Pair<BlockPos, Holder<Biome>> findBiomeHorizontal(int x, int y, int z, int radius, int blockCheckInterval, Predicate<Holder<Biome>> predicate, RandomSource random, boolean bl, Climate.Sampler noiseSampler) {
        return null;
    }
}
