package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import com.github.xandergos.terraindiffusionmc.pipeline.BiomeNeighborhood.MacroOceanIsolationSnapshot;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manages the local {@link WorldPipeline} lifecycle, single-threaded inference
 * executor,
 * tile/coarse caches, and test supplier hooks.
 *
 * <p>
 * When {@code scale == 1} the pipeline is sampled at native model resolution
 * directly.
 * When {@code scale > 1} the pipeline is sampled at native resolution and
 * bilinearly upsampled
 * (delegated to {@link TerrainTilePreparer}), giving 1 block =
 * {@code nativeResolution / scale}.
 */
public final class LocalTerrainProvider {
    private static final Logger LOG = LoggerFactory.getLogger(LocalTerrainProvider.class);

    // =========================================================================
    // Constants
    // =========================================================================

    private static final int COARSE_TO_NATIVE = 32 * WorldPipelineModelConfig.latentCompression();

    /**
     * Padding around a tile covering the combined coastal and river-enclosure
     * search radii.
     */
    public static final int BIOME_ELEV_PAD = BiomeNeighborhood.BIOME_ELEV_PAD;

    private static final int MAX_CACHE_SIZE = 64;
    private static final int MAX_CACHE_SIZE_HEADROOM = 8;
    private static final int MAX_COARSE_CACHE_SIZE = 16384;

    // Default spawn/explorer coarse range pre-warmed once already resident in
    // MemoryTileStore.
    private static final int INTERIOR_COARSE_WARM_MIN = -32;
    private static final int INTERIOR_COARSE_WARM_MAX = 48;

    private static final int COARSE_CHANNEL_COUNT = 7;
    private static final int COARSE_CHANNEL_ELEV = 0;
    private static final int COARSE_CHANNEL_TEMP = 2;
    private static final int COARSE_CHANNEL_PRECIP = 4;
    private static final int COARSE_CHANNEL_WEIGHT = 6;
    private static final float MIN_COARSE_WEIGHT = 1e-6f;

    // =========================================================================
    // Public data types & test hooks
    // =========================================================================

    /**
     * Tile heightmap and biome data produced for worldgen or synthetic test
     * suppliers.
     *
     * <p>
     * The {@code nearOcean} and {@code riverEnclosed} arrays are precomputed
     * once when the tile is prepared and then reused across vertical biome queries.
     */
    public static final class HeightmapData implements BiomeNeighborhood.ElevationGrid {
        // The core object of this class. Stores a 2D grid of elevation values in
        // signed-sqrt form. Consumed mainly by Minecraft-facing and visualization code.
        public final short[][] heightmap;
        public final short[][] biomeIds;
        // The width and height of `heightmap`.
        public final int width;
        public final int height;
        public final float[] climate;
        // The same data as in `heightmap`, but extended on each side with the
        // elevations of neighbouring (i.e. outside the bounds of `height` x `width`)
        // pixels. `elevPad` is the width of the padding on a single side.
        // Stored as a row-major 1D array, the format both
        // produced by the Model (in fact, `heightmap` itself is a cropping and
        // reshaping of `elevPadded`) and consumed by most terrain processing code.
        public final short[] elevPadded;
        public final int elevPad;
        // Cache arrays for expensive calculations involving point-radius regions.
        // All use the same 1D format as `elevPadded`.
        public final boolean[] macroOceanIsolated;
        private final boolean[] nearOcean;
        private final boolean[] riverEnclosed;
        private final boolean[] dryBiomeCells;

        public HeightmapData(short[][] heightmap, short[][] biomeIds, int width, int height) {
            this(heightmap, biomeIds, width, height, null, null, 0, null);
        }

        public HeightmapData(short[][] heightmap, short[][] biomeIds, int width, int height, float[] climate) {
            this(heightmap, biomeIds, width, height, climate, null, 0, null);
        }

        public HeightmapData(short[][] heightmap, short[][] biomeIds, int width, int height,
                float[] climate, short[] elevPadded, int elevPad) {
            this(heightmap, biomeIds, width, height, climate, elevPadded, elevPad, null);
        }

        public HeightmapData(short[][] heightmap, short[][] biomeIds, int width, int height,
                float[] climate, short[] elevPadded, int elevPad, boolean[] macroOceanIsolated) {
            this.heightmap = heightmap;
            this.biomeIds = biomeIds;
            this.width = width;
            this.height = height;
            this.climate = climate;
            this.elevPadded = elevPadded;
            this.elevPad = elevPad;
            this.macroOceanIsolated = macroOceanIsolated;
            BiomeNeighborhood.NeighborhoodMasks masks = BiomeNeighborhood.computeNeighborhoodMasks(this, width, height);
            this.nearOcean = masks.nearOcean();
            this.riverEnclosed = masks.riverEnclosed();
            this.dryBiomeCells = masks.dryBiomeCells();
        }

        /**
         * Reads floored elevation (in meters) at {@code (localX + dx, localZ + dz)},
         * using the padded elevation border when available and clamping cleanly
         * otherwise.
         */
        @Override
        public short elevAtOffset(int localX, int localZ, int dx, int dz) {
            int x = localX + dx;
            int z = localZ + dz;
            if (elevPadded != null && elevPad > 0) {
                int pW = width + 2 * elevPad;
                int pH = height + 2 * elevPad;
                int px = TerrainTilePreparer.clamp(x + elevPad, 0, pW - 1);
                int pz = TerrainTilePreparer.clamp(z + elevPad, 0, pH - 1);
                return elevPadded[pz * pW + px];
            }
            int cx = TerrainTilePreparer.clamp(x, 0, width - 1);
            int cz = TerrainTilePreparer.clamp(z, 0, height - 1);
            return heightmap[cz][cx];
        }

        /**
         * Returns the captured macro-ocean isolation flag, defaulting to {@code true}
         * when absent.
         */
        public boolean isMacroOceanIsolated(int localX, int localZ) {
            if (macroOceanIsolated == null) {
                return true;
            }
            int x = TerrainTilePreparer.clamp(localX, 0, width - 1);
            int z = TerrainTilePreparer.clamp(localZ, 0, height - 1);
            return macroOceanIsolated[z * width + x];
        }

        /**
         * Returns whether {@code (localX, localZ)} lies in a low coastal zone near
         * non-enclosed ocean.
         */
        public boolean isNearOcean(int localX, int localZ) {
            int x = TerrainTilePreparer.clamp(localX, 0, width - 1);
            int z = TerrainTilePreparer.clamp(localZ, 0, height - 1);
            return nearOcean[z * width + x];
        }

        /**
         * Returns whether {@code (localX, localZ)} is a shallow submerged column
         * enclosed by opposing land banks.
         */
        public boolean isRiverEnclosed(int localX, int localZ) {
            int x = TerrainTilePreparer.clamp(localX, 0, width - 1);
            int z = TerrainTilePreparer.clamp(localZ, 0, height - 1);
            return riverEnclosed[z * width + x];
        }

        /**
         * Returns whether the 4x4 block biome cell starting at this column is fully
         * dry.
         */
        public boolean isBiomeCellDry(int localX, int localZ) {
            int x = TerrainTilePreparer.clamp(localX, 0, width - 1);
            int z = TerrainTilePreparer.clamp(localZ, 0, height - 1);
            return dryBiomeCells[z * width + x];
        }
    }

    public record CoarseSample(short elevMeters, float tempC, float precip) {
    }

    /**
     * Combined raw native model output (for TD explorer layers) alongside the exact
     * worldgen-prepared block-space inputs sampled at
     * {@code ((nativeI0+r)*scale, (nativeJ0+c)*scale)}
     * (for Minecraft climate and biome explorer layers).
     */
    public static final class PreparedDetailData {
        public final float[] rawElev;
        public final float[] rawClimate; // 5 * H * W or null
        public final boolean hasMcInputs;
        public final short[] mcElevMeters;
        public final short[] mcBaseBiomeIds;
        public final float[] mcSlope;
        public final float[] mcTempC;
        public final float[] mcPrecip;
        public final boolean[] mcNearOcean;
        public final boolean[] mcRiverEnclosed;
        public final boolean[] mcMacroOceanIsolated;

        public PreparedDetailData(float[] rawElev, float[] rawClimate, boolean hasMcInputs,
                short[] mcElevMeters, short[] mcBaseBiomeIds, float[] mcSlope,
                float[] mcTempC, float[] mcPrecip) {
            this(rawElev, rawClimate, hasMcInputs, mcElevMeters, mcBaseBiomeIds, mcSlope, mcTempC, mcPrecip,
                    null, null, null);
        }

        public PreparedDetailData(float[] rawElev, float[] rawClimate, boolean hasMcInputs,
                short[] mcElevMeters, short[] mcBaseBiomeIds, float[] mcSlope,
                float[] mcTempC, float[] mcPrecip,
                boolean[] mcNearOcean, boolean[] mcRiverEnclosed,
                boolean[] mcMacroOceanIsolated) {
            this.rawElev = rawElev;
            this.rawClimate = rawClimate;
            this.hasMcInputs = hasMcInputs;
            this.mcElevMeters = mcElevMeters;
            this.mcBaseBiomeIds = mcBaseBiomeIds;
            this.mcSlope = mcSlope;
            this.mcTempC = mcTempC;
            this.mcPrecip = mcPrecip;
            this.mcNearOcean = mcNearOcean;
            this.mcRiverEnclosed = mcRiverEnclosed;
            this.mcMacroOceanIsolated = mcMacroOceanIsolated;
        }
    }

    public interface TestHeightmapSupplier {
        HeightmapData fetchHeightmap(int i1, int j1, int i2, int j2);
    }

    public interface TestCoarseSupplier {
        CoarseSample sampleCoarse(int ci, int cj, boolean allowCompute);
    }

    // =========================================================================
    // Singleton state, caches & executor
    // =========================================================================

    private record CacheKey(int i1, int j1, int i2, int j2) {
    }

    private record CacheEntry(HeightmapData data, AtomicLong lastAccessed) {
    }

    private static final Map<CacheKey, CacheEntry> CACHE = new ConcurrentHashMap<>();
    private static final AtomicLong CACHE_CLOCK = new AtomicLong();
    private static final Map<CacheKey, Future<HeightmapData>> PENDING = new ConcurrentHashMap<>();
    private static final Map<Long, CoarseSample> COARSE_CACHE = new ConcurrentHashMap<>();

    /**
     * Single thread for {@code pipeline.get()} so {@code MemoryTileStore} is not
     * accessed concurrently.
     */
    private static final ExecutorService INFERENCE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "terrain-diffusion-inference");
        t.setDaemon(true);
        return t;
    });

    private static final Object INIT_LOCK = new Object();

    private static volatile TestHeightmapSupplier TEST_HEIGHTMAP_SUPPLIER;
    private static volatile TestCoarseSupplier TEST_COARSE_SUPPLIER;
    private static volatile LocalTerrainProvider INSTANCE;

    private final WorldPipeline pipeline;

    private LocalTerrainProvider(long seed, PipelineModels models) {
        this.pipeline = models != null ? new WorldPipeline(seed, models) : null;
    }

    private LocalTerrainProvider(WorldPipeline pipeline) {
        this.pipeline = pipeline;
    }

    // =========================================================================
    // Lifecycle & test hooks
    // =========================================================================

    public static void setTestHeightmapSupplier(TestHeightmapSupplier supplier) {
        TEST_HEIGHTMAP_SUPPLIER = supplier;
        clearCache();
    }

    public static void clearTestHeightmapSupplier() {
        TEST_HEIGHTMAP_SUPPLIER = null;
        synchronized (INIT_LOCK) {
            if (INSTANCE != null && INSTANCE.pipeline == null) {
                INSTANCE = null;
            }
        }
        clearCache();
    }

    public static void setTestCoarseSupplier(TestCoarseSupplier supplier) {
        TEST_COARSE_SUPPLIER = supplier;
        COARSE_CACHE.clear();
    }

    public static void clearTestCoarseSupplier() {
        TEST_COARSE_SUPPLIER = null;
        COARSE_CACHE.clear();
    }

    public static boolean hasTestSupplier() {
        return TEST_HEIGHTMAP_SUPPLIER != null;
    }

    public static boolean hasTestCoarseSupplier() {
        return TEST_COARSE_SUPPLIER != null;
    }

    /**
     * Initializes the provider with the given 64-bit world seed. Creates the
     * pipeline once;
     * subsequent worlds only update the seed and clear caches.
     */
    public static synchronized void init(long seed) {
        if (TEST_HEIGHTMAP_SUPPLIER != null) {
            clearCache();
            return;
        }
        PipelineModels models = requireLoadedModels();
        if (INSTANCE == null) {
            INSTANCE = new LocalTerrainProvider(seed, models);
        } else {
            updateSeedIfChanged(INSTANCE, seed);
        }
    }

    /**
     * Initializes a coarse-only pipeline (loads only {@code coarse_model.onnx}) for
     * standalone
     * visualization and elevation histogram tools.
     */
    public static synchronized void initCoarseOnly(long seed) {
        ModelAssetManager.ensureCoarseAssetsReady();
        if (INSTANCE != null && INSTANCE.pipeline != null) {
            if (!INSTANCE.pipeline.isCoarseOnly()) {
                throw new IllegalStateException("LocalTerrainProvider is already initialized with the full pipeline");
            }
            updateSeedIfChanged(INSTANCE, seed);
            return;
        }
        OnnxModel coarseModel = new OnnxModel(ModelAssetManager.resolveAssetPath("coarse_model.onnx"), "coarse");
        WorldPipeline coarsePipeline = WorldPipeline.coarseOnly(seed, coarseModel, true);
        INSTANCE = new LocalTerrainProvider(coarsePipeline);
    }

    public static LocalTerrainProvider getInstance() {
        if (TEST_HEIGHTMAP_SUPPLIER != null) {
            if (INSTANCE == null) {
                synchronized (INIT_LOCK) {
                    if (INSTANCE == null) {
                        INSTANCE = new LocalTerrainProvider(0L, (PipelineModels) null);
                    }
                }
            }
            return INSTANCE;
        }
        if (INSTANCE != null) {
            return INSTANCE;
        }
        synchronized (INIT_LOCK) {
            if (INSTANCE != null) {
                return INSTANCE;
            }
            INSTANCE = new LocalTerrainProvider(0L, requireLoadedModels());
        }
        return INSTANCE;
    }

    /** Returns true if the active pipeline only has the coarse stage loaded. */
    public static boolean isCoarseOnly() {
        LocalTerrainProvider provider = INSTANCE;
        return provider != null && provider.pipeline != null && provider.pipeline.isCoarseOnly();
    }

    /**
     * Closes any owned pipeline models and resets the provider (used by standalone
     * CLIs on shutdown).
     */
    public static synchronized void shutdown() {
        clearCache();

        if (INSTANCE != null && INSTANCE.pipeline != null) {
            INSTANCE.pipeline.close();
        }

        INSTANCE = null;
    }

    /** Returns the current world seed used by the pipeline. */
    public static long getSeed() {
        LocalTerrainProvider provider = INSTANCE;
        return provider != null && provider.pipeline != null ? provider.pipeline.getSeed() : 0L;
    }

    public static void clearCache() {
        CACHE.clear();
        PENDING.clear();
        COARSE_CACHE.clear();
    }

    private static PipelineModels requireLoadedModels() {
        PipelineModels.awaitLoad();
        PipelineModels models = PipelineModels.getInstance();
        if (models == null) {
            throw new IllegalStateException("PipelineModels failed to load");
        }
        return models;
    }

    private static void updateSeedIfChanged(LocalTerrainProvider provider, long newSeed) {
        if (provider.pipeline.getSeed() != newSeed) {
            provider.pipeline.setSeed(newSeed);
            clearCache();
        }
    }

    // =========================================================================
    // Explorer API — all pipeline calls routed through INFERENCE_EXECUTOR
    // =========================================================================

    /**
     * Fetches raw native terrain/climate data for
     * {@code [nativeI0, nativeI0+nativeH) x [nativeJ0, nativeJ0+nativeW)}
     * and, when {@code withClimate} is true, also prepares the exact worldgen
     * block-space inputs
     * at the corresponding world block coordinates for the given {@code scale}.
     */
    public static PreparedDetailData getPreparedDetailData(
            int nativeI0, int nativeJ0, int nativeH, int nativeW, boolean withClimate, int scale) throws Exception {
        int clampedScale = Math.max(1, scale);
        int pad = withClimate
                ? (clampedScale <= 1
                        ? BIOME_ELEV_PAD
                        : TerrainTilePreparer.ceilDiv(BIOME_ELEV_PAD, clampedScale) + 3)
                : 0;
        return submitToInferenceThread(() -> {
            LocalTerrainProvider provider = getInstance();
            float[][] out = provider.pipeline.get(
                    nativeI0 - pad, nativeJ0 - pad,
                    nativeI0 + nativeH + pad, nativeJ0 + nativeW + pad,
                    withClimate);
            MacroOceanIsolationSnapshot isolationSnapshot = withClimate
                    ? provider.captureMacroOceanIsolationSnapshot(
                            nativeI0, nativeJ0, nativeI0 + nativeH, nativeJ0 + nativeW, clampedScale)
                    : null;
            return TerrainTilePreparer.prepareDetailDataFromNative(
                    nativeI0, nativeJ0, nativeH, nativeW, clampedScale, pad,
                    out[0], out[1], withClimate, withClimate, isolationSnapshot);
        });
    }

    /**
     * Pure preparation step retained for callers of the original public API.
     */
    public static PreparedDetailData prepareDetailDataFromNative(
            int nativeI0, int nativeJ0, int nativeH, int nativeW, int scale, int pad,
            float[] paddedElev, float[] paddedClimate, boolean withMcInputs) {
        return TerrainTilePreparer.prepareDetailDataFromNative(
                nativeI0, nativeJ0, nativeH, nativeW, scale, pad,
                paddedElev, paddedClimate, withMcInputs, false, null);
    }

    /**
     * Runs elevation and climate inference on the inference thread.
     *
     * @return {@code float[2]}: {@code [0]} = elev ({@code H*W}), {@code [1]} =
     *         climate ({@code 5*H*W}, or null)
     */
    public static float[][] getPipelineData(int i1, int j1, int i2, int j2, boolean withClimate) throws Exception {
        return submitToInferenceThread(() -> getInstance().pipeline.get(i1, j1, i2, j2, withClimate));
    }

    /**
     * Fetches a coarse tensor slice on the inference thread.
     * Coordinates are in coarse index units (1 unit =
     * {@code 32 * latentCompression} native pixels).
     *
     * @return {@link FloatTensor} with shape {@code [7, ci1-ci0, cj1-cj0]}
     */
    public static FloatTensor getPipelineCoarse(int ci0, int cj0, int ci1, int cj1) throws Exception {
        return submitToInferenceThread(() -> {
            WorldPipeline pipeline = getInstance().pipeline;
            FloatTensor slice = pipeline.getCoarseSlice(ci0, cj0, ci1, cj1);
            populateCoarseCache(slice, ci0, cj0, ci1, cj1);
            warmInteriorCoarseCacheIfResident(pipeline);
            return slice;
        });
    }

    /**
     * Changes the world seed used by the pipeline and clears all caches.
     * Note: this also affects terrain generation for new Minecraft chunks.
     */
    public static void changeSeedFromExplorer(long newSeed) throws Exception {
        submitToInferenceThread(() -> {
            LocalTerrainProvider provider = getInstance();
            provider.pipeline.setSeed(newSeed);
            clearCache();
            return null;
        });
    }

    /** Changes to a random new seed; returns the new seed value. */
    public static long generateRandomSeedFromExplorer() throws Exception {
        long newSeed = new Random().nextLong();
        changeSeedFromExplorer(newSeed);
        return newSeed;
    }

    private static <T> T submitToInferenceThread(Callable<T> task) throws Exception {
        return INFERENCE_EXECUTOR.submit(task).get();
    }

    // =========================================================================
    // Coarse sampling & cache
    // =========================================================================

    /**
     * Returns the physical block width of one coarse pixel at the current world
     * scale.
     */
    public static int blocksPerCoarsePixel() {
        return COARSE_TO_NATIVE * WorldScaleManager.getCurrentScale();
    }

    /** Converts block coordinates to coarse pixel indices {@code [ci, cj]}. */
    public static int[] blockToCoarseCoords(int blockX, int blockZ) {
        int blocksPerCoarse = blocksPerCoarsePixel();
        return new int[] {
                Math.floorDiv(blockZ, blocksPerCoarse),
                Math.floorDiv(blockX, blocksPerCoarse)
        };
    }

    /**
     * Lock-free lookup of an already-cached coarse sample without triggering
     * inference or
     * submitting tasks to {@code INFERENCE_EXECUTOR}.
     */
    public static CoarseSample getCachedCoarseSample(int blockX, int blockZ) {
        int stride = blocksPerCoarsePixel();
        int ci = Math.floorDiv(blockZ, stride);
        int cj = Math.floorDiv(blockX, stride);
        return lookupCachedOrTestCoarse(ci, cj, BiomeNeighborhood.coarseCellKey(ci, cj), false);
    }

    /**
     * Samples coarse elevation and climate for {@code (blockX, blockZ)} without
     * running the
     * base or decoder diffusion models.
     *
     * <p>
     * When {@code allowCompute} is false, only already-cached coarse data is read
     * (never
     * triggering ONNX inference or blocking on {@code INFERENCE_EXECUTOR}).
     */
    public static CoarseSample sampleCoarseAtBlock(int blockX, int blockZ, boolean allowCompute) {
        int stride = blocksPerCoarsePixel();
        int ci = Math.floorDiv(blockZ, stride);
        int cj = Math.floorDiv(blockX, stride);
        long key = BiomeNeighborhood.coarseCellKey(ci, cj);

        TestCoarseSupplier testSupplier = TEST_COARSE_SUPPLIER;
        if (testSupplier != null) {
            CoarseSample resolved = lookupTestCoarse(ci, cj, key, allowCompute, testSupplier);
            if (allowCompute && resolved != null) {
                populateTestCoarseRing(ci, cj, testSupplier);
                resolved = COARSE_CACHE.get(key);
            }
            return resolved;
        }

        CoarseSample resolved = lookupCachedCoarse(key);
        if (!allowCompute || isCoarseRingCached(ci, cj)) {
            return resolved;
        }
        LocalTerrainProvider provider = INSTANCE;
        if (provider == null || provider.pipeline == null) {
            return resolved;
        }

        try {
            return submitToInferenceThread(() -> {
                if (isCoarseRingCached(ci, cj)) {
                    return COARSE_CACHE.get(key);
                }
                reserveCoarseCacheCapacity(3 * 3);
                FloatTensor slice = provider.pipeline.getCoarseSlice(
                        ci - 1, cj - 1, ci + 2, cj + 2);
                populateCoarseCache(slice, ci - 1, cj - 1, ci + 2, cj + 2);
                return COARSE_CACHE.get(key);
            });
        } catch (Exception e) {
            LOG.warn("Coarse biome sample failed at coarse ({}, {}): {}", ci, cj, e.getMessage());
            return resolved;
        }
    }

    private static CoarseSample lookupCachedOrTestCoarse(int ci, int cj, long key, boolean allowCompute) {
        CoarseSample cached = lookupCachedCoarse(key);
        if (cached != null) {
            return cached;
        }
        TestCoarseSupplier testCoarse = TEST_COARSE_SUPPLIER;
        if (testCoarse != null) {
            return lookupTestCoarse(ci, cj, key, allowCompute, testCoarse);
        }
        return null;
    }

    private static CoarseSample lookupCachedCoarse(long key) {
        return COARSE_CACHE.get(key);
    }

    private static CoarseSample lookupTestCoarse(
            int ci, int cj, long key, boolean allowCompute, TestCoarseSupplier testSupplier) {
        CoarseSample cached = lookupCachedCoarse(key);
        if (cached != null) {
            return cached;
        }
        CoarseSample sample = testSupplier.sampleCoarse(ci, cj, allowCompute);
        if (sample != null) {
            putCoarseCache(key, sample);
        }
        return sample;
    }

    private static void populateTestCoarseRing(int ci, int cj, TestCoarseSupplier testSupplier) {
        reserveCoarseCacheCapacity(3 * 3);
        for (int dr = -1; dr <= 1; dr++) {
            for (int dc = -1; dc <= 1; dc++) {
                int neighborCi = ci + dr;
                int neighborCj = cj + dc;
                long key = BiomeNeighborhood.coarseCellKey(neighborCi, neighborCj);
                lookupTestCoarse(neighborCi, neighborCj, key, true, testSupplier);
            }
        }
    }

    private static boolean isCoarseRingCached(int ci, int cj) {
        for (int dr = -1; dr <= 1; dr++) {
            for (int dc = -1; dc <= 1; dc++) {
                long key = BiomeNeighborhood.coarseCellKey(ci + dr, cj + dc);
                if (!COARSE_CACHE.containsKey(key)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static void reserveCoarseCacheCapacity(int entries) {
        int targetSize = Math.max(0, MAX_COARSE_CACHE_SIZE - entries);
        int excess = COARSE_CACHE.size() - targetSize;
        if (excess <= 0) {
            return;
        }
        COARSE_CACHE.entrySet().stream()
                .limit(excess + MAX_CACHE_SIZE_HEADROOM)
                .map(Map.Entry::getKey)
                .forEach(COARSE_CACHE::remove);
    }

    /**
     * Captures a request-scoped snapshot of the coarse ring surrounding a native
     * tile
     * (when already resident in {@code MemoryTileStore}) and warms
     * {@code COARSE_CACHE}.
     */
    private MacroOceanIsolationSnapshot captureMacroOceanIsolationSnapshot(
            int i1, int j1, int i2, int j2, int scale) {
        if (pipeline == null) {
            return null;
        }
        int ci0 = Math.floorDiv(i1, COARSE_TO_NATIVE) - 1;
        int cj0 = Math.floorDiv(j1, COARSE_TO_NATIVE) - 1;
        int ci1 = TerrainTilePreparer.ceilDiv(i2, COARSE_TO_NATIVE) + 1;
        int cj1 = TerrainTilePreparer.ceilDiv(j2, COARSE_TO_NATIVE) + 1;
        if (!pipeline.isCoarseRangeCached(ci0, cj0, ci1, cj1)) {
            return null;
        }
        FloatTensor slice = pipeline.getCoarseSlice(ci0, cj0, ci1, cj1);
        Map<Long, Short> elevations = populateCoarseCache(slice, ci0, cj0, ci1, cj1);
        return new MacroOceanIsolationSnapshot(elevations, COARSE_TO_NATIVE * scale);
    }

    private static void warmInteriorCoarseCacheIfResident(WorldPipeline pipeline) {
        long sentinelKey = BiomeNeighborhood.coarseCellKey(INTERIOR_COARSE_WARM_MIN, INTERIOR_COARSE_WARM_MIN);
        if (!COARSE_CACHE.containsKey(sentinelKey)
                && pipeline.isCoarseRangeCached(
                        INTERIOR_COARSE_WARM_MIN, INTERIOR_COARSE_WARM_MIN,
                        INTERIOR_COARSE_WARM_MAX, INTERIOR_COARSE_WARM_MAX)) {
            FloatTensor interior = pipeline.getCoarseSlice(
                    INTERIOR_COARSE_WARM_MIN, INTERIOR_COARSE_WARM_MIN,
                    INTERIOR_COARSE_WARM_MAX, INTERIOR_COARSE_WARM_MAX);
            populateCoarseCache(
                    interior,
                    INTERIOR_COARSE_WARM_MIN, INTERIOR_COARSE_WARM_MIN,
                    INTERIOR_COARSE_WARM_MAX, INTERIOR_COARSE_WARM_MAX);
        }
    }

    private static Map<Long, Short> populateCoarseCache(FloatTensor slice, int ci0, int cj0, int ci1, int cj1) {
        Map<Long, Short> elevations = new HashMap<>();
        int height = ci1 - ci0;
        int width = cj1 - cj0;
        int plane = height * width;
        if (slice == null || slice.data.length < COARSE_CHANNEL_COUNT * plane) {
            return elevations;
        }
        for (int r = 0; r < height; r++) {
            for (int c = 0; c < width; c++) {
                CoarseSample sample = coarseSampleFromSlice(slice, r * width + c, plane);
                if (sample != null) {
                    long key = BiomeNeighborhood.coarseCellKey(ci0 + r, cj0 + c);
                    putCoarseCache(key, sample);
                    elevations.put(key, sample.elevMeters());
                }
            }
        }
        return elevations;
    }

    private static void putCoarseCache(long key, CoarseSample sample) {
        if (COARSE_CACHE.size() >= MAX_COARSE_CACHE_SIZE) {
            COARSE_CACHE.entrySet().stream()
                    .limit(MAX_CACHE_SIZE_HEADROOM)
                    .map(Map.Entry::getKey)
                    .forEach(COARSE_CACHE::remove);
        }
        COARSE_CACHE.put(key, sample);
    }

    private static CoarseSample coarseSampleFromSlice(FloatTensor slice, int pixel, int plane) {
        float weight = slice.data[COARSE_CHANNEL_WEIGHT * plane + pixel];
        if (weight <= MIN_COARSE_WEIGHT) {
            return null;
        }
        float elevSqrt = slice.data[COARSE_CHANNEL_ELEV * plane + pixel] / weight;
        float elevRaw = Math.signum(elevSqrt) * elevSqrt * elevSqrt;
        short elevMeters = (short) TerrainTilePreparer.clamp(Math.round(elevRaw), Short.MIN_VALUE, Short.MAX_VALUE);
        float tempC = slice.data[COARSE_CHANNEL_TEMP * plane + pixel] / weight;
        float precip = Math.max(0f, slice.data[COARSE_CHANNEL_PRECIP * plane + pixel] / weight);
        return new CoarseSample(elevMeters, tempC, precip);
    }

    // =========================================================================
    // Heightmap tile fetch & LRU cache
    // =========================================================================

    /**
     * Returns a cached full-resolution heightmap tile if already present, without
     * triggering
     * diffusion inference or model loading.
     */
    public static HeightmapData getCachedHeightmap(int i1, int j1, int i2, int j2) {
        CacheEntry cached = CACHE.get(new CacheKey(i1, j1, i2, j2));
        if (cached != null) {
            cached.lastAccessed.set(CACHE_CLOCK.incrementAndGet());
            return cached.data;
        }
        return null;
    }

    /**
     * Fetches the heightmap for a block-coordinate region ({@code i = Z, j = X}).
     *
     * <p>
     * Blocks the calling thread until the tile is ready (uncached tiles can take
     * 10-30+ seconds).
     */
    public HeightmapData fetchHeightmap(int i1, int j1, int i2, int j2) {
        CacheKey key = new CacheKey(i1, j1, i2, j2);
        CacheEntry cached = CACHE.get(key);
        if (cached != null) {
            cached.lastAccessed.set(CACHE_CLOCK.incrementAndGet());
            return cached.data;
        }

        TestHeightmapSupplier testSupplier = TEST_HEIGHTMAP_SUPPLIER;
        if (testSupplier != null) {
            HeightmapData data = testSupplier.fetchHeightmap(i1, j1, i2, j2);
            CACHE.put(key, new CacheEntry(data, new AtomicLong(CACHE_CLOCK.incrementAndGet())));
            evictLruTo(MAX_CACHE_SIZE);
            return data;
        }

        return genHeightmap(key, i1, j1, i2, j2);
    }

    private HeightmapData genHeightmap(CacheKey key, int i1, int j1, int i2, int j2) {
        int scale = WorldScaleManager.getCurrentScale();
        FutureTask<HeightmapData> task = new FutureTask<>(() -> {
            long computedWindowCountBefore = pipeline.getTotalComputedWindowCount();
            HeightmapData data = scale <= 1
                    ? handle1x(i1, j1, i2, j2)
                    : handleUpsampled(i1, j1, i2, j2, scale);
            long newlyComputedWindowCount = pipeline.getTotalComputedWindowCount() - computedWindowCountBefore;
            LOG.info(
                    "Terrain Diffusion ({}) finished generating region {}x{} ({} newly computed windows)",
                    OnnxModel.getResolvedInferenceProvider(), j2 - j1, i2 - i1, newlyComputedWindowCount);
            CACHE.put(key, new CacheEntry(data, new AtomicLong(CACHE_CLOCK.incrementAndGet())));
            evictLruTo(MAX_CACHE_SIZE);
            PENDING.remove(key);
            return data;
        });
        Future<HeightmapData> existing = PENDING.putIfAbsent(key, task);
        FutureTask<HeightmapData> toRun = (existing == null) ? task : (FutureTask<HeightmapData>) existing;
        if (existing == null) {
            LOG.info(
                    "Terrain Diffusion ({}) uncached region requested: ({}, {})-({}, {}) size {}x{}",
                    OnnxModel.getResolvedInferenceProvider(), j1, i1, j2, i2, j2 - j1, i2 - i1);
            INFERENCE_EXECUTOR.submit(toRun);
        }
        try {
            return toRun.get();
        } catch (Exception e) {
            PENDING.remove(key);
            throw new RuntimeException("Terrain tile failed: " + key, e);
        }
    }

    private static void evictLruTo(int maxSize) {
        int headroomHalf = MAX_CACHE_SIZE_HEADROOM / 2;
        if (CACHE.size() > maxSize + headroomHalf) {
            CACHE.entrySet().stream()
                    .sorted(Comparator.comparingLong(e -> e.getValue().lastAccessed.get()))
                    .limit(MAX_CACHE_SIZE_HEADROOM)
                    .map(Map.Entry::getKey)
                    .forEach(CACHE::remove);
        }
    }

    // =========================================================================
    // Pipeline fetch & preparation
    // =========================================================================

    private HeightmapData handle1x(int i1, int j1, int i2, int j2) {
        int height = i2 - i1;
        int width = j2 - j1;
        int pad = BIOME_ELEV_PAD;

        float[] elevBiomePaddedFlat = pipeline.get(i1 - pad, j1 - pad, i2 + pad, j2 + pad, false)[0];
        float[] elevPadded = TerrainTilePreparer.cropFlatFromFlat(
                elevBiomePaddedFlat, width + 2 * pad, pad - 1, pad - 1, height + 2, width + 2);
        float[][] out = pipeline.get(i1, j1, i2, j2, true);
        MacroOceanIsolationSnapshot isolationSnapshot = captureMacroOceanIsolationSnapshot(i1, j1, i2, j2, 1);
        return TerrainTilePreparer.prepare1x(
                i1, j1, height, width, out[0], elevPadded, out[1],
                TerrainTilePreparer.toFloorShorts(elevBiomePaddedFlat), pad, true, isolationSnapshot);
    }

    private HeightmapData handleUpsampled(int i1, int j1, int i2, int j2, int scale) {
        int pad = BIOME_ELEV_PAD;
        int i1n = Math.floorDiv(i1, scale);
        int j1n = Math.floorDiv(j1, scale);
        int i2n = TerrainTilePreparer.ceilDiv(i2, scale);
        int j2n = TerrainTilePreparer.ceilDiv(j2, scale);

        // Enough native padding for BIOME_ELEV_PAD upsampled block neighbors plus
        // bilinear margin.
        int nativePad = TerrainTilePreparer.ceilDiv(pad, scale) + 2;
        int i1p = i1n - nativePad;
        int j1p = j1n - nativePad;
        int i2p = i2n + nativePad;
        int j2p = j2n + nativePad;

        float[][] out = pipeline.get(i1p, j1p, i2p, j2p, true);
        MacroOceanIsolationSnapshot isolationSnapshot = captureMacroOceanIsolationSnapshot(i1n, j1n, i2n, j2n, scale);
        return TerrainTilePreparer.prepareUpsampled(
                i1, j1, i2, j2, scale, i1n, j1n, i2p - i1p, j2p - j1p,
                nativePad, pad, out[0], out[1], true, isolationSnapshot);
    }
}
