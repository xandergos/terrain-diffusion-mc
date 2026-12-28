package com.github.xandergos.terraindiffusionmc.pipeline.noise;

/** Contiguous CHW noise with a single reusable scratch tile for non-aligned windows. */
public final class GaussianNoisePatch {
    private GaussianNoisePatch() {}

    public static float[] generate(long baseSeed, int y, int x, int side, int channels) {
        int y0 = Math.floorDiv(y, side), x0 = Math.floorDiv(x, side);
        int y1 = Math.floorDiv(y + side - 1, side), x1 = Math.floorDiv(x + side - 1, side);
        int plane = side * side;
        float[] out = new float[channels * plane];
        if (y0 == y1 && x0 == x1) {
            PortableRng.fillStandardNormal(PortableRng.tileSeed(baseSeed, y0, x0), out, 0, out.length);
            return out;
        }
        float[] tile = new float[out.length];
        for (int ty = y0; ty <= y1; ty++) {
            int dy = ty * side - y;
            for (int tx = x0; tx <= x1; tx++) {
                int dx = tx * side - x;
                PortableRng.fillStandardNormal(PortableRng.tileSeed(baseSeed, ty, tx), tile, 0, tile.length);
                for (int c = 0; c < channels; c++) {
                    for (int r = Math.max(0, dy); r < Math.min(side, dy + side); r++) {
                        int dst = c * plane + r * side + Math.max(0, dx);
                        System.arraycopy(tile, dst - dy * side - dx, out, dst, side - Math.abs(dx));
                    }
                }
            }
        }
        return out;
    }
}
