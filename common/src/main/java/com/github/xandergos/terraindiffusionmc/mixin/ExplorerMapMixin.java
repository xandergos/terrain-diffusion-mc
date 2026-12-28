package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Bound the synchronous search done when a cartographer offers an explorer map. */
@Mixin(ServerLevel.class)
public abstract class ExplorerMapMixin {
    @ModifyVariable(method = "findNearestMapStructure", at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private int terrainDiffusionMc$limitMapRadius(int value, TagKey<Structure> tag, BlockPos origin,
                                                  int radius, boolean skipKnown) {
        if (!skipKnown || !tag.location().getPath().endsWith("_maps")) return value;
        ServerLevel level = (ServerLevel) (Object) this;
        if (!(level.getChunkSource().getGenerator().getBiomeSource() instanceof TerrainDiffusionBiomeSource)) {
            return value;
        }
        int limit = TerrainDiffusionConfig.mapSearchRadius();
        return limit < 0 ? value : Math.min(value, limit);
    }
}
