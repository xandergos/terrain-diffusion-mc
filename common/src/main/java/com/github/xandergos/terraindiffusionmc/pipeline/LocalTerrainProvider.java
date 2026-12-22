package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Random;
import java.util.Comparator;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Provides terrain heightmap and biome data from the local WorldPipeline.
 *
 * <p>
 * When scale=1 the pipeline is sampled at native model resolution directly.
 * When scale>1 the pipeline is sampled at native resolution and the result is
 * bilinearly upsampled, giving 1 block = nativeResolution/scale.
 */
public final class LocalTerrainProvider {
    private static final Logger LOG = LoggerFactory.getLogger(LocalTerrainProvider.class);

    private static final float NATIVE_RESOLUTION = WorldPipelineModelConfig.nativeResolution();

    private static final FastNoiseLite ELEV_NOISE_COARSE = makeFnl(99999, 1f / 24f, 3, 2f, 0.5f);
    private static final FastNoiseLite ELEV_NOISE_FINE = makeFnl(88888, 1f / 6f, 2, 2f, 0.6f);

    private static FastNoiseLite makeFnl(int seed, float freq, int oct, float lac, float gain) {
        FastNoiseLite fnl = new FastNoiseLite(seed);
        fnl.SetNoiseType(FastNoiseLite.NoiseType.Perlin);
        fnl.SetFrequency(freq);
        fnl.SetFractalType(FastNoiseLite.FractalType.FBm);
        fnl.SetFractalOctaves(oct);
        fnl.SetFractalLacunarity(lac);
        fnl.SetFractalGain(gain);
        return fnl;
    }

    public static final class HeightmapData {
        public final short[][] heightmap;
        public final short[][] biomeIds;
        public final int width;
        public final int height;
        public final float[] climate;

        public HeightmapData(short[][] heightmap, short[][] biomeIds, int width, int height) {
            this(heightmap, biomeIds, width, height, null);
        }

        public HeightmapData(short[][] heightmap, short[][] biomeIds, int width, int height, float[] climate) {
            this.heightmap = heightmap;
            this.biomeIds = biomeIds;
            this.width = width;
            this.height = height;
            this.climate = climate;
        }
    }

    private static record CacheKey(int i1, int j1, int i2, int j2) {
    }

    private static record CacheEntry(HeightmapData data, AtomicLong lastAccessed) {
    }

    private static final int MAX_CACHE_SIZE = 64;
    private static final int MAX_CACHE_SIZE_HEADROOM = 8;
    private static final Map<CacheKey, CacheEntry> CACHE = new ConcurrentHashMap<>();
    private static final AtomicLong CACHE_CLOCK = new AtomicLong();
    private static final Map<CacheKey, Future<HeightmapData>> PENDING = new ConcurrentHashMap<>();
    /**
     * Single thread for pipeline.get() so MemoryTileStore is not accessed
     * concurrently.
     */
    private static final ExecutorService INFERENCE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "terrain-diffusion-inference");
        t.setDaemon(true);
        return t;
    });

    public static final class CoarseSample {
        public final short elevMeters;
        public final float tempC;
        public final float precip;

        public CoarseSample(short elevMeters, float tempC, float precip) {
            this.elevMeters = elevMeters;
            this.tempC = tempC;
            this.precip = precip;
        }
    }

    public interface TestHeightmapSupplier {
        HeightmapData fetchHeightmap(int i1, int j1, int i2, int j2);
    }

    public interface TestCoarseSupplier {
        CoarseSample sampleCoarse(int ci, int cj, boolean allowCompute);
    }

    private static final int MAX_COARSE_CACHE_SIZE = 16384;
    private static final Map<Long, CoarseSample> COARSE_CACHE = new ConcurrentHashMap<>();

    private static volatile TestHeightmapSupplier TEST_HEIGHTMAP_SUPPLIER;
    private static volatile TestCoarseSupplier TEST_COARSE_SUPPLIER;
    private static volatile LocalTerrainProvider INSTANCE;
    private static long instanceSeed;

    private final WorldPipeline pipeline;

    private static final Object INIT_LOCK = new Object();

    private LocalTerrainProvider(long seed, PipelineModels models) {
        this.pipeline = models != null ? new WorldPipeline(seed, models) : null;
    }

    private LocalTerrainProvider(long seed, WorldPipeline pipeline) {
        this.pipeline = pipeline;
    }

    public static void setTestHeightmapSupplier(TestHeightmapSupplier supplier) {
        TEST_HEIGHTMAP_SUPPLIER = supplier;
        CACHE.clear();
        PENDING.clear();
        COARSE_CACHE.clear();
    }

    public static void clearTestHeightmapSupplier() {
        TEST_HEIGHTMAP_SUPPLIER = null;
        synchronized (INIT_LOCK) {
            if (INSTANCE != null && INSTANCE.pipeline == null) {
                INSTANCE = null;
            }
        }
        CACHE.clear();
        PENDING.clear();
        COARSE_CACHE.clear();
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
     * Seed is 64-bit world seed. Creates provider once; later worlds only update
     * seed and clear caches (lightweight).
     */
    public static synchronized void init(long seed) {
        if (TEST_HEIGHTMAP_SUPPLIER != null) {
            instanceSeed = seed;
            CACHE.clear();
            PENDING.clear();
            COARSE_CACHE.clear();
            return;
        }
        PipelineModels.awaitLoad();
        PipelineModels models = PipelineModels.getInstance();
        if (models == null)
            throw new IllegalStateException("PipelineModels failed to load");
        if (INSTANCE == null) {
            INSTANCE = new LocalTerrainProvider(seed, models);
            instanceSeed = seed;
        } else if (instanceSeed != seed) {
            INSTANCE.pipeline.setSeed(seed);
            instanceSeed = seed;
            CACHE.clear();
            PENDING.clear();
            COARSE_CACHE.clear();
        }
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
        if (INSTANCE != null)
            return INSTANCE;

        synchronized (INIT_LOCK) {
            if (INSTANCE != null)
                return INSTANCE;
            PipelineModels.awaitLoad();
            PipelineModels models = PipelineModels.getInstance();
            if (models == null)
                throw new IllegalStateException("PipelineModels failed to load");
            INSTANCE = new LocalTerrainProvider(0L, models);
            instanceSeed = 0L;
        }

        return INSTANCE;
    }

    public static void clearCache() {
        CACHE.clear();
        PENDING.clear();
        COARSE_CACHE.clear();
    }

    // =========================================================================
    // Explorer API — all pipeline calls routed through INFERENCE_EXECUTOR
    // =========================================================================

    /**
     * Initializes a coarse-only pipeline (loads only coarse_model.onnx) for standalone
     * visualization and elevation histogram tools.
     */
    public static synchronized void initCoarseOnly(long seed) {
        ModelAssetManager.ensureAssetsReady();
        if (INSTANCE != null && INSTANCE.pipeline != null) {
            if (!INSTANCE.pipeline.isCoarseOnly()) {
                throw new IllegalStateException("LocalTerrainProvider is already initialized with the full pipeline");
            }
            if (instanceSeed != seed) {
                INSTANCE.pipeline.setSeed(seed);
                instanceSeed = seed;
                CACHE.clear();
                PENDING.clear();
                COARSE_CACHE.clear();
            }
            return;
        }
        OnnxModel coarseModel = new OnnxModel(ModelAssetManager.resolveAssetPath("coarse_model.onnx"), "coarse");
        WorldPipeline coarsePipeline = WorldPipeline.coarseOnly(seed, coarseModel, true);
        INSTANCE = new LocalTerrainProvider(seed, coarsePipeline);
        instanceSeed = seed;
    }

    /** Returns true if the active pipeline only has the coarse stage loaded. */
    public static boolean isCoarseOnly() {
        LocalTerrainProvider provider = INSTANCE;
        return provider != null && provider.pipeline != null && provider.pipeline.isCoarseOnly();
    }

    /** Closes any owned pipeline models and resets the provider (used by standalone CLIs on shutdown). */
    public static synchronized void shutdown() {
        CACHE.clear();
        PENDING.clear();
        COARSE_CACHE.clear();
        LocalTerrainProvider provider = INSTANCE;
        INSTANCE = null;
        if (provider != null && provider.pipeline != null) {
            provider.pipeline.close();
        }
    }

    /** Returns the current world seed used by the pipeline. */
    public static long getSeed() {
        return instanceSeed;
    }

    /**
     * Run elevation and climate inference on the inference thread.
     *
     * @return float[2]: [0] = elev (H*W), [1] = climate (5*H*W, or null)
     */
    public static float[][] getPipelineData(int i1, int j1, int i2, int j2, boolean withClimate) throws Exception {
        return submitToInferenceThread(() -> getInstance().pipeline.get(i1, j1, i2, j2, withClimate));
    }

    /**
     * Fetch a coarse tensor slice on the inference thread.
     * Coordinates are in coarse index units (1 unit = 256 native pixels).
     *
     * @return FloatTensor with shape [7, ci1-ci0, cj1-cj0]
     */
    public static FloatTensor getPipelineCoarse(int ci0, int cj0, int ci1, int cj1) throws Exception {
        return submitToInferenceThread(() -> {
            WorldPipeline pipeline = getInstance().pipeline;
            FloatTensor slice = pipeline.getCoarseSlice(ci0, cj0, ci1, cj1);
            populateCoarseCache(slice, ci0, cj0, ci1, cj1);
            if (!COARSE_CACHE.containsKey(coarseCacheKey(-32, -32))
                    && pipeline.isCoarseRangeCached(-32, -32, 48, 48)) {
                FloatTensor interior = pipeline.getCoarseSlice(-32, -32, 48, 48);
                populateCoarseCache(interior, -32, -32, 48, 48);
            }
            return slice;
        });
    }

    /**
     * Change the world seed used by the pipeline and clear all caches.
     * Note: this also affects terrain generation for new Minecraft chunks.
     */
    public static void changeSeedFromExplorer(long newSeed) throws Exception {
        submitToInferenceThread(() -> {
            LocalTerrainProvider provider = getInstance();
            provider.pipeline.setSeed(newSeed);
            instanceSeed = newSeed;
            CACHE.clear();
            PENDING.clear();
            COARSE_CACHE.clear();
            return null;
        });
    }

    /** Change to a random new seed; returns the new seed value. */
    public static long generateRandomSeedFromExplorer() throws Exception {
        long newSeed = new Random().nextLong();
        changeSeedFromExplorer(newSeed);
        return newSeed;
    }

    private static <T> T submitToInferenceThread(Callable<T> task) throws Exception {
        return INFERENCE_EXECUTOR.submit(task).get();
    }

    /**
     * Returns a cached full-resolution heightmap tile if already present, without
     * triggering diffusion inference or model loading.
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
     * Converts block coordinates to coarse pixel indices {@code [ci, cj]}.
     */
    public static int[] blockToCoarseCoords(int blockX, int blockZ) {
        int scale = WorldScaleManager.getCurrentScale();
        int blocksPerCoarse = 32 * WorldPipelineModelConfig.latentCompression() * scale;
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
     * When {@code allowCompute} is false, only already-cached coarse data is
     * read (never triggering ONNX inference or blocking on
     * {@code INFERENCE_EXECUTOR}).
     */
    public static CoarseSample sampleCoarseAtBlock(int blockX, int blockZ, boolean allowCompute) {
        int[] coarseCoords = blockToCoarseCoords(blockX, blockZ);
        int ci = coarseCoords[0];
        int cj = coarseCoords[1];
        long key = coarseCacheKey(ci, cj);

        CoarseSample cached = COARSE_CACHE.get(key);
        if (cached != null) {
            return cached;
        }

        TestCoarseSupplier testCoarse = TEST_COARSE_SUPPLIER;
        if (testCoarse != null) {
            CoarseSample sample = testCoarse.sampleCoarse(ci, cj, allowCompute);
            if (sample != null) {
                putCoarseCache(key, sample);
            }
            return sample;
        }

        LocalTerrainProvider provider = INSTANCE;
        if (provider == null || provider.pipeline == null) {
            return null;
        }

        if (!allowCompute && !provider.pipeline.isCoarseRangeCached(ci, cj, ci + 1, cj + 1)) {
            return null;
        }

        try {
            return submitToInferenceThread(() -> {
                CoarseSample existing = COARSE_CACHE.get(key);
                if (existing != null) {
                    return existing;
                }

                if (!allowCompute) {
                    return null;
                }

                FloatTensor slice = provider.pipeline.getCoarseSlice(ci, cj, ci + 1, cj + 1);
                populateCoarseCache(slice, ci, cj, ci + 1, cj + 1);
                return COARSE_CACHE.get(key);
            });
        } catch (Exception e) {
            LOG.warn("Coarse biome sample failed at coarse ({}, {}): {}", ci, cj, e.getMessage());
            return null;
        }
    }

    /**
     * @return A hash of a row-column index pair as a single long; last 32 bits of
     *         row followed by last 32 bits of column.
     */
    private static long coarseCacheKey(int ci, int cj) {
        return (((long) ci) << 32) ^ (cj & 0xffffffffL);
    }

    private static void putCoarseCache(long key, CoarseSample sample) {
        // if coarse cache full, evict MAX_CACHE_SIZE_HEADROOM entries
        if (COARSE_CACHE.size() >= MAX_COARSE_CACHE_SIZE) {
            COARSE_CACHE.entrySet().stream().limit(MAX_CACHE_SIZE_HEADROOM).map(Map.Entry::getKey)
                    .forEach(COARSE_CACHE::remove);
        }
        COARSE_CACHE.put(key, sample);
    }

    private static void populateCoarseCache(FloatTensor slice, int ci0, int cj0, int ci1, int cj1) {
        int h = ci1 - ci0;
        int w = cj1 - cj0;
        int plane = h * w;
        if (slice == null || slice.data.length < 7 * plane) {
            return;
        }
        for (int r = 0; r < h; r++) {
            for (int c = 0; c < w; c++) {
                int px = r * w + c;
                float weight = slice.data[6 * plane + px];
                if (weight <= 1e-6f) {
                    continue;
                }
                float elevSqrt = slice.data[px] / weight;
                float elevRaw = Math.signum(elevSqrt) * elevSqrt * elevSqrt;
                short elevMeters = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(elevRaw)));
                float tempC = slice.data[2 * plane + px] / weight;
                float precip = Math.max(0f, slice.data[4 * plane + px] / weight);
                putCoarseCache(coarseCacheKey(ci0 + r, cj0 + c), new CoarseSample(elevMeters, tempC, precip));
            }
        }
    }

    /**
     * Fetch heightmap for a block-coordinate region (i=Z, j=X).
     * Coordinates are in block space; scale from config determines blocks per
     * native pixel.
     * Blocks the calling thread until the tile is ready (one tile can take 10–30+
     * seconds).
     * If the caller is the server or a chunk worker, the game will stall until this
     * returns.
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

        return this.genHeightmap(key, i1, j1, i2, j2);
    }

    private HeightmapData genHeightmap(CacheKey key, int i1, int j1, int i2, int j2) {
        int scale = WorldScaleManager.getCurrentScale();
        FutureTask<HeightmapData> task = new FutureTask<>(() -> {
            long computedWindowCountBefore = pipeline.getTotalComputedWindowCount();
            HeightmapData data = scale <= 1
                    ? handle1x(i1, j1, i2, j2)
                    : handleUpsampled(i1, j1, i2, j2, scale);
            long computedWindowCountAfter = pipeline.getTotalComputedWindowCount();

            long newlyComputedWindowCount = computedWindowCountAfter - computedWindowCountBefore;
            int regionWidth = j2 - j1;
            int regionHeight = i2 - i1;
            LOG.info(
                    "Terrain Diffusion ({}) finished generating region {}x{} ({} newly computed windows)",
                    OnnxModel.getResolvedInferenceProvider(), regionWidth, regionHeight, newlyComputedWindowCount);
            CACHE.put(key, new CacheEntry(data, new AtomicLong(CACHE_CLOCK.incrementAndGet())));
            evictLruTo(MAX_CACHE_SIZE);
            PENDING.remove(key);
            return data;
        });
        Future<HeightmapData> existing = PENDING.putIfAbsent(key, task);
        FutureTask<HeightmapData> toRun = (existing == null) ? task : (FutureTask<HeightmapData>) existing;
        if (existing == null) {
            int regionWidth = j2 - j1;
            int regionHeight = i2 - i1;
            LOG.info(
                    "Terrain Diffusion ({}) uncached region requested: ({}, {})-({}, {}) size {}x{}",
                    OnnxModel.getResolvedInferenceProvider(), j1, i1, j2, i2, regionWidth, regionHeight);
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
    // Scale == 1: block coords == native pixel coords
    // =========================================================================

    private HeightmapData handle1x(int i1, int j1, int i2, int j2) {
        int H = i2 - i1, W = j2 - j1;

        float[] elevPadded = pipeline.get(i1 - 1, j1 - 1, i2 + 1, j2 + 1, false)[0];
        float[][] out = pipeline.get(i1, j1, i2, j2, true);
        float[] elevFlat = out[0];
        float[] climate = out[1];

        short[] biomeFlat = BiomeClassifier.classify(elevFlat, climate, i1, j1, elevPadded, H, W, NATIVE_RESOLUTION);
        return buildHeightmapData(elevFlat, biomeFlat, climate, H, W);
    }

    // =========================================================================
    // Scale > 1: pipeline at native res → bilinear upsample to block res
    // =========================================================================

    private HeightmapData handleUpsampled(int i1, int j1, int i2, int j2, int scale) {
        int H = i2 - i1, W = j2 - j1;
        float pixelSizeM = NATIVE_RESOLUTION / scale;

        // Convert block coords to native pixel coords
        int i1n = Math.floorDiv(i1, scale);
        int j1n = Math.floorDiv(j1, scale);
        int i2n = -Math.floorDiv(-i2, scale);
        int j2n = -Math.floorDiv(-j2, scale);

        // 2-pixel native padding (1 for bilinear + 1 for slope)
        int i1p = i1n - 2, j1p = j1n - 2;
        int i2p = i2n + 2, j2p = j2n + 2;
        int nH = i2p - i1p, nW = j2p - j1p;

        float[][] out = pipeline.get(i1p, j1p, i2p, j2p, true);
        float[] elevNativeFlat = out[0];
        float[] climateNativeFlat = out[1];

        // Bilinear upsample elevation: (nH, nW) → (nH*scale, nW*scale)
        float[][] elevNative2D = to2D(elevNativeFlat, nH, nW);
        float[][] elevUp = LaplacianUtils.bilinearResize(elevNative2D, nH * scale, nW * scale);

        // Crop offsets in the upsampled array
        int padUp = 2 * scale;
        int offsetI = i1 - i1n * scale;
        int offsetJ = j1 - j1n * scale;
        int cropI1 = padUp + offsetI;
        int cropJ1 = padUp + offsetJ;

        float[] elevSmooth = cropFlat(elevUp, cropI1, cropJ1, H, W, nH * scale, nW * scale);
        float[] elevPadded = cropFlat(elevUp, cropI1 - 1, cropJ1 - 1, H + 2, W + 2, nH * scale, nW * scale);

        // Upsample climate (4, nH, nW) → (4, H, W)
        float[] climate = upsampleClimate(climateNativeFlat, nH, nW, cropI1, cropJ1, H, W, scale, nH * scale,
                nW * scale);

        float[] elevOut = addElevationNoise(elevSmooth, elevPadded, i1, j1, H, W, pixelSizeM);

        short[] biomeFlat = BiomeClassifier.classify(elevSmooth, climate, i1, j1, elevPadded, H, W, pixelSizeM);
        return buildHeightmapData(elevOut, biomeFlat, climate, H, W);
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private float[] addElevationNoise(float[] elevSmooth, float[] elevPadded,
            int i1, int j1, int H, int W, float pixelSizeM) {
        float[] slopeGradient = sobelGradient(elevPadded, H + 2, W + 2, H, W);
        float[] elevOut = elevSmooth.clone();
        float normFactor = 40f * pixelSizeM / NATIVE_RESOLUTION;
        float ampC = 100f * pixelSizeM / NATIVE_RESOLUTION;
        float ampF = 70f * pixelSizeM / NATIVE_RESOLUTION;

        for (int r = 0; r < H; r++) {
            for (int c = 0; c < W; c++) {
                int idx = r * W + c;
                float e = elevSmooth[idx];
                if (e < 0f)
                    continue;

                float grad = slopeGradient[idx];
                float sf = Math.min(1f, grad / normFactor);
                sf = sf * sf * (float) Math.sqrt(sf);

                float nx = j1 + c, ny = i1 + r;
                elevOut[idx] = e
                        + ELEV_NOISE_COARSE.GetNoise(nx, ny) * ampC * sf
                        + ELEV_NOISE_FINE.GetNoise(nx, ny) * ampF * sf;
            }
        }
        return elevOut;
    }

    private static float[] sobelGradient(float[] padded, int pH, int pW, int H, int W) {
        final float[] SOBEL_X = { -1, 0, 1, -2, 0, 2, -1, 0, 1 };
        final float[] SOBEL_Y = { -1, -2, -1, 0, 0, 0, 1, 2, 1 };
        float[] result = new float[H * W];
        for (int r = 0; r < H; r++) {
            for (int c = 0; c < W; c++) {
                float dx = 0, dy = 0;
                for (int k = 0; k < 9; k++) {
                    float v = padded[(r + k / 3) * pW + (c + k % 3)];
                    dx += v * SOBEL_X[k];
                    dy += v * SOBEL_Y[k];
                }
                dx /= 8f;
                dy /= 8f;
                result[r * W + c] = (float) Math.sqrt(dx * dx + dy * dy);
            }
        }
        return result;
    }

    private static float[] upsampleClimate(float[] climNative, int nH, int nW,
            int cropI1, int cropJ1, int H, int W,
            int scale, int upH, int upW) {
        if (climNative == null)
            return null;
        float[] result = new float[4 * H * W];
        for (int ch = 0; ch < 4; ch++) {
            float[][] chNative = new float[nH][nW];
            for (int r = 0; r < nH; r++)
                System.arraycopy(climNative, ch * nH * nW + r * nW, chNative[r], 0, nW);
            float[][] chUp = LaplacianUtils.bilinearResize(chNative, upH, upW);
            for (int r = 0; r < H; r++)
                for (int c = 0; c < W; c++)
                    result[ch * H * W + r * W + c] = chUp[cropI1 + r][cropJ1 + c];
        }
        return result;
    }

    private static float[] cropFlat(float[][] src, int r0, int c0, int H, int W, int srcH, int srcW) {
        float[] out = new float[H * W];
        for (int r = 0; r < H; r++) {
            int sr = Math.max(0, Math.min(srcH - 1, r0 + r));
            for (int c = 0; c < W; c++)
                out[r * W + c] = src[sr][Math.max(0, Math.min(srcW - 1, c0 + c))];
        }
        return out;
    }

    private static float[][] to2D(float[] flat, int H, int W) {
        float[][] a = new float[H][W];
        for (int r = 0; r < H; r++)
            System.arraycopy(flat, r * W, a[r], 0, W);
        return a;
    }

    private static HeightmapData buildHeightmapData(float[] elevFlat, short[] biomeFlat, float[] climate, int H,
            int W) {
        short[][] heightmap = new short[H][W];
        short[][] biomeIds = new short[H][W];
        for (int r = 0; r < H; r++)
            for (int c = 0; c < W; c++) {
                float e = elevFlat[r * W + c];
                heightmap[r][c] = (short) Math.max(-32768, Math.min(32767, (int) Math.floor(e)));
                biomeIds[r][c] = biomeFlat[r * W + c];
            }
        return new HeightmapData(heightmap, biomeIds, W, H, climate);
    }
}
