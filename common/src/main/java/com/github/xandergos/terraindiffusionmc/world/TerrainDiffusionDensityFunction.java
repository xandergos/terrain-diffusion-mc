package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.mojang.serialization.MapCodec;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;

public class TerrainDiffusionDensityFunction implements DensityFunction {
    public static final MapCodec<TerrainDiffusionDensityFunction> CODEC =
            MapCodec.unit(TerrainDiffusionDensityFunction::new);

    public static final KeyDispatchDataCodec<TerrainDiffusionDensityFunction> CODEC_HOLDER = KeyDispatchDataCodec.of(CODEC);

    private static final int CAVE_SURFACE_MARGIN = 16;
    private static final int CAVE_MIN_Y = -58;
    private static final int CAVE_MAX_Y = 54;
    private static final int SEA_LEVEL = 63;

    @Override
    public double compute(DensityFunction.FunctionContext context) {
        int x = context.blockX();
        int z = context.blockZ();
        int y = context.blockY();

        int tileSize = TerrainDiffusionConfig.tileSize();
        int tileShift = Integer.numberOfTrailingZeros(tileSize);

        int tileX = x >> tileShift;
        int tileZ = z >> tileShift;

        int blockStartX = tileX << tileShift;
        int blockStartZ = tileZ << tileShift;
        int blockEndX = blockStartX + tileSize;
        int blockEndZ = blockStartZ + tileSize;

        HeightmapData data = LocalTerrainProvider.getInstance().fetchHeightmap(blockStartZ, blockStartX, blockEndZ, blockEndX);
        if (data == null || data.heightmap == null) {
            return 1.0;
        }

        return computeColumnDensity(data, blockStartX, blockStartZ, x, y, z);
    }

    private static double computeColumnDensity(HeightmapData data, int blockStartX, int blockStartZ,
                                               int x, int y, int z) {
        int localX = Math.max(0, Math.min(data.width  - 1, x - blockStartX));
        int localZ = Math.max(0, Math.min(data.height - 1, z - blockStartZ));

        int targetHeight = HeightConverter.convertToMinecraftHeight(data.heightmap[localZ][localX]);
        if (y >= targetHeight) {
            return -1.0;
        }

        return shouldCarveNoiseCave(x, y, z, targetHeight) ? -1.0 : 1.0;
    }

    /**
     * Adds 1.18-style 3D noise caves under the Terrain Diffusion heightmap without changing the
     * surface silhouette. Vanilla's full noise-router cave stack cannot be reused directly here
     * because final_density is owned by the heightmap density function, so this recreates the two
     * important pieces: broad cheese chambers and thinner noodle passages.
     */
    private static boolean shouldCarveNoiseCave(int x, int y, int z, int surfaceY) {
        int depth = surfaceY - y;
        if (depth < CAVE_SURFACE_MARGIN || y < CAVE_MIN_Y || y > CAVE_MAX_Y) {
            return false;
        }

        // Do not punch shallow holes through ocean floors; the column-aware fluid picker keeps
        // coastal water intact, but this guard prevents dry cracks immediately under cold seas.
        if (surfaceY < SEA_LEVEL && depth < 28) {
            return false;
        }

        double vertical = caveVerticalFactor(y, depth);
        if (vertical <= 0.0) {
            return false;
        }

        double regional = valueNoise2dSigned(x, z, 256, 0x2D31_A5A5);
        double cheese = 0.48 * valueNoise3dSigned(x, y, z, 112, 0x6C8E_9CF5)
                + 0.34 * valueNoise3dSigned(x, y, z, 56, 0x14B8_7A31)
                + 0.18 * valueNoise3dSigned(x, y, z, 28, 0x4F1B_C0DE)
                + 0.16 * regional;
        double cheeseThreshold = 0.38 - 0.24 * vertical;
        if (cheese > cheeseThreshold) {
            return true;
        }

        double tunnelA = valueNoise3dSigned(x, y, z, 42, 0x0B10_DA7A);
        double tunnelB = valueNoise3dSigned(x, y, z, 42, 0x5E1F_7E2D);
        double tunnelGate = valueNoise3dSigned(x, y, z, 96, 0x7715_1A17);
        double radius = 0.045 + 0.085 * vertical;
        return tunnelGate > -0.20 && tunnelA * tunnelA + tunnelB * tunnelB < radius * radius;
    }

    private static double caveVerticalFactor(int y, int depth) {
        double depthGate = clamp01((depth - CAVE_SURFACE_MARGIN) / 42.0);
        double lowerGate = clamp01((y - CAVE_MIN_Y) / 18.0);
        double upperGate = clamp01((CAVE_MAX_Y - y) / 26.0);
        double middleBoost = 1.0 - 0.35 * clamp01(Math.abs(y + 4) / 72.0);
        return clamp01(depthGate * Math.min(lowerGate, upperGate) * middleBoost);
    }

    private static double valueNoise2dSigned(int x, int z, int scale, int salt) {
        return valueNoise2d01(x, z, scale, salt) * 2.0 - 1.0;
    }

    private static double valueNoise3dSigned(int x, int y, int z, int scale, int salt) {
        return valueNoise3d01(x, y, z, scale, salt) * 2.0 - 1.0;
    }

    private static double valueNoise2d01(int x, int z, int scale, int salt) {
        int x0 = Math.floorDiv(x, scale);
        int z0 = Math.floorDiv(z, scale);
        double fx = Math.floorMod(x, scale) / (double) scale;
        double fz = Math.floorMod(z, scale) / (double) scale;
        double sx = smoothstep(fx);
        double sz = smoothstep(fz);

        double a = hash01(x0, z0, 0, salt);
        double b = hash01(x0 + 1, z0, 0, salt);
        double c = hash01(x0, z0 + 1, 0, salt);
        double d = hash01(x0 + 1, z0 + 1, 0, salt);
        return lerp(lerp(a, b, sx), lerp(c, d, sx), sz);
    }

    private static double valueNoise3d01(int x, int y, int z, int scale, int salt) {
        int x0 = Math.floorDiv(x, scale);
        int y0 = Math.floorDiv(y, scale);
        int z0 = Math.floorDiv(z, scale);
        double fx = Math.floorMod(x, scale) / (double) scale;
        double fy = Math.floorMod(y, scale) / (double) scale;
        double fz = Math.floorMod(z, scale) / (double) scale;
        double sx = smoothstep(fx);
        double sy = smoothstep(fy);
        double sz = smoothstep(fz);

        double c000 = hash01(x0,     z0,     y0,     salt);
        double c100 = hash01(x0 + 1, z0,     y0,     salt);
        double c010 = hash01(x0,     z0 + 1, y0,     salt);
        double c110 = hash01(x0 + 1, z0 + 1, y0,     salt);
        double c001 = hash01(x0,     z0,     y0 + 1, salt);
        double c101 = hash01(x0 + 1, z0,     y0 + 1, salt);
        double c011 = hash01(x0,     z0 + 1, y0 + 1, salt);
        double c111 = hash01(x0 + 1, z0 + 1, y0 + 1, salt);

        double x00 = lerp(c000, c100, sx);
        double x10 = lerp(c010, c110, sx);
        double x01 = lerp(c001, c101, sx);
        double x11 = lerp(c011, c111, sx);
        double y0v = lerp(x00, x10, sz);
        double y1v = lerp(x01, x11, sz);
        return lerp(y0v, y1v, sy);
    }

    private static double hash01(int x, int z, int y, int salt) {
        long h = salt & 0xFFFFFFFFL;
        h ^= (long) x * 0x9E3779B185EBCA87L;
        h = Long.rotateLeft(h, 17);
        h ^= (long) z * 0xC2B2AE3D27D4EB4FL;
        h = Long.rotateLeft(h, 23);
        h ^= (long) y * 0x165667B19E3779F9L;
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

    private static double clamp01(double value) {
        if (value < 0.0) return 0.0;
        if (value > 1.0) return 1.0;
        return value;
    }

    private static final class FillContext {
        int blockStartX, blockStartZ, blockEndX, blockEndZ;
        HeightmapData data;

        void update(int x, int z) {
            if (x < blockStartX || x >= blockEndX) this.init(x, z);
            if (z < blockStartZ || z >= blockEndZ) this.init(x, z);
        }

        void init(int x, int z) {
            int tileSize = TerrainDiffusionConfig.tileSize();
            int tileShift = Integer.numberOfTrailingZeros(tileSize);

            int tileX = x >> tileShift;
            int tileZ = z >> tileShift;

            this.blockStartX = tileX << tileShift;
            this.blockStartZ = tileZ << tileShift;
            this.blockEndX = blockStartX + tileSize;
            this.blockEndZ = blockStartZ + tileSize;

            this.data = LocalTerrainProvider.getInstance()
                .fetchHeightmap(blockStartZ, blockStartX, blockEndZ, blockEndX);
        }
    }

    @Override
    public void fillArray(double[] densities, DensityFunction.ContextProvider applier) {
        if (densities.length == 0) return;

        FillContext ctx = new FillContext();
        DensityFunction.FunctionContext pos = applier.forIndex(0);
        int x = pos.blockX();
        int z = pos.blockZ();
        ctx.init(x, z);

        for (int i = 0; i < densities.length; i++) {
            pos = applier.forIndex(i);
            x = pos.blockX();
            z = pos.blockZ();
            int y = pos.blockY();
            ctx.update(x, z);

            HeightmapData data = ctx.data;
            if (data == null || data.heightmap == null) {
                densities[i] = 1.0;
                continue;
            }

            densities[i] = computeColumnDensity(data, ctx.blockStartX, ctx.blockStartZ, x, y, z);
        }
    }

    @Override
    public DensityFunction mapAll(DensityFunction.Visitor visitor) {
        return visitor.apply(this);
    }

    @Override
    public double minValue() {
        return -1;
    }

    @Override
    public double maxValue() {
        return 1;
    }

    @Override
    public KeyDispatchDataCodec<? extends DensityFunction> codec() {
        return CODEC_HOLDER;
    }
}
