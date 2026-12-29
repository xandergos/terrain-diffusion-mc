package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.CoarseSample;

import java.util.HashSet;
import java.util.Set;

/**
 * Thread-local scope that routes terrain height and biome lookups away from
 * uncached 256x256 diffusion tile inference and onto cached tiles or the cheap
 * coarse pipeline stage, with hard budgets on coarse compute and candidate
 * checks.
 *
 * <p>
 * Used by synchronous server-thread callers such as
 * {@code ChunkGenerator.findNearestMapStructure} (explorer maps, Cartographer
 * trades, Dolphins, Eyes of Ender, {@code /locate structure}) and
 * {@code MapItem.renderBiomePreviewMap} so they never freeze the server thread
 * on uncached full-resolution diffusion inference.
 */
public final class CoarseQueryContext implements AutoCloseable {

    public enum Mode {
        STRUCTURE_LOCATE,
        BIOME_PREVIEW
    }

    public static final int DEFAULT_STRUCTURE_LOCATE_MAX_COARSE_TILES = Integer.getInteger(
            "terraindiffusion.structureLocateMaxCoarseTiles", 9);
    public static final int DEFAULT_STRUCTURE_LOCATE_MAX_CHECKS = Integer.getInteger(
            "terraindiffusion.structureLocateMaxChecks", 1024);
    public static final int DEFAULT_BIOME_PREVIEW_MAX_COARSE_TILES = Integer.getInteger(
            "terraindiffusion.biomePreviewMaxCoarseTiles", 4);

    private static final ThreadLocal<CoarseQueryContext> ACTIVE = new ThreadLocal<>();

    private final Mode mode;
    private final CoarseQueryContext previous;
    private final int maxCoarseTiles;
    private final int maxChecks;
    private final Set<Long> computedCoarseTiles = new HashSet<>();
    private int checksPerformed;
    private boolean coarseBudgetExhausted;
    private boolean closed;

    private CoarseQueryContext(Mode mode, CoarseQueryContext previous, int maxCoarseTiles, int maxChecks) {
        this.mode = mode;
        this.previous = previous;
        this.maxCoarseTiles = Math.max(0, maxCoarseTiles);
        this.maxChecks = Math.max(0, maxChecks);
    }

    /**
     * Enters a bounded coarse-only scope for structure location on the current
     * thread.
     */
    public static CoarseQueryContext enterStructureLocate() {
        return enterStructureLocate(
                DEFAULT_STRUCTURE_LOCATE_MAX_COARSE_TILES,
                DEFAULT_STRUCTURE_LOCATE_MAX_CHECKS);
    }

    /**
     * Enters a structure-location scope with explicit coarse-tile and
     * candidate-check budgets.
     */
    public static CoarseQueryContext enterStructureLocate(int maxCoarseTiles, int maxChecks) {
        CoarseQueryContext prev = ACTIVE.get();
        CoarseQueryContext ctx = new CoarseQueryContext(Mode.STRUCTURE_LOCATE, prev, maxCoarseTiles, maxChecks);
        ACTIVE.set(ctx);
        return ctx;
    }

    /**
     * Enters a bounded coarse-only scope for explorer-map biome preview rendering.
     */
    public static CoarseQueryContext enterBiomePreview() {
        return enterBiomePreview(DEFAULT_BIOME_PREVIEW_MAX_COARSE_TILES);
    }

    /** Enters a biome-preview scope with an explicit coarse-tile budget. */
    public static CoarseQueryContext enterBiomePreview(int maxCoarseTiles) {
        CoarseQueryContext prev = ACTIVE.get();
        CoarseQueryContext ctx = new CoarseQueryContext(Mode.BIOME_PREVIEW, prev, maxCoarseTiles, Integer.MAX_VALUE);
        ACTIVE.set(ctx);
        return ctx;
    }

    /** Returns the active context on the current thread, or {@code null}. */
    public static CoarseQueryContext current() {
        return ACTIVE.get();
    }

    /**
     * Returns true if any coarse-only query scope is active on the current thread.
     */
    public static boolean isActive() {
        return ACTIVE.get() != null;
    }

    /**
     * Returns true if a structure-location scope is active on the current thread.
     */
    public static boolean isStructureLocateActive() {
        CoarseQueryContext ctx = ACTIVE.get();
        return ctx != null && ctx.mode == Mode.STRUCTURE_LOCATE;
    }

    /**
     * Returns true if an active scope exists and has exhausted its budget or been
     * cancelled.
     */
    public static boolean isCurrentExhausted() {
        CoarseQueryContext ctx = ACTIVE.get();
        return ctx != null && ctx.isExhausted();
    }

    public Mode mode() {
        return mode;
    }

    public int checksPerformed() {
        return checksPerformed;
    }

    public int computedCoarseTileCount() {
        return computedCoarseTiles.size();
    }

    public boolean isCoarseBudgetExhausted() {
        return coarseBudgetExhausted;
    }

    /**
     * Returns true if the server is shutting down, the current thread was
     * interrupted, or this scope has exhausted either its candidate-check or
     * coarse-tile compute budget.
     */
    public boolean isExhausted() {
        return LocalTerrainProvider.isShuttingDown()
                || Thread.currentThread().isInterrupted()
                || checksPerformed >= maxChecks
                || coarseBudgetExhausted;
    }

    /**
     * Consumes one structure candidate check slot, returning false if the scope is
     * already exhausted or cancelled.
     */
    public boolean consumeCandidateCheck() {
        if (isExhausted()) {
            return false;
        }
        checksPerformed++;
        return true;
    }

    /**
     * Samples the coarse terrain map at {@code (blockX, blockZ)} within this
     * scope's coarse-tile budget. Cached coarse samples are returned freely;
     * uncached coarse stride tiles count against {@code maxCoarseTiles}.
     */
    public CoarseSample sampleCoarseAtBlock(int blockX, int blockZ) {
        if (LocalTerrainProvider.isShuttingDown() || Thread.currentThread().isInterrupted()) {
            return null;
        }

        CoarseSample cached = LocalTerrainProvider.sampleCoarseAtBlock(blockX, blockZ, false);
        if (cached != null) {
            return cached;
        }

        if (coarseBudgetExhausted) {
            return null;
        }

        int[] coarseCoords = LocalTerrainProvider.blockToCoarseCoords(blockX, blockZ);
        int coarseStride = WorldPipeline.coarseTileStride();

        // coarseTileKey stores a **budgeting key**, in that two coarse pixel requests
        // inside the same coarseStride x coarseStride window will receive the same key
        // and not count as a new request for coarse pixel request accounting purposes
        // (because they were ostensibly generated in the same 64 x 64 initial request).
        long coarseTileKey = BiomeNeighborhood.coarseCellKey(
                Math.floorDiv(coarseCoords[0], coarseStride),
                Math.floorDiv(coarseCoords[1], coarseStride));

        if (!computedCoarseTiles.contains(coarseTileKey)) {
            if (computedCoarseTiles.size() >= maxCoarseTiles) {
                coarseBudgetExhausted = true;
                return null;
            }
            computedCoarseTiles.add(coarseTileKey);
        }

        return LocalTerrainProvider.sampleCoarseAtBlock(blockX, blockZ, true);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (previous == null) {
            ACTIVE.remove();
        } else {
            ACTIVE.set(previous);
        }
    }
}
