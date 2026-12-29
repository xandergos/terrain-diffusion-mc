package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.pipeline.CoarseQueryContext;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.mojang.datafixers.util.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

/**
 * Prevents {@link ChunkGenerator#findNearestMapStructure} (triggered by explorer
 * map chests, Cartographer trades, Dolphins, Eyes of Ender, and
 * {@code /locate structure}) from blocking the server thread on uncached
 * 256x256 diffusion tile inference.
 *
 * <p>
 * When the active generator uses {@link TerrainDiffusionBiomeSource}, structure
 * location runs inside a bounded {@link CoarseQueryContext}: already-loaded or
 * cached-tile chunks are verified normally, while uncached distant candidates
 * are evaluated against the coarse pipeline stage without triggering
 * synchronous {@code STRUCTURE_STARTS} chunk generation.
 */
@Mixin(ChunkGenerator.class)
public abstract class ChunkGeneratorMixin {

    @Unique
    private static final int STRUCTURE_TILE_CACHE_MARGIN = 32;

    @Shadow
    public abstract BiomeSource getBiomeSource();

    @Inject(method = "findNearestMapStructure", at = @At("HEAD"), cancellable = true)
    private void wrapTerrainDiffusionStructureLocate(
            ServerLevel level,
            HolderSet<Structure> structure,
            BlockPos pos,
            int searchRadius,
            boolean skipKnownStructures,
            CallbackInfoReturnable<Pair<BlockPos, Holder<Structure>>> cir) {
        if (CoarseQueryContext.isStructureLocateActive()) {
            return;
        }
        if (!(this.getBiomeSource() instanceof TerrainDiffusionBiomeSource)) {
            return;
        }
        try (CoarseQueryContext ignored = CoarseQueryContext.enterStructureLocate()) {
            cir.setReturnValue(((ChunkGenerator) (Object) this).findNearestMapStructure(
                    level, structure, pos, searchRadius, skipKnownStructures));
        }
    }

    @Inject(
            method = "getNearestGeneratedStructure(Ljava/util/Set;Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/world/level/StructureManager;IIIZJLnet/minecraft/world/level/levelgen/structure/placement/RandomSpreadStructurePlacement;)Lcom/mojang/datafixers/util/Pair;",
            at = @At("HEAD"),
            cancellable = true)
    private static void shortCircuitExhaustedRandomSpreadRing(
            Set<Holder<Structure>> structureHoldersSet,
            LevelReader level,
            StructureManager structureManager,
            int x,
            int y,
            int z,
            boolean skipKnownStructures,
            long seed,
            RandomSpreadStructurePlacement spreadPlacement,
            CallbackInfoReturnable<Pair<BlockPos, Holder<Structure>>> cir) {
        if (CoarseQueryContext.isCurrentExhausted()) {
            cir.setReturnValue(null);
        }
    }

    @Inject(method = "getStructureGeneratingAt", at = @At("HEAD"), cancellable = true)
    private static void evaluateStructureCandidateWithoutBlockingDiffusion(
            Set<Holder<Structure>> structureHoldersSet,
            LevelReader level,
            StructureManager structureManager,
            boolean skipKnownStructures,
            StructurePlacement placement,
            ChunkPos chunkPos,
            CallbackInfoReturnable<Pair<BlockPos, Holder<Structure>>> cir) {
        if (!CoarseQueryContext.isStructureLocateActive()) {
            return;
        }

        CoarseQueryContext ctx = CoarseQueryContext.current();
        if (ctx == null || !ctx.consumeCandidateCheck()) {
            cir.setReturnValue(null);
            return;
        }

        for (Holder<Structure> holder : structureHoldersSet) {
            if (LocalTerrainProvider.isShuttingDown()
                    || Thread.currentThread().isInterrupted()
                    || ctx.isCoarseBudgetExhausted()) {
                cir.setReturnValue(null);
                return;
            }
            StructureCheckResult result = structureManager.checkStructurePresence(
                    chunkPos, holder.value(), placement, skipKnownStructures);
            if (result == StructureCheckResult.START_NOT_PRESENT) {
                continue;
            }
            if (!skipKnownStructures && result == StructureCheckResult.START_PRESENT) {
                cir.setReturnValue(Pair.of(placement.getLocatePos(chunkPos), holder));
                return;
            }

            ChunkAccess loadedChunk = level.getChunk(chunkPos.x, chunkPos.z, ChunkStatus.STRUCTURE_STARTS, false);
            boolean areaCached = LocalTerrainProvider.isChunkAreaTileCached(
                    chunkPos.getMinBlockX() - STRUCTURE_TILE_CACHE_MARGIN,
                    chunkPos.getMinBlockZ() - STRUCTURE_TILE_CACHE_MARGIN,
                    chunkPos.getMaxBlockX() + STRUCTURE_TILE_CACHE_MARGIN,
                    chunkPos.getMaxBlockZ() + STRUCTURE_TILE_CACHE_MARGIN);

            if (result == StructureCheckResult.START_PRESENT || loadedChunk != null || areaCached) {
                ChunkAccess chunkAccess = loadedChunk != null
                        ? loadedChunk
                        : level.getChunk(chunkPos.x, chunkPos.z, ChunkStatus.STRUCTURE_STARTS);
                StructureStart start = structureManager.getStartForStructure(
                        SectionPos.bottomOf(chunkAccess), holder.value(), chunkAccess);
                if (start != null && start.isValid()
                        && (!skipKnownStructures || tryAddStructureReference(structureManager, start))) {
                    cir.setReturnValue(Pair.of(placement.getLocatePos(start.getChunkPos()), holder));
                    return;
                }
                continue;
            }

            if (result == StructureCheckResult.CHUNK_LOAD_NEEDED) {
                // Coarse evaluation accepted this ungenerated candidate; return the
                // locate position directly rather than forcing synchronous chunk
                // generation (and 256x256 diffusion inference) on the server thread.
                cir.setReturnValue(Pair.of(placement.getLocatePos(chunkPos), holder));
                return;
            }
        }

        cir.setReturnValue(null);
    }

    @Unique
    private static boolean tryAddStructureReference(StructureManager structureManager, StructureStart start) {
        if (start.canBeReferenced()) {
            structureManager.addReference(start);
            return true;
        }
        return false;
    }
}
