package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.explorer.StandaloneBiomeBootstrap;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.PreparedDetailData;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource.BiomeClimateSample;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PreparedDetailDataTest {

    @Test
    void scale1MatchesWorldgenInputsAndSwampErosionRespondsToHumidity() {
        int nativeI0 = 10, nativeJ0 = -20, H = 12, W = 12, pad = 1;
        int pH = H + 2 * pad, pW = W + 2 * pad;
        float[] paddedElev = new float[pH * pW];
        float[] paddedClim = new float[5 * pH * pW];
        int pPlane = pH * pW;
        for (int r = 0; r < pH; r++) {
            for (int c = 0; c < pW; c++) {
                int idx = r * pW + c;
                // Flat warm humid lowland -> high humidity biases erosion into E6 (swamp / mangrove_swamp)
                paddedElev[idx] = 80.5f + 0.25f * r;
                paddedClim[idx] = 22.0f; // temp C
                paddedClim[pPlane + idx] = 400.0f; // t_season (tStd=4)
                paddedClim[2 * pPlane + idx] = 1600.0f; // precip
                paddedClim[3 * pPlane + idx] = 20.0f; // p_cv
                paddedClim[4 * pPlane + idx] = -0.006f; // beta
            }
        }

        PreparedDetailData prep = LocalTerrainProvider.prepareDetailDataFromNative(
                nativeI0, nativeJ0, H, W, 1, pad, paddedElev, paddedClim, true);

        assertTrue(prep.hasMcInputs);
        // TD raw layer preserves exact unfloored native output & all 5 climate channels
        assertEquals(paddedElev[pad * pW + pad], prep.rawElev[0], 1e-6f);
        assertEquals(5 * H * W, prep.rawClimate.length);
        assertEquals(-0.006f, prep.rawClimate[4 * H * W], 1e-6f);

        // Matches worldgen prepare1x exactly
        HeightmapData wg = TerrainTilePreparer.prepare1x(H, W, prep.rawElev,
                prep.rawClimate, null, 0);
        for (int r = 0; r < H; r++) {
            for (int c = 0; c < W; c++) {
                int idx = r * W + c;
                assertEquals(wg.heightmap[r][c], prep.mcElevMeters[idx]);
            }
        }

        // Verify humid flat lowland enters E6 [0.56, 0.95] while arid flat lowland stays below 0.55
        WorldScaleManager.setScaleForTesting(1);
        try {
            TerrainDiffusionBiomeSource bs = StandaloneBiomeBootstrap.createBiomeSource(List.of());
            boolean foundErosionDiff = false;
            for (int r = 0; r < H && !foundErosionDiff; r++) {
                for (int c = 0; c < W && !foundErosionDiff; c++) {
                    int idx = r * W + c;
                    int bx = nativeJ0 + c, bz = nativeI0 + r;
                    BiomeClimateSample humidSample = bs.sampleSurfaceBiomeAndClimate(
                            bx, bz, prep.mcElevMeters[idx], prep.mcSlope[idx],
                            prep.mcTempC[idx], prep.mcPrecip[idx], true);
                    BiomeClimateSample aridSample = bs.sampleSurfaceBiomeAndClimate(
                            bx, bz, prep.mcElevMeters[idx], prep.mcSlope[idx],
                            prep.mcTempC[idx], 100.0f, true);
                    assertTrue(aridSample.erosion() < 0.55f,
                            "Arid warm flat lowland must not enter E6 swamp erosion band");
                    if (humidSample.erosion() >= 0.56f && humidSample.erosion() <= 0.95f
                            && Math.abs(humidSample.erosion() - aridSample.erosion()) > 1e-4f) {
                        foundErosionDiff = true;
                    }
                }
            }
            assertTrue(foundErosionDiff, "Humid flat lowland must enter E6 swamp erosion compared to arid lowland");

            // Verify elevation lapse-rate fallback cools high elevations when climate is absent
            BiomeClimateSample lowlandNoClimate = bs.sampleSurfaceBiomeAndClimate(
                    0, 0, (short) 100, 0.0f, 0.0f, 0.0f, false);
            BiomeClimateSample alpineNoClimate = bs.sampleSurfaceBiomeAndClimate(
                    0, 0, (short) 2500, 0.0f, 0.0f, 0.0f, false);
            assertTrue(alpineNoClimate.temperature() < lowlandNoClimate.temperature() - 0.5f,
                    "No-climate fallback must lapse temperature downward at alpine elevation");
        } finally {
            WorldScaleManager.setScaleForTesting(WorldScaleManager.DEFAULT_SCALE);
        }
    }

    @Test
    void upsampledStripPreparationMatchesSingleBlockWindowAndKeepsRawTdSeparate() {
        for (int scale : new int[] { 2, 4 }) {
            int nativeI0 = -4, nativeJ0 = 6, H = 10, W = 8, pad = 3;
            int pH = H + 2 * pad, pW = W + 2 * pad;
            int pPlane = pH * pW;
            float[] paddedElev = new float[pPlane];
            float[] paddedClim = new float[5 * pPlane];
            for (int r = 0; r < pH; r++) {
                for (int c = 0; c < pW; c++) {
                    int idx = r * pW + c;
                    // Steep synthetic slope so addElevationNoise visibly alters block-space
                    // elevation
                    paddedElev[idx] = 400.0f + 45.0f * r + 35.0f * c;
                    paddedClim[idx] = 14.0f + 0.5f * r;
                    paddedClim[pPlane + idx] = 500.0f;
                    paddedClim[2 * pPlane + idx] = 1100.0f + 20.0f * c;
                    paddedClim[3 * pPlane + idx] = 40.0f;
                    paddedClim[4 * pPlane + idx] = -0.0065f;
                }
            }

            PreparedDetailData prep = TerrainTilePreparer.prepareDetailDataFromNative(
                    nativeI0, nativeJ0, H, W, scale, pad, paddedElev, paddedClim, true);

            // Compute exact single block-space window reference using prepareUpsampled
            // directly
            int bi1 = nativeI0 * scale - 1;
            int bj1 = nativeJ0 * scale - 1;
            int bi2 = (nativeI0 + H) * scale + 1;
            int bj2 = (nativeJ0 + W) * scale + 1;
            int i1n = Math.floorDiv(bi1, scale);
            int j1n = Math.floorDiv(bj1, scale);
            int i2n = -Math.floorDiv(-bi2, scale);
            int j2n = -Math.floorDiv(-bj2, scale);
            int i1p = i1n - 2, j1p = j1n - 2;
            int nH = (i2n + 2) - i1p, nW = (j2n + 2) - j1p;

            float[] refElev = new float[nH * nW];
            float[] refClim = new float[4 * nH * nW];
            int srcR0 = i1p - (nativeI0 - pad), srcC0 = j1p - (nativeJ0 - pad);
            for (int r = 0; r < nH; r++) {
                System.arraycopy(paddedElev, (srcR0 + r) * pW + srcC0, refElev, r * nW, nW);
                for (int ch = 0; ch < 4; ch++) {
                    System.arraycopy(paddedClim, ch * pPlane + (srcR0 + r) * pW + srcC0,
                            refClim, ch * nH * nW + r * nW, nW);
                }
            }
            HeightmapData ref = TerrainTilePreparer.prepareUpsampled(
                    bi1, bj1, bi2, bj2, scale, i1n, j1n, nH, nW, 2, 0, refElev, refClim);

            float pixelSizeM = WorldPipelineModelConfig.nativeResolution() / scale;
            int refPlane = ref.width * ref.height;
            boolean sawElevDiffFromRaw = false;
            for (int r = 0; r < H; r++) {
                int lz = 1 + r * scale;
                for (int c = 0; c < W; c++) {
                    int lx = 1 + c * scale;
                    int idx = r * W + c;
                    int rIdx = lz * ref.width + lx;
                    assertEquals(ref.heightmap[lz][lx], prep.mcElevMeters[idx],
                            "scale=" + scale + " elev at " + r + "," + c);
                    float refSlope = BiomeNeighborhood.computeLocalSlope(
                            ref.heightmap, ref.width, ref.height, lx, lz, pixelSizeM);
                    assertEquals(refSlope, prep.mcSlope[idx], 1e-5f, "scale=" + scale + " slope at " + r + "," + c);
                    assertEquals(ref.climate[rIdx], prep.mcTempC[idx], 1e-5f);
                    assertEquals(Math.max(0f, ref.climate[2 * refPlane + rIdx]), prep.mcPrecip[idx], 1e-5f);

                    float rawE = paddedElev[(r + pad) * pW + (c + pad)];
                    assertEquals(rawE, prep.rawElev[idx], 1e-6f);
                    if (Math.abs(prep.mcElevMeters[idx] - Math.floor(rawE)) > 0.5f) {
                        sawElevDiffFromRaw = true;
                    }
                }
            }
            assertTrue(sawElevDiffFromRaw,
                    "Expected upsampled+noisy MC elevation to differ from raw native model elevation at scale="
                            + scale);
        }
    }

    @Test
    void upsampledBiomePaddingUsesTheSameNoisyElevationAsTheCenter() {
        int scale = 2;
        int i1 = 0, j1 = 0, H = 4, W = 4;
        int blockBiomePad = LocalTerrainProvider.BIOME_ELEV_PAD;
        int nativePad = Math.max(2, -Math.floorDiv(-blockBiomePad, scale) + 2);
        int i1n = Math.floorDiv(i1, scale);
        int j1n = Math.floorDiv(j1, scale);
        int nH = -Math.floorDiv(-(i1 + H), scale) + 2 * nativePad - i1n;
        int nW = -Math.floorDiv(-(j1 + W), scale) + 2 * nativePad - j1n;
        int nativePlane = nH * nW;
        float[] elev = new float[nativePlane];
        float[] climate = new float[4 * nativePlane];
        for (int r = 0; r < nH; r++) {
            for (int c = 0; c < nW; c++) {
                int idx = r * nW + c;
                elev[idx] = 400.0f + 45.0f * r + 35.0f * c;
                climate[idx] = 14.0f;
                climate[2 * nativePlane + idx] = 900.0f;
            }
        }

        HeightmapData unpadded = TerrainTilePreparer.prepareUpsampled(
                i1, j1, i1 + H, j1 + W, scale, i1n, j1n, nH, nW,
                nativePad, 0, elev, climate);
        HeightmapData padded = TerrainTilePreparer.prepareUpsampled(
                i1, j1, i1 + H, j1 + W, scale, i1n, j1n, nH, nW,
                nativePad, blockBiomePad, elev, climate);

        assertEquals((H + 2 * blockBiomePad) * (W + 2 * blockBiomePad), padded.elevPadded.length);
        for (int r = 0; r < H; r++) {
            assertArrayEquals(unpadded.heightmap[r], padded.heightmap[r],
                    "Biome padding must not change the final center height");
            for (int c = 0; c < W; c++) {
                assertEquals(
                        padded.heightmap[r][c],
                        padded.elevAtOffset(c, r, 0, 0),
                        "Padded biome elevation must include the same noise as the final center height");
            }
        }
    }

    @Test
    void climateNoiseUsesVanillaNormalAtScale1AndLargeBiomesAtScale2Plus() {
        TerrainDiffusionBiomeSource bs = StandaloneBiomeBootstrap.createBiomeSource(List.of());
        int[][] probes = { { 1200, -700 }, { -2300, 1500 }, { 4096, 3072 }, { -950, -1850 } };
        short elev = 320;
        float slope = 0.05f;
        float tempC = 14.0f;
        float precip = 1000.0f;

        try {
            for (int[] probe : probes) {
                int x = probe[0];
                int z = probe[1];

                WorldScaleManager.setScaleForTesting(1);
                BiomeClimateSample scale1AtP = bs.sampleBiomeAndClimate(
                        x, 80, z, elev, slope, tempC, precip, true);

                WorldScaleManager.setScaleForTesting(2);
                BiomeClimateSample scale2AtP = bs.sampleBiomeAndClimate(
                        x, 80, z, elev, slope, tempC, precip, true);
                BiomeClimateSample scale2At2P = bs.sampleBiomeAndClimate(
                        2 * x, 80, 2 * z, elev, slope, tempC, precip, true);
                BiomeClimateSample scale2At4P = bs.sampleBiomeAndClimate(
                        4 * x, 80, 4 * z, elev, slope, tempC, precip, true);

                WorldScaleManager.setScaleForTesting(4);
                BiomeClimateSample scale4AtP = bs.sampleBiomeAndClimate(
                        x, 80, z, elev, slope, tempC, precip, true);

                // Large Biomes shifts firstOctave by -2 (4x wavelength) for temp/humid/cont/erosion
                assertEquals(scale1AtP.temperature(), scale2At4P.temperature(), 1e-5f,
                        "temperature at scale=2 (4x,4z) should match scale=1 (x,z)");
                assertEquals(scale1AtP.humidity(), scale2At4P.humidity(), 1e-5f,
                        "humidity at scale=2 (4x,4z) should match scale=1 (x,z)");
                assertEquals(scale1AtP.continentalness(), scale2At4P.continentalness(), 1e-5f,
                        "continentalness at scale=2 (4x,4z) should match scale=1 (x,z)");
                assertEquals(scale1AtP.erosion(), scale2At4P.erosion(), 1e-5f,
                        "erosion at scale=2 (4x,4z) should match scale=1 (x,z)");

                // Weirdness scales 2x (1/512 -> 1/1024) at scale >= 2
                assertEquals(scale1AtP.weirdness(), scale2At2P.weirdness(), 1e-5f,
                        "weirdness at scale=2 (2x,2z) should match scale=1 (x,z)");

                // All scales >= 2 share the Large Biomes profile
                assertEquals(scale2AtP.temperature(), scale4AtP.temperature(), 1e-6f);
                assertEquals(scale2AtP.humidity(), scale4AtP.humidity(), 1e-6f);
                assertEquals(scale2AtP.continentalness(), scale4AtP.continentalness(), 1e-6f);
                assertEquals(scale2AtP.erosion(), scale4AtP.erosion(), 1e-6f);
                assertEquals(scale2AtP.weirdness(), scale4AtP.weirdness(), 1e-6f);
            }
        } finally {
            WorldScaleManager.setScaleForTesting(WorldScaleManager.DEFAULT_SCALE);
        }
    }
}
