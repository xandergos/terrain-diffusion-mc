package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.pipeline.biome.BiomeCatalog;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class RiverNetwork {
    private final Drainage g;
    private final WaterTerrain terrain;
    private final int cell;
    private final List<Integer> sites = new ArrayList<>();
    private final WaterTerrain.Lake[] lakes;
    private final WaterTerrain.Lake[] pools;
    private final Map<Long, List<WaterTerrain.Lake>> basins = new HashMap<>();
    private int lastU = Integer.MIN_VALUE;
    private int lastV;
    private int minimumLine;
    private final WaterTerrain.Lake[][] neighbours;
    private WaterTerrain.Lake[] nearby;
    private final int[] deferred;
    private int nextLevel;
    private final BitSet resolved = new BitSet();

    RiverNetwork(Drainage g, WaterTerrain terrain) {
        this.g = g;
        this.terrain = terrain;
        this.cell = g.cell;
        this.lakes = new WaterTerrain.Lake[g.mean.length];
        this.pools = new WaterTerrain.Lake[4 * g.mean.length];
        this.neighbours = new WaterTerrain.Lake[pools.length][];
        this.deferred = new int[pools.length];

        for (int z = Drainage.HALO-8; z < g.rows - Drainage.HALO+8; z++) {
            for (int x = Drainage.HALO-8; x < g.cols - Drainage.HALO+8; x++) {
                int i = z * g.cols + x;
                // Coarse drainage can have an outgoing slope even when
                // the decoded sub-basin closes. Check converging cells too.
                if (terrain.hasBasins() && g.mean[i]>0 && (g.strands[i]==0 ||
                        g.mean[i]<1200 && (g.wet[i] && g.flow[i]-g.rain[i]>=0.65 && g.rain[i]>=0.30 || openValley(i)))) {
                    this.sites.add(i);
                }
            }
        }
    }

    private int cx(int i) {
        return this.g.left + i % this.g.cols;
    }

    private int cz(int i) {
        return this.g.top + i / this.g.cols;
    }

    // An elongated valley can have a real sill even when the much
    // coarser drainage grid sends its entire runoff to another cell.
    private boolean openValley(int i) {
        return !g.wet[i] && g.rain[i]>=0.55 && g.flow[i]-g.rain[i]>=0.32;
    }

    private double fullness(int i) {
        if (g.strands[i]!=0 && openValley(i)) return 1;
        return Math.clamp(0.64+0.16*g.rain[i]+0.046*Math.log1p(g.flow[i]),0.66,0.985);
    }

    private WaterTerrain.Lake lake(int i) {
        if (this.lakes[i] == null) {
            double fullness=fullness(i);
            this.lakes[i] = this.terrain.lake(new LakeBasin.Site(cx(i),cz(i),g.strands[i]!=0), this.g.px[i], this.g.pz[i], fullness, 1966);
        }

        return this.lakes[i];
    }

    private boolean intersects(int i, int x, int z, int right, int bottom) {
        int rim=g.strands[i]==0 ? 2 : 1;
        return (cx(i)-rim)*cell<=right && (cx(i)+rim+1)*cell>x
                && (cz(i)-rim)*cell<=bottom && (cz(i)+rim+1)*cell>z;
    }

    private WaterTerrain.Lake localLake(int u, int v) {
        int key = 4 * this.index(u, v) + 2 * (v & 1) + (u & 1);
        if (!this.resolved.get(key)) {
            this.pools[key] = this.resolveLocalLake(u, v);
            this.resolved.set(key);
        }

        return this.pools[key];
    }

    private WaterTerrain.Lake resolveLocalLake(int u, int v) {
        if (g.rain[index(u,v)]<0.37) return null;
        WaterTerrain.Lake pool = this.local(u, v).pool();
        if (pool == null) {
            return null;
        } else {
            for (int i : this.sites) {
                if (this.intersects(i, pool.x(), pool.z(), pool.x() + pool.side() - 1, pool.z() + pool.side() - 1)) {
                    WaterTerrain.Lake lake = this.lake(i);
                    if (lake.line() > 0) {
                        WaterTerrain.Lake low = pool.line() <= lake.line() ? pool : lake;
                        WaterTerrain.Lake high = low == pool ? lake : pool;
                        int k = low.cells().nextSetBit(0);
                        if (k >= 0 && high.contains(low.x() + k % low.side(), low.z() + k / low.side())) {
                            return null;
                        }
                    }
                }
            }

            return pool;
        }
    }

    private List<WaterTerrain.Lake> bowls(int u, int v) {
        long k = RiverRoute.key(u, v);
        List<WaterTerrain.Lake> bodies = this.basins.get(k);
        if (bodies != null) {
            return bodies;
        } else {
            int site = this.index(u, v);
            bodies = this.g.mean[site] <= 0 ? List.of() : this.terrain.bowls(u, v, this.g.rain[site]);
            this.basins.put(k, bodies);
            return bodies;
        }
    }

    private int lakeAt(int x, int z) {
        int line = 0;

        int u = Math.floorDiv(x, this.cell / 2);
        int v = Math.floorDiv(z, this.cell / 2);
        if (u!=lastU || v!=lastV) {
            int k=4*index(u,v)+2*(v&1)+(u&1);
            nearby=neighbours[k];
            nextLevel=deferred[k];
            lastU=u;
            lastV=v;
        }
        if (nearby==null || nextLevel>0 && terrain.ground(x,z)<=nextLevel) {
            int k=4*index(u,v)+2*(v&1)+(u&1);
            var bodies=new ArrayList<WaterTerrain.Lake>();
            int span=cell/2;
            int ground=terrain.ground(x,z);
            int next=0;
            for (int site:sites) {
                if (!intersects(site,u*span,v*span,(u+1)*span-1,(v+1)*span-1)) continue;
                if (lakes[site]==null) {
                    var id=new LakeBasin.Site(cx(site),cz(site),g.strands[site]!=0);
                    int high=terrain.highestWater(id,g.px[site],g.pz[site],fullness(site));
                    if (high==0) continue;
                    if (high<ground) {
                        next=Math.max(next,high);
                        continue;
                    }
                }
                var lake=lake(site);
                if (lake.line()>0) bodies.add(lake);
            }
            for (int j=v-1;j<=v+1;j++) for (int a=u-1;a<=u+1;a++)
                bodies.addAll(bowls(a,j));
            WaterTerrain.Lake pool=localLake(u,v);
            if (pool!=null) bodies.add(pool);
            deferred[k]=nextLevel=next;
            neighbours[k]=nearby=bodies.toArray(WaterTerrain.Lake[]::new);
        }

        for (WaterTerrain.Lake body : this.nearby) {
            if (body.line() > line && body.contains(x, z)) {
                line = body.line();
            }
        }

        return line;
    }

    static boolean spring(short biome, int temperature) {
        return switch (biome) {
            case 5, 17, 18, 22, 26, 27, 28, 31, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49 -> false;
            default -> true;
            case 35 -> temperature < 2000;
        };
    }

    private int index(int x, int z) {
        return (Math.floorDiv(z, 2) - this.g.top) * this.g.cols + Math.floorDiv(x, 2) - this.g.left;
    }

    // Runoff entering a dry valley is still available downstream. It
    // does not override the biome check at each candidate spring.
    private double supply(int i) {
        double imported=Math.max(0,g.flow[i]-g.rain[i]);
        return g.rain[i]+Math.min(0.45,0.65*imported);
    }

    private Headwaters local(int x, int z) {
        int i = this.index(x, z);
        return this.terrain.survey(x, z, supply(i));
    }

    private RiverRoute trunk(int i, int x, int z, int radius) {
        var point=terrain.climate(x,z);
        return spring(point.biome(),point.temperature()) && this.terrain.ground(x, z) >= 65 && this.lakeAt(x, z) <= 0
            ? new RiverRoute.Search(this.terrain, this::lakeAt, radius, this.g.flow[i], this.cell / 256, this.g.key(i)).trace(x, z, null)
            : RiverRoute.EMPTY;
    }

    private RiverRoute tributary(int i, Headwaters.Spring s, int radius) {
        if (this.lakeAt(s.x(), s.z()) > 0) {
            return RiverRoute.EMPTY;
        } else {
            double q = Math.clamp(Math.sqrt(this.g.flow[i]) + s.score() * 0.75, 1.1, 8.5);
            long seed = this.g.key(i) ^ RiverRoute.key(s.x(), s.z());
            return new RiverRoute.Search(this.terrain, this::lakeAt, radius, q, this.cell / 256, seed).tributary(s.x(), s.z());
        }
    }

    private static int distance(int x, int z, int left, int top, int right, int bottom) {
        int dx = Math.max(0, Math.max(left - x, x - right));
        int dz = Math.max(0, Math.max(top - z, z - bottom));
        return dx * dx + dz * dz;
    }

    private RiverRoute overflow(WaterTerrain.Lake body, int i, int reach) {
        int first = body.cells().nextSetBit(0);
        if (first >= 0 && this.lakeAt(body.x() + first % body.side(), body.z() + first / body.side()) == body.line()) {
            int scale = this.cell / 256;
            double area = (double)body.cells().cardinality() / (scale * scale);
            // Regional flow and fine contributing area include the same
            // rainfall. Use the stronger estimate rather than summing twice.
            double local=g.flow[i]+Math.sqrt(area)*g.rain[i]*0.26;
            double discharge=Math.max(local,5.0*Math.log1p(body.catchment()*supply(i)/165.0));
            return new RiverRoute.Search(terrain,this::lakeAt,reach,Math.max(1.25,discharge),scale,
                    g.key(i)^RiverRoute.key(body.x(),body.z())).outlet(body,true);
        } else {
            return RiverRoute.EMPTY;
        }
    }

    private void mountainLakes(LocalTerrainProvider.HeightmapData tile, int x, int z, int right, int bottom, List<RiverRoute> routes) {
        int span = this.cell / 2;
        // Low-gradient rivers can cross a long coastal plain with no
        // intermediate sink. The search and the rendering halo must agree.
        int maxReach=6*span;
        int margin=maxReach+RiverRoute.MARGIN;

        for (int v = Math.floorDiv(z - margin, span) - 1; v <= Math.floorDiv(bottom + margin, span) + 1; v++) {
            for (int u = Math.floorDiv(x - margin, span) - 1; u <= Math.floorDiv(right + margin, span) + 1; u++) {
                int i = this.index(u, v);
                int extent=3*span-1;
                if (distance((u-1)*span,(v-1)*span,x-extent,z-extent,right,bottom)>margin*margin) continue;
                List<WaterTerrain.Lake> lakes = this.bowls(u, v);

                for (int j = 0; j < lakes.size(); j++) {
                    WaterTerrain.Lake lake = lakes.get(j);
                    // The outlet can bypass several intermediate basins when
                    // quantization removes their shallow contour at a small scale.
                    int reach=lake.catchment()>=2400 ? maxReach : g.mean[i]<650 ? 4*span : 3*span;
                    int range=reach+RiverRoute.MARGIN;
                    int edge = lake.side() - 1;
                    int d = distance(lake.x(), lake.z(), x - edge, z - edge, right, bottom);
                    if (d == 0) {
                        fill(lake, tile, x, z);
                    }

                    if (d <= range * range && lake.line()>=minimumLine) {
                        routes.add(this.terrain.route(new WaterTerrain.Source(u, v, -3 - j), () -> this.overflow(lake, i, reach)));
                    }
                }
            }
        }
    }

    void render(LocalTerrainProvider.HeightmapData tile, int x, int z) {
        // A non-rising stream that starts below the lowest possible
        // waterline cannot affect this tile, even on a two-block sill.
        // Count the ocean as 62 to retain incoming falls on the coast.
        short min=Short.MAX_VALUE;
        for (short[] row:tile.heightmap)
            for (short h:row) if (h<min) min=h;
        minimumLine=min<0 ? 62 : 60+(int)(min/terrain.resolution());
        int right = x + tile.width - 1;
        int bottom = z + tile.height - 1;
        this.beaches(tile, x, z);
        ArrayList<RiverRoute> routes = new ArrayList<>();
        this.mountainLakes(tile, x, z, right, bottom, routes);

        for (int i : this.sites) {
            boolean local = this.intersects(i, x, z, right, bottom);
            if (local) {
                fill(this.lake(i), tile, x, z);
            }

            // Each basin owns the search for its spillways. Never depend on
            // which incoming spring or which tile happened to see it first.
            // Under-supplied broad basins have verified freeboard above
            // the lake, so cannot contribute a downstream channel.
            if (g.strands[i]!=0 && LakeBasin.retains(fullness(i))) continue;
            int radius=g.strands[i]==0 ? 2*cell : cell*5/4;
            int margin=radius+RiverRoute.MARGIN;
            if (intersects(i,x-margin,z-margin,right+margin,bottom+margin)) {
                var lake=lake(i);
                int edge=lake.side()-1;
                if (lake.line()>=minimumLine && distance(lake.x(),lake.z(),x-edge,z-edge,right,bottom)<=margin*margin) {
                    routes.add(terrain.route(new WaterTerrain.Source(cx(i),cz(i),WaterTerrain.OUTLET),
                            ()->overflow(lake,i,radius)));
                }
            }
        }

        for (int row = Drainage.HALO-3; row < g.rows-Drainage.HALO+3; row++) {
            for (int col = Drainage.HALO-3; col < g.cols-Drainage.HALO+3; col++) {
                int i = row * this.g.cols + col;
                if (this.g.strands[i] != 0 && !(this.g.rain[i] < 0.37) && this.g.wet[i]) {
                    int sx = (int)Math.floor(this.g.px[i]);
                    int sz = (int)Math.floor(this.g.pz[i]);
                    int reach = this.g.flow[i] >= 8.0 ? 2 * this.cell : this.cell * 5 / 4;
                    int range = reach + RiverRoute.MARGIN;
                    if (distance(sx,sz,x,z,right,bottom)<=range*range && terrain.ground(sx,sz)>=minimumLine) {
                        routes.add(this.terrain.route(new WaterTerrain.Source(this.cx(i), this.cz(i), -2), () -> this.trunk(i, sx, sz, reach)));
                    }
                }
            }
        }

        int span = this.cell / 2;
        int radius = span * 9 / 4;
        int margin = radius + RiverRoute.MARGIN;

        for (int v = Math.floorDiv(z - margin, span); v <= Math.floorDiv(bottom + margin, span); v++) {
            for (int u = Math.floorDiv(x - margin, span); u <= Math.floorDiv(right + margin, span); u++) {
                int i = this.index(u, v);
                int left = u * span;
                int top = v * span;
                int dist = distance(left, top, x - span + 1, z - span + 1, right, bottom);
                if (dist<=margin*margin && supply(i)>=0.37) {
                    WaterTerrain.Lake pool = this.localLake(u, v);
                    if (g.rain[i]>=0.37 && pool!=null && pool.line()>=minimumLine) {
                        if (dist == 0) {
                            fill(pool, tile, x, z);
                        }

                        routes.add(this.terrain.route(new WaterTerrain.Source(u, v, Integer.MIN_VALUE), () -> this.overflow(pool, i, radius)));
                    }

                    List<Headwaters.Spring> springs = this.local(u, v).springs();

                    for (int branch = 0; branch < springs.size(); branch++) {
                        Headwaters.Spring spring = springs.get(branch);
                        if (distance(spring.x(),spring.z(),x,z,right,bottom)<=margin*margin && terrain.ground(spring.x(),spring.z())>=minimumLine) {
                            routes.add(this.terrain.route(new WaterTerrain.Source(u, v, branch), () -> this.tributary(i, spring, radius)));
                        }
                    }
                }
            }
        }

        FlowGraph graph = new FlowGraph();

        for (RiverRoute route : routes) {
            if (route==RiverRoute.EMPTY || !route.intersects(x,z,right,bottom)) continue;
            graph.add(route, (ux, v) -> this.terrain.ground(ux, v) <= 62 ? 62 : this.lakeAt(ux, v));
        }

        List<RiverRoute> connected = graph.resolve();

        for (RiverRoute route : connected) {
            for (WaterTerrain.Lake pond : route.ponds()) {
                fill(pond, tile, x, z);
            }
        }

        for (RiverRoute route : connected) {
            route.paint(tile, x, z, this.terrain.resolution());
        }

        // Apply bounded cuts after every ordinary channel to avoid order-dependent overwrites.
        for (var route:connected) route.mask().deepen(tile,x,z,terrain.resolution());
        // A bank widening from below must not lower a neighbouring pass.
        for (var route:connected) route.mask().banks(tile,x,z,terrain.resolution());
        graph.join(tile, x, z, this.terrain.resolution());
        for (var route:connected)
            Wetlands.paint(route,tile,x,z,terrain.resolution(),cell/256);
    }

    private void beaches(LocalTerrainProvider.HeightmapData tile, int x0, int z0) {
        int range = 5 + 3 * (this.cell / 256);

        for (int row = 0; row < tile.height; row++) {
            for (int col = 0; col < tile.width; col++) {
                int m = tile.heightmap[row][col];
                int b = tile.biomeIds[row][col];
                if (m >= 0 && m < 40 && b != 6 && b != 7 && b != 35 && b != 40 && b != 50 && b != 38 && b != 39) {
                    int x = x0 + col;
                    int z = z0 + row;

                    for (int d = 0; d < 8; d++) {
                        int u = d < 4 ? range * RiverRoute.DX[d] : (d % 2 == 0 ? 1 : -1) * range * 7 / 10;
                        int v = d < 4 ? range * RiverRoute.DZ[d] : (d < 6 ? 1 : -1) * range * 7 / 10;
                        if (this.terrain.meters(x + u, z + v) < 0) {
                            tile.biomeIds[row][col] = (short)(tile.temperature[row][col] < 100 ? 39 : 38);
                            break;
                        }
                    }
                }
            }
        }
    }

    // A one-column strait between two flooded lobes has no room for
    // a hull. Only cut a level shelf adjacent to such a bottleneck.
    // The full basin footprint is available across chunk and tile edges.
    static boolean strait(WaterTerrain.Lake lake,int x,int z) {
        boolean w=lake.contains(x-1,z),e=lake.contains(x+1,z);
        boolean n=lake.contains(x,z-1),s=lake.contains(x,z+1);
        if (w && e && n && s) return false;
        if ((w?1:0)+(e?1:0)+(n?1:0)+(s?1:0)<2) return false;
        return !(w && (n && lake.contains(x-1,z-1) || s && lake.contains(x-1,z+1))
              || e && (n && lake.contains(x+1,z-1) || s && lake.contains(x+1,z+1)));
    }

    private void widenStrait(WaterTerrain.Lake lake,LocalTerrainProvider.HeightmapData tile,
                             int x,int z,int col,int row) {
        int line=lake.line();
        for (int k=0;k<4;k++) {
            int dx=RiverRoute.DX[k],dz=RiverRoute.DZ[k];
            int i=col+dx,j=row+dz,u=x+dx,v=z+dz;
            if (i<0 || j<0 || i>=tile.width || j>=tile.height || tile.water[j][i]!=0
                    || lake.contains(u,v) || terrain.ground(u,v)!=line+1) continue;
            boolean safe=true;
            for (int a=0;a<4;a++) {
                int px=u+RiverRoute.DX[a],pz=v+RiverRoute.DZ[a];
                if (!lake.contains(px,pz) && terrain.ground(px,pz)<=line) { safe=false; break; }
            }
            if (!safe) continue;
            tile.water[j][i]=(short)line;
            tile.channel[j][i]=2;
            tile.biomeIds[j][i]=(short)(BiomeCatalog.cold(tile.biomeIds[j][i])?37:36);
        }
    }

    private void fill(WaterTerrain.Lake lake, LocalTerrainProvider.HeightmapData tile, int x0, int z0) {
        int line = lake.line();
        if (line > 62) {
            int left = Math.max(x0-1, lake.x());
            int right = Math.min(x0 + tile.width+1, lake.x() + lake.side());
            if (left < right) {
                int top = Math.max(z0-1, lake.z());
                int bottom = Math.min(z0 + tile.height+1, lake.z() + lake.side());

                for (int z = top; z < bottom; z++) {
                    int offset = (z - lake.z()) * lake.side() - lake.x();

                    for (int bit = lake.cells().nextSetBit(offset + left); bit >= 0 && bit < offset + right; bit = lake.cells().nextSetBit(bit + 1)) {
                        int row = z - z0;
                        int col = bit - offset - x0;
                        if (strait(lake,x0+col,z)) widenStrait(lake,tile,x0+col,z,col,row);
                        if (col<0 || row<0 || col>=tile.width || row>=tile.height) continue;
                        if (tile.water[row][col] < line && tile.heightmap[row][col] >= 0) {
                            tile.channel[row][col]=0;
                            tile.water[row][col] = (short)line;
                            tile.biomeIds[row][col] = (short)(BiomeCatalog.cold(tile.biomeIds[row][col]) ? 37 : 36);
                        }
                    }
                }
            }
        }
    }
}
