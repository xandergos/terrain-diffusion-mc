package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ElevationProminenceTransformTest {

    @Test
    void identityAndOceanPixelsAreUnchanged() {
        assertTrue(ElevationProminenceTransform.isIdentity(1.0f));
        assertFalse(ElevationProminenceTransform.isIdentity(0.99f));

        float[] alphas = { 0.1f, 0.5f, 1.0f };
        float[] oceanVals = { -4000f, -100f, -0.5f, 0f };
        for (float alpha : alphas) {
            for (float ocean : oceanVals) {
                assertEquals(ocean, ElevationProminenceTransform.apply(ocean, 2000f, alpha));
                assertEquals(ocean, ElevationProminenceTransform.apply(ocean, -500f, alpha));
            }
        }
        assertEquals(2800f, ElevationProminenceTransform.apply(2800f, 2800f, 1.0f));
        assertEquals(4500f, ElevationProminenceTransform.apply(4500f, 2800f, 1.0f));
    }

    @Test
    void coastlineTransitionsContinuouslyToZeroRegardlessOfCoarseBaseline() {
        float[] coarseBaselines = { -900f, 0f, 500f, 2500f };
        for (float coarse : coarseBaselines) {
            float nearCoast = ElevationProminenceTransform.apply(0.01f, coarse, 0.4f);
            assertTrue(nearCoast > 0f && nearCoast <= 0.01f,
                    "Expected continuous coastal elevation near 0+ for coarse=" + coarse + ", got " + nearCoast);
        }
    }

    @Test
    void inlandValleysStayPositiveAndPreservesDrainageGradient() {
        float coarse = 2400f;
        float alpha = 0.5f;
        float low = ElevationProminenceTransform.apply(400f, coarse, alpha);
        float mid = ElevationProminenceTransform.apply(1200f, coarse, alpha);
        float apron = ElevationProminenceTransform.apply(2400f, coarse, alpha);

        assertEquals(200f, low, 1e-4f);
        assertEquals(600f, mid, 1e-4f);
        assertEquals(1200f, apron, 1e-4f);
        assertTrue(0f < low && low < mid && mid < apron);
    }

    @Test
    void peaksRetainLocalPositiveReliefWhileApronsDrop() {
        float coarse = 2800f;
        float alpha = 0.5f;
        float apron = ElevationProminenceTransform.apply(2800f, coarse, alpha);
        assertEquals(1400f, apron, 1e-4f);

        float[] reliefs = { 25f, 50f, 500f, 1700f };
        float prev = apron;
        for (float d : reliefs) {
            float m = coarse + d;
            float actual = ElevationProminenceTransform.apply(m, coarse, alpha);
            float expected = alpha * m + (1.0f - alpha) * ((d * d) / (d + 50.0f));
            assertEquals(expected, actual, 1e-3f);
            assertTrue(actual > alpha * m, "Peak above coarse baseline must stay above pure alpha*m");
            assertTrue(actual > prev, "Transformed elevation must increase monotonically with relief");
            prev = actual;
        }
    }

    @Test
    void landAlwaysSatisfiesStrictPositiveAndNoInflationBounds() {
        float[] rawVals = { 0.5f, 10f, 100f, 500f, 1500f, 2800f, 4500f, 9000f };
        float[] coarseVals = { -500f, 0f, 500f, 2000f, 4000f };
        float[] alphas = { 0.1f, 0.3f, 0.5f, 0.8f, 1.0f };

        for (float m : rawVals) {
            for (float c : coarseVals) {
                for (float alpha : alphas) {
                    float out = ElevationProminenceTransform.apply(m, c, alpha);
                    assertTrue(out > 0f && out <= m,
                            "Bounds violated for m=" + m + ", c=" + c + ", alpha=" + alpha + " -> " + out);
                }
            }
        }
    }

    @Test
    void coarseExtractionGuardsZeroWeightClampsOceanAndIsShiftInvariant() {
        // Build a synthetic 6x6 coarse world covering ci, cj in [-2, 4)
        int fullH = 6, fullW = 6;
        float[][] worldCh0 = new float[fullH][fullW];
        float[][] worldWeight = new float[fullH][fullW];
        for (int r = 0; r < fullH; r++) {
            for (int c = 0; c < fullW; c++) {
                worldCh0[r][c] = (r == 0 && c == 0) ? -25.0f : (10.0f + 7.5f * r + 4.0f * c);
                worldWeight[r][c] = (r == 1 && c == 1) ? 0.0f : 0.8f;
            }
        }

        // Verify zero-weight guard and negative ocean clamping on a 2x2 slice
        FloatTensor smallSlice = makeCoarseSlice(worldCh0, worldWeight, 0, 0, 2, 2);
        float[][] smallPos = WorldPipeline.extractPositiveCoarseElev(smallSlice, 2, 2);
        assertEquals(0f, smallPos[0][0], 1e-6f, "Negative ocean sqrt elevation must clamp to 0");
        assertEquals(0f, smallPos[1][1], 1e-6f, "Zero-weight coarse cell must guard to 0");
        float expected01 = (worldCh0[0][1] / worldWeight[0][1]);
        assertEquals(expected01 * expected01, smallPos[0][1], 1e-3f);

        // Verify shift-invariance across overlapping native windows (-12, 0, and 256)
        int S = 256;
        int testNativeI = 256;
        int testNativeJ = 256;
        int[][] windows = {
                { -12, -12, 268, 268 },
                { 0, 0, 260, 260 },
                { 256, 256, 512, 512 }
        };
        float expectedSample = Float.NaN;
        for (int[] w : windows) {
            int i1 = w[0], j1 = w[1], i2 = w[2], j2 = w[3];
            int ci1 = Math.floorDiv(i1, S);
            int cj1 = Math.floorDiv(j1, S);
            int ci2 = -Math.floorDiv(-i2, S);
            int cj2 = -Math.floorDiv(-j2, S);
            int cH = (ci2 - ci1) + 2;
            int cW = (cj2 - cj1) + 2;
            // Offset world array by +2 so ci=-2 maps to index 0
            FloatTensor slice = makeCoarseSlice(worldCh0, worldWeight, (ci1 - 1) + 2, (cj1 - 1) + 2, cH, cW);
            float[][] pos = WorldPipeline.extractPositiveCoarseElev(slice, cH, cW);

            float gridY = (testNativeI + 0.5f) / S - ci1 + 0.5f;
            float gridX = (testNativeJ + 0.5f) / S - cj1 + 0.5f;
            float sampled = WorldPipeline.bilinearSample2D(pos, cH, cW, gridY, gridX);
            if (Float.isNaN(expectedSample)) {
                expectedSample = sampled;
            } else {
                assertEquals(expectedSample, sampled, 1e-4f,
                        "Coarse bilinear sample must be shift-invariant across tile boundaries");
            }
        }
    }

    @Test
    void terrainTilePreparerSmoothTaperPreventsSubZeroFloodingOnSteepLowDryLand() {
        int scale = 2;
        int nH = 16, nW = 16;
        int nativePad = 3;
        float[] elevNative = new float[nH * nW];
        // Steep dry slope starting just above sea level (2 m up to ~400 m)
        for (int r = 0; r < nH; r++) {
            for (int c = 0; c < nW; c++) {
                elevNative[r * nW + c] = 2.0f + 26.0f * r + 18.0f * c;
            }
        }

        HeightmapData data = TerrainTilePreparer.prepareUpsampled(
                0, 0, 16, 16, scale, 0, 0, nH, nW, nativePad, 0, elevNative, null);
        int positiveCount = 0;
        for (int z = 0; z < data.height; z++) {
            for (int x = 0; x < data.width; x++) {
                short h = data.heightmap[z][x];
                assertTrue(h >= 0, "Dry steep slope must never drop below 0 m after addElevationNoise, got " + h);
                if (h > 0) {
                    positiveCount++;
                }
            }
        }
        assertTrue(positiveCount == data.width * data.height,
                "Smooth noise taper should preserve positive dry elevations instead of flattening to 0 m");
    }

    private static FloatTensor makeCoarseSlice(
            float[][] worldCh0, float[][] worldWeight, int r0, int c0, int cH, int cW) {
        FloatTensor tensor = new FloatTensor(new int[]{ 7, cH, cW });
        int plane = cH * cW;
        for (int r = 0; r < cH; r++) {
            for (int c = 0; c < cW; c++) {
                int px = r * cW + c;
                tensor.data[px] = worldCh0[r0 + r][c0 + c];
                tensor.data[6 * plane + px] = worldWeight[r0 + r][c0 + c];
            }
        }
        return tensor;
    }
}
