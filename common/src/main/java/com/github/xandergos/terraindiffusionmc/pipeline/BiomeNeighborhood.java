package com.github.xandergos.terraindiffusionmc.pipeline;

import java.util.Map;

/**
 * Pure elevation-neighborhood rules shared by terrain preparation and biome
 * classification.
 *
 * <p>
 * Keeping these constants and geometric predicates in the {@code pipeline}
 * package prevents
 * circular coupling between {@link LocalTerrainProvider} and the biome source
 * while giving
 * coastal, river-enclosure, slope, and macro-ocean isolation checks a single
 * definition.
 */
public final class BiomeNeighborhood {

    public static final int COAST_RADIUS_BLOCKS = 12;
    public static final short COAST_MAX_ELEV_METERS = 32;
    public static final int RIVER_LAND_RADIUS_BLOCKS = 16;
    public static final short RIVER_MAX_DEPTH_METERS = 80;
    public static final int MUSHROOM_MIN_OCEAN_NEIGHBORS = 5;

    /**
     * Padding required around a tile so a coast search
     * ({@value #COAST_RADIUS_BLOCKS} blocks)
     * followed by a land-enclosure search ({@value #RIVER_LAND_RADIUS_BLOCKS}
     * blocks) stays
     * within real terrain samples.
     */
    public static final int BIOME_ELEV_PAD = COAST_RADIUS_BLOCKS + RIVER_LAND_RADIUS_BLOCKS;

    private static final int MACRO_OCEAN_NEIGHBOR_COUNT = 8;
    private static final int[][] LAND_ENCLOSURE_AXES = { { 1, 0 }, { 0, 1 }, { 1, 1 }, { 1, -1 } };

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
     * Looks up coarse elevation (in meters) for coarse cell {@code (ci, cj)}, or
     * returns
     * {@code null} when that coarse sample is unavailable.
     */
    @FunctionalInterface
    public interface CoarseElevationLookup {
        Short elevationAt(int ci, int cj);
    }

    public record NeighborhoodMasks(
            boolean[] nearOcean,
            boolean[] riverEnclosed,
            boolean[] dryBiomeCells) {
    }

    /**
     * Immutable coarse-elevation snapshot captured alongside a terrain tile so
     * mushroom-island
     * isolation remains stable regardless of subsequent coarse-cache eviction.
     */
    public record MacroOceanIsolationSnapshot(Map<Long, Short> elevations, int blocksPerCoarsePixel) {

        /**
         * Evaluates the 8-neighbor coarse-ocean ring around {@code (blockX, blockZ)}.
         * Returns {@code null} if any of the 8 surrounding coarse cells is missing from
         * the snapshot.
         */
        public Boolean evaluate(int blockX, int blockZ) {
            int centerCi = Math.floorDiv(blockZ, blocksPerCoarsePixel);
            int centerCj = Math.floorDiv(blockX, blocksPerCoarsePixel);
            return isMacroOceanIsolated(
                    centerCi, centerCj, (ci, cj) -> elevations.get(coarseCellKey(ci, cj)));
        }
    }

    /**
     * Packs coarse row/column indices {@code (ci, cj)} into a single map key: high
     * 32 bits
     * hold {@code ci} and low 32 bits hold {@code cj}.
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
     * of non-enclosed
     * ocean water (excluding land-flanked inland river channels).
     */
    public static boolean isNearOcean(ElevationGrid grid, short centerElev, int localX, int localZ) {
        return isCoastalElevation(centerElev)
                && hasOceanWithin(grid, localX, localZ, COAST_RADIUS_BLOCKS);
    }

    /**
     * Returns true when a shallow submerged column (no deeper than
     * {@link #RIVER_MAX_DEPTH_METERS})
     * has dry land on opposing sides along at least one axis within
     * {@link #RIVER_LAND_RADIUS_BLOCKS}.
     */
    public static boolean isRiverEnclosed(ElevationGrid grid, short centerElev, int localX, int localZ) {
        return centerElev < 0
                && centerElev >= -RIVER_MAX_DEPTH_METERS
                && isEnclosedByLand(grid, localX, localZ, RIVER_LAND_RADIUS_BLOCKS);
    }

    /**
     * Precomputes coastal and river-enclosure decisions for a whole terrain tile.
     *
     * <p>
     * The coastal halo includes the full coast radius around the tile. Each
     * possible ocean
     * source is evaluated for enclosure once, then its exact circular influence is
     * applied to
     * the tile with horizontal interval differences.
     */
    public static NeighborhoodMasks computeNeighborhoodMasks(
            ElevationGrid grid, int width, int height) {
        boolean[] nearOcean = new boolean[width * height];
        boolean[] riverEnclosed = new boolean[width * height];
        boolean[] dryBiomeCells = new boolean[width * height];

        // Ocean sources may lie outside the requested tile but within the coast radius.
        // The enclosure cache covers this padded halo, not just the visible tile.
        int haloWidth = width + 2 * COAST_RADIUS_BLOCKS;
        int haloHeight = height + 2 * COAST_RADIUS_BLOCKS;
        byte[] enclosureState = new byte[haloWidth * haloHeight];

        // Coastal results only matter for columns in the low, dry elevation band.
        // Detect such a column first so all-land tiles can skip the ocean-source sweep.
        boolean hasCoastalCandidate = false;
        for (int localZ = 0; localZ < height && !hasCoastalCandidate; localZ++) {
            for (int localX = 0; localX < width; localX++) {
                if (isCoastalElevation(grid.elevAtOffset(localX, localZ, 0, 0))) {
                    hasCoastalCandidate = true;
                    break;
                }
            }
        }

        // Compute the tile-local properties that do not depend on ocean reachability.
        // Shallow submerged columns use the shared enclosure cache; deeper water is
        // intentionally excluded from river enclosure.
        for (int localZ = 0; localZ < height; localZ++) {
            for (int localX = 0; localX < width; localX++) {
                short elevation = grid.elevAtOffset(localX, localZ, 0, 0);
                if (elevation < 0 && elevation >= -RIVER_MAX_DEPTH_METERS) {
                    int idx = localZ * width + localX;
                    riverEnclosed[idx] = isCachedEnclosed(
                            grid, localX, localZ, haloWidth, enclosureState);
                }
                // Mushroom-field assignment is zoomed to 4x4 biome cells, so record
                // whether the full cell is dry rather than only the sampled column.
                dryBiomeCells[localZ * width + localX] = isBiomeCellDry(
                        grid, localX, localZ);
            }
        }

        // With no coastal-elevation candidates, river and dryness masks are complete
        // and the coastal mask can remain entirely false.
        if (!hasCoastalCandidate) {
            return new NeighborhoodMasks(nearOcean, riverEnclosed, dryBiomeCells);
        }

        // Build horizontal difference arrays for circular ocean influence. For each
        // qualifying water source, addCoastalSource records +1 at the start and -1
        // after the end of every affected row interval.
        int[] coastalIntervals = new int[height * (width + 1)];
        for (int hz = 0; hz < haloHeight; hz++) {
            int localZ = hz - COAST_RADIUS_BLOCKS;
            for (int hx = 0; hx < haloWidth; hx++) {
                int localX = hx - COAST_RADIUS_BLOCKS;
                short elevation = grid.elevAtOffset(localX, localZ, 0, 0);

                // Dry cells are not ocean sources. Shallow water is also excluded
                // when enclosed by opposing banks, because that represents a river.
                // Deep water cannot be a qualifying river, so it remains an ocean source.
                if (elevation >= 0
                        || (elevation >= -RIVER_MAX_DEPTH_METERS
                                && isCachedEnclosed(grid, localX, localZ, haloWidth, enclosureState))) {
                    continue;
                }
                addCoastalSource(localX, localZ, width, height, coastalIntervals);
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
                int idx = z * width + x;
                nearOcean[idx] = active > 0
                        && isCoastalElevation(grid.elevAtOffset(x, z, 0, 0));
            }
        }
        return new NeighborhoodMasks(nearOcean, riverEnclosed, dryBiomeCells);
    }

    /**
     * Checks the 8 surrounding coarse neighbors of {@code (centerCi, centerCj)} for
     * ocean
     * ({@code elevation < 0}). Returns {@code null} when fewer than all 8 neighbors
     * are available.
     */
    public static Boolean isMacroOceanIsolated(int centerCi, int centerCj, CoarseElevationLookup lookup) {
        int available = 0;
        int ocean = 0;
        for (int dr = -1; dr <= 1; dr++) {
            for (int dc = -1; dc <= 1; dc++) {
                if (dr == 0 && dc == 0) {
                    continue;
                }
                Short elevation = lookup.elevationAt(centerCi + dr, centerCj + dc);
                if (elevation != null) {
                    available++;
                    if (elevation < 0) {
                        ocean++;
                    }
                }
            }
        }
        return available == MACRO_OCEAN_NEIGHBOR_COUNT
                ? ocean >= MUSHROOM_MIN_OCEAN_NEIGHBORS
                : null;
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
                short elevation = grid.elevAtOffset(localX, localZ, dx, dz);
                if (elevation < 0
                        && !isRiverEnclosed(grid, elevation, localX + dx, localZ + dz)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isEnclosedByLand(ElevationGrid grid, int localX, int localZ, int radius) {
        int diagRadius = Math.max(1, (int) Math.round(radius / Math.sqrt(2.0)));
        for (int[] axis : LAND_ENCLOSURE_AXES) {
            int maxStep = axis[0] != 0 && axis[1] != 0 ? diagRadius : radius;
            if (hasLandAlongRay(grid, localX, localZ, axis[0], axis[1], maxStep)
                    && hasLandAlongRay(grid, localX, localZ, -axis[0], -axis[1], maxStep)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasLandAlongRay(
            ElevationGrid grid, int localX, int localZ, int stepX, int stepZ, int maxStep) {
        for (int d = 1; d <= maxStep; d++) {
            if (grid.elevAtOffset(localX, localZ, stepX * d, stepZ * d) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCachedEnclosed(
            ElevationGrid grid, int localX, int localZ, int haloWidth, byte[] enclosureState) {
        int haloX = localX + COAST_RADIUS_BLOCKS;
        int haloZ = localZ + COAST_RADIUS_BLOCKS;
        int idx = haloZ * haloWidth + haloX;
        byte cached = enclosureState[idx];
        if (cached != 0) {
            return cached == 2;
        }
        boolean enclosed = isEnclosedByLand(
                grid, localX, localZ, RIVER_LAND_RADIUS_BLOCKS);
        enclosureState[idx] = (byte) (enclosed ? 2 : 1);
        return enclosed;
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

    private static boolean isBiomeCellDry(ElevationGrid grid, int localX, int localZ) {
        for (int dz = 0; dz < 4; dz++) {
            for (int dx = 0; dx < 4; dx++) {
                if (grid.elevAtOffset(localX, localZ, dx, dz) < 0) {
                    return false;
                }
            }
        }
        return true;
    }
}
