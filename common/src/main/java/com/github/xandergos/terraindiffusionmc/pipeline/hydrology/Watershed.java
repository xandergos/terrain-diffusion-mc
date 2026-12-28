package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import com.github.xandergos.terraindiffusionmc.pipeline.biome.BiomeCatalog;
import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.github.xandergos.terraindiffusionmc.world.HeightConverter;
import java.util.PriorityQueue;
import static com.github.xandergos.terraindiffusionmc.pipeline.hydrology.Drainage.unit;

/** Paint water into an independent material layer. The decoded DEM is read-only. */
public final class Watershed {
    @FunctionalInterface public interface Field { FloatTensor read(int z, int x, int endZ, int endX); }
    public static final int HALO = Drainage.HALO;
    private static final int RIM = 5;
    private final int scale, cell, x0, z0, x1, z1, step;
    private final HeightmapData tile;
    private final ValleyField valleys;
    private final Drainage g;
    private final WaterTerrain terrain;
    private final float resolution;
    private final float[] distance;

    static void apply(long seed, int scale, int x, int z, int step, HeightmapData tile, Field source) {
        apply(seed, scale, x, z, step, tile, source, null);
    }

    static void apply(long seed, int scale, int x, int z, int step, HeightmapData tile, Field source, ValleyField valleys) {
        apply(seed, scale, x, z, step, tile, source, valleys, 30f / scale, null);
    }

    public static void apply(long seed, int scale, int x, int z, int step, HeightmapData tile, Field source,
                      ValleyField valleys, float resolution, WaterTerrain terrain) {
        new Watershed(seed, scale, x, z, step, tile, source, valleys, resolution, terrain).render();
    }

    private Watershed(long seed, int scale, int x, int z, int step, HeightmapData tile, Field source, ValleyField valleys,
                      float resolution, WaterTerrain terrain) {
        this.terrain = terrain;
        this.resolution = resolution;
        this.valleys = valleys;
        this.scale = scale;
        this.cell = 256 * scale;
        this.tile = tile;
        this.step = step;
        this.x0 = x;
        this.z0 = z;
        x1 = x + (tile.width - 1) * step;
        z1 = z + (tile.height - 1) * step;
        int left = Math.floorDiv(x, cell) - HALO, top = Math.floorDiv(z, cell) - HALO;
        int right = Math.floorDiv(x1, cell) + HALO + 1, bottom = Math.floorDiv(z1, cell) + HALO + 1;
        g = new Drainage(seed, scale, left, top, right - left, bottom - top, source.read(top, left, bottom, right));
        if (terrain!=null) {
            distance=null;
            return;
        }
        distance=new float[tile.height*tile.width];
        java.util.Arrays.fill(distance,Float.POSITIVE_INFINITY);
    }

    private static double mix(double a, double b, double t) { return a + (b - a) * t; }
    private static double smooth(double t) { return t * t * (3 - 2 * t); }
    private static double wave(long key, double t) {
        int i = (int)Math.floor(t);
        return mix(unit(key + i), unit(key + i + 1), smooth(t - i));
    }

    private void render() {
        if (terrain!=null) {
            new RiverNetwork(g,terrain).render(tile,x0,z0);
            return;
        }
        // Regional biome preview only. At this zoom there is no decoded DEM.
        for (int z = HALO - RIM - 1; z < g.rows - HALO + RIM + 1; z++)
            for (int x = HALO - RIM - 1; x < g.cols - HALO + RIM + 1; x++) {
                int i = z * g.cols + x;
                if (g.strands[i] != 0 || g.mean[i] <= 0) continue;
                basin(i);
            }
        for (int z = HALO - 2; z < g.rows - HALO + 2; z++)
            for (int x = HALO - 2; x < g.cols - HALO + 2; x++) {
                int i = z * g.cols + x;
                if (!g.wet[i]) continue;
                if (g.strands[i]==0) continue;
                for (int bits = g.strands[i]; bits != 0; bits &= bits-1) {
                    int d = Integer.numberOfTrailingZeros(bits), j = i + g.delta[d];
                    if (Math.min(g.px[i],g.px[j]) > x1 + cell || Math.max(g.px[i],g.px[j]) < x0 - cell ||
                            Math.min(g.pz[i],g.pz[j]) > z1 + cell || Math.max(g.pz[i],g.pz[j]) < z0 - cell) continue;
                    channel(i,j,d);
                }
            }
    }

    private record Rim(int index, double height) implements Comparable<Rim> {
        public int compareTo(Rim r) { return Double.compare(height, r.height); }
    }

    private double pass(int j) {
        return g.low[j] + Math.min(175, 0.53 * (g.mean[j] - g.low[j]));
    }

    /** Lowest reachable saddle on a route to lower ground or out of this basin. */
    private double spill(int sink) {
        var queue = new PriorityQueue<Rim>();
        boolean[] visited = new boolean[g.low.length];
        queue.add(new Rim(sink, pass(sink)));
        visited[sink] = true;
        while (!queue.isEmpty()) {
            var q = queue.remove();
            int i = q.index;
            int radius = Math.max(Math.abs(i % g.cols - sink % g.cols), Math.abs(i / g.cols - sink / g.cols));
            if (radius == RIM || g.head[i] < g.head[sink]) return q.height;
            for (int d : g.delta) {
                int j = i + d;
                if (visited[j]) continue;
                visited[j] = true;
                queue.add(new Rim(j, Math.max(pass(j), q.height)));
            }
        }
        return pass(sink);
    }

    // Only the connected depression below this saddle can hold water. Do not
    // project a disc across a divide or invent an embankment at the boundary.
    private boolean[] connected(int sink, double level) {
        boolean[] wet = new boolean[g.low.length];
        int[] queue = new int[(RIM * 2 + 1) * (RIM * 2 + 1)];
        int head = 0, tail = 0;
        queue[tail++] = sink;
        wet[sink] = true;
        while (head < tail) {
            int i = queue[head++];
            for (int d : g.delta) {
                int j = i + d;
                if (wet[j] || g.mean[j] <= 0 || pass(j) > level) continue;
                if (Math.abs(j % g.cols - sink % g.cols) >= RIM || Math.abs(j / g.cols - sink / g.cols) >= RIM) continue;
                wet[j] = true;
                queue[tail++] = j;
            }
        }
        return wet;
    }

    private double membership(boolean[] wet, double x, double z) {
        int col = (int)Math.floor(x), row = (int)Math.floor(z), k = row * g.cols + col;
        double u = smooth(x - col), v = smooth(z - row);
        double north = mix(wet[k] ? 1 : 0, wet[k+1] ? 1 : 0, u);
        double south = mix(wet[k+g.cols] ? 1 : 0, wet[k+g.cols+1] ? 1 : 0, u);
        return mix(north, south, v);
    }

    private double fullness(int i) {
        return Math.clamp(0.64 + 0.16 * g.rain[i] + 0.046 * Math.log1p(g.flow[i]), 0.66, 0.985);
    }

    private boolean near(double x,double z,double margin) {
        return x>=x0-margin && x<=x1+margin && z>=z0-margin && z<=z1+margin;
    }

    private void basin(int i) {
        double bottom = Math.max(0, g.low[i]);
        double sill = spill(i);
        if (sill <= bottom) return;
        double fullness = fullness(i);
        double level = Math.min(bottom + 315, mix(bottom, sill, fullness));
        int line = HeightConverter.convertAtResolution((short)level, resolution) - 1;
        if (line <= 62 || line > 1966) return;
        boolean[] wet = connected(i, level);
        int minX = Math.max(0, ((i % g.cols + g.left - RIM) * cell - x0) / step);
        int maxX = Math.min(tile.width - 1, ((i % g.cols + g.left + RIM + 1) * cell - x0) / step);
        int minZ = Math.max(0, ((i / g.cols + g.top - RIM) * cell - z0) / step);
        int maxZ = Math.min(tile.height - 1, ((i / g.cols + g.top + RIM + 1) * cell - z0) / step);
        for (int z = minZ; z <= maxZ; z++) for (int x = minX; x <= maxX; x++) {
            short raw = tile.heightmap[z][x];
            if (raw >= level || tile.water[z][x] >= line) continue;
            int land = HeightConverter.convertAtResolution(raw, resolution);
            if (land > line) continue;
            double u = (x0 + x * step) / (double)cell - g.left - 0.5;
            double v = (z0 + z * step) / (double)cell - g.top - 0.5;
            double near = membership(wet, u, v);
            if (near < 0.5 || (raw < 0 && near < 0.82)) continue;
            paint(x, z, line, 0);
        }
    }

    private double radius(double runoff) {
        return Math.clamp(0.77 + (Math.sqrt(runoff) - 1.05) * 1.87 * Math.sqrt(scale), 0.77, 18 * Math.sqrt(scale));
    }

    private void channel(int i, int j, int direction) {
        double visibleFlow=0;
        for (int bits=g.strands[i];bits!=0;bits&=bits-1)
            visibleFlow+=g.fraction[8*i+Integer.numberOfTrailingZeros(bits)];
        double share=g.fraction[8*i+direction]/visibleFlow;
        long key = g.key(i) ^ Long.rotateLeft(g.key(j), 17);
        double dx = g.px[j] - g.px[i], dz = g.pz[j] - g.pz[i], length = Math.hypot(dx,dz);
        double nx = -dz / length, nz = dx / length;
        double q = g.flow[i] * share;
        double r0 = g.inflow[i] == 0 ? 0.79 : radius(q);
        double r1 = radius(Math.max(q, Math.min(g.flow[j], q * 1.44 + 0.6)));
        double slope = (g.head[i] - Math.max(0,g.head[j])) / (resolution * length);
        double relief = (g.mean[i] - g.low[i] + g.mean[j] - g.low[j]) * 0.5;
        double freedom = Math.clamp(1.09 - slope * 4.1 - relief / 1530, 0.14, 1);
        double width = r0 + r1;
        double wavelength = Math.max(32 * Math.sqrt(scale), width * (12 + 2 * unit(key + 44)));
        double amp = Math.min(0.16 * length, wavelength * (0.18 + 0.068 * unit(key + 45))) * freedom;
        double phase = Math.PI * unit(key + 97);
        int n = Math.max(32, (int)Math.ceil(length / Math.min(wavelength / 24, 3.2 * scale)));
        double[] x = new double[n+1], z = new double[n+1], r = new double[n+1];
        double[] bendWeight=new double[n+1];
        boolean visible=false;
        for (int k = 0; k <= n; k++) {
            double t = (double)k / n, h = smooth(t);
            double a = length * t * (1-t) * (1-t), b = length * (1-t) * t * t;
            double env = smooth(Math.min(1, Math.min(t, 1-t) * 5.2));
            double varying = wave(key + 18, t * 3.9);
            double localWidth = mix(r0, r1, h);
            double waveLengthHere = Math.max(0.65, 2 * localWidth / width);
            phase += 2 * Math.PI * length / (n * wavelength * waveLengthHere)
                    * (0.95 + 0.38 * wave(key + 531, t * 7.6));
            double theta = phase + 0.43 * varying;
            double sine = Math.sin(theta);
            double bend = env * (amp * (sine + 0.12 * Math.sin(2 * theta + varying)) *
                    (1 + 0.34 * wave(key + 126, t * 5.1)) + freedom * length * 0.064 * wave(key + 75, t * 3.1));
            double skew = -env * amp * 0.26 * Math.sin(2 * theta + 0.45 * varying);
            x[k] = g.px[i] + dx*h + g.tangentX[i]*a - g.tangentX[j]*b + nx*bend + nz*skew;
            z[k] = g.pz[i] + dz*h + g.tangentZ[i]*a - g.tangentZ[j]*b + nz*bend - nx*skew;
            r[k] = localWidth * (1 + env * 0.17 * wave(key+29,t*11));
            bendWeight[k]=sine*env;
            visible|=near(x[k],z[k],cell*0.40+r[k]);
        }
        if (!visible) return;
        double start = 62 + Math.max(0,g.head[i])/resolution;
        double end = 62 + Math.max(0,g.head[j])/resolution;
        for (int k=1;k<=n;k++)
            reach(x[k-1],z[k-1],x[k],z[k],r[k-1],r[k],bendWeight[k],
                    mix(start,end,(k-1.0)/n),mix(start,end,(double)k/n));
    }

    private void reach(double ax, double az, double bx, double bz, double ra, double rb, double bend, double start, double end) {
        double pad = Math.max(Math.max(ra,rb), step) + (valleys == null ? 8 * step : 18 * scale);
        int rim=0;
        int xMin = Math.max(-rim, (int)Math.ceil((Math.min(ax, bx) - pad - x0) / step));
        int zMin = Math.max(-rim, (int)Math.ceil((Math.min(az, bz) - pad - z0) / step));
        int xMax = Math.min(tile.width - 1 + rim, (int)Math.floor((Math.max(ax, bx) + pad - x0) / step));
        int zMax = Math.min(tile.height - 1 + rim, (int)Math.floor((Math.max(az, bz) + pad - z0) / step));
        if (xMax < xMin || zMax < zMin) return;
        double dx = bx-ax, dz = bz-az, inv = 1 / Math.max(0.001, dx*dx + dz*dz);
        for (int z = zMin; z <= zMax; z++) for (int x = xMin; x <= xMax; x++) {
            int gx = x0 + x*step, gz = z0 + z*step;
            int shift = valleys == null ? 0 : valleys.displacement(gx,gz);
            double u = gx + (shift >> 16) / 64.0 - ax, v = gz + (short)shift / 64.0 - az;
            double t = Math.clamp((u*dx + v*dz)*inv,0,1);
            double rx = u-t*dx, rz = v-t*dz;
            double width = Math.max(0.76 * step, mix(ra,rb,t));
            double squared=rx*rx+rz*rz;
            int line=(int)Math.round(mix(start,end,t));
            if (squared>width*width) continue;
            double side = Math.signum(dx*v-dz*u);
            double inset = 1 - Math.sqrt(squared) / width;
            int depth = width < 1.2 ? 1 : Math.clamp(1 + (int)(inset * 2.7 + 1.2 * bend * side), 1, 4);
            surface(x,z,depth,line,(float)(squared/(width*width)));
        }
    }

    private void surface(int x, int z, int depth, int line, float score) {
        if (tile.heightmap[z][x]<0 || (tile.water[z][x]>0 && tile.channel[z][x]==0)) return;
        int k=z*tile.width+x;
        if (distance[k]<score || (distance[k]==score && tile.water[z][x]!=0 && tile.water[z][x]<=line)) return;
        distance[k]=score;
        paint(x,z,line,depth);
    }

    private void paint(int x, int z, int line, int depth) {
        tile.water[z][x] = (short)line;
        tile.channel[z][x] = (byte)depth;
        tile.biomeIds[z][x] = (short)(BiomeCatalog.cold(tile.biomeIds[z][x]) ? 37 : 36);
    }
}
