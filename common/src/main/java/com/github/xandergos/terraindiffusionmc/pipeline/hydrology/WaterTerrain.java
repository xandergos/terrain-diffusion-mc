package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.pipeline.WorldPipeline;
import com.github.xandergos.terraindiffusionmc.world.HeightConverter;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Supplier;

public final class WaterTerrain {
    private final WaterTerrain.Sample sample;
    private final WorldPipeline model;
    private final LinkedHashMap<Long,LocalTerrainProvider.Probe> probes=new LinkedHashMap<>(16,0.75f,true);
    private final LinkedHashMap<Long,float[]> climates=new LinkedHashMap<>(16,0.75f,true);
    private final LinkedHashMap<Long, short[]> surveys = new LinkedHashMap<>(128, 0.75F, true);
    private long heightKey = Long.MIN_VALUE;
    private short[][] height;
    private LocalTerrainProvider.Probe recent;
    private final WaterTerrain.Read read;
    private final WaterTerrain.Basins basins;
    private final int scale;
    private final float resolution;
    private final LinkedHashMap<Long, LocalTerrainProvider.HeightmapData> tiles = new LinkedHashMap<>(64, 0.75F, true);
    private final LinkedHashMap<LakeBasin.Site, WaterTerrain.Lake> lakes = new LinkedHashMap<>(16, 0.75F, true);
    static final int OUTLET = -1;
    static final int TRUNK = -2;
    static final int LOCAL_OUTLET = Integer.MIN_VALUE;
    private final LinkedHashMap<Long, Headwaters> heads = new LinkedHashMap<>(64, 0.75F, true);
    private final LinkedHashMap<WaterTerrain.Source, RiverRoute> paths = new LinkedHashMap<>(64, 0.75F, true);
    private static final int PATH_BUDGET=10*1024*1024;
    private int pathBytes;
    private int words;
    private long last = Long.MIN_VALUE;
    private LocalTerrainProvider.HeightmapData cached;
    private final LinkedHashMap<Long, List<WaterTerrain.Lake>> bowls = new LinkedHashMap<>(32, 0.75F, true);
    private int bowlWords;

    Headwaters survey(int x, int z, double rain) {
        long k = RiverRoute.key(x, z);
        Headwaters result = this.heads.get(k);
        if (result == null) {
            result = Headwaters.survey(this, x * 128 * this.scale, z * 128 * this.scale, this.scale, rain);
            if (this.heads.size() >= 128) {
                this.heads.pollFirstEntry();
            }

            this.heads.put(k, result);
        }

        return result;
    }

    RiverRoute route(WaterTerrain.Source source, Supplier<RiverRoute> build) {
        RiverRoute path = this.paths.get(source);
        if (path != null) {
            return path;
        } else {
            path = build.get();
            this.paths.put(source, path);
            pathBytes+=path.weight();
            while ((pathBytes>PATH_BUDGET || paths.size()>512) && paths.size()>1) {
                pathBytes-=paths.pollFirstEntry().getValue().weight();
            }
            return path;
        }
    }

    WaterTerrain(int scale, float resolution, WaterTerrain.Read read, WaterTerrain.Basins basins) {
        this(scale, resolution, read, basins, null, null);
    }

    public WaterTerrain(int scale, float resolution, WaterTerrain.Read read, WaterTerrain.Basins basins,
                        WaterTerrain.Sample sample, WorldPipeline model) {
        this.model=model;
        this.sample = sample;
        this.scale = scale;
        this.resolution = resolution;
        this.read = read;
        this.basins = basins;
    }

    private static long key(int x, int z) {
        return (long)(x >> 8) << 32 | z >> 8 & 4294967295L;
    }

    public LocalTerrainProvider.HeightmapData tile(int x, int z) {
        long k = key(x, z);
        if (this.last != k) {
            LocalTerrainProvider.HeightmapData a = this.tiles.get(k);
            if (a == null) {
                a = this.read.read(x & -256, z & -256);
                this.tiles.put(k, a);
                if (this.tiles.size() > 12) {
                    this.tiles.remove(this.tiles.keySet().iterator().next());
                }
            }

            this.cached = a;
            this.last = k;
        }

        return this.cached;
    }

    long worldSeed(long fallback) { return model==null ? fallback : model.getSeed(); }

    boolean hasBasins() { return basins!=null; }

    float resolution() {
        return this.resolution;
    }

    short meters(int x, int z) {
        if (model==null) return tile(x,z).heightmap[z&255][x&255];
        locate(x,z);
        return height!=null ? height[z&255][x&255] : recent.meters(x,z);
    }

    private void locate(int x,int z) {
        long k=key(x,z);
        if (heightKey!=k) {
            var full=tiles.get(k);
            height=full==null ? null : full.heightmap;
            recent=full==null ? probe(x,z) : null;
            heightKey=k;
        }
    }

    private boolean submerged(int x,int z,int line) {
        if (model==null || scale==1) return ground(x,z)<=line;
        locate(x,z);
        return height==null ? recent.submerged(x,z,line)
                : HeightConverter.convertAtResolution(height[z&255][x&255],resolution)<=line;
    }

    short[] surveyHeights(int u, int v) {
        long k = RiverRoute.key(u, v);
        short[] coarse = this.surveys.get(k);
        if (coarse == null) {
            coarse = new short[4096];
            float[] data = this.sample == null ? null : this.sample.read(u * 128, v * 128);

            for (int z = 0; z < 64; z++) {
                for (int x = 0; x < 64; x++) {
                    int i = z * 2 * 128 + x * 2;
                    coarse[z * 64 + x] = data == null
                        ? this.meters((128 * u + 2 * x + 1) * this.scale, (128 * v + 2 * z + 1) * this.scale)
                        : (short)Math.floor(0.25F * (data[i] + data[i + 1] + data[i + 128] + data[i + 129]));
                }
            }

            if (this.surveys.size() >= 384) {
                this.surveys.pollFirstEntry();
            }

            this.surveys.put(k, coarse);
        }

        return coarse;
    }

    private LocalTerrainProvider.Probe probe(int x,int z) {
        long k=key(x,z);
        var field=probes.get(k);
        if (field==null) {
            field=new LocalTerrainProvider.Probe(model,x&-256,z&-256,scale);
            // A native tile with 256² samples takes 260 KiB at scale 1.
            // At higher scales only queried blocks acquire a detailed height.
            if (probes.size()>=(scale==1?40:scale==2?56:72)) probes.pollFirstEntry();
            probes.put(k,field);
        }
        return field;
    }

    public record Climate(short biome,short temperature) {}

    Climate climate(int x,int z) {
        var t=model==null ? tile(x,z) : tiles.get(key(x,z));
        if (t!=null) return new Climate(t.biomeIds[z&255][x&255],t.temperature[z&255][x&255]);
        var field=probe(x,z);
        long k=key(x,z);
        var data=climates.get(k);
        if (data==null) {
            data=field.climate(model);
            if (climates.size()>=Math.min(16,3*scale*scale)) climates.pollFirstEntry();
            climates.put(k,data);
        }
        return field.at(x,z,data);
    }

    int ground(int x, int z) {
        return HeightConverter.convertAtResolution(this.meters(x, z), this.resolution);
    }

    // A neighbouring route can query a high ridge in the same search
    // window as a very large lowland lake. Keep the much cheaper survey
    // until a query actually descends to a possible water level.
    private final LinkedHashMap<LakeBasin.Site,LakeBasin> estimates = new LinkedHashMap<>(64,0.75f,true);

    private LakeBasin estimate(LakeBasin.Site site,double x,double z,double fullness) {
        LakeBasin basin=estimates.get(site);
        if (basin==null) {
            basin=basins.get(site,x/scale,z/scale,fullness);
            if (estimates.size()>=48) estimates.pollFirstEntry();
            estimates.put(site,basin);
        }
        return basin;
    }

    int highestWater(LakeBasin.Site site,double x,double z,double fullness) {
        var known=lakes.get(site);
        if (known!=null) return known.line;
        if (basins==null) return 0;
        var basin=estimate(site,x,z,fullness);
        int level=HeightConverter.convertAtResolution(basin.level,resolution)-1;
        if (level<=62) return 0;
        // refine() may search two extra vertical blocks on open sites.
        return Math.min(1966,level+(site.broadOnly()?2:0));
    }

    WaterTerrain.Lake lake(LakeBasin.Site site, double x, double z, double fullness, int ceiling) {
        WaterTerrain.Lake cached = this.lakes.get(site);
        if (cached != null) {
            return cached;
        } else if (this.basins == null) {
            return new WaterTerrain.Lake(0, 0, 0, 0, new BitSet(), null);
        } else {
            LakeBasin basin = estimate(site,x,z,fullness);
            WaterTerrain.Lake result = this.refine(site, basin, ceiling,
                    site.broadOnly() && LakeBasin.retains(fullness));
            this.words = this.words + result.cells.size() / 64;
            this.lakes.put(site, result);

            while ((this.words > 1572864 || this.lakes.size() > 32) && this.lakes.size() > 1) {
                this.words = this.words - this.lakes.remove(this.lakes.keySet().iterator().next()).cells.size() / 64;
            }

            return result;
        }
    }

    private WaterTerrain.Lake refine(LakeBasin.Site site, LakeBasin basin, int ceiling, boolean retained) {
        int cell = 256 * this.scale;
        int rim=site.broadOnly() ? 1 : 2;
        int side=(2*rim+1)*cell;
        int left=(site.x()-rim)*cell;
        int top=(site.z()-rim)*cell;
        WaterTerrain.Lake empty = new WaterTerrain.Lake(left, top, side, 0, new BitSet(), basin);
        int limit = Math.min(ceiling, HeightConverter.convertAtResolution(basin.level, this.resolution) - 1);
        if (limit > 62 && limit <= 1966) {
            int cx = (int)(basin.x(basin.length() - 1) * this.scale);
            int cz = (int)(basin.z(basin.length() - 1) * this.scale);
            if (site.broadOnly() && !retained) limit=Math.min(1966,limit+2);
            int low = Integer.MAX_VALUE;
            int start = -1;
            int r = 8 * this.scale;

            for (int z = cz - r; z <= cz + r; z++) {
                for (int x = cx - r; x <= cx + r; x++) {
                    int floor = this.ground(x, z);
                    if (floor < low) {
                        low = floor;
                        start = (z - top) * side + x - left;
                    }
                }
            }

            if (low<=62) return empty;
            // Reserve a complete dry contour between an under-supplied
            // lake and the lowest spill. If detailed relief opens a gap,
            // lower the whole surface instead of damming the gap.
            var result=closedContour(left,top,side,start,low,retained ? Math.min(1966,limit+1) : limit,empty);
            if (retained && result.line>low) {
                var wet=flood(left,top,side,start,result.line-1);
                result=new Lake(left,top,side,result.line-1,wet,basin);
            }
            int minArea=retained ? Math.max(16384,3000*scale*scale) : 1536*scale*scale;
            if (site.broadOnly() && (result.line<=low || result.cells.cardinality()<minArea)) return empty;
            return result.line>0 ? result.withCatchment(basin.catchment).compact() : empty;
        } else {
            return empty;
        }
    }

    WaterTerrain.Lake localLake(int left, int top, int side, int x, int z, int ceiling) {
        int low = Integer.MAX_VALUE;
        int start = -1;

        for (int v = z - 2 * this.scale; v <= z + 2 * this.scale; v++) {
            for (int u = x - 2 * this.scale; u <= x + 2 * this.scale; u++) {
                int h = this.ground(u, v);
                if (h < low) {
                    low = h;
                    start = (v - top) * side + u - left;
                }
            }
        }

        if (low <= 62) {
            return null;
        } else {
            WaterTerrain.Lake body = this.closedContour(
                left, top, side, start, low, Math.min(1966, ceiling), new WaterTerrain.Lake(left, top, side, 0, new BitSet(), null)
            );
            int area = body.cells.cardinality();
            return body.line > low && area >= 24 * this.scale * this.scale && area <= side * side / 5 ? body : null;
        }
    }

    List<WaterTerrain.Lake> bowls(int u, int v, double rain) {
        long k = RiverRoute.key(u, v);
        List<WaterTerrain.Lake> bodies = this.bowls.get(k);
        if (bodies == null) {
            bodies = SpillBasins.find(this, u, v, this.scale, rain);
            this.bowls.put(k, bodies);

            for (WaterTerrain.Lake body : bodies) {
                this.bowlWords = this.bowlWords + body.cells.size() / 64;
            }

            while ((this.bowlWords > 786432 || this.bowls.size() > 288) && this.bowls.size() > 1) {
                for (WaterTerrain.Lake body : this.bowls.pollFirstEntry().getValue()) {
                    this.bowlWords = this.bowlWords - body.cells.size() / 64;
                }
            }
        }

        return bodies;
    }

    WaterTerrain.Lake bowl(int left, int top, int side, int x, int z, int ceiling) {
        int low = Integer.MAX_VALUE;
        int start = -1;

        for (int v = z - 3 * this.scale; v <= z + 3 * this.scale; v++) {
            for (int u = x - 3 * this.scale; u <= x + 3 * this.scale; u++) {
                int h = this.ground(u, v);
                if (h < low) {
                    low = h;
                    start = (v - top) * side + u - left;
                }
            }
        }

        if (low > 62 && ceiling >= low) {
            WaterTerrain.Lake body = this.closedContour(
                left, top, side, start, low, Math.min(1966, ceiling), new WaterTerrain.Lake(left, top, side, 0, new BitSet(), null)
            );
            if (body.line>=low && body.cells.cardinality()>=(low>62+850/resolution ? 6 : 14)*scale*scale) {
                return body.compact();
            } else {
                return null;
            }
        } else {
            return null;
        }
    }

    private WaterTerrain.Lake closedContour(int left, int top, int side, int start, int low, int limit, WaterTerrain.Lake empty) {
        LakeBasin basin = empty.basin;
        int lo = Math.max(63, low);
        int hi = limit;
        int line = limit;

        WaterTerrain.Lake best;
        for (best = empty; lo <= hi; line = lo + hi >>> 1) {
            BitSet fill = this.flood(left, top, side, start, line);
            if (fill != null) {
                best = new WaterTerrain.Lake(left, top, side, line, fill, basin);
                lo = line + 1;
            } else {
                hi = line - 1;
            }
        }

        return best;
    }

    private BitSet flood(int left, int top, int side, int start, int line) {
        BitSet wet = new BitSet();
        // Flood a horizontal run at a time. Queue one seed per adjacent
        // run, including overhangs around dry islands. Touching an outer
        // edge still disqualifies the entire contour.
        var queue=new it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue(256);
        queue.enqueue(start);
        while (!queue.isEmpty()) {
            int i=queue.dequeueInt();
            if (wet.get(i)) continue;
            int row=i/side, x=i%side, z=top+row;
            if (row==0 || row==side-1) return null;
            int a=x,b=x;
            while (a>0 && submerged(left+a-1,z,line)) a--;
            while (b+1<side && submerged(left+b+1,z,line)) b++;
            if (a==0 || b==side-1) return null;
            wet.set(row*side+a,row*side+b+1);
            for (int d=-1;d<=1;d+=2) {
                int next=(row+d)*side;
                boolean running=false;
                for (int u=a;u<=b;u++) {
                    if (wet.get(next+u)) {
                        u=Math.min(b,wet.nextClearBit(next+u)-next-1);
                        running=false;
                    } else if (submerged(left+u,z+d,line)) {
                        if (!running) queue.enqueue(next+u);
                        running=true;
                    } else running=false;
                }
            }
        }
        return wet;
    }

    @FunctionalInterface
    public interface Basins {
        LakeBasin get(LakeBasin.Site site, double x, double z, double fullness);
    }

    record Lake(int x, int z, int side, int line, BitSet cells, LakeBasin basin,double catchment) {
        Lake(int x,int z,int side,int line,BitSet cells,LakeBasin basin) {
            this(x,z,side,line,cells,basin,0);
        }

        Lake withCatchment(double area) {
            return new Lake(x,z,side,line,cells,basin,area);
        }

        // A basin's search window is not its shoreline. Tighten the
        // spatial index once, including a one-column rim for sill tests.
        Lake compact() {
            int minX=side,maxX=0,minZ=cells.nextSetBit(0)/side,maxZ=(cells.length()-1)/side;
            for (int z=minZ;z<=maxZ;z++) {
                int row=z*side;
                minX=Math.min(minX,cells.nextSetBit(row)-row);
                maxX=Math.max(maxX,cells.previousSetBit(row+side-1)-row);
            }
            int width=Math.max(maxX-minX,maxZ-minZ)+3;
            var dst=new BitSet();
            for (int z=minZ;z<=maxZ;z++) {
                int row=z*side,end=row+maxX,offset=(z-minZ+1)*width+1-minX-row;
                for (int k=cells.nextSetBit(row+minX);k>=0 && k<=end;) {
                    int next=cells.nextClearBit(k);
                    dst.set(k+offset,next+offset);
                    k=cells.nextSetBit(next);
                }
            }
            return new Lake(x+minX-1,z+minZ-1,width,line,dst,basin,catchment);
        }

        boolean contains(int gx, int gz) {
            int dx = gx - this.x;
            int dz = gz - this.z;
            return dx >= 0 && dz >= 0 && dx < this.side && dz < this.side && this.cells.get(dz * this.side + dx);
        }
    }

    @FunctionalInterface
    public interface Read {
        LocalTerrainProvider.HeightmapData read(int x, int z);
    }

    @FunctionalInterface
    public interface Sample {
        float[] read(int x, int z);
    }

    record Source(int cellX, int cellZ, int inlet) {
    }
}
