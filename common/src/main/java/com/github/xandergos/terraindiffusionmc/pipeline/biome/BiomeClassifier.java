package com.github.xandergos.terraindiffusionmc.pipeline.biome;

import com.github.xandergos.terraindiffusionmc.pipeline.noise.FastNoiseLite;

/**
 * Rule-based biome classifier port of _classify_biome in minecraft_api.py.
 *
 * <p>Uses fixed-seed FastNoiseLite instances for climate and elevation noise perturbations.
 * Biome IDs match the Python server's _BIOME_ID mapping.
 */
public final class BiomeClassifier {

    // Fixed-seed noise instances (matching Python's module-level _TEMP_NOISE etc.)
    private static final FastNoiseLite TEMP_NOISE, TEMP_NOISE_FINE;
    private static final FastNoiseLite PRECIP_NOISE;
    private static final FastNoiseLite REGION = makeFnl(37137, 1f/510f, 4, 2.12f, 0.51f);
    private static final FastNoiseLite EXPOSURE = makeFnl(47111, 1f/301f, 3, 2.07f, 0.49f);
    private static final FastNoiseLite FOLDS = makeFnl(15553, 1f/163f, 3, 2.1f, 0.51f);

    static {
        TEMP_NOISE = makeFnl(12345, 1f/500f, 3, 2f, 0.5f);
        TEMP_NOISE_FINE = makeFnl(54321, 1f/128f, 2, 2f, 0.5f);
        PRECIP_NOISE = makeFnl(12345, 1f/500f, 5, 2f, 0.5f);
    }

    private static FastNoiseLite makeFnl(int seed, float freq, int oct, float lac, float gain) {
        FastNoiseLite fnl = new FastNoiseLite(seed);
        fnl.SetNoiseType(FastNoiseLite.NoiseType.Perlin);
        fnl.SetFrequency(freq);
        fnl.SetFractalType(FastNoiseLite.FractalType.FBm);
        fnl.SetFractalOctaves(oct);
        fnl.SetFractalLacunarity(lac);
        fnl.SetFractalGain(gain);
        return fnl;
    }

    // Biome IDs
    static final short PLAINS = 1, SNOWY_PLAINS = 3, DESERT = 5, SWAMP = 6;
    static final short FOREST = 8, TAIGA = 15, SNOWY_TAIGA = 16, SAVANNA = 17;
    static final short WINDSWEPT_HILLS = 19, JUNGLE = 23, BADLANDS = 26, MEADOW = 29;
    static final short DRY_GRASSLAND = 31, SNOWY_SLOPES = 32, FROZEN_PEAKS = 33, STONY_PEAKS = 35;
    static final short WARM_OCEAN = 41, OCEAN = 44, COLD_OCEAN = 46, FROZEN_OCEAN = 48;
    static final short FOREST_SPARSE = 108, TAIGA_SPARSE = 115, SNOWY_TAIGA_SPARSE = 116;

    /**
     * Classify biomes for a grid of pixels.
     *
     * @param elev       elevation in meters, (H, W) row-major
     * @param climate    climate data (5, H, W) row-major or null
     * @param i0         top-left row in world space (for noise sampling)
     * @param j0         top-left col in world space
     * @param elevPadded elevation with 1-pixel padding, (H+2, W+2) row-major
     * @param H          height
     * @param W          width
     * @param pixelSizeM physical size of one pixel in meters
     * @return short array (H, W) with biome IDs
     */
    public static short[] classify(float[] elev, float[] climate, int i0, int j0,
                                    float[] elevPadded, int H, int W, float pixelSizeM) {
        return classify(elev, climate, i0, j0, elevPadded, H, W, pixelSizeM, 1);
    }

    public static short[] classify(float[] elev, float[] climate, int i0, int j0,
                            float[] elevPadded, int H, int W, float pixelSizeM, int step) {
        short[] out = new short[H * W];
        for (int i = 0; i < H * W; i++) out[i] = PLAINS;

        if (climate == null || climate.length < 4 * H * W) {
            return out;
        }

        // Climate still determines the group. These fields never enter cave density.
        // Compute slope from padded elevation using Sobel (divide by pixelSizeM for ratio)
        float[] slopeRatio = computeSlopeRatio(elevPadded, H, W, pixelSizeM);

        // Process per-pixel
        for (int r = 0; r < H; r++) {
            for (int c = 0; c < W; c++) {
                int idx = r * W + c;
                float elevVal   = elev[idx];
                float altM      = Math.max(0f, elevVal);
                float slope     = slopeRatio[idx];

                // Climate channels: [0]=temp, [1]=t_season, [2]=precip, [3]=p_cv
                float nx = j0 + c * step, nz = i0 + r * step;
                float coarseT = TEMP_NOISE.GetNoise(nx, nz);
                float fineT = TEMP_NOISE_FINE.GetNoise(nx, nz);
                float temp = climate[idx] + (0.4f * coarseT + 0.2f * fineT);
                float tSeason  = climate[H * W + idx];
                float precip   = Math.max(0f, climate[2 * H * W + idx]) * (1.0f + 0.2f * PRECIP_NOISE.GetNoise(nx, nz));
                float pCV      = climate[3 * H * W + idx];

                // Derived climate variables
                float tStd     = tSeason / 100f;
                float tEff     = Math.max(0f, temp + 0.5f * tStd);
                float pet      = Math.max(250f, 250f + 25f * tEff + 0.7f * tEff * tEff);
                float aridity  = precip / Math.max(1f, pet);
                float seasonPenalty = 1f - 0.35f * Math.min(1f, pCV / 100f);
                float treeMoisture = aridity * seasonPenalty;

                // Growing season
                float amplitude = tStd * 1.414f;
                float growingSeason;
                if (amplitude < 0.1f) {
                    growingSeason = temp > 5f ? 365f : 0f;
                } else {
                    float x = (5f - temp) / amplitude;
                    if (x <= -1f) growingSeason = 365f;
                    else if (x >= 1f) growingSeason = 0f;
                    else growingSeason = 365f * (0.5f - (float) Math.asin(Math.max(-1f, Math.min(1f, x))) / (float) Math.PI);
                }

                float gsFactor = Math.max(0f, Math.min(1f, (growingSeason - 60f) / (150f - 60f)));
                float effTreeMoisture = treeMoisture * gsFactor;

                // Slope-dependent bare threshold
                float moistureFactor = Math.max(0f, Math.min(1f, (treeMoisture - 0.35f) / 0.45f));
                float bareThreshold = 0.7f + (1.19f - 0.7f) * moistureFactor;

                // Tree coverage classification
                boolean treesNone = effTreeMoisture < 0.2f;
                boolean tooArid   = treeMoisture < 0.05f;
                boolean tooCold   = growingSeason < 60f;
                boolean barren    = tooArid || tooCold;
                boolean treesSparse    = !treesNone && effTreeMoisture < 0.5f;
                boolean treesForest    = !treesNone && effTreeMoisture >= 0.5f && effTreeMoisture < 0.8f;
                boolean treesDense     = !treesNone && effTreeMoisture >= 0.8f && effTreeMoisture < 1.3f;
                boolean treesRainforest = !treesNone && effTreeMoisture >= 1.3f;

                // Slope overrides
                boolean slopeMedium = slope >= 0.62f && slope < bareThreshold;
                boolean slopeBare   = slope >= bareThreshold;
                if (slopeMedium) {
                    if (treesForest || treesDense || treesRainforest) { treesSparse = true; }
                    treesForest = false; treesDense = false; treesRainforest = false;
                }
                if (slopeBare) {
                    treesNone = true; treesSparse = false; treesForest = false;
                    treesDense = false; treesRainforest = false;
                }

                // Snow classification
                float snowTemp = temp + (3.0f * coarseT + 2.0f * fineT);
                boolean isSteep = slope > 0.78f;
                boolean hasSnow = snowTemp < 0f && precip > 150f && !isSteep;

                // Elevation/temp bands
                boolean isOcean   = elevVal < 0f;
                boolean mountains = altM > 2500f;
                boolean lowland   = altM < 200f;
                boolean frozen    = temp < -5f;
                boolean cold      = temp >= -5f && temp < 5f;
                boolean cool      = temp >= 5f  && temp < 12f;
                boolean temperate = temp >= 12f && temp < 20f;
                boolean warm      = temp >= 20f && temp < 26f;
                boolean hot       = temp >= 26f;

                short biome = PLAINS;

                if (isOcean) {
                    if (frozen) biome = FROZEN_OCEAN;
                    else if (cold) biome = COLD_OCEAN;
                    else if (warm || hot) biome = WARM_OCEAN;
                    else biome = OCEAN;
                } else if (mountains) {
                    if (slopeBare) {
                        biome = hasSnow ? FROZEN_PEAKS : STONY_PEAKS;
                    } else if (hasSnow) {
                        if (treesNone) biome = SNOWY_SLOPES;
                        else if (treesSparse || treesForest) biome = SNOWY_TAIGA_SPARSE;
                        else biome = SNOWY_TAIGA;
                    } else if (treesNone) {
                        if (barren) biome = WINDSWEPT_HILLS;
                        else if (treeMoisture < 0.35f || precip < 350f) biome = DRY_GRASSLAND;
                        else biome = PLAINS;
                    } else if (treesSparse || treesForest) {
                        biome = TAIGA_SPARSE;
                    } else {
                        biome = TAIGA;
                    }
                } else {
                    // Lowland/midland
                    if (hasSnow && treesNone) {
                        biome = SNOWY_PLAINS;
                    } else if (hasSnow) {
                        biome = (treesSparse || treesForest) ? SNOWY_TAIGA_SPARSE : SNOWY_TAIGA;
                    } else if (treesNone) {
                        if (warm || hot) biome = DESERT;
                        else if (barren && !lowland && (cold || cool || temperate)) biome = DRY_GRASSLAND;
                        else if (treeMoisture < 0.35f || precip < 350f) biome = DRY_GRASSLAND;
                        else biome = PLAINS;
                    } else if (treesSparse || treesForest) {
                        if (hot) biome = JUNGLE;
                        else if (warm && treesSparse && !slopeMedium) biome = SAVANNA;
                        else if (warm && treesForest) biome = FOREST_SPARSE;
                        else if (temperate) biome = FOREST_SPARSE;
                        else biome = TAIGA_SPARSE;
                    } else if (treesDense) {
                        if (hot) biome = JUNGLE;
                        else if (warm && lowland) biome = SWAMP;
                        else if (cool || cold) biome = TAIGA;
                        else biome = FOREST;
                    } else { // rainforest
                        if (hot || (warm && temp >= 18f && tStd < 5f)) biome = JUNGLE;
                        else if (lowland) biome = SWAMP;
                        else if (cool || cold) biome = TAIGA;
                        else biome = FOREST;
                    }
                }

                // Bare slope override for lowland/non-mountain cliffs
                if (slopeBare && !isOcean && !mountains) {
                    biome = hasSnow ? FROZEN_PEAKS : STONY_PEAKS;
                }

                // Keep the original climate decisions for grassland and the two mountain types.
                if (protectedBiome(biome)) {
                    out[idx] = biome;
                    continue;
                }
                // Rotate and bend the variant fields in native terrain coordinates. Local relief
                // shifts the ecotone along contours. Different families do not share one mask.
                float spacing = pixelSizeM / (30f * step);
                float u = (0.8f * nx + 0.6f * nz) * spacing;
                float v = (0.8f * nz - 0.6f * nx) * spacing;
                float family = switch (biome) {
                    case TAIGA, TAIGA_SPARSE, SNOWY_TAIGA, SNOWY_TAIGA_SPARSE -> 1501;
                    case FOREST, FOREST_SPARSE -> 3142;
                    case JUNGLE, SWAMP, SAVANNA -> 5751;
                    case DESERT -> 7183;
                    default -> 0;
                };
                float bend = FOLDS.GetNoise(u, v);
                float exposure = EXPOSURE.GetNoise(u + family, v + 105f * bend);
                float px = u + 178f * exposure + 61f * fineT + altM * 0.13f;
                float pz = v + 162f * bend - 108f * coarseT - altM * 0.08f;
                float patch = REGION.GetNoise(px + family, pz - family) + 0.19f * bend;
                float region = exposure + 0.20f * coarseT;
                if (!isOcean) {
                    patch += 0.12f * Math.clamp(treeMoisture - 0.7f, -0.5f, 0.5f);
                    region += Math.clamp(0.18f * (slope - 0.22f), -0.04f, 0.11f);
                }
                out[idx] = diversify(biome, elevVal, slope, temp, treeMoisture, patch, region);
            }
        }
        return out;
    }

    private static boolean protectedBiome(short base) {
        return base == STONY_PEAKS || base == SNOWY_SLOPES || base == DRY_GRASSLAND;
    }

    static short diversify(short base, float elevation, float slope, float temp, float moisture, float patch, float region) {
        if (protectedBiome(base)) return base;
        if (elevation < 0) {
            boolean deep = elevation < -600;
            if (temp < -5) return (short)(deep ? 49 : 48);
            if (temp < 5) return (short)(deep ? 47 : 46);
            if (temp >= 24 && !deep) return WARM_OCEAN;
            if (temp >= 17) return (short)(deep ? 43 : 42);
            return (short)(deep ? 45 : 44);
        }
        // Rare humid coastal fields. Coral seas and deep water retain their ocean biomes.
        if (elevation < 150 && temp > 6 && moisture > 0.5f && patch > 0.48f && region < -0.19f) return 50;
        if (elevation < 36 && base != SWAMP && moisture < 1.15f)
            return (short)(slope > 0.34f ? 40 : temp < 1f ? 39 : 38);
        // Cold shoulders below the treeline cutoff also host the two ice-capped variants.
        // Never reclassify the protected snowy_slopes and stony_peaks choices above.
        if (base == FROZEN_PEAKS || (elevation > 1750 && slope > 0.38f && temp < -3
                && (base == SNOWY_PLAINS || base == SNOWY_TAIGA_SPARSE || base == SNOWY_TAIGA)))
            return patch > 0.12f ? (short)34 : FROZEN_PEAKS;
        if (base == SNOWY_PLAINS) return patch > 0.28f ? (short)4 : base;
        if (base == SNOWY_TAIGA_SPARSE || base == SNOWY_TAIGA) {
            if (elevation > 900 && patch < -0.14f) return 30;
            return base == SNOWY_TAIGA_SPARSE && patch > 0.32f ? base : SNOWY_TAIGA;
        }
        if (base == SWAMP) return temp >= 19 && patch > 0.02f ? (short)7 : SWAMP;
        if (base == JUNGLE) return (short)(patch < -0.19f ? 24 : patch > 0.23f ? 25 : 23);
        if (base == SAVANNA) return (short)(slope > 0.30f ? 22 : elevation > 850 ? 18 : 17);
        if (base == DESERT) {
            if (patch < 0.12f) return DESERT;
            return (short)(slope > 0.24f ? STONY_PEAKS : moisture > 0.17f && region > 0 ? 28 : 26);
        }
        if (base == WINDSWEPT_HILLS || slope > 0.48f)
            return (short)(patch < -0.20f ? 20 : patch > 0.16f ? 21 : 19);
        if (elevation > 820 && temp > 3 && temp < 19 && patch > 0.09f)
            return (short)(patch > 0.32f ? 51 : 29);
        if (base == TAIGA || base == TAIGA_SPARSE) {
            if (base == TAIGA_SPARSE && patch > 0.32f) return base;
            if (patch < -0.14f) return (short)(region < 0 ? 13 : 14);
            return TAIGA;
        }
        if (base == FOREST || base == FOREST_SPARSE) {
            if (base == FOREST_SPARSE && patch > 0.32f) return base;
            if (patch < -0.21f) return (short)(com.github.xandergos.terraindiffusionmc.MinecraftApi.HAS_PALE_GARDEN
                    && patch < -0.37f ? 55 : 11);
            if (patch > 0.15f) return (short)(region > 0.08f ? 12 : 10);
            if (region < -0.26f) return 9;
            return base == FOREST_SPARSE && region > 0.08f ? PLAINS : FOREST;
        }
        return patch < -0.25f ? (short)2 : PLAINS;
    }

    private static float[] computeSlopeRatio(float[] elevPadded, int H, int W, float pixelSizeM) {
        // Sobel kernels / 8 applied to (H+2, W+2) padded array → (H, W) output
        float[] slope = new float[H * W];
        int PW = W + 2;
        float[] sx = {-1,0,1, -2,0,2, -1,0,1};
        float[] sy = {-1,-2,-1, 0,0,0, 1,2,1};
        for (int r = 0; r < H; r++) {
            for (int c = 0; c < W; c++) {
                float dx = 0, dy = 0;
                for (int kr = 0; kr < 3; kr++)
                    for (int kc = 0; kc < 3; kc++) {
                        float v = elevPadded[(r + kr) * PW + (c + kc)];
                        dx += v * sx[kr * 3 + kc];
                        dy += v * sy[kr * 3 + kc];
                    }
                dx /= 8f; dy /= 8f;
                slope[r * W + c] = (float) Math.sqrt(dx * dx + dy * dy) / pixelSizeM;
            }
        }
        return slope;
    }
}
