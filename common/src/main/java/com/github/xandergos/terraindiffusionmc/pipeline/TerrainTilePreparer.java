package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.pipeline.BiomeNeighborhood.MacroOceanIsolationSnapshot;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.PreparedDetailData;

import java.util.HashMap;
import java.util.Map;

/**
 * Stateless terrain preparation helpers shared by worldgen tile generation and
 * the explorer.
 *
 * <p>
 * Isolates upsampling, elevation detail noise, Sobel slope calculation, padding
 * crops, and
 * {@link PreparedDetailData} assembly from {@link LocalTerrainProvider}'s
 * caching, lifecycle,
 * and executor responsibilities.
 */
final class TerrainTilePreparer {

    private static final float NATIVE_RESOLUTION = WorldPipelineModelConfig.nativeResolution();

    private static final int CLIMATE_CHANNELS = 4;
    private static final int CLIMATE_CHANNEL_TEMP = 0;
    private static final int CLIMATE_CHANNEL_PRECIP = 2;

    private static final int MIN_NATIVE_PAD_SCALE1 = 1;
    private static final int MIN_NATIVE_PAD_UPSAMPLED = 3;
    private static final int DETAIL_STRIP_TARGET_BLOCKS = 128;
    private static final int MIN_DETAIL_STRIP_NATIVE_HEIGHT = 4;

    private static final float ELEV_NOISE_NORM_BASE = 40f;
    private static final float ELEV_NOISE_AMP_COARSE = 100f;
    private static final float ELEV_NOISE_AMP_FINE = 70f;

    private static final FastNoiseLite ELEV_NOISE_COARSE = makeFnl(99999, 1f / 24f, 3, 2f, 0.5f);
    private static final FastNoiseLite ELEV_NOISE_FINE = makeFnl(88888, 1f / 6f, 2, 2f, 0.6f);

    private static final float[] SOBEL_X = { -1, 0, 1, -2, 0, 2, -1, 0, 1 };
    private static final float[] SOBEL_Y = { -1, -2, -1, 0, 0, 0, 1, 2, 1 };

    private TerrainTilePreparer() {
    }

    private record RawClimate(float[] data, int channels) {
    }

    private static final class DetailOutputBuffers {
        final short[] elevMeters;
        final short[] baseBiomeIds;
        final float[] slope;
        final float[] tempC;
        final float[] precip;
        final boolean[] nearOcean;
        final boolean[] riverEnclosed;
        final boolean[] macroOceanIsolated;

        DetailOutputBuffers(int size) {
            this.elevMeters = new short[size];
            this.baseBiomeIds = new short[size];
            this.slope = new float[size];
            this.tempC = new float[size];
            this.precip = new float[size];
            this.nearOcean = new boolean[size];
            this.riverEnclosed = new boolean[size];
            this.macroOceanIsolated = new boolean[size];
        }

        void writeDetailSample(
                int idx, HeightmapData data, int localX, int localZ,
                short[][] slopeMap, int slopeW, int slopeH, int slopeX, int slopeZ, float pixelSizeM,
                float[] climate, int climatePlane, int climateIdx) {
            this.elevMeters[idx] = data.heightmap[localZ][localX];
            this.baseBiomeIds[idx] = data.biomeIds[localZ][localX];
            this.slope[idx] = BiomeNeighborhood.computeLocalSlope(
                    slopeMap, slopeW, slopeH, slopeX, slopeZ, pixelSizeM);
            this.tempC[idx] = climate[CLIMATE_CHANNEL_TEMP * climatePlane + climateIdx];
            this.precip[idx] = Math.max(0f, climate[CLIMATE_CHANNEL_PRECIP * climatePlane + climateIdx]);
            this.nearOcean[idx] = data.isNearOcean(localX, localZ);
            this.riverEnclosed[idx] = data.isRiverEnclosed(localX, localZ);
            this.macroOceanIsolated[idx] = data.isMacroOceanIsolated(localX, localZ);
        }

        PreparedDetailData toPrepared(float[] rawElev, float[] rawClimate) {
            return new PreparedDetailData(
                    rawElev, rawClimate, true,
                    elevMeters, baseBiomeIds, slope, tempC, precip,
                    nearOcean, riverEnclosed, macroOceanIsolated);
        }
    }

    static PreparedDetailData prepareDetailDataFromNative(
            int nativeI0, int nativeJ0, int nativeH, int nativeW, int scale, int pad,
            float[] paddedElev, float[] paddedClimate, boolean withMcInputs,
            boolean captureMacroOceanIsolation, MacroOceanIsolationSnapshot isolationSnapshot) {
        int pH = nativeH + 2 * pad;
        int pW = nativeW + 2 * pad;
        int nPlane = nativeH * nativeW;
        int pPlane = pH * pW;

        float[] rawElev = extractRawPlane(paddedElev, pW, nativeH, nativeW, pad);
        RawClimate rawClimate = extractRawClimate(paddedClimate, pPlane, pW, nPlane, nativeH, nativeW, pad);

        if (!withMcInputs || rawClimate.data == null) {
            return new PreparedDetailData(
                    rawElev, rawClimate.data, false, null, null, null, null, null, null, null, null);
        }

        DetailOutputBuffers buffers = new DetailOutputBuffers(nPlane);
        if (scale <= 1) {
            prepareDetailScale1(
                    nativeI0, nativeJ0, nativeH, nativeW, pad,
                    paddedElev, pW, rawElev, rawClimate.data, nPlane,
                    captureMacroOceanIsolation, isolationSnapshot, buffers);
        } else {
            prepareDetailUpsampled(
                    nativeI0, nativeJ0, nativeH, nativeW, scale, pad,
                    paddedElev, paddedClimate, pW, pPlane, rawClimate.channels,
                    captureMacroOceanIsolation, isolationSnapshot, buffers);
        }

        return buffers.toPrepared(rawElev, rawClimate.data);
    }

    /**
     * Prepares a native-resolution ({@code scale == 1}) tile using the exact
     * worldgen classifier path.
     */
    static HeightmapData prepare1x(
            int i1, int j1, int height, int width,
            float[] elevFlat, float[] elevPadded, float[] climate,
            short[] elevBiomePadded, int elevBiomePad,
            boolean captureMacroOceanIsolation,
            MacroOceanIsolationSnapshot isolationSnapshot) {
        short[] biomeFlat = BiomeClassifier.classify(
                elevFlat, climate, i1, j1, elevPadded, height, width, NATIVE_RESOLUTION);
        return buildHeightmapData(
                i1, j1, elevFlat, biomeFlat, climate,
                elevBiomePadded, elevBiomePad, height, width,
                captureMacroOceanIsolation, isolationSnapshot);
    }

    /**
     * Prepares an upsampled ({@code scale > 1}) tile using bilinear resize and
     * slope-modulated noise.
     *
     * <p>
     * When {@code blockBiomePad > 0}, elevation noise is applied over the padded
     * region (with
     * its 1-pixel gradient halo) and the center tile is cropped from that same
     * noisy buffer so
     * neighborhood checks see elevations identical to the final center heightmap.
     */
    static HeightmapData prepareUpsampled(
            int i1, int j1, int i2, int j2, int scale,
            int i1n, int j1n, int nH, int nW,
            int nativePad, int blockBiomePad,
            float[] elevNativeFlat, float[] climateNativeFlat,
            boolean captureMacroOceanIsolation,
            MacroOceanIsolationSnapshot isolationSnapshot) {
        int height = i2 - i1;
        int width = j2 - j1;
        float pixelSizeM = NATIVE_RESOLUTION / scale;
        int upH = nH * scale;
        int upW = nW * scale;

        float[][] elevUp = LaplacianUtils.bilinearResize(to2D(elevNativeFlat, nH, nW), upH, upW);
        int cropI1 = nativePad * scale + (i1 - i1n * scale);
        int cropJ1 = nativePad * scale + (j1 - j1n * scale);

        float[] elevSmooth = cropFlat(elevUp, cropI1, cropJ1, height, width, upH, upW);
        float[] elevPadded = cropFlat(elevUp, cropI1 - 1, cropJ1 - 1, height + 2, width + 2, upH, upW);
        float[] climate = upsampleClimate(climateNativeFlat, nH, nW, cropI1, cropJ1, height, width, upH, upW);

        short[] elevBiomePadded = null;
        float[] elevOut;
        if (blockBiomePad > 0) {
            int paddedH = height + 2 * blockBiomePad;
            int paddedW = width + 2 * blockBiomePad;
            float[] biomeElevSmooth = cropFlat(
                    elevUp, cropI1 - blockBiomePad, cropJ1 - blockBiomePad, paddedH, paddedW, upH, upW);
            float[] biomeElevHalo = cropFlat(
                    elevUp, cropI1 - blockBiomePad - 1, cropJ1 - blockBiomePad - 1,
                    paddedH + 2, paddedW + 2, upH, upW);
            float[] biomeElevNoisy = addElevationNoise(
                    biomeElevSmooth, biomeElevHalo,
                    i1 - blockBiomePad, j1 - blockBiomePad, paddedH, paddedW, pixelSizeM);
            elevBiomePadded = toFloorShorts(biomeElevNoisy);
            elevOut = cropFlatFromFlat(biomeElevNoisy, paddedW, blockBiomePad, blockBiomePad, height, width);
        } else {
            elevOut = addElevationNoise(elevSmooth, elevPadded, i1, j1, height, width, pixelSizeM);
        }

        short[] biomeFlat = BiomeClassifier.classify(
                elevSmooth, climate, i1, j1, elevPadded, height, width, pixelSizeM);
        return buildHeightmapData(
                i1, j1, elevOut, biomeFlat, climate,
                elevBiomePadded, blockBiomePad, height, width,
                captureMacroOceanIsolation, isolationSnapshot);
    }

    private static float[] extractRawPlane(float[] paddedElev, int pW, int nativeH, int nativeW, int pad) {
        float[] rawElev = new float[nativeH * nativeW];
        for (int r = 0; r < nativeH; r++) {
            System.arraycopy(paddedElev, (r + pad) * pW + pad, rawElev, r * nativeW, nativeW);
        }
        return rawElev;
    }

    private static RawClimate extractRawClimate(
            float[] paddedClimate, int pPlane, int pW, int nPlane, int nativeH, int nativeW, int pad) {
        if (paddedClimate == null || pPlane <= 0) {
            return new RawClimate(null, 0);
        }
        int channels = paddedClimate.length / pPlane;
        if (channels < CLIMATE_CHANNELS) {
            return new RawClimate(null, channels);
        }
        float[] rawClimate = new float[channels * nPlane];
        for (int ch = 0; ch < channels; ch++) {
            for (int r = 0; r < nativeH; r++) {
                System.arraycopy(
                        paddedClimate, ch * pPlane + (r + pad) * pW + pad,
                        rawClimate, ch * nPlane + r * nativeW, nativeW);
            }
        }
        return new RawClimate(rawClimate, channels);
    }

    private static void prepareDetailScale1(
            int nativeI0, int nativeJ0, int nativeH, int nativeW, int pad,
            float[] paddedElev, int pW, float[] rawElev, float[] rawClimate, int nPlane,
            boolean captureMacroOceanIsolation, MacroOceanIsolationSnapshot isolationSnapshot,
            DetailOutputBuffers buffers) {
        if (pad < MIN_NATIVE_PAD_SCALE1) {
            throw new IllegalArgumentException("scale<=1 preparation requires pad>=1");
        }
        float[] elevPadded1 = cropFlatFromFlat(
                paddedElev, pW, pad - 1, pad - 1, nativeH + 2, nativeW + 2);
        HeightmapData data = prepare1x(
                nativeI0, nativeJ0, nativeH, nativeW, rawElev, elevPadded1, rawClimate,
                toFloorShorts(paddedElev), pad, captureMacroOceanIsolation, isolationSnapshot);
        short[][] hmPadded = toFloorShorts2D(elevPadded1, nativeH + 2, nativeW + 2);

        for (int r = 0; r < nativeH; r++) {
            for (int c = 0; c < nativeW; c++) {
                int idx = r * nativeW + c;
                buffers.writeDetailSample(
                        idx, data, c, r,
                        hmPadded, nativeW + 2, nativeH + 2, c + 1, r + 1, NATIVE_RESOLUTION,
                        rawClimate, nPlane, idx);
            }
        }
    }

    private static void prepareDetailUpsampled(
            int nativeI0, int nativeJ0, int nativeH, int nativeW, int scale, int pad,
            float[] paddedElev, float[] paddedClimate, int pW, int pPlane, int rawClimCh,
            boolean captureMacroOceanIsolation, MacroOceanIsolationSnapshot isolationSnapshot,
            DetailOutputBuffers buffers) {
        if (pad < MIN_NATIVE_PAD_UPSAMPLED) {
            throw new IllegalArgumentException("scale>1 preparation requires pad>=3");
        }
        float pixelSizeM = NATIVE_RESOLUTION / scale;
        int stripNativeH = Math.max(
                MIN_DETAIL_STRIP_NATIVE_HEIGHT, Math.min(nativeH, DETAIL_STRIP_TARGET_BLOCKS / scale));
        int climChToCopy = Math.min(CLIMATE_CHANNELS, rawClimCh);
        int nBaseI = nativeI0 - pad;
        int nBaseJ = nativeJ0 - pad;
        int availNativePad = Math.max(2, pad - 1);
        int blockBiomePad = Math.min(
                BiomeNeighborhood.BIOME_ELEV_PAD, Math.max(0, (availNativePad - 2) * scale));

        for (int r0 = 0; r0 < nativeH; r0 += stripNativeH) {
            int r1 = Math.min(nativeH, r0 + stripNativeH);
            int bi1 = (nativeI0 + r0) * scale - 1;
            int bi2 = (nativeI0 + r1) * scale + 1;
            int bj1 = nativeJ0 * scale - 1;
            int bj2 = (nativeJ0 + nativeW) * scale + 1;

            int i1n = Math.floorDiv(bi1, scale);
            int j1n = Math.floorDiv(bj1, scale);
            int i2n = ceilDiv(bi2, scale);
            int j2n = ceilDiv(bj2, scale);
            int i1p = i1n - availNativePad;
            int j1p = j1n - availNativePad;
            int sNH = (i2n + availNativePad) - i1p;
            int sNW = (j2n + availNativePad) - j1p;
            int srcR0 = i1p - nBaseI;
            int srcC0 = j1p - nBaseJ;

            float[] subElev = cropFlatFromFlat(paddedElev, pW, srcR0, srcC0, sNH, sNW);
            float[] subClim = cropClimateChannels(paddedClimate, pPlane, pW, climChToCopy, srcR0, srcC0, sNH, sNW);

            HeightmapData strip = prepareUpsampled(
                    bi1, bj1, bi2, bj2, scale, i1n, j1n, sNH, sNW, availNativePad, blockBiomePad,
                    subElev, subClim, captureMacroOceanIsolation, isolationSnapshot);
            int stripPlane = strip.width * strip.height;
            for (int r = r0; r < r1; r++) {
                int localZ = 1 + (r - r0) * scale;
                for (int c = 0; c < nativeW; c++) {
                    int localX = 1 + c * scale;
                    int idx = r * nativeW + c;
                    int sIdx = localZ * strip.width + localX;
                    buffers.writeDetailSample(
                            idx, strip, localX, localZ,
                            strip.heightmap, strip.width, strip.height, localX, localZ, pixelSizeM,
                            strip.climate, stripPlane, sIdx);
                }
            }
        }
    }

    private static float[] cropClimateChannels(
            float[] paddedClimate, int pPlane, int pW, int channels,
            int srcR0, int srcC0, int subH, int subW) {
        float[] subClim = new float[channels * subH * subW];
        for (int ch = 0; ch < channels; ch++) {
            for (int sr = 0; sr < subH; sr++) {
                System.arraycopy(
                        paddedClimate, ch * pPlane + (srcR0 + sr) * pW + srcC0,
                        subClim, ch * subH * subW + sr * subW, subW);
            }
        }
        return subClim;
    }

    private static HeightmapData buildHeightmapData(
            int i1, int j1, float[] elevFlat, short[] biomeFlat, float[] climate,
            short[] elevPadded, int elevPad, int height, int width,
            boolean captureMacroOceanIsolation, MacroOceanIsolationSnapshot isolationSnapshot) {
        short[][] heightmap = new short[height][width];
        short[][] biomeIds = new short[height][width];
        for (int r = 0; r < height; r++) {
            for (int c = 0; c < width; c++) {
                int idx = r * width + c;
                heightmap[r][c] = floorClampToShort(elevFlat[idx]);
                biomeIds[r][c] = biomeFlat[idx];
            }
        }
        boolean[] macroOceanIsolated = captureMacroOceanIsolation
                ? buildMacroOceanIsolationMask(i1, j1, height, width, isolationSnapshot)
                : null;
        return new HeightmapData(
                heightmap, biomeIds, width, height, climate, elevPadded, elevPad, macroOceanIsolated);
    }

    private static boolean[] buildMacroOceanIsolationMask(
            int i1, int j1, int height, int width, MacroOceanIsolationSnapshot isolationSnapshot) {
        boolean[] mask = new boolean[height * width];
        if (isolationSnapshot == null) {
            return mask;
        }
        int coarseStride = isolationSnapshot.blocksPerCoarsePixel();
        Map<Long, Boolean> isolationByCell = new HashMap<>();
        for (int r = 0; r < height; r++) {
            int blockZ = i1 + r;
            int ci = Math.floorDiv(blockZ, coarseStride);
            for (int c = 0; c < width; c++) {
                int blockX = j1 + c;
                int cj = Math.floorDiv(blockX, coarseStride);
                long cellKey = BiomeNeighborhood.coarseCellKey(ci, cj);
                mask[r * width + c] = isolationByCell.computeIfAbsent(
                        cellKey, key -> Boolean.TRUE.equals(isolationSnapshot.evaluate(blockX, blockZ)));
            }
        }
        return mask;
    }

    private static float[] addElevationNoise(
            float[] elevSmooth, float[] elevPadded,
            int i1, int j1, int height, int width, float pixelSizeM) {
        float[] slopeGradient = sobelGradient(elevPadded, width + 2, height, width);
        float[] elevOut = elevSmooth.clone();
        float resolutionScale = pixelSizeM / NATIVE_RESOLUTION; // equiv to 1 / scale
        float normFactor = ELEV_NOISE_NORM_BASE * resolutionScale;
        float ampC = ELEV_NOISE_AMP_COARSE * resolutionScale;
        float ampF = ELEV_NOISE_AMP_FINE * resolutionScale;

        for (int r = 0; r < height; r++) {
            for (int c = 0; c < width; c++) {
                int idx = r * width + c;
                float e = elevSmooth[idx];
                if (e < 0f) {
                    continue;
                }
                float sf = Math.min(1f, slopeGradient[idx] / normFactor);
                sf = sf * sf * (float) Math.sqrt(sf);

                float nx = j1 + c;
                float ny = i1 + r;
                elevOut[idx] = e
                        + ELEV_NOISE_COARSE.GetNoise(nx, ny) * ampC * sf
                        + ELEV_NOISE_FINE.GetNoise(nx, ny) * ampF * sf;
            }
        }
        return elevOut;
    }

    private static float[] sobelGradient(float[] padded, int pW, int height, int width) {
        float[] result = new float[height * width];
        for (int r = 0; r < height; r++) {
            for (int c = 0; c < width; c++) {
                float dx = 0;
                float dy = 0;
                for (int k = 0; k < 9; k++) {
                    float v = padded[(r + k / 3) * pW + (c + k % 3)];
                    dx += v * SOBEL_X[k];
                    dy += v * SOBEL_Y[k];
                }
                dx /= 8f;
                dy /= 8f;
                result[r * width + c] = (float) Math.sqrt(dx * dx + dy * dy);
            }
        }
        return result;
    }

    private static float[] upsampleClimate(
            float[] climNative, int nH, int nW,
            int cropI1, int cropJ1, int height, int width, int upH, int upW) {
        if (climNative == null) {
            return null;
        }
        float[] result = new float[CLIMATE_CHANNELS * height * width];
        for (int ch = 0; ch < CLIMATE_CHANNELS; ch++) {
            float[][] chNative = new float[nH][nW];
            for (int r = 0; r < nH; r++) {
                System.arraycopy(climNative, ch * nH * nW + r * nW, chNative[r], 0, nW);
            }
            float[][] chUp = LaplacianUtils.bilinearResize(chNative, upH, upW);
            for (int r = 0; r < height; r++) {
                for (int c = 0; c < width; c++) {
                    result[ch * height * width + r * width + c] = chUp[cropI1 + r][cropJ1 + c];
                }
            }
        }
        return result;
    }

    static float[] cropFlatFromFlat(float[] src, int srcW, int r0, int c0, int height, int width) {
        float[] out = new float[height * width];
        for (int r = 0; r < height; r++) {
            System.arraycopy(src, (r0 + r) * srcW + c0, out, r * width, width);
        }
        return out;
    }

    private static float[] cropFlat(
            float[][] src, int r0, int c0, int height, int width, int srcH, int srcW) {
        float[] out = new float[height * width];
        for (int r = 0; r < height; r++) {
            int sr = clamp(r0 + r, 0, srcH - 1);
            for (int c = 0; c < width; c++) {
                out[r * width + c] = src[sr][clamp(c0 + c, 0, srcW - 1)];
            }
        }
        return out;
    }

    private static float[][] to2D(float[] flat, int height, int width) {
        float[][] out = new float[height][width];
        for (int r = 0; r < height; r++) {
            System.arraycopy(flat, r * width, out[r], 0, width);
        }
        return out;
    }

    static short[] toFloorShorts(float[] elevFlat) {
        short[] out = new short[elevFlat.length];
        for (int i = 0; i < elevFlat.length; i++) {
            out[i] = floorClampToShort(elevFlat[i]);
        }
        return out;
    }

    private static short[][] toFloorShorts2D(float[] flat, int height, int width) {
        short[][] out = new short[height][width];
        for (int r = 0; r < height; r++) {
            for (int c = 0; c < width; c++) {
                out[r][c] = floorClampToShort(flat[r * width + c]);
            }
        }
        return out;
    }

    static short floorClampToShort(float value) {
        return (short) clamp((int) Math.floor(value), Short.MIN_VALUE, Short.MAX_VALUE);
    }

    static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /** Ceiling integer division for a positive {@code divisor}. */
    static int ceilDiv(int numerator, int divisor) {
        return -Math.floorDiv(-numerator, divisor);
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
}
