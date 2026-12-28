package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

/**
 * Direct a reach towards the thalweg predicted by the latent elevation band.
 * Use an inverse displacement so every sample comes from the existing padded
 * decode, even on tile edges. A bounded derivative of a Gaussian avoids chasing
 * one-block erosion noise. Neither neighbours nor extra ONNX runs are needed.
 */
public final class ValleyField {
    private static final double[] KERNEL = {1, 6, 15, 20, 15, 6, 1};
    private final int left, top, stride, width;
    private final float[] dx, dz;

    public ValleyField(float[][] heights, int nativeX, int nativeZ, int compression, int scale) {
        left = nativeX * scale;
        top = nativeZ * scale;
        stride = compression * scale;
        width = heights[0].length;
        dx = new float[width * heights.length];
        dz = new float[dx.length];
        for (int z = 3; z < heights.length - 3; z++) for (int x = 3; x < width - 3; x++) {
            double east = 0, south = 0;
            for (int j = -3; j <= 3; j++) for (int i = -3; i <= 3; i++) {
                double h = heights[z + j][x + i];
                double v = KERNEL[i + 3] * KERNEL[j + 3] * h * Math.abs(h) / 6144;
                east += i * v;
                south += j * v;
            }
            double gain = 1.15 * stride / Math.sqrt(196 + east * east + south * south);
            dx[z * width + x] = (float)(gain * east);
            dz[z * width + x] = (float)(gain * south);
        }
    }

    private float sample(float[] values, int k, float u, float v) {
        return (1-v) * (values[k] + u * (values[k+1] - values[k]))
                + v * (values[k+width] + u * (values[k+width+1] - values[k+width]));
    }

    // Two signed displacements packed in 1/64 block units, no allocation in the rasterizer.
    int displacement(int x, int z) {
        float fx = (x - left + 0.5f) / stride - 0.5f, fz = (z - top + 0.5f) / stride - 0.5f;
        int i = (int)fx, j = (int)fz;
        int k = j * width + i;
        int a = Math.round(64 * sample(dx, k, fx - i, fz - j));
        int b = Math.round(64 * sample(dz, k, fx - i, fz - j));
        return (a << 16) | (b & 65535);
    }
}
