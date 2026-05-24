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
    private static final int SURFACE_MARGIN = 10;
    private static final int CAVE_BIOME_MAX_Y = 320;
    private static final int DEEP_DARK_MAX_Y = -28;

    private TerrainDiffusionCaveRules() {}

    public static boolean hasLushCaveBelow(short surfaceBiome, int x, int z, int surfaceY) {
        // Sample several depths instead of a single fixed Y. Terrain Diffusion can scale
        // mountains much higher than vanilla terrain, so the lush cave layer can sit above
        // or below the usual vanilla search band depending on local height.
        int[] depths = new int[] { 18, 32, 52, 76, 112, 156 };
        for (int depth : depths) {
            int y = surfaceY - depth;
            if (selectCaveBiome(surfaceBiome, x, y, z, surfaceY) == BiomePalette.LUSH_CAVES) {
                return true;
            }
        }
        return false;
    }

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

        double broad = valueNoise2d01(x, z, 176, 0x5EED_CA7E);
        double medium = valueNoise2d01(x, z, 84, 0x51A7_EC0D);
        double fine = valueNoise2d01(x, z, 36, 0x0D15_EA5E);
        double cavePatch = 0.58 * broad + 0.30 * medium + 0.12 * fine;

        // Lush caves are a biome layer, not a carving rule. Make them common enough to be
        // discoverable under humid/vegetated terrain while keeping dry, frozen and stony regions
        // mostly dripstone. Neutral terrain gets occasional lush patches so plains do not become
        // nothing but dripstone.
        if (y >= -48 && y <= CAVE_BIOME_MAX_Y) {
            double lushThreshold = 0.63;
            if (isLushSurface(surfaceBiome)) {
                lushThreshold = 0.46;
            } else if (isMoistTemperateSurface(surfaceBiome)) {
                lushThreshold = 0.53;
            } else if (isNeutralLushCandidate(surfaceBiome)) {
                lushThreshold = 0.59;
            }

            if (isDrySurface(surfaceBiome)) {
                lushThreshold += 0.30;
            }
            if (isFrozenSurface(surfaceBiome) || isStonySurface(surfaceBiome)) {
                lushThreshold += 0.18;
            }
            if (surfaceY > 96 && !isDrySurface(surfaceBiome) && !isFrozenSurface(surfaceBiome)) {
                lushThreshold -= 0.04;
            }
            if (y > 160) {
                // Tall Terrain Diffusion worlds can put real cave interiors far above vanilla's
                // usual cave-biome ceiling. Keep those interiors in the cave-biome family instead
                // of leaking snowy_plains/snowy_slopes/frozen_peaks back into them.
                lushThreshold += 0.06;
            }

            if (cavePatch > lushThreshold) {
                return BiomePalette.LUSH_CAVES;
            }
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
                || biome == BiomePalette.TAIGA
                || biome == BiomePalette.WINDSWEPT_FOREST;
    }

    private static boolean isNeutralLushCandidate(short biome) {
        return biome == BiomePalette.PLAINS
                || biome == BiomePalette.SUNFLOWER_PLAINS
                || biome == BiomePalette.MEADOW
                || biome == BiomePalette.GROVE;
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
