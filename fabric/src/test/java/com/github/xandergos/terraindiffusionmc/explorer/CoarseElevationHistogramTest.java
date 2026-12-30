package com.github.xandergos.terraindiffusionmc.explorer;

import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoarseElevationHistogramTest {

    @Test
    void alignedAutomaticBinsIncludeBothExtremesAndPutZeroWithLand() {
        assertAlignedExtremes(new float[] { -0.125f, 0.0f, 9.625f }, 80);
        assertAlignedExtremes(new float[] { -12.1f, 0.0f, 21.2f }, 100);
    }

    @Test
    void explicitBoundsBypassZeroAlignmentAndRenderSvgAndPng() throws IOException {
        float[] elevations = { -2.0f, 0.0f, 4.0f };
        int plane = elevations.length;
        FloatTensor slice = new FloatTensor(new int[] { 7, 1, plane });
        System.arraycopy(elevations, 0, slice.data, 0, plane);
        for (int i = 0; i < plane; i++) {
            slice.data[6 * plane + i] = 1.0f;
        }

        CoarseElevationHistogram.Result result = CoarseElevationHistogram.compute(
                slice, "42", 0, 1, 0, plane,
                new CoarseElevationHistogram.Options(0, 6, -3.0f, 3.0f, true, false, false));

        assertEquals(-3.0, result.binMin());
        assertEquals(3.0, result.binMax());
        assertEquals(1.0, result.binWidth());
        assertEquals(0.0, result.bins().get(3).left());

        String svg = CoarseElevationHistogram.toSvg(result, 640, 360);
        assertTrue(svg.contains("0 (sqrt(m))"));
        assertTrue(svg.contains("p50"));
        assertTrue(svg.contains("#3b82f6"));
        assertTrue(svg.contains("#1f9d6b"));

        byte[] png = CoarseElevationHistogram.toPng(result, 640, 360);
        assertTrue(png.length > 8);
        assertEquals((byte) 0x89, png[0]);
        assertEquals((byte) 0x50, png[1]);
        assertEquals((byte) 0x4e, png[2]);
        assertEquals((byte) 0x47, png[3]);
    }

    private static void assertAlignedExtremes(float[] elevations, int binCount) {
        int plane = elevations.length;
        FloatTensor slice = new FloatTensor(new int[] { 7, 1, plane });
        System.arraycopy(elevations, 0, slice.data, 0, plane);
        for (int i = 0; i < plane; i++) {
            slice.data[6 * plane + i] = 1.0f;
        }

        CoarseElevationHistogram.Result result = CoarseElevationHistogram.compute(
                slice, "test", 0, 1, 0, plane,
                new CoarseElevationHistogram.Options(0, binCount, null, null, true, false, false));

        int counted = 0;
        for (CoarseElevationHistogram.Bin bin : result.bins()) {
            counted += bin.count();
        }
        assertEquals(plane, counted, "Every sample must fit inside the outward-rounded bounds");
        assertTrue(result.bins().getFirst().left() <= elevations[0]);
        assertTrue(result.bins().getLast().right() >= elevations[plane - 1]);

        int zeroBin = 0;
        while (zeroBin < result.bins().size() - 1 && result.bins().get(zeroBin + 1).left() <= 0.0) {
            zeroBin++;
        }
        assertEquals(0.0, result.bins().get(zeroBin).left());
        assertTrue(result.bins().get(zeroBin).right() > 0.0);
        assertEquals(1, result.bins().get(zeroBin).count());
    }
}
