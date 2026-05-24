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
 * Removes surface-rule soil that leaks onto cave floors.
 *
 * <p>The Terrain Diffusion noise router must keep preliminary_surface_level wired
 * directly to terrain-diffusion-mc:terrain_diffusion. That preserves the custom
 * heightmap, but Minecraft's stock surface rules can still interpret internal
 * cave floors as ordinary biome surface and place grass/dirt there. This pass is
 * deliberately narrow: it only strips grass/dirt-style surface material when it
 * is well below the pipeline surface for the column.</p>
 */
public final class TerrainDiffusionSurfaceMaterialCleaner {
    private static final int SURFACE_SKIN_DEPTH = 8;

    private TerrainDiffusionSurfaceMaterialCleaner() {
    }

    public static void cleanCaveSurfaceMaterial(ChunkAccess chunk) {
        ChunkPos pos = chunk.getPos();
        int minX = pos.getMinBlockX();
        int minZ = pos.getMinBlockZ();
        int minY = chunk.getMinY();
        int maxY = minY + chunk.getHeight() - 1;

        BlockPos.MutableBlockPos mutable = new BlockPos.MutableBlockPos();
        SurfaceTile tile = new SurfaceTile();

        for (int localZ = 0; localZ < 16; localZ++) {
            int z = minZ + localZ;
            for (int localX = 0; localX < 16; localX++) {
                int x = minX + localX;
                int surfaceY = tile.sampleSurfaceHeight(x, z, maxY);
                int lastProtectedY = surfaceY - SURFACE_SKIN_DEPTH;
                int scanTop = Math.min(maxY, lastProtectedY);
                if (scanTop < minY) {
                    continue;
                }

                for (int y = scanTop; y >= minY; y--) {
                    mutable.set(x, y, z);
                    BlockState state = chunk.getBlockState(mutable);
                    if (!isLeakedSurfaceSoil(state)) {
                        continue;
                    }

                    BlockState replacement = y <= 0
                            ? Blocks.DEEPSLATE.defaultBlockState()
                            : Blocks.STONE.defaultBlockState();
                    chunk.setBlockState(mutable, replacement, 0);
                }
            }
        }
    }

    private static boolean isLeakedSurfaceSoil(BlockState state) {
        return state.is(Blocks.GRASS_BLOCK)
                || state.is(Blocks.DIRT)
                || state.is(Blocks.COARSE_DIRT)
                || state.is(Blocks.ROOTED_DIRT)
                || state.is(Blocks.PODZOL)
                || state.is(Blocks.MYCELIUM);
    }

    private static final class SurfaceTile {
        private int blockStartX = Integer.MIN_VALUE;
        private int blockStartZ = Integer.MIN_VALUE;
        private int blockEndX = Integer.MIN_VALUE;
        private int blockEndZ = Integer.MIN_VALUE;
        private HeightmapData data;

        int sampleSurfaceHeight(int x, int z, int fallback) {
            if (data == null || x < blockStartX || x >= blockEndX || z < blockStartZ || z >= blockEndZ) {
                init(x, z);
            }
            if (data == null || data.heightmap == null || data.width <= 0 || data.height <= 0) {
                return fallback;
            }

            int localX = Math.max(0, Math.min(data.width - 1, x - blockStartX));
            int localZ = Math.max(0, Math.min(data.height - 1, z - blockStartZ));
            return HeightConverter.convertToMinecraftHeight(data.heightmap[localZ][localX]);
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
