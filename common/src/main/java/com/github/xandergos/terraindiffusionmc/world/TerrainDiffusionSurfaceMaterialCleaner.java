package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;

/**
 * Removes surface-rule soil and snow that leak onto cave floors.
 *
 * <p>The Terrain Diffusion noise router must keep preliminary_surface_level wired
 * directly to terrain-diffusion-mc:terrain_diffusion. That preserves the custom
 * heightmap, but Minecraft's stock surface rules can still interpret internal
 * cave floors as ordinary biome surface and place grass/dirt/snow there. This pass is
 * deliberately narrow: it only strips grass/dirt-style surface material when it
 * is well below the pipeline surface for the column.</p>
 */
public final class TerrainDiffusionSurfaceMaterialCleaner {
    private static final int SURFACE_SKIN_DEPTH = 8;
    private static final int SOLID_BEDROCK_FLOOR_DEPTH = 5;
    private static final int AZALEA_CELL_SIZE = 24;
    private static final int AZALEA_EDGE_MARGIN = 3;

    private TerrainDiffusionSurfaceMaterialCleaner() {
    }

    public static void cleanCaveSurfaceMaterial(ChunkAccess chunk) {
        ChunkPos pos = chunk.getPos();
        int minX = pos.getMinBlockX();
        int minZ = pos.getMinBlockZ();
        int minY = chunk.getMinY();
        int maxY = minY + chunk.getHeight() - 1;

        BlockPos.MutableBlockPos mutable = new BlockPos.MutableBlockPos();
        fillSolidBedrockFloor(chunk, mutable, minX, minZ, minY, maxY);

        SurfaceTile tile = new SurfaceTile();

        for (int localZ = 0; localZ < 16; localZ++) {
            int z = minZ + localZ;
            for (int localX = 0; localX < 16; localX++) {
                int x = minX + localX;
                SurfaceSample surface = tile.sample(x, z, maxY);
                int surfaceY = surface.height();
                int lastProtectedY = surfaceY - SURFACE_SKIN_DEPTH;
                int scanTop = Math.min(maxY, lastProtectedY);
                if (scanTop >= minY) {
                    for (int y = scanTop; y >= minY; y--) {
                        mutable.set(x, y, z);
                        BlockState state = chunk.getBlockState(mutable);
                        if (isLeakedSurfaceOverlay(state)) {
                            chunk.setBlockState(mutable, Blocks.AIR.defaultBlockState(), 0);
                            continue;
                        }
                        if (!isLeakedSurfaceSoil(state)) {
                            continue;
                        }

                        BlockState replacement = y <= 0
                                ? Blocks.DEEPSLATE.defaultBlockState()
                                : Blocks.STONE.defaultBlockState();
                        chunk.setBlockState(mutable, replacement, 0);
                    }
                }

                maybePlaceSurfaceAzalea(chunk, mutable, surface, localX, localZ, x, z, minY, maxY);
            }
        }
    }

    private static void fillSolidBedrockFloor(ChunkAccess chunk,
                                              BlockPos.MutableBlockPos mutable,
                                              int minX,
                                              int minZ,
                                              int minY,
                                              int maxY) {
        int topY = Math.min(maxY, minY + SOLID_BEDROCK_FLOOR_DEPTH - 1);
        for (int localZ = 0; localZ < 16; localZ++) {
            int z = minZ + localZ;
            for (int localX = 0; localX < 16; localX++) {
                int x = minX + localX;
                for (int y = minY; y <= topY; y++) {
                    mutable.set(x, y, z);
                    if (!chunk.getBlockState(mutable).is(Blocks.BEDROCK)) {
                        chunk.setBlockState(mutable, Blocks.BEDROCK.defaultBlockState(), 0);
                    }
                }
            }
        }
    }

    private static void maybePlaceSurfaceAzalea(ChunkAccess chunk,
                                                BlockPos.MutableBlockPos mutable,
                                                SurfaceSample surface,
                                                int localX,
                                                int localZ,
                                                int x,
                                                int z,
                                                int minY,
                                                int maxY) {
        if (!surface.hasBiome()) {
            return;
        }
        if (localX < AZALEA_EDGE_MARGIN || localX > 15 - AZALEA_EDGE_MARGIN
                || localZ < AZALEA_EDGE_MARGIN || localZ > 15 - AZALEA_EDGE_MARGIN) {
            return;
        }
        if (!isAzaleaCandidateColumn(x, z)) {
            return;
        }
        if (!TerrainDiffusionCaveRules.hasLushCaveBelow(surface.biomeId(), x, z, surface.height())) {
            return;
        }

        int groundY = findSurfaceGroundY(chunk, mutable, x, z, surface.height(), minY, maxY);
        if (groundY == Integer.MIN_VALUE || groundY + 7 > maxY) {
            return;
        }

        mutable.set(x, groundY, z);
        if (!isAzaleaGround(chunk.getBlockState(mutable))) {
            return;
        }
        mutable.set(x, groundY + 1, z);
        if (!canReplaceForAzalea(chunk.getBlockState(mutable))) {
            return;
        }

        placeAzaleaTree(chunk, mutable, x, groundY, z);
    }

    private static int findSurfaceGroundY(ChunkAccess chunk,
                                          BlockPos.MutableBlockPos mutable,
                                          int x,
                                          int z,
                                          int surfaceY,
                                          int minY,
                                          int maxY) {
        int startY = Math.min(maxY - 1, surfaceY + 3);
        int endY = Math.max(minY, surfaceY - SURFACE_SKIN_DEPTH - 1);
        for (int y = startY; y >= endY; y--) {
            mutable.set(x, y, z);
            BlockState ground = chunk.getBlockState(mutable);
            mutable.set(x, y + 1, z);
            BlockState above = chunk.getBlockState(mutable);
            if (isAzaleaGround(ground) && canReplaceForAzalea(above)) {
                return y;
            }
        }
        return Integer.MIN_VALUE;
    }

    private static void placeAzaleaTree(ChunkAccess chunk,
                                        BlockPos.MutableBlockPos mutable,
                                        int x,
                                        int groundY,
                                        int z) {
        mutable.set(x, groundY, z);
        chunk.setBlockState(mutable, Blocks.ROOTED_DIRT.defaultBlockState(), 0);

        int trunkHeight = 4 + deterministicInt(x, z, 0xA2A1_EA7A, 2);
        BlockState log = Blocks.OAK_LOG.defaultBlockState();
        for (int dy = 1; dy <= trunkHeight; dy++) {
            mutable.set(x, groundY + dy, z);
            if (canReplaceForAzalea(chunk.getBlockState(mutable))) {
                chunk.setBlockState(mutable, log, 0);
            }
        }

        int canopyBase = groundY + trunkHeight - 1;
        placeLeafLayer(chunk, mutable, x, z, canopyBase, 2, false);
        placeLeafLayer(chunk, mutable, x, z, canopyBase + 1, 2, true);
        placeLeafLayer(chunk, mutable, x, z, canopyBase + 2, 1, true);

        mutable.set(x, canopyBase + 2, z);
        if (canReplaceForAzalea(chunk.getBlockState(mutable))) {
            chunk.setBlockState(mutable, floweringLeavesFor(x, z, canopyBase + 2), 0);
        }
    }

    private static void placeLeafLayer(ChunkAccess chunk,
                                       BlockPos.MutableBlockPos mutable,
                                       int centerX,
                                       int centerZ,
                                       int y,
                                       int radius,
                                       boolean rounded) {
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                int distance = Math.abs(dx) + Math.abs(dz);
                if (rounded && distance > radius + 1) {
                    continue;
                }
                if (!rounded && Math.abs(dx) == radius && Math.abs(dz) == radius
                        && deterministicDouble(centerX + dx, centerZ + dz, 0xF10F_A7EA) < 0.55) {
                    continue;
                }
                mutable.set(centerX + dx, y, centerZ + dz);
                if (canReplaceForAzalea(chunk.getBlockState(mutable))) {
                    chunk.setBlockState(mutable, floweringLeavesFor(centerX + dx, centerZ + dz, y), 0);
                }
            }
        }
    }

    private static BlockState floweringLeavesFor(int x, int z, int y) {
        double flower = deterministicDouble(x, z + y * 31, 0xF10A_EAED);
        return flower > 0.72
                ? Blocks.FLOWERING_AZALEA_LEAVES.defaultBlockState()
                : Blocks.AZALEA_LEAVES.defaultBlockState();
    }

    private static boolean isAzaleaCandidateColumn(int x, int z) {
        int cellX = Math.floorDiv(x, AZALEA_CELL_SIZE);
        int cellZ = Math.floorDiv(z, AZALEA_CELL_SIZE);
        int originX = cellX * AZALEA_CELL_SIZE;
        int originZ = cellZ * AZALEA_CELL_SIZE;
        int candidateX = originX + deterministicInt(cellX, cellZ, 0xA7A1_EA01, AZALEA_CELL_SIZE);
        int candidateZ = originZ + deterministicInt(cellX, cellZ, 0xA7A1_EA02, AZALEA_CELL_SIZE);
        if (candidateX != x || candidateZ != z) {
            return false;
        }
        // Not every lush patch gets a visible tree. The tree should be a signal, not a carpet.
        return deterministicDouble(cellX, cellZ, 0xA7A1_EA03) > 0.38;
    }

    private static boolean isAzaleaGround(BlockState state) {
        return state.is(Blocks.GRASS_BLOCK)
                || state.is(Blocks.DIRT)
                || state.is(Blocks.COARSE_DIRT)
                || state.is(Blocks.ROOTED_DIRT)
                || state.is(Blocks.PODZOL)
                || state.is(Blocks.MOSS_BLOCK)
                || state.is(Blocks.MUD);
    }

    private static boolean canReplaceForAzalea(BlockState state) {
        return state.isAir()
                || state.is(Blocks.SNOW)
                || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.SHORT_GRASS)
                || state.is(Blocks.FERN)
                || state.is(Blocks.LARGE_FERN)
                || state.is(Blocks.AZALEA)
                || state.is(Blocks.FLOWERING_AZALEA);
    }

    private static boolean isLeakedSurfaceSoil(BlockState state) {
        return state.is(Blocks.GRASS_BLOCK)
                || state.is(Blocks.DIRT)
                || state.is(Blocks.COARSE_DIRT)
                || state.is(Blocks.ROOTED_DIRT)
                || state.is(Blocks.PODZOL)
                || state.is(Blocks.MYCELIUM)
                || state.is(Blocks.SNOW_BLOCK)
                || state.is(Blocks.POWDER_SNOW);
    }

    private static boolean isLeakedSurfaceOverlay(BlockState state) {
        return state.is(Blocks.SNOW);
    }

    private static int deterministicInt(int x, int z, int salt, int bound) {
        if (bound <= 1) {
            return 0;
        }
        return (int) Math.floor(deterministicDouble(x, z, salt) * bound) % bound;
    }

    private static double deterministicDouble(int x, int z, int salt) {
        long h = salt & 0xFFFFFFFFL;
        h ^= (long) x * 0x9E3779B185EBCA87L;
        h = Long.rotateLeft(h, 17);
        h ^= (long) z * 0xC2B2AE3D27D4EB4FL;
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        h ^= h >>> 33;
        return ((h >>> 40) & 0xFFFFFFL) / (double) 0x1000000L;
    }

    private record SurfaceSample(int height, short biomeId, boolean hasBiome) {}

    private static final class SurfaceTile {
        private int blockStartX = Integer.MIN_VALUE;
        private int blockStartZ = Integer.MIN_VALUE;
        private int blockEndX = Integer.MIN_VALUE;
        private int blockEndZ = Integer.MIN_VALUE;
        private HeightmapData data;

        SurfaceSample sample(int x, int z, int fallback) {
            if (data == null || x < blockStartX || x >= blockEndX || z < blockStartZ || z >= blockEndZ) {
                init(x, z);
            }
            if (data == null || data.heightmap == null || data.width <= 0 || data.height <= 0) {
                return new SurfaceSample(fallback, (short) 0, false);
            }

            int localX = Math.max(0, Math.min(data.width - 1, x - blockStartX));
            int localZ = Math.max(0, Math.min(data.height - 1, z - blockStartZ));
            int height = HeightConverter.convertToMinecraftHeight(data.heightmap[localZ][localX]);
            if (data.biomeIds == null || localZ >= data.biomeIds.length || localX >= data.biomeIds[localZ].length) {
                return new SurfaceSample(height, (short) 0, false);
            }
            return new SurfaceSample(height, data.biomeIds[localZ][localX], true);
        }

        private void init(int x, int z) {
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
}
