package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.pipeline.biome.BiomeClassifier;
import com.github.xandergos.terraindiffusionmc.pipeline.hydrology.WaterTerrain;
import com.github.xandergos.terraindiffusionmc.pipeline.hydrology.Watershed;
import com.github.xandergos.terraindiffusionmc.pipeline.model.ModelAssetManager;
import com.github.xandergos.terraindiffusionmc.pipeline.model.WorldPipelineModelConfig;
import com.github.xandergos.terraindiffusionmc.pipeline.noise.FastNoiseLite;
import com.github.xandergos.terraindiffusionmc.pipeline.onnx.OnnxModel;
import com.github.xandergos.terraindiffusionmc.pipeline.onnx.PipelineModels;
import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import com.github.xandergos.terraindiffusionmc.world.HeightConverter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.Map;
import java.util.Comparator;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Provides terrain heightmap and biome data from the local WorldPipeline.
 *
 * <p>When scale=1 the pipeline is sampled at native model resolution directly.
 * When scale>1 the pipeline is sampled at native resolution and the result is
 * bilinearly upsampled, giving 1 block = nativeResolution/scale.
 */
public final class LocalTerrainProvider {
    private static final Logger LOG = LoggerFactory.getLogger(LocalTerrainProvider.class);

    private final float nativeResolution;

    private static final FastNoiseLite ELEV_NOISE_COARSE = makeFnl(99999, 1f/24f, 3, 2f, 0.5f);
    private static final FastNoiseLite ELEV_NOISE_FINE   = makeFnl(88888, 1f/6f,  2, 2f, 0.6f);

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
        /** Top source block in this column, or zero when vanilla handles the water. */
        public final short[][] water;
        /** Solid surface layers occupied by the channel, zero for dry land and natural lake beds. */
        public final byte[][] channel;
        // A port deepens a single layer of a shallow lake. Vertical sheets
        // above the receiving pool do not raise the level of that pool.
        private final java.util.BitSet ports=new java.util.BitSet();
        final it.unimi.dsi.fastutil.ints.Int2ShortOpenHashMap falls=
                new it.unimi.dsi.fastutil.ints.Int2ShortOpenHashMap(0);
        public void port(int row,int col) { ports.set(row*width+col); }
        boolean isPort(int row,int col) { return ports.get(row*width+col); }
        int cut(int row,int col) { return isPort(row,col) ? 1 : channel[row][col]; }
        int fall(int row,int col) { return falls.get(row*width+col); }

        /** Keep the highest connected waterfall when channels meet. */
        public void raiseFall(int row, int col, int top) {
            if (top > fall(row, col)) falls.put(row * width + col, (short) top);
        }

        public final short[][] temperature; // hundredths of a degree
        public final int width;
        public final int height;
        public HeightmapData(short[][] heightmap, short[][] biomeIds, int width, int height) {
            this.heightmap = heightmap;
            this.water = new short[height][width];
            this.channel = new byte[height][width];
            this.temperature = new short[height][width];
            this.biomeIds  = biomeIds;
            this.width     = width;
            this.height    = height;
        }
    }

    private static record CacheKey(int i1, int j1, int i2, int j2) {}
    private static record CacheEntry(HeightmapData data, AtomicLong lastAccessed) {}

    private static final int MAX_CACHE_SIZE = 64;
    private final Map<CacheKey, CacheEntry> cache = new ConcurrentHashMap<>();
    private final AtomicLong clock = new AtomicLong();
    private final Map<CacheKey, Request> pending = new ConcurrentHashMap<>();
    private volatile boolean stopping;
    private static final ThreadLocal<Runnable> checkpoint=new ThreadLocal<>();

    private static final class Request extends CompletableFuture<HeightmapData> {
        boolean neededByGame;
        Request(boolean required) { neededByGame=required; }
    }

    // The chunk system still needs the generator during the save. Only
    // retire work for the explorer and speculative neighbours at this stage.
    public static void beginStopping() {
        var world=active;
        if (world!=null) world.thenAccept(provider->{
            provider.stopping=true;
            provider.pending.forEach((key,request)->{
                if (provider.pending.computeIfPresent(key,(k,r)->
                        r==request && !r.neededByGame ? null : r)==null)
                    request.cancel(false);
            });
        });
    }

    /** Check whether the inference worker should cancel the current preview or prefetch. */
    public static void generationCheckpoint() {
        Runnable check=checkpoint.get();
        if (check!=null) check.run();
    }

    private <T> T previewTask(Callable<T> work) throws Exception {
        checkPreview();
        var task=INFERENCE_EXECUTOR.submit(()->{
            checkpoint.set(this::checkPreview);
            try {
                checkPreview();
                return work.call();
            } finally { checkpoint.remove(); }
        });
        try { return task.get(); }
        catch (InterruptedException stopped) {
            task.cancel(false);
            throw stopped;
        }
    }

    private void checkPreview() {
        checkActive();
        if (stopping) throw new CancellationException("Explorer closed");
    }
    /** Single thread for pipeline.get() so MemoryTileStore is not accessed concurrently. */
    private static final ThreadPoolExecutor INFERENCE_EXECUTOR = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), r -> {
        Thread t = new Thread(r, "terrain-diffusion-inference");
        t.setDaemon(true);
        return t;
    });

    // A cached area must be able to reach the game while a different area
    // waits for a new model window. Only one writer owns the disk LRU.
    private static final ExecutorService READS=Executors.newFixedThreadPool(2,
            Thread.ofPlatform().daemon().name("terrain-diffusion-reader-",0).factory());
    private static final ThreadPoolExecutor WRITES=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4),Thread.ofPlatform().daemon().name("terrain-diffusion-writer").factory(),
            new ThreadPoolExecutor.DiscardPolicy()); // optional cache, never queue an unbounded number of tiles
    private static volatile CompletableFuture<LocalTerrainProvider> active;
    private final PipelineModels models;
    private final WorldPipeline pipeline;
    private final DiskTileCache disk;
    private final int scale;
    private WorldPipeline preview; // only touched on the inference thread

    private LocalTerrainProvider(long seed, int scale, Path world) {
        this.scale = scale;
        this.models = new PipelineModels();
        try {
            this.nativeResolution = WorldPipelineModelConfig.nativeResolution();
            this.pipeline = new WorldPipeline(seed, models);
            int total=TerrainDiffusionConfig.diskCacheMiB();
            int windows=total<32 ? 0 : total/2;
            String revision=ModelAssetManager.revision();
            if (windows>0) this.pipeline.useDisk(new com.github.xandergos.terraindiffusionmc.infinitetensor.WindowCache(
                    world,seed,revision,windows));
            this.disk = new DiskTileCache(world,seed,scale,revision,total-windows);
        } catch (RuntimeException | Error failure) {
            models.close();
            throw failure;
        }
    }

    /** Invoked only for a Terrain Diffusion overworld. Duplicate Fabric load events are harmless. */
    public static synchronized void init(long seed, Path world) {
        if (active != null) return;
        int scale = WorldScaleManager.getCurrentScale();
        active = CompletableFuture.supplyAsync(() -> new LocalTerrainProvider(seed, scale, world), INFERENCE_EXECUTOR);
        var owner=active;
        active.whenComplete((provider, error) -> {
            if (error != null) LOG.error("Terrain Diffusion initialization failed", error);
            else {
                LOG.info("Terrain Diffusion ready at scale {}", scale);
                int delay=TerrainDiffusionConfig.idleSeconds();
                if (delay>0) scheduleIdleCheck(new WeakReference<>(owner),delay);
            }
        });
    }

    private static void scheduleIdleCheck(WeakReference<CompletableFuture<LocalTerrainProvider>> ticket, int seconds) {
        CompletableFuture.delayedExecutor(Math.min(10, seconds), TimeUnit.SECONDS, INFERENCE_EXECUTOR).execute(() -> {
            CompletableFuture<LocalTerrainProvider> owner = ticket.get();
            if (owner != null && active == owner) {
                LocalTerrainProvider provider = owner.getNow(null);
                if (provider != null && INFERENCE_EXECUTOR.getQueue().isEmpty() && provider.pending.isEmpty()) {
                    long delay = TimeUnit.SECONDS.toNanos(seconds);
                    if (provider.models.releaseIdle(System.nanoTime(), delay)) {
                        provider.preview = null;
                        provider.lastDetail = null;
                    }
                }

                if (active == owner) {
                    scheduleIdleCheck(ticket, seconds);
                }
            }
        });
    }

    public static boolean isActive() { return active != null; }

    public static LocalTerrainProvider getInstance() {
        var current = active;
        if (current == null) throw new IllegalStateException("No active Terrain Diffusion world");
        return current.join();
    }

    public static synchronized void shutdown() {
        var current = active;
        active = null;
        if (current == null) return;
        current.thenAccept(p->{
            p.stopping=true;
            p.pending.values().forEach(r->r.cancel(false));
        });
        // Queued behind any in-flight inference. A new world gets independent caches.
        current.thenAcceptAsync(provider -> {
            provider.cache.clear();
            provider.preview = null;
            provider.models.close();
        }, INFERENCE_EXECUTOR);
    }

    public static long getSeed() { return getInstance().pipeline.getSeed(); }

    private WorldPipeline forPreview(long seed) {
        if (pipeline.getSeed() == seed) return pipeline;
        if (preview == null) preview = new WorldPipeline(seed, models, true);
        else if (preview.getSeed() != seed) preview.setSeed(seed);
        return preview;
    }

    private record Coarse(long seed, int z, int x, int endZ, int endX, FloatTensor data) {}
    private volatile Coarse lastCoarse;
    private volatile Detail lastDetail;
    public record Detail(long seed, int z, int x, int size, float[] elevation, float[] temperature, byte[] biome, short[] surfaceY) {
        public int pixels() { return size > 1024 ? RegionalMap.PIXELS : size; }
    }

    /** One complete snapshot for relief, climate, biomes and the hover payload. Never wait on the
     * inference worker from inside that same worker. Submit one tile at a time to yield to chunks. */
    public Detail detail(long seed, int z, int x, int size) throws Exception {
        if (size < 1 || (size > 1024 && size != 4096 && size != 8192)
                || Math.abs((long)x) > 30_004_096 || Math.abs((long)z) > 30_004_096)
            throw new IllegalArgumentException("Invalid detail extent");
        var hit = lastDetail;
        if (hit != null && hit.seed == seed && hit.x == x && hit.z == z && hit.size == size) return hit;
        if (size > 1024) return lastDetail = RegionalMap.render(seed, scale, z, x, size);
        float[] elev = new float[size * size], temp = new float[size * size];
        byte[] ids = new byte[size * size];
        short[] surfaceY = new short[size * size];
        for (int tz = z & -tileSize; tz < z + size; tz += tileSize) {
            for (int tx = x & -tileSize; tx < x + size; tx += tileSize) {
                if (Thread.currentThread().isInterrupted() || active == null || active.getNow(null) != this)
                    throw new InterruptedException("Preview cancelled");
                HeightmapData tile = previewTile(seed, tx, tz);
                for (int iz = Math.max(z, tz); iz < Math.min(z + size, tz + tileSize); iz++) {
                    int r = iz - tz;
                    for (int ix = Math.max(x, tx); ix < Math.min(x + size, tx + tileSize); ix++) {
                        int k = (iz - z) * size + ix - x, col = ix - tx;
                        elev[k] = tile.heightmap[r][col];
                        temp[k] = tile.temperature[r][col] * 0.01f;
                        ids[k] = (byte)tile.biomeIds[r][col];
                        surfaceY[k] = standingY(tile, r, col, scale);
                    }
                }
            }
        }
        return lastDetail = new Detail(seed, z, x, size, elev, temp, ids, surfaceY);
    }

    private HeightmapData previewTile(long seed, int x, int z) throws Exception {
        checkPreview();
        var key = new CacheKey(z, x, z + tileSize, x + tileSize);
        if (seed == pipeline.getSeed()) {
            var hit=cache.get(key);
            if (hit!=null) {
                hit.lastAccessed.set(clock.incrementAndGet());
                return hit.data;
            }
            return enqueue(key,false).get();
        }
        return previewTask(()->generate(forPreview(seed), key));
    }

    /** First free Y on the generated terrain, before trees and structures. */
    static short standingY(HeightmapData tile, int row, int col, int scale) {
        int land = HeightConverter.convertToMinecraftHeight(tile.heightmap[row][col], scale);
        return (short)Math.min(Math.min(1968,64+336*scale), Math.max(tile.fall(row,col)+1,tile.water[row][col] > 0 ? tile.water[row][col]+1 : Math.max(63,land)));
    }

    /** Resolve an overview click with a single full-resolution tile, keeping the overview intact. */
    public int surfaceY(long seed, int x, int z) throws Exception {
        if (Math.abs((long)x) > 29_999_984 || Math.abs((long)z) > 29_999_984)
            throw new IllegalArgumentException("Outside world border");
        int tx = x & -tileSize, tz = z & -tileSize;
        return standingY(previewTile(seed, tx, tz), z - tz, x - tx, scale);
    }

    public static FloatTensor getPipelineCoarse(long seed, int i1, int j1, int i2, int j2) throws Exception {
        LocalTerrainProvider owner = getInstance();
        Coarse hit = owner.lastCoarse;
        if (hit != null && hit.seed == seed && hit.z == i1 && hit.x == j1 && hit.endZ == i2 && hit.endX == j2)
            return hit.data;
        var data = owner.previewTask(() -> owner.forPreview(seed).getCoarseSlice(i1, j1, i2, j2));
        owner.lastCoarse = new Coarse(seed, i1, j1, i2, j2, data);
        return data;
    }

    // A worker samples the same chunk thousands of times. Avoid looking up the
    // shared LRU on every block. A weak reference cannot pin an evicted region.
    private record LastTile(int z, int x, WeakReference<HeightmapData> data) {}
    private final ThreadLocal<LastTile> lastTile = new ThreadLocal<>();
    private final int tileSize = TerrainDiffusionConfig.tileSize();

    public HeightmapData tileAt(int blockX, int blockZ) {
        int mask = -tileSize; // tileSize is a power of two, including for negative positions
        int x = blockX & mask;
        int z = blockZ & mask;
        LastTile previous = lastTile.get();
        if (previous != null && previous.x == x && previous.z == z) {
            var data = previous.data.get();
            if (data != null) return data;
        }
        var data = fetchHeightmap(z, x, z + tileSize, x + tileSize);
        lastTile.set(new LastTile(z, x, new WeakReference<>(data)));
        return data;
    }

    public int heightAt(int blockX, int blockZ) {
        int mask = tileSize - 1;
        var tile = tileAt(blockX, blockZ);
        int row = blockZ & mask, col = blockX & mask;
        return HeightConverter.convertToMinecraftHeight(tile.heightmap[row][col], scale);
    }

    /** First non-solid block. Only wet channel columns can replace surface material. */
    public int bedAt(int x, int z) {
        int mask = tileSize - 1;
        var tile = tileAt(x,z);
        int row=z & mask, col=x & mask, depth=tile.cut(row,col);
        return HeightConverter.convertToMinecraftHeight(tile.heightmap[row][col], scale) - depth;
    }

    public int fallAt(int x, int z) {
        int mask = this.tileSize - 1;
        return this.tileAt(x, z).fall(z & mask, x & mask);
    }

    public int surfaceWaterAt(int x, int z) {
        var tile = tileAt(x,z);
        int mask = tileSize - 1;
        int water = tile.water[z & mask][x & mask];
        return water == 0 && tile.heightmap[z & mask][x & mask] < 0 ? 62 : water;
    }

    public int waterAt(int x, int z) {
        return tileAt(x, z).water[z & (tileSize - 1)][x & (tileSize - 1)];
    }

    public short biomeAt(int blockX, int blockZ) {
        int mask = tileSize - 1;
        return tileAt(blockX, blockZ).biomeIds[blockZ & mask][blockX & mask];
    }

    public record LoadedTile(int x, int z, HeightmapData data) {}

    public java.util.List<LoadedTile> loadedTiles() {
        int size = TerrainDiffusionConfig.tileSize();
        return cache.entrySet().stream()
                .filter(entry -> entry.getValue().data.width == size && entry.getValue().data.height == size)
                .map(entry -> new LoadedTile(entry.getKey().j1, entry.getKey().i1, entry.getValue().data))
                .toList();
    }

    /** Block coordinates, Z first. A failed/interrupted waiter cannot remove a newer request. */
    public HeightmapData fetchHeightmap(int i1, int j1, int i2, int j2) {
        CacheKey key = new CacheKey(i1, j1, i2, j2);
        CacheEntry hit = cache.get(key);
        if (hit != null) {
            hit.lastAccessed.set(clock.incrementAndGet());
            return hit.data;
        }
        try {
            return enqueue(key).get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for terrain " + key, interrupted);
        } catch (ExecutionException failed) {
            throw new IllegalStateException("Terrain tile failed: " + key, failed.getCause());
        }
    }

    private CompletableFuture<HeightmapData> enqueue(CacheKey key) {
        return enqueue(key,true);
    }

    private CompletableFuture<HeightmapData> enqueue(CacheKey key,boolean required) {
        var request=new Request(required);
        // Promotion and background cancellation are atomic for this key.
        var prior=pending.compute(key,(k,current)->{
            if (current==null) return request;
            if (required) current.neededByGame=true;
            return current;
        });
        if (prior!=request) return prior;
        request.whenComplete((tile,failure)->pending.remove(key,request));
        if (!required && stopping) {
            pending.computeIfPresent(key,(k,r)->r==request && !r.neededByGame ? null:r);
            if (pending.get(key)!=request) {
                request.cancel(false);
                return request;
            }
        }
        int size=key.i2-key.i1;
        boolean persist=size==tileSize && size==key.j2-key.j1;
        READS.execute(()->{
            if (request.isDone()) return;
            try {
                checkActive();
                CacheEntry hit=cache.get(key);
                if (hit!=null) { request.complete(hit.data); return; }
                var saved=persist ? disk.read(key.i1,key.j1,size) : null;
                if (saved!=null) {
                    checkActive();
                    publish(key,saved);
                    request.complete(saved);
                } else {
                    INFERENCE_EXECUTOR.execute(()->{
                        if (request.isDone()) return;
                        checkpoint.set(()->{
                            if (request.isCancelled()) throw new CancellationException("Retired terrain request");
                        });
                        try {
                            var tile=compute(key);
                            if (request.complete(tile) && persist) WRITES.execute(()->disk.write(key.i1,key.j1,tile));
                        } catch (Throwable failure) {
                            request.completeExceptionally(failure);
                        } finally {
                            checkpoint.remove();
                        }
                    });
                }
            } catch (Throwable failure) {
                request.completeExceptionally(failure);
            }
        });
        return request;
    }

    private void checkActive() {
        var current=active;
        if (current==null || current.getNow(null)!=this)
            throw new CancellationException("This world has closed");
    }

    /** Defer submission, leaving the Minecraft executor available for
     * unrelated ready chunks. Never wait on the world initialization here. */
    public static <T> CompletableFuture<T> submitChunk(int x,int z,java.util.function.Supplier<T> action,Executor worker) {
        var owner=active;
        if (owner==null) return CompletableFuture.supplyAsync(action,worker);
        return owner.thenCompose(p->{
            int size=p.tileSize, tx=x & -size, tz=z & -size;
            var key=new CacheKey(tz,tx,tz+size,tx+size);
            var hit=p.cache.get(key);
            if (hit!=null) hit.lastAccessed.set(p.clock.incrementAndGet());
            var ready=hit==null ? p.enqueue(key) : CompletableFuture.completedFuture(hit.data);
            return ready.thenApplyAsync(tile->{
                p.checkActive();
                p.lastTile.set(new LastTile(tz,tx,new WeakReference<>(tile)));
                return action.get();
            },worker);
        });
    }

    /** At most one speculative tile, only on an idle worker and adjacent to
     * known terrain. Actual chunk requests join its future via the normal path. */
    public static boolean prefetch(int x, int z) {
        var current = active;
        if (current == null || !current.isDone() || current.isCompletedExceptionally()
                || INFERENCE_EXECUTOR.getActiveCount() != 0 || !INFERENCE_EXECUTOR.getQueue().isEmpty()) return false;
        var provider = current.getNow(null);
        if (provider == null || provider.stopping || !provider.pending.isEmpty()) return false;
        int size = provider.tileSize;
        x &= -size;
        z &= -size;
        var key = new CacheKey(z, x, z + size, x + size);
        if (provider.cache.containsKey(key)) return false;
        for (int dz = -size; dz <= size; dz += size) for (int dx = -size; dx <= size; dx += size) {
            if (provider.cache.containsKey(new CacheKey(z+dz, x+dx, z+dz+size, x+dx+size))) {
                provider.enqueue(key,false);
                return true;
            }
        }
        return false;
    }

    private HeightmapData compute(CacheKey key) {
        checkActive();
        CacheEntry hit=cache.get(key);
        if (hit!=null) return hit.data;
        long start=System.nanoTime();
        var data=generate(pipeline,key);
        checkActive();
        publish(key,data);
        LOG.debug("Terrain {} ready in {} ms ({})",key,(System.nanoTime()-start)/1_000_000,
                OnnxModel.getResolvedInferenceProvider());
        return data;
    }

    // Disk hits and new generations may finish concurrently. Keep the
    // capacity check and eviction atomic without locking cache reads.
    private synchronized void publish(CacheKey key,HeightmapData data) {
        cache.put(key, new CacheEntry(data, new AtomicLong(clock.incrementAndGet())));
        int max = Math.min(MAX_CACHE_SIZE, TerrainDiffusionConfig.terrainCacheMiB() * 1024 * 1024 / (9 * tileSize * tileSize));
        int excess = cache.size() - Math.max(1, max);
        if (excess > 0) {
            cache.entrySet().stream().sorted(Comparator.comparingLong(e -> e.getValue().lastAccessed.get()))
                    .limit(excess).map(Map.Entry::getKey).forEach(cache::remove);
        }
    }

    // =========================================================================
    // Scale == 1: block coords == native pixel coords
    // =========================================================================

    private HeightmapData generate(WorldPipeline model, CacheKey key) {
        var terrain=model.terrain(scale, (tx,tz)->dryTerrain(model,tx,tz,tx+256,tz+256));
        var tile=key.j2-key.j1==256 && key.i2-key.i1==256 && (key.j1&255)==0 && (key.i1&255)==0
                ? terrain.tile(key.j1,key.i1) : dryTerrain(model,key.j1,key.i1,key.j2,key.i2);
        // Keep the pre-hydrology biome for future headwater queries, even if this
        // was the first tile requested by the explorer. Heights are immutable.
        var result=new HeightmapData(tile.heightmap,tile.biomeIds.clone(),tile.width,tile.height);
        for (int z=0;z<tile.height;z++) {
            result.biomeIds[z]=tile.biomeIds[z].clone();
            result.temperature[z]=tile.temperature[z];
        }
        Watershed.apply(model.getSeed(),scale,key.j1,key.i1,1,result,model::getCoarseSlice,
                null,nativeResolution/scale,terrain);
        return result;
    }

    private HeightmapData dryTerrain(WorldPipeline model, int x, int z, int endX, int endZ) {
        return scale == 1 ? handle1x(model,z,x,endZ,endX) : handleUpsampled(model,z,x,endZ,endX,scale);
    }

    private HeightmapData handle1x(WorldPipeline model, int i1, int j1, int i2, int j2) {
        int h = i2 - i1, w = j2 - j1;
        // A single padded inference replaces separate overlapping requests for slope and climate.
        var out = model.sample(i1 - 1, j1 - 1, i2 + 1, j2 + 1, true, 0);
        float[] elev = new float[h * w], climate = new float[4 * h * w];
        for (int r = 0; r < h; r++) {
            int from = (r + 1) * (w + 2) + 1;
            System.arraycopy(out.elevation(), from, elev, r * w, w);
            for (int ch = 0; ch < 4; ch++)
                System.arraycopy(out.climate(), ch * (h + 2) * (w + 2) + from, climate, (ch * h + r) * w, w);
        }
        short[] biomes = BiomeClassifier.classify(elev, climate, i1, j1, out.elevation(), h, w, nativeResolution);
        var tile = buildHeightmapData(elev, biomes, climate, h, w);
        return tile;
    }

    // Scale > 1: pipeline at native res → bilinear upsample to block res
    // =========================================================================

    private record Elevation(short[][] meters,float[] smooth,float[] padded,float[] climate) {}

    private HeightmapData handleUpsampled(WorldPipeline model, int i1, int j1, int i2, int j2, int scale) {
        Elevation field = upsample(model, i1, j1, i2, j2, scale);
        int h = i2 - i1;
        int w = j2 - j1;
        short[] ids = BiomeClassifier.classify(field.smooth, field.climate, i1, j1, field.padded, h, w, this.nativeResolution / scale);
        return assemble(field.meters, ids, field.climate, h, w);
    }

    private static Elevation upsample(WorldPipeline model, int i1, int j1, int i2, int j2, int scale) {
        int H = i2 - i1;
        int W = j2 - j1;
        int i1n = Math.floorDiv(i1, scale);
        int j1n = Math.floorDiv(j1, scale);
        int top = i1n - 2;
        int left = j1n - 2;
        int bottom = Math.ceilDiv(i2, scale) + 2;
        int right = Math.ceilDiv(j2, scale) + 2;
        WorldPipeline.Sample out = model.sample(top, left, bottom, right, true, 0);
        int cropI = 2 * scale + i1 - i1n * scale;
        int cropJ = 2 * scale + j1 - j1n * scale;
        float[] padded = resample(out.elevation(), bottom - top, right - left, cropI - 1, cropJ - 1, H + 2, W + 2, scale, 1);
        float[] climate = resample(out.climate(), bottom - top, right - left, cropI, cropJ, H, W, scale, 4);
        float[] smooth = new float[H * W];
        short[][] heights = new short[H][W];
        float nativeM = WorldPipelineModelConfig.nativeResolution();
        float pixel = nativeM / scale;
        float norm = 40.0F * pixel / nativeM;
        float ampC = 100.0F * pixel / nativeM;
        float ampF = 70.0F * pixel / nativeM;
        int stride = W + 2;

        for (int z = 0; z < H; z++) {
            for (int x = 0; x < W; x++) {
                int k = z * stride + x;
                float e = padded[k + stride + 1];
                smooth[z * W + x] = e;

                heights[z][x] = detailedHeight(padded,k,stride,e,j1+x,i1+z,norm,ampC,ampF);
            }
        }

        return new Elevation(heights, smooth, padded, climate);
    }

    private static float[] resample(float[] src, int rows, int cols, int y0, int x0,
                                    int height, int width, int scale, int channels) {
        float[] result = new float[channels * height * width];
        resampleInto(src,rows,cols,y0,x0,height,width,scale,channels,result);
        return result;
    }

    private static void resampleInto(float[] src,int rows,int cols,int y0,int x0,
                                     int height,int width,int scale,int channels,float[] result) {
        for (int y = 0; y < height; y++) {
            float fy = (y0 + y + 0.5f) / scale - 0.5f;
            int row = (int)fy;
            float wy = fy - row;
            for (int x = 0; x < width; x++) {
                float fx = (x0 + x + 0.5f) / scale - 0.5f;
                int col = (int)fx;
                float wx = fx - col;
                for (int ch = 0; ch < channels; ch++) {
                    int k = (ch * rows + row) * cols + col;
                    result[(ch * height + y) * width + x] = (1 - wy) * (1 - wx) * src[k]
                            + (1 - wy) * wx * src[k + 1] + wy * (1 - wx) * src[k + cols]
                            + wy * wx * src[k + cols + 1];
                }
            }
        }
    }

    private static short detailedHeight(float[] padded,int k,int stride,float e,int x,int z,
                                         float norm,float ampC,float ampF) {
        if (e >= 0.0F) {
            float dx = (
                    -padded[k]
                        + padded[k + 2]
                        - 2.0F * padded[k + stride]
                        + 2.0F * padded[k + stride + 2]
                        - padded[k + stride * 2]
                        + padded[k + stride * 2 + 2]
                )
                / 8.0F;
            float dy = (
                    -padded[k]
                        - 2.0F * padded[k + 1]
                        - padded[k + 2]
                        + padded[k + stride * 2]
                        + 2.0F * padded[k + stride * 2 + 1]
                        + padded[k + stride * 2 + 2]
                )
                / 8.0F;
            float sf = Math.min(1.0F, (float)Math.sqrt(dx * dx + dy * dy) / norm);
            sf = sf * sf * (float)Math.sqrt(sf);
            if (sf > 0.0F) {
                e = e + ELEV_NOISE_COARSE.GetNoise(x, z) * ampC * sf + ELEV_NOISE_FINE.GetNoise(x, z) * ampF * sf;
            }
        }

        return (short)Math.clamp((long)((int)Math.floor(e)), -32768, 32767);
    }

    /** Sample the exact same native field and Sobel neighbourhood as a
     * complete tile. Headwater surveys only classify candidate springs.
     * Each instance belongs to the single inference worker. */
    public static final class Probe {
        private final float[] elevation;
        // Rows are allocated only where the flow search actually visits.
        private final short[][] computed=new short[256][];
        private final java.util.BitSet valid=new java.util.BitSet();
        private final int scale,rows,cols,top,left;
        private final float pixel,norm,ampC,ampF;
        private final float[] padded=new float[9], center=new float[1], climate=new float[4];

        public Probe(WorldPipeline model,int x,int z,int scale) {
            this.scale=scale;
            int border=scale==1?1:2;
            int tx=Math.floorDiv(x,scale)-border, tz=Math.floorDiv(z,scale)-border;
            int endX=Math.ceilDiv(x+256,scale)+border, endZ=Math.ceilDiv(z+256,scale)+border;
            this.left=tx*scale;
            this.top=tz*scale;
            this.cols=endX-tx;
            this.rows=endZ-tz;
            elevation=model.sample(tz,tx,endZ,endX,false,0).elevation();
            float nativeM=WorldPipelineModelConfig.nativeResolution();
            pixel=nativeM/scale;
            norm=40f*pixel/nativeM;
            ampC=100f*pixel/nativeM;
            ampF=70f*pixel/nativeM;
        }

        private void patch(int x,int z) {
            if (scale==1) {
                for (int i=0;i<3;i++) System.arraycopy(elevation,(z-top+i-1)*cols+x-left-1,padded,3*i,3);
            } else {
                resampleInto(elevation,rows,cols,z-top-1,x-left-1,3,3,scale,1,padded);
            }
        }

        // A bilinear value lies between the four native samples. Both
        // FBm layers are bounded by one and the slope factor by [0,1].
        // Inside a deep lake we can prove submersion without computing
        // the Sobel patch or the five Perlin octaves. Near shore always
        // use the exact same height as terrain and chunk generation.
        public boolean submerged(int x,int z,int line) {
            int row=(int)((z-top+0.5f)/scale-0.5f);
            int col=(int)((x-left+0.5f)/scale-0.5f);
            int k=row*cols+col;
            float upper=Math.max(Math.max(elevation[k],elevation[k+1]),
                    Math.max(elevation[k+cols],elevation[k+cols+1]));
            if (upper+ampC+ampF+2 < (line-62)*pixel) return true;
            return com.github.xandergos.terraindiffusionmc.world.HeightConverter
                    .convertAtResolution(meters(x,z),pixel)<=line;
        }

        public short meters(int x,int z) {
            if (scale==1) return (short)Math.clamp((int)Math.floor(elevation[(z-top)*cols+x-left]),-32768,32767);
            int i=z&255, j=x&255, index=i*256+j;
            short[] row=computed[i];
            if (row!=null && valid.get(index)) return row[j];
            if (row==null) computed[i]=row=new short[256];
            patch(x,z);
            row[j]=detailedHeight(padded,0,3,padded[4],x,z,norm,ampC,ampF);
            valid.set(index);
            return row[j];
        }

        public float[] climate(WorldPipeline model) {
            int tz=top/scale,tx=left/scale;
            return model.computeClimate(tz,tx,tz+rows,tx+cols,elevation,rows,cols);
        }

        public WaterTerrain.Climate at(int x,int z,float[] source) {
            patch(x,z);
            center[0]=padded[4];
            if (scale==1) {
                for (int i=0;i<4;i++) climate[i]=source[(i*rows+z-top)*cols+x-left];
            } else {
                resampleInto(source,rows,cols,z-top,x-left,1,1,scale,4,climate);
            }
            short id=BiomeClassifier.classify(center,climate,z,x,padded,1,1,pixel)[0];
            return new WaterTerrain.Climate(id,(short)Math.clamp(Math.round(climate[0]*100f),-32768,32767));
        }
    }

    static HeightmapData buildHeightmapData(float[] elevFlat, short[] biomeFlat, float[] climate, int H, int W) {
        return assemble(meters(elevFlat, H, W, W, 0), biomeFlat, climate, H, W);
    }

    private static short[][] meters(float[] elev, int h, int w, int stride, int offset) {
        short[][] result = new short[h][w];

        for (int z = 0; z < h; z++) {
            for (int x = 0; x < w; x++) {
                result[z][x] = (short)Math.clamp((long)((int)Math.floor(elev[offset + z * stride + x])), -32768, 32767);
            }
        }

        return result;
    }

    private static HeightmapData assemble(short[][] heightmap, short[] biomeFlat, float[] climate, int H, int W) {
        short[][] biomeIds = new short[H][W];

        for (int z = 0; z < H; z++) {
            System.arraycopy(biomeFlat, z * W, biomeIds[z], 0, W);
        }

        HeightmapData data = new HeightmapData(heightmap, biomeIds, W, H);

        for (int r = 0; r < H; r++) {
            for (int x = 0; x < W; x++) {
                data.temperature[r][x] = (short)Math.clamp((long)Math.round(climate[r * W + x] * 100.0F), -32768, 32767);
            }
        }

        return data;
    }

}
