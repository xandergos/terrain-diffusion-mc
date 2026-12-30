package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
     * Padding around a tile covering the coastal search radius.
     */
    public static final int BIOME_ELEV_PAD = BiomeNeighborhood.BIOME_ELEV_PAD;

    private static final int MAX_CACHE_SIZE = 64;
    private static final int MAX_CACHE_SIZE_HEADROOM = 8;
    private static final int MAX_COARSE_CACHE_SIZE = 16384;
    private static final long SHUTDOWN_POLL_INTERVAL_MS = 250L;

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
     * Tile heightmap and climate data produced for worldgen or synthetic test
     * suppliers.
     *
     * <p>
     * The {@code nearOcean} array is precomputed once when the tile is prepared
     * and then reused across vertical biome queries.
     */
    public static final class HeightmapData implements BiomeNeighborhood.ElevationGrid {
        // The core object of this class. Stores a 2D grid of elevation values in
        // signed-sqrt form. Consumed mainly by Minecraft-facing and visualization code.
        public final short[][] heightmap;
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
        private final boolean[] nearOcean;

        public HeightmapData(short[][] heightmap, int width, int height) {
            this(heightmap, width, height, null, null, 0);
        }

        public HeightmapData(short[][] heightmap, int width, int height, float[] climate) {
            this(heightmap, width, height, climate, null, 0);
        }

        public HeightmapData(short[][] heightmap, int width, int height,
                float[] climate, short[] elevPadded, int elevPad) {
            this.heightmap = heightmap;
            this.width = width;
            this.height = height;
            this.climate = climate;
            this.elevPadded = elevPadded;
            this.elevPad = elevPad;
            this.nearOcean = BiomeNeighborhood.computeNearOceanMask(this, width, height);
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
         * Returns whether {@code (localX, localZ)} lies in a low coastal zone near
         * submerged ocean water.
         */
        public boolean isNearOcean(int localX, int localZ) {
            int x = TerrainTilePreparer.clamp(localX, 0, width - 1);
            int z = TerrainTilePreparer.clamp(localZ, 0, height - 1);
            return nearOcean[z * width + x];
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
        public final float[] mcSlope;
        public final float[] mcTempC;
        public final float[] mcPrecip;
        public final boolean[] mcNearOcean;

        public PreparedDetailData(float[] rawElev, float[] rawClimate, boolean hasMcInputs,
                short[] mcElevMeters, float[] mcSlope,
                float[] mcTempC, float[] mcPrecip,
                boolean[] mcNearOcean) {
            this.rawElev = rawElev;
            this.rawClimate = rawClimate;
            this.hasMcInputs = hasMcInputs;
            this.mcElevMeters = mcElevMeters;
            this.mcSlope = mcSlope;
            this.mcTempC = mcTempC;
            this.mcPrecip = mcPrecip;
            this.mcNearOcean = mcNearOcean;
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

    private record CacheKey(int i1, int j1, int i2, int j2, float baseElevationScale) {
    }

    private static float activeBaseElevationScale() {
        return WorldScaleManager.getCurrentBaseElevationScale();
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
    private static volatile boolean SHUTTING_DOWN;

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
     * Marks the provider as shutting down and cancels any queued (not yet started)
     * heightmap tasks so callers waiting on {@code INFERENCE_EXECUTOR} unblock
     * promptly without aborting native ONNX calls mid-execution.
     */
    public static void beginShutdown() {
        SHUTTING_DOWN = true;
        for (Future<HeightmapData> future : PENDING.values()) {
            future.cancel(false);
        }
        PENDING.clear();
    }

    /** Clears the shutdown flag when a new server/world session starts. */
    public static void resetShutdown() {
        SHUTTING_DOWN = false;
    }

    /** Returns true if a server shutdown has cancelled pending terrain inference. */
    public static boolean isShuttingDown() {
        return SHUTTING_DOWN;
    }

    /**
     * Initializes the provider with the given 64-bit world seed. Creates the
     * pipeline once;
     * subsequent worlds only update the seed and clear caches.
     */
    public static synchronized void init(long seed) {
        resetShutdown();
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
        resetShutdown();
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
        return getPreparedDetailData(
                nativeI0, nativeJ0, nativeH, nativeW, withClimate, scale, activeBaseElevationScale());
    }

    /**
     * Overload accepting an explicit captured {@code baseElevationScale} so callers such as
     * {@code ExplorerServer} can tag cached bundles with the exact scale used for inference.
     */
    public static PreparedDetailData getPreparedDetailData(
            int nativeI0, int nativeJ0, int nativeH, int nativeW, boolean withClimate, int scale,
            float baseElevationScale) throws Exception {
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
                    withClimate, baseElevationScale);
            return TerrainTilePreparer.prepareDetailDataFromNative(
                    nativeI0, nativeJ0, nativeH, nativeW, clampedScale, pad,
                    out[0], out[1], withClimate);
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
                paddedElev, paddedClimate, withMcInputs);
    }

    /**
     * Runs elevation and climate inference on the inference thread.
     *
     * @return {@code float[2]}: {@code [0]} = elev ({@code H*W}), {@code [1]} =
     *         climate ({@code 5*H*W}, or null)
     */
    public static float[][] getPipelineData(int i1, int j1, int i2, int j2, boolean withClimate) throws Exception {
        float baseElevationScale = activeBaseElevationScale();
        return submitToInferenceThread(
                () -> getInstance().pipeline.get(i1, j1, i2, j2, withClimate, baseElevationScale));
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
     * Samples coarse elevation and climate for {@code (blockX, blockZ)} without
     * running the base or decoder diffusion models.
     *
     * <p>
     * When {@code allowCompute} is false, only already-cached coarse data is read
     * (never triggering ONNX inference or blocking on {@code INFERENCE_EXECUTOR}).
     */
    public static CoarseSample sampleCoarseAtBlock(int blockX, int blockZ, boolean allowCompute) {
        int stride = blocksPerCoarsePixel();
        int ci = Math.floorDiv(blockZ, stride);
        int cj = Math.floorDiv(blockX, stride);
        long key = BiomeNeighborhood.coarseCellKey(ci, cj);

        TestCoarseSupplier testSupplier = TEST_COARSE_SUPPLIER;
        if (testSupplier != null) {
            return lookupTestCoarse(ci, cj, key, allowCompute, testSupplier);
        }

        CoarseSample resolved = lookupCachedCoarse(key);
        if (!allowCompute || resolved != null) {
            return resolved;
        }
        if (SHUTTING_DOWN || Thread.currentThread().isInterrupted()) {
            return null;
        }
        LocalTerrainProvider provider = INSTANCE;
        if (provider == null || provider.pipeline == null) {
            return null;
        }

        try {
            Future<CoarseSample> future = INFERENCE_EXECUTOR.submit(() -> {
                if (SHUTTING_DOWN) {
                    return null;
                }
                CoarseSample cached = lookupCachedCoarse(key);
                if (cached != null) {
                    return cached;
                }
                FloatTensor slice = provider.pipeline.getCoarseSlice(ci, cj, ci + 1, cj + 1);
                populateCoarseCache(slice, ci, cj, ci + 1, cj + 1);
                return COARSE_CACHE.get(key);
            });
            return awaitFuture(future);
        } catch (Exception e) {
            if (SHUTTING_DOWN) {
                return null;
            }
            LOG.warn("Coarse biome sample failed at coarse ({}, {}): {}", ci, cj, e.getMessage());
            return null;
        }
    }

    /**
     * Lock-free lookup of an already-cached coarse cell without triggering
     * inference or invoking test suppliers.
     */
    public static CoarseSample getCachedCoarseSample(int ci, int cj) {
        return COARSE_CACHE.get(BiomeNeighborhood.coarseCellKey(ci, cj));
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
        if (allowCompute && (SHUTTING_DOWN || Thread.currentThread().isInterrupted())) {
            return null;
        }
        CoarseSample sample = testSupplier.sampleCoarse(ci, cj, allowCompute);
        if (sample != null && !SHUTTING_DOWN) {
            putCoarseCache(key, sample);
        }
        return sample;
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

    private static void populateCoarseCache(FloatTensor slice, int ci0, int cj0, int ci1, int cj1) {
        int height = ci1 - ci0;
        int width = cj1 - cj0;
        int plane = height * width;
        if (slice == null || slice.data.length < COARSE_CHANNEL_COUNT * plane) {
            return;
        }
        for (int r = 0; r < height; r++) {
            for (int c = 0; c < width; c++) {
                CoarseSample sample = coarseSampleFromSlice(slice, r * width + c, plane);
                if (sample != null) {
                    long key = BiomeNeighborhood.coarseCellKey(ci0 + r, cj0 + c);
                    putCoarseCache(key, sample);
                }
            }
        }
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
        CacheEntry cached = CACHE.get(new CacheKey(i1, j1, i2, j2, activeBaseElevationScale()));
        if (cached != null) {
            cached.lastAccessed.set(CACHE_CLOCK.incrementAndGet());
            return cached.data;
        }
        return null;
    }

    /**
     * Returns true if the configured heightmap tile covering {@code (blockX, blockZ)}
     * is already resident in {@link #CACHE}.
     */
    public static boolean isBlockTileCached(int blockX, int blockZ) {
        int tileSize = TerrainDiffusionConfig.tileSize();
        int tileShift = Integer.numberOfTrailingZeros(tileSize);
        int blockStartX = (blockX >> tileShift) << tileShift;
        int blockStartZ = (blockZ >> tileShift) << tileShift;
        return CACHE.containsKey(new CacheKey(
                blockStartZ, blockStartX, blockStartZ + tileSize, blockStartX + tileSize, activeBaseElevationScale()));
    }

    /**
     * Returns true if all heightmap tiles covering the axis-aligned block rectangle
     * {@code [minBlockX, maxBlockX] x [minBlockZ, maxBlockZ]} are already resident
     * in {@link #CACHE}.
     */
    public static boolean isChunkAreaTileCached(int minBlockX, int minBlockZ, int maxBlockX, int maxBlockZ) {
        return isBlockTileCached(minBlockX, minBlockZ)
                && isBlockTileCached(maxBlockX, minBlockZ)
                && isBlockTileCached(minBlockX, maxBlockZ)
                && isBlockTileCached(maxBlockX, maxBlockZ);
    }

    /**
     * Fetches the heightmap for a block-coordinate region ({@code i = Z, j = X}).
     *
     * <p>
     * Blocks the calling thread until the tile is ready (uncached tiles can take
     * 10-30+ seconds). Returns {@code null} immediately if the server is shutting
     * down or the calling thread is interrupted.
     */
    public HeightmapData fetchHeightmap(int i1, int j1, int i2, int j2) {
        float baseElevationScale = activeBaseElevationScale();
        CacheKey key = new CacheKey(i1, j1, i2, j2, baseElevationScale);
        CacheEntry cached = CACHE.get(key);
        if (cached != null) {
            cached.lastAccessed.set(CACHE_CLOCK.incrementAndGet());
            return cached.data;
        }

        if (SHUTTING_DOWN || Thread.currentThread().isInterrupted()) {
            return null;
        }

        TestHeightmapSupplier testSupplier = TEST_HEIGHTMAP_SUPPLIER;
        if (testSupplier != null) {
            HeightmapData data = testSupplier.fetchHeightmap(i1, j1, i2, j2);
            if (data != null && !SHUTTING_DOWN) {
                CACHE.put(key, new CacheEntry(data, new AtomicLong(CACHE_CLOCK.incrementAndGet())));
                evictLruTo(MAX_CACHE_SIZE);
            }
            return data;
        }

        return genHeightmap(key, i1, j1, i2, j2, baseElevationScale);
    }

    private HeightmapData genHeightmap(
            CacheKey key, int i1, int j1, int i2, int j2, float baseElevationScale) {
        int scale = WorldScaleManager.getCurrentScale();
        FutureTask<HeightmapData> task = new FutureTask<>(() -> {
            if (SHUTTING_DOWN) {
                PENDING.remove(key);
                return null;
            }
            long computedWindowCountBefore = pipeline.getTotalComputedWindowCount();
            HeightmapData data = scale <= 1
                    ? handle1x(i1, j1, i2, j2, baseElevationScale)
                    : handleUpsampled(i1, j1, i2, j2, scale, baseElevationScale);
            long newlyComputedWindowCount = pipeline.getTotalComputedWindowCount() - computedWindowCountBefore;
            LOG.info(
                    "Terrain Diffusion ({}) finished generating region {}x{} ({} newly computed windows)",
                    OnnxModel.getResolvedInferenceProvider(), j2 - j1, i2 - i1, newlyComputedWindowCount);
            if (!SHUTTING_DOWN && data != null) {
                CACHE.put(key, new CacheEntry(data, new AtomicLong(CACHE_CLOCK.incrementAndGet())));
                evictLruTo(MAX_CACHE_SIZE);
            }
            PENDING.remove(key);
            return data;
        });
        Future<HeightmapData> existing = PENDING.putIfAbsent(key, task);
        FutureTask<HeightmapData> toRun = (existing == null) ? task : (FutureTask<HeightmapData>) existing;
        if (existing == null) {
            if (SHUTTING_DOWN) {
                PENDING.remove(key, task);
                return null;
            }
            LOG.info(
                    "Terrain Diffusion ({}) uncached region requested: ({}, {})-({}, {}) size {}x{}",
                    OnnxModel.getResolvedInferenceProvider(), j1, i1, j2, i2, j2 - j1, i2 - i1);
            INFERENCE_EXECUTOR.submit(toRun);
        }
        try {
            return awaitFuture(toRun);
        } catch (Exception e) {
            PENDING.remove(key, toRun);
            if (SHUTTING_DOWN) {
                return null;
            }
            throw new RuntimeException("Terrain tile failed: " + key, e);
        }
    }

    private static <T> T awaitFuture(Future<T> future) throws Exception {
        while (true) {
            if (SHUTTING_DOWN) {
                future.cancel(false);
                return null;
            }
            try {
                return future.get(SHUTDOWN_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ignored) {
                // Re-check shutdown and interrupt state on each poll slice.
            } catch (CancellationException ignored) {
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                future.cancel(false);
                return null;
            }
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

    private HeightmapData handle1x(int i1, int j1, int i2, int j2, float baseElevationScale) {
        int height = i2 - i1;
        int width = j2 - j1;
        int pad = BIOME_ELEV_PAD;

        float[] elevBiomePaddedFlat = pipeline.get(
                i1 - pad, j1 - pad, i2 + pad, j2 + pad, false, baseElevationScale)[0];
        float[][] out = pipeline.get(i1, j1, i2, j2, true, baseElevationScale);
        return TerrainTilePreparer.prepare1x(
                height, width, out[0], out[1],
                TerrainTilePreparer.toFloorShorts(elevBiomePaddedFlat), pad);
    }

    private HeightmapData handleUpsampled(int i1, int j1, int i2, int j2, int scale, float baseElevationScale) {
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

        float[][] out = pipeline.get(i1p, j1p, i2p, j2p, true, baseElevationScale);
        return TerrainTilePreparer.prepareUpsampled(
                i1, j1, i2, j2, scale, i1n, j1n, i2p - i1p, j2p - j1p,
                nativePad, pad, out[0], out[1]);
    }
}
