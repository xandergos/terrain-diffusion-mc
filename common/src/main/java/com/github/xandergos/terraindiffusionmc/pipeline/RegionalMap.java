package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.pipeline.biome.BiomeClassifier;
import com.github.xandergos.terraindiffusionmc.pipeline.hydrology.Watershed;
import com.github.xandergos.terraindiffusionmc.pipeline.model.WorldPipelineModelConfig;

/**
 * Approximate overview only. It samples the same coarse field and routes the same
 * catchments without decoding 256 or 1024 full tiles. Never enters the world cache.
 */
final class RegionalMap {
    static final int PIXELS = 512;
    private RegionalMap() {}

    static LocalTerrainProvider.Detail render(long seed, int scale, int z, int x, int span) throws Exception {
        int step = span / PIXELS, cell = 256 * scale, n = PIXELS * PIXELS;
        int left = Math.floorDiv(x, cell) - Watershed.HALO;
        int top = Math.floorDiv(z, cell) - Watershed.HALO;
        int right = Math.floorDiv(x + span - step, cell) + Watershed.HALO + 1;
        int bottom = Math.floorDiv(z + span - step, cell) + Watershed.HALO + 1;
        var grid = LocalTerrainProvider.getPipelineCoarse(seed, top, left, bottom, right);
        int width = right - left, count = width * (bottom - top);
        float[] data = new float[count * 6];
        for (int k = 0; k < count; k++) {
            float weight = Math.max(1.e-6f, grid.data[6 * count + k]);
            for (int ch = 0; ch < 6; ch++) {
                float v = grid.data[ch * count + k] / weight;
                data[ch * count + k] = ch < 2 ? v * Math.abs(v) : v;
            }
        }
        float[] climate = new float[n * 4], padded = new float[(PIXELS+2)*(PIXELS+2)], elev = new float[n];
        for (int row = -1; row <= PIXELS; row++) for (int col = -1; col <= PIXELS; col++) {
            double u = (x + col * step) / (double)cell - left - 0.5;
            double v = (z + row * step) / (double)cell - top - 0.5;
            int k = (int)v * width + (int)u;
            float a = (float)(u - (int)u), b = (float)(v - (int)v);
            float e = bicubic(data, k, width, a, b);
            padded[(row+1)*(PIXELS+2)+col+1] = e;
            if (row < 0 || col < 0 || row >= PIXELS || col >= PIXELS) continue;
            int dest = row * PIXELS + col;
            elev[dest] = e;
            for (int ch = 0; ch < 4; ch++)
                climate[ch*n + dest] = bicubic(data, k + (ch+2)*count, width, a, b);
        }
        float resolution = WorldPipelineModelConfig.nativeResolution() * step / scale;
        var ids = BiomeClassifier.classify(elev, climate, z, x, padded, PIXELS, PIXELS, resolution, step);
        var tile = LocalTerrainProvider.buildHeightmapData(elev, ids, climate, PIXELS, PIXELS);
        Watershed.apply(seed, scale, x, z, step, tile, (t,l,b,r) -> grid, null, resolution / step, null);
        byte[] biomes = new byte[n];
        float[] temperatures = new float[n];
        for (int i = 0; i < n; i++) {
            int row = i / PIXELS, col = i % PIXELS;
            elev[i] = tile.heightmap[row][col];
            temperatures[i] = climate[i];
            biomes[i] = (byte)tile.biomeIds[row][col];
        }
        return new LocalTerrainProvider.Detail(seed, z, x, span, elev, temperatures, biomes, null);
    }

    // Continuous first derivatives remove the diamond-shaped contours of the
    // bilinear overview. Limit overshoot to the range of the surrounding cell.
    private static float cubic(float a, float b, float c, float d, float u) {
        return b + 0.5f*u*((c-a) + u*((2*a - 5*b + 4*c - d) + u*(3*(b-c) + d-a)));
    }

    private static float row(float[] f, int k, float u) {
        return cubic(f[k-1],f[k],f[k+1],f[k+2],u);
    }

    private static float bicubic(float[] f, int k, int width, float u, float v) {
        float a = row(f,k-width,u), b = row(f,k,u), c = row(f,k+width,u), d = row(f,k+2*width,u);
        float lo = Math.min(Math.min(f[k],f[k+1]),Math.min(f[k+width],f[k+width+1]));
        float hi = Math.max(Math.max(f[k],f[k+1]),Math.max(f[k+width],f[k+width+1]));
        return Math.clamp(cubic(a,b,c,d,v),lo,hi);
    }
}
