package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.biome.BiomePalette;

/**
 * Biome-only underground rules for Terrain Diffusion worlds.
 *
 * <p>Actual cave carving is intentionally left to Minecraft's own cave density functions and
 * carvers. This class only prevents surface biomes such as plains, forests and deserts from being
 * reported far enough below the generated surface, where visible cave interiors should use the vanilla cave-biome family.</p>
 */
public final class TerrainDiffusionCaveRules {
    private static final int SURFACE_MARGIN = 24;
    private static final int CAVE_BIOME_MAX_Y = 128;
    private static final int DEEP_DARK_MAX_Y = -28;

    private TerrainDiffusionCaveRules() {}

    public static short selectCaveBiome(short surfaceBiome, int x, int y, int z, int surfaceY) {
        int depth = surfaceY - y;
        if (depth < SURFACE_MARGIN || y > CAVE_BIOME_MAX_Y) {
            return surfaceBiome;
        }

        if (y <= DEEP_DARK_MAX_Y && depth > 46) {
            double deepPatch = 0.68 * valueNoise2d01(x, z, 192, 0xD33B_DA2C)
                    + 0.32 * valueNoise2d01(x, z, 80, 0xA11C_0DE5);
            if (deepPatch > 0.78) {
                return BiomePalette.DEEP_DARK;
            }
        }

        double broad = valueNoise2d01(x, z, 144, 0x5EED_CA7E);
        double medium = valueNoise2d01(x, z, 64, 0x51A7_EC0D);
        double fine = valueNoise2d01(x, z, 28, 0x0D15_EA5E);
        double cavePatch = 0.56 * broad + 0.30 * medium + 0.14 * fine;

        double lushScore = cavePatch
                + (isLushSurface(surfaceBiome) ? 0.20 : 0.0)
                + (isMoistTemperateSurface(surfaceBiome) ? 0.10 : 0.0)
                - (isDrySurface(surfaceBiome) ? 0.28 : 0.0)
                - (isFrozenSurface(surfaceBiome) ? 0.18 : 0.0)
                + (surfaceY > 92 ? 0.04 : 0.0);
        if (y >= -30 && y <= 44 && lushScore > 0.72) {
            return BiomePalette.LUSH_CAVES;
        }

        double dripstoneScore = (1.0 - cavePatch)
                + (isDrySurface(surfaceBiome) ? 0.22 : 0.0)
                + (isStonySurface(surfaceBiome) ? 0.10 : 0.0)
                - (isLushSurface(surfaceBiome) ? 0.08 : 0.0);
        if (y >= -54 && y <= 48 && dripstoneScore > 0.70) {
            return BiomePalette.DRIPSTONE_CAVES;
        }

        return BiomePalette.DRIPSTONE_CAVES;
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

    private static boolean isMoistTemperateSurface(short biome) {
        return biome == BiomePalette.FOREST
                || biome == BiomePalette.BIRCH_FOREST
                || biome == BiomePalette.OLD_GROWTH_PINE_TAIGA
                || biome == BiomePalette.OLD_GROWTH_SPRUCE_TAIGA
                || biome == BiomePalette.TAIGA;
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

    private static boolean isFrozenSurface(short biome) {
        return biome == BiomePalette.SNOWY_PLAINS
                || biome == BiomePalette.ICE_SPIKES
                || biome == BiomePalette.SNOWY_TAIGA
                || biome == BiomePalette.SNOWY_SLOPES
                || biome == BiomePalette.FROZEN_PEAKS
                || biome == BiomePalette.JAGGED_PEAKS
                || biome == BiomePalette.FROZEN_RIVER
                || biome == BiomePalette.FROZEN_OCEAN
                || biome == BiomePalette.DEEP_FROZEN_OCEAN;
    }

    private static boolean isStonySurface(short biome) {
        return biome == BiomePalette.STONY_PEAKS
                || biome == BiomePalette.JAGGED_PEAKS
                || biome == BiomePalette.FROZEN_PEAKS
                || biome == BiomePalette.SNOWY_SLOPES;
    }

    private static double valueNoise2d01(int x, int z, int scale, int salt) {
        int x0 = Math.floorDiv(x, scale);
        int z0 = Math.floorDiv(z, scale);
        double fx = Math.floorMod(x, scale) / (double) scale;
        double fz = Math.floorMod(z, scale) / (double) scale;
        double sx = smoothstep(fx);
        double sz = smoothstep(fz);

        double a = hash01(x0, z0, salt);
        double b = hash01(x0 + 1, z0, salt);
        double c = hash01(x0, z0 + 1, salt);
        double d = hash01(x0 + 1, z0 + 1, salt);
        return lerp(lerp(a, b, sx), lerp(c, d, sx), sz);
    }

    private static double hash01(int x, int z, int salt) {
        long h = salt & 0xFFFFFFFFL;
        h ^= (long) x * 0x9E3779B185EBCA87L;
        h = Long.rotateLeft(h, 17);
        h ^= (long) z * 0xC2B2AE3D27D4EB4FL;
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        return ((h >>> 40) & 0xFFFFFFL) / (double) 0x1000000L;
    }

    private static double smoothstep(double t) {
        return t * t * (3.0 - 2.0 * t);
    }

    private static double lerp(double a, double b, double t) {
        return a + (b - a) * t;
    }
}
