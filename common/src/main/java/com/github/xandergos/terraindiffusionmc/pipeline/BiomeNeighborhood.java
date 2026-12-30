package com.github.xandergos.terraindiffusionmc.pipeline;

/**
 * Pure elevation-neighborhood rules shared by terrain preparation and biome
 * classification.
 *
 * <p>
 * Keeping these constants and geometric predicates in the {@code pipeline}
 * package prevents circular coupling between {@link LocalTerrainProvider} and
 * the biome source while giving coastal and slope checks a single definition.
 */
public final class BiomeNeighborhood {

    public static final int COAST_RADIUS_BLOCKS = 12;
    public static final short COAST_MAX_ELEV_METERS = 32;

    /**
     * Padding required around a tile so a coast search
     * ({@value #COAST_RADIUS_BLOCKS} blocks) stays within real terrain samples.
     */
    public static final int BIOME_ELEV_PAD = COAST_RADIUS_BLOCKS;

    private BiomeNeighborhood() {
    }

    /**
     * Supplies floored elevation (in meters) relative to a local tile coordinate.
     * Implemented directly by {@link LocalTerrainProvider.HeightmapData} to avoid
     * allocating capturing lambdas during neighborhood scans.
     */
    @FunctionalInterface
    public interface ElevationGrid {
        short elevAtOffset(int localX, int localZ, int dx, int dz);
    }

    /**
     * Packs coarse row/column indices {@code (ci, cj)} into a single map key: high
     * 32 bits hold {@code ci} and low 32 bits hold {@code cj}.
     */
    public static long coarseCellKey(int ci, int cj) {
        return (((long) ci) << 32) ^ (cj & 0xffffffffL);
    }

    /**
     * Returns true when {@code elevMeters} lies in the low dry coastal band
     * {@code [0, COAST_MAX_ELEV_METERS]}.
     */
    public static boolean isCoastalElevation(short elevMeters) {
        return elevMeters >= 0 && elevMeters <= COAST_MAX_ELEV_METERS;
    }

    /**
     * Returns true when a low dry column lies within {@link #COAST_RADIUS_BLOCKS}
     * of submerged water ({@code elevation < 0}).
     */
    public static boolean isNearOcean(ElevationGrid grid, short centerElev, int localX, int localZ) {
        return isCoastalElevation(centerElev)
                && hasOceanWithin(grid, localX, localZ, COAST_RADIUS_BLOCKS);
    }

    /**
     * Precomputes coastal proximity decisions for a whole terrain tile.
     *
     * <p>
     * The coastal halo includes the full coast radius around the tile. Each
     * submerged column in the halo applies its circular influence to the tile
     * with horizontal interval differences.
     */
    public static boolean[] computeNearOceanMask(ElevationGrid grid, int width, int height) {
        boolean[] nearOcean = new boolean[width * height];

        // Coastal results only matter for columns in the low, dry elevation band.
        // Detect such a column first so highland/ocean-only tiles can skip the halo sweep.
        boolean hasCoastalCandidate = false;
        for (int localZ = 0; localZ < height && !hasCoastalCandidate; localZ++) {
            for (int localX = 0; localX < width; localX++) {
                if (isCoastalElevation(grid.elevAtOffset(localX, localZ, 0, 0))) {
                    hasCoastalCandidate = true;
                    break;
                }
            }
        }
        if (!hasCoastalCandidate) {
            return nearOcean;
        }

        // Build horizontal difference arrays for circular ocean influence. For each
        // submerged source in the padded halo, addCoastalSource records +1 at the start
        // and -1 after the end of every affected row interval.
        int haloWidth = width + 2 * COAST_RADIUS_BLOCKS;
        int haloHeight = height + 2 * COAST_RADIUS_BLOCKS;
        int[] coastalIntervals = new int[height * (width + 1)];
        for (int hz = 0; hz < haloHeight; hz++) {
            int localZ = hz - COAST_RADIUS_BLOCKS;
            for (int hx = 0; hx < haloWidth; hx++) {
                int localX = hx - COAST_RADIUS_BLOCKS;
                if (grid.elevAtOffset(localX, localZ, 0, 0) < 0) {
                    addCoastalSource(localX, localZ, width, height, coastalIntervals);
                }
            }
        }

        // Prefix-sum each row to recover the number of qualifying ocean circles that
        // cover each column. Only low dry columns convert positive coverage into a
        // near-ocean result.
        for (int z = 0; z < height; z++) {
            int active = 0;
            int intervalRow = z * (width + 1);
            for (int x = 0; x < width; x++) {
                active += coastalIntervals[intervalRow + x];
                nearOcean[z * width + x] = active > 0
                        && isCoastalElevation(grid.elevAtOffset(x, z, 0, 0));
            }
        }
        return nearOcean;
    }

    /**
     * Computes local slope magnitude using central differences over a padded
     * {@link ElevationGrid}.
     */
    public static float computeLocalSlope(ElevationGrid grid, int lx, int lz, float pixelSizeM) {
        float dx = (grid.elevAtOffset(lx, lz, 1, 0) - grid.elevAtOffset(lx, lz, -1, 0)) / 2.0f;
        float dz = (grid.elevAtOffset(lx, lz, 0, 1) - grid.elevAtOffset(lx, lz, 0, -1)) / 2.0f;
        return (float) Math.sqrt(dx * dx + dz * dz) / Math.max(1.0f, pixelSizeM);
    }

    /**
     * Computes local slope magnitude on an unpadded heightmap using clamped central
     * differences.
     */
    public static float computeLocalSlope(short[][] heightmap, int width, int height, int lx, int lz,
            float pixelSizeM) {
        int x0 = Math.max(0, lx - 1);
        int x1 = Math.min(width - 1, lx + 1);
        int z0 = Math.max(0, lz - 1);
        int z1 = Math.min(height - 1, lz + 1);
        float dx = (heightmap[lz][x1] - heightmap[lz][x0]) / (float) Math.max(1, x1 - x0);
        float dz = (heightmap[z1][lx] - heightmap[z0][lx]) / (float) Math.max(1, z1 - z0);
        return (float) Math.sqrt(dx * dx + dz * dz) / Math.max(1.0f, pixelSizeM);
    }

    private static boolean hasOceanWithin(ElevationGrid grid, int localX, int localZ, int radius) {
        int r2 = radius * radius;
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                if ((dx == 0 && dz == 0) || dx * dx + dz * dz > r2) {
                    continue;
                }
                if (grid.elevAtOffset(localX, localZ, dx, dz) < 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void addCoastalSource(
            int localX, int localZ, int width, int height, int[] coastalIntervals) {
        int radius = COAST_RADIUS_BLOCKS;
        int radiusSquared = radius * radius;
        for (int dz = -radius; dz <= radius; dz++) {
            int z = localZ + dz;
            if (z < 0 || z >= height) {
                continue;
            }
            int horizontalRadius = (int) Math.sqrt(radiusSquared - dz * dz);
            int x0 = Math.max(0, localX - horizontalRadius);
            int x1 = Math.min(width - 1, localX + horizontalRadius);
            if (x0 <= x1) {
                int row = z * (width + 1);
                coastalIntervals[row + x0]++;
                coastalIntervals[row + x1 + 1]--;
            }
        }
    }
}
