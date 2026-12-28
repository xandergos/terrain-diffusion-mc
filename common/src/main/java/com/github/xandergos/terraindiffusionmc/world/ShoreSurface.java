package com.github.xandergos.terraindiffusionmc.world;

import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;

/** Surface rules use the global sea level and quart biomes. Correct only the
 * actual floor of an inland water column and the skin of a sandy beach. */
public final class ShoreSurface {
    private ShoreSurface() {}

    public static void apply(ChunkAccess chunk,LocalTerrainProvider provider) {
        int left=chunk.getPos().getMinBlockX(),top=chunk.getPos().getMinBlockZ();
        for (int z=top;z<top+16;z++) for (int x=left;x<left+16;x++) {
            boolean submerged=provider.waterAt(x,z)>0;
            short biome=provider.biomeAt(x,z);
            boolean beach=biome==38 || biome==39;
            if (!submerged && !beach) continue;
            int y=provider.bedAt(x,z)-1;
            for (int layer=0;layer<(submerged?1:3);layer++,y--) {
                int index=chunk.getSectionIndex(y);
                if (index<0 || index>=chunk.getSections().length) break;
                var section=chunk.getSection(index);
                var state=section.getBlockState(x&15,y&15,z&15);
                BlockState replacement=material(state,submerged,beach);
                if (replacement!=state) section.setBlockState(x&15,y&15,z&15,replacement);
                else if (!state.is(Blocks.SAND)) break;
            }
        }
    }

    public static BlockState material(BlockState state,boolean submerged,boolean beach) {
        boolean turf=state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.MYCELIUM) || state.is(Blocks.PODZOL);
        if (submerged) return turf ? Blocks.DIRT.defaultBlockState() : state;
        if (beach && (turf || state.is(Blocks.DIRT) || state.is(Blocks.COARSE_DIRT)
                || state.is(Blocks.STONE) || state.is(Blocks.GRAVEL))) return Blocks.SAND.defaultBlockState();
        return state;
    }
}
