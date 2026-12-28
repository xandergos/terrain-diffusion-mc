package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.IntBinaryOperator;

record RiverRoute(
    List<WaterTerrain.Lake> ponds,
    List<RiverRoute.Step> path,
    List<List<RiverRoute.Step>> arms,
    ChannelMask mask,
    RiverRoute.Step receiver,
    RiverRoute.Step inlet,
    RiverRoute onward,
    RiverRoute secondary
) {
    RiverRoute(List<WaterTerrain.Lake> ponds,List<Step> path,List<List<Step>> arms,ChannelMask mask,
               Step receiver,Step inlet,RiverRoute onward) {
        this(ponds,path,arms,mask,receiver,inlet,onward,null);
    }
    static final int MARGIN = 96;
    static final RiverRoute EMPTY = new RiverRoute(List.of(), List.of(), List.of(), null, null, null, null);
    static final int[] DX = new int[]{1, 0, -1, 0};
    static final int[] DZ = new int[]{0, 1, 0, -1};

    static long key(int x, int z) {
        return (long)x << 32 | z & 4294967295L;
    }

    // A cached route is complete, including its validated downstream
    // receiver. Only materialize graph nodes for tiles it can touch.
    boolean intersects(int x,int z,int right,int bottom) {
        // Include dry wetland fringes when a branch runs along a tile edge.
        int fringe=arms.isEmpty()?0:Wetlands.MAX_MARGIN;
        if (mask==null || mask.intersects(x-fringe,z-fringe,right+fringe,bottom+fringe)) return true;
        for (var body:ponds) if (body.x()<=right && body.z()<=bottom &&
                body.x()+body.side()>x && body.z()+body.side()>z) return true;
        return onward!=null && onward.intersects(x,z,right,bottom)
                || secondary!=null && secondary.intersects(x,z,right,bottom);
    }

    // Approximate retained bytes, counting a packed pixel as one int,
    // a path point as an object plus its reference, and lakes as bitsets.
    int weight() {
        int bytes=192+32*path.size()+(mask==null ? 0 : mask.bytes());
        for (var body:ponds) bytes+=112+body.cells().size()/8;
        for (var arm:arms) bytes+=64+32*arm.size();
        return bytes+(onward==null ? 0 : onward.weight())+(secondary==null ? 0 : secondary.weight());
    }

    void paint(LocalTerrainProvider.HeightmapData tile, int x, int z, float resolution) {
        if (this.mask != null) {
            this.mask.paint(tile, x, z, resolution);
        }
    }

    /** Sparse 64x64 pages for a block search. A flat 168k-column
     * flood needs tens of KiB, not a resizable table of coordinate pairs.
     * Each page is one long per row. */
    private static final class Footprint {
        final long[][] pages;
        final int left,top,cols;
        int size;

        Footprint(int x,int z,int radius) {
            left=(x-radius)>>6;
            top=(z-radius)>>6;
            cols=((x+radius)>>6)-left+1;
            pages=new long[cols*(((z+radius)>>6)-top+1)][];
        }

        boolean add(int x,int z) {
            int k=((z>>6)-top)*cols+(x>>6)-left;
            long[] page=pages[k];
            if (page==null) pages[k]=page=new long[64];
            long bit=1L<<(x&63);
            if ((page[z&63]&bit)!=0) return false;
            page[z&63]|=bit;
            size++;
            return true;
        }
    }

    static final class Search {
        private final WaterTerrain terrain;
        private final IntBinaryOperator lakes;
        private final int radius;
        private final int scale;
        private final double discharge;
        private final long seed;
        private int sx;
        private int sz;
        private WaterTerrain.Lake origin;
        private LongOpenHashSet triedRim;
        private int chain;
        private int upstreamLength;
        private int anchorX,anchorZ;
        private int pondLimit = 260000;

        RiverRoute tributary(int x, int z) {
            this.pondLimit = (int)(Math.min(4096.0, 1536.0 + 640.0 * this.discharge) * this.scale * this.scale);
            return this.trace(x, z, null);
        }

        Search(WaterTerrain terrain, IntBinaryOperator lakes, int radius, double discharge, int scale, long seed) {
            this.terrain = terrain;
            this.lakes = lakes;
            this.radius = radius;
            this.scale = scale;
            this.discharge = discharge;
            this.seed = seed;
        }

        // A natural pass always wins. A fed basin may also cross a short,
        // shallow lip, but only after certifying a route to lower water.
        RiverRoute outlet(WaterTerrain.Lake body) {
            return outlet(body,false);
        }

        RiverRoute outlet(WaterTerrain.Lake body,boolean fed) {
            // The mouth of a mapped reservoir inherits upstream development.
            // A small terminal pond in a traced chain already has an exact length.
            if (chain==0 && body.catchment()>0)
                upstreamLength=(int)Math.min(4000,Math.sqrt(body.catchment())*scale*6);
            var primary=pass(body,0);
            int area=body.cells().cardinality();
            if (primary==EMPTY && area<=60000 && (fed || discharge>=2 && area>=900)) {
                primary=pass(body,1);
                if (primary==EMPTY) primary=pass(body,2);
            }
            // Only independent natural saddles qualify. A second channel
            // has to reach a lower receiver, away from the first spillway.
            if (!fed || primary==EMPTY || chain!=0 || discharge<6 || area<70*scale*scale
                    || primary.path.size()<24 || body.line()<=63) return primary;
            var other=new Search(terrain,lakes,radius,discharge*0.34,scale,seed^0x7d34c952L);
            other.primary=primary;
            other.minSpacing=Math.max(9*scale,0.64*Math.sqrt(area));
            other.upstreamLength=upstreamLength;
            var second=other.pass(body,0);
            if (second==EMPTY) return primary;
            // Partition the flow only when both outlets were certified.
            var narrower=mask(primary.path,primary.arms,primary.ponds,discharge*0.66);
            return new RiverRoute(primary.ponds,primary.path,primary.arms,narrower,
                    primary.receiver,primary.inlet,primary.onward,second);
        }

        private RiverRoute primary;
        private double minSpacing;

        private boolean tooClose(int x,int z) {
            return primary!=null && Math.hypot(x-primary.inlet.x,z-primary.inlet.z)<minSpacing;
        }

        private boolean separate(RiverRoute route) {
            if (primary==null) return true;
            if (route.path.size()<24 || tooClose(route.inlet.x,route.inlet.z)) return false;
            int n=Math.min(48,route.path.size());
            for (int i=0;i<n;i+=4) {
                Step s=route.path.get(i);
                for (int j=0;j<Math.min(96,primary.path.size());j+=3) {
                    Step p=primary.path.get(j);
                    if (Math.hypot(s.x-p.x,s.z-p.z)<Math.min(12,minSpacing*0.42)) return false;
                }
            }
            return true;
        }

        private record Rim(Visit cell,int excavated) {}

        private RiverRoute pass(WaterTerrain.Lake body,int cut) {
            int spill=body.line()+1,side=body.side();
            var frontier=new ArrayDeque<Rim>();
            var seen=new LongOpenHashSet();
            var cells=body.cells();
            for (int i=cells.nextSetBit(0);i>=0;i=cells.nextSetBit(i+1)) {
                if (i>=side && i%side>0 && i%side+1<side && cells.get(i-1) && cells.get(i+1)
                        && cells.get(i-side) && cells.get(i+side)) continue;
                for (int d=0;d<4;d++) {
                    int x=body.x()+i%side+DX[d],z=body.z()+i/side+DZ[d];
                    if (body.contains(x,z) || chain>0 && outside(x,z) || !seen.add(key(x,z))) continue;
                    int h=terrain.ground(x,z);
                    if (h>=spill && h<=spill+cut && !tooClose(x,z) && lakes.applyAsInt(x,z)==0)
                        frontier.add(new Rim(new Visit(x,z,spill,terrain.meters(x,z),0,null),h>spill ? 1 : 0));
                }
            }
            triedRim=new LongOpenHashSet();
            int tries=0,limit=radius/3;
            while (!frontier.isEmpty() && seen.size()<120000) {
                Rim rim=frontier.remove();
                Visit v=rim.cell;
                for (int d=0;d<4;d++) {
                    int x=v.x+DX[d],z=v.z+DZ[d];
                    if (body.contains(x,z) || chain>0 && outside(x,z) || !seen.add(key(x,z))) continue;
                    int land=terrain.ground(x,z);
                    if (land>=spill) {
                        // A level shelf after the lip costs no excavation.
                        // Charging it against the twelve raised columns
                        // used to strand water just downstream of a pass.
                        int spent=rim.excavated+(land>spill ? 1 : 0);
                        if (land<=spill+cut && spent<=12 && v.length<limit && lakes.applyAsInt(x,z)==0)
                            frontier.add(new Rim(new Visit(x,z,spill,terrain.meters(x,z),v.length+1,v),spent));
                        continue;
                    }
                    Visit start=v;
                    while (start.parent!=null) start=start.parent;
                    if (!triedRim.add(key(start.x,start.z))) continue;
                    // Keep the entire sill path. Never expose a cut leading
                    // to a dead end or one that fills the upstream hollow.
                    var route=trace(start.x,start.z,body,
                            new Visit(x,z,land,terrain.meters(x,z),v.length+1,v));
                    if (route!=EMPTY && separate(route)) return route;
                    if (++tries>=(primary!=null ? 3 : cut==0 ? 24 : 8)) return EMPTY;
                }
            }
            return EMPTY;
        }

        private boolean outside(int x, int z) {
            int dx=x-anchorX;
            int dz=z-anchorZ;
            return dx * dx + dz * dz > this.radius * this.radius;
        }

        RiverRoute trace(int x, int z, WaterTerrain.Lake origin) {
            return trace(x,z,origin,null);
        }

        private RiverRoute trace(int x,int z,WaterTerrain.Lake origin,Visit prefix) {
            this.sx = x;
            this.sz = z;
            this.origin = origin;
            if (chain==0) { anchorX=x; anchorZ=z; }
            int start = origin==null ? terrain.ground(x,z) : origin.line()+1;
            PriorityQueue<RiverRoute.Visit> open = new PriorityQueue<>();
            var seen=new Footprint(anchorX,anchorZ,radius);
            Visit entry=prefix!=null ? prefix : new Visit(x,z,start,terrain.meters(x,z),0,null);
            open.add(entry);
            for (Visit k=entry;k!=null;k=k.parent) {
                if (outside(k.x,k.z)) return EMPTY;
                seen.add(k.x,k.z);
            }
            RiverRoute.Visit low = null;
            ArrayList<RiverRoute.Visit> sinks = new ArrayList<>();
            IntArrayList levels = new IntArrayList();
            int failedExits=0;
            int budget=Math.min(360000,84000*scale);

            while (!open.isEmpty() && seen.size<=budget) {
                if ((seen.size&4095)==0) LocalTerrainProvider.generationCheckpoint();
                RiverRoute.Visit v = open.remove();
                if (outside(v.x,v.z) || v.ground>start) continue;

                if (this.triedRim != null && v.ground == start) {
                    this.triedRim.add(RiverRoute.key(v.x, v.z));
                }

                int water = v.ground <= 62 ? 62 : this.lakes.applyAsInt(v.x, v.z);
                if (water > 0) {
                    if (water < start && (origin == null || water < origin.line())) {
                        var path=finish(v.parent,water,null,new Step(v.x,v.z,water));
                        if (path!=EMPTY) return path;
                        // Another exit may skirt an impassable depression.
                        if (++failedExits>=4) break;
                    }
                    continue;
                }

                if (low == null || v.ground < low.ground) {
                    low = v;
                }

                if (v.ground > low.ground && low.length > 8 && v.ground <= start) {
                    if (!sinks.isEmpty() && sinks.getLast() == low) {
                        levels.set(sinks.size() - 1, v.ground - 1);
                    } else {
                        sinks.add(low);
                        levels.add(v.ground - 1);
                    }

                    if (v.ground - low.ground >= Math.max(6, this.scale * 3)) {
                        break;
                    }
                }

                for (int d = 0; d < 4; d++) {
                    int u = v.x + RiverRoute.DX[d];
                    int w = v.z + RiverRoute.DZ[d];
                    if (!outside(u,w) && (origin==null || !origin.contains(u,w)) && seen.add(u,w)) {
                        short meters=terrain.meters(u,w);
                        int h=com.github.xandergos.terraindiffusionmc.world.HeightConverter.convertAtResolution(meters,terrain.resolution());
                        if (h<=start) open.add(new Visit(u,w,h,meters,v.length+1,v));
                    }
                }
            }

            for (int i = sinks.size() - 1; i >= 0; i--) {
                RiverRoute.Visit pit = sinks.get(i);

                for (int level = levels.getInt(i); level >= pit.ground; level--) {
                    WaterTerrain.Lake end = this.flood(pit, level);
                    if (end != null) {
                        if (end.cells().cardinality() < 24 * this.scale * this.scale || origin != null && level >= origin.line()) {
                            break;
                        }

                        RiverRoute route = this.finish(pit, level, end, new RiverRoute.Step(pit.x, pit.z, level));
                        if (route != RiverRoute.EMPTY) {
                            return route;
                        }
                        break;
                    }
                }
            }

            return RiverRoute.EMPTY;
        }

        private RiverRoute finish(RiverRoute.Visit end, int level, WaterTerrain.Lake terminal, RiverRoute.Step receiver) {
            ArrayList<WaterTerrain.Lake> beds = new ArrayList<>();
            if (terminal != null) {
                beds.add(terminal);
            }

            ArrayList<RiverRoute.Step> steps = new ArrayList<>();
            WaterTerrain.Lake active = terminal;

            for (RiverRoute.Visit v = end; v != null; v = v.parent) {
                if (v.ground <= level) {
                    if (active == null || !active.contains(v.x, v.z)) {
                        active = this.flood(v, level);
                        if (active == null) {
                            return RiverRoute.EMPTY;
                        }

                        beds.add(active);
                    }
                } else {
                    level = v.ground - 1;
                    active = null;
                }

                steps.add(new RiverRoute.Step(v.x, v.z, level));
            }

            if (!steps.isEmpty() && (this.origin == null || level == this.origin.line())) {
                Collections.reverse(steps);
                if (steps.size()>=48) steps=Meanders.fit(terrain,lakes,steps,seed,discharge,scale);
                if (terminal != null && terminal.contains(this.sx, this.sz)) {
                    return RiverRoute.EMPTY;
                } else if (FlowGraph.continuous(steps) && (receiver.equals(steps.getLast()) || FlowGraph.edge(steps.getLast(), receiver))) {
                    RiverRoute.Step inlet = null;
                    if (this.origin != null) {
                        int d = 0;

                        while (true) {
                            if (d < 4) {
                                if (!this.origin.contains(this.sx + RiverRoute.DX[d], this.sz + RiverRoute.DZ[d])) {
                                    d++;
                                    continue;
                                }

                                inlet = new RiverRoute.Step(this.sx + RiverRoute.DX[d], this.sz + RiverRoute.DZ[d], this.origin.line());
                            }

                            if (inlet == null || !FlowGraph.edge(inlet, steps.getFirst())) {
                                return RiverRoute.EMPTY;
                            }
                            break;
                        }
                    }

                    var distributaries=Delta.branches(terrain,lakes,steps,List.of(),receiver,discharge,scale,seed);
                    // Leave room between the last gravel bars upstream and
                    // the permanent distributaries. Do not thread another
                    // braid through the islands at the mouth.
                    var reach=distributaries.isEmpty() ? steps : steps.subList(0,Math.max(0,steps.size()-92));
                    var braids=Floodplain.branches(terrain,lakes,reach,discharge,scale,seed);
                    var arms=new ArrayList<>(braids);
                    arms.addAll(distributaries);
                    ChannelMask mask=mask(steps,arms,beds,discharge);
                    RiverRoute next=continueBeyond(terminal,steps.size());
                    return new RiverRoute(List.copyOf(beds),List.copyOf(steps),List.copyOf(arms),mask,receiver,inlet,next);
                } else {
                    return RiverRoute.EMPTY;
                }
            } else {
                return RiverRoute.EMPTY;
            }
        }

        private ChannelMask mask(List<Step> steps,List<List<Step>> arms,List<WaterTerrain.Lake> beds,double q) {
            return ChannelMask.build(terrain,steps,arms,q,scale,seed,origin!=null,(x,z)->{
                if (terrain.ground(x,z)<=62) return 62;
                if (origin!=null && origin.contains(x,z)) return origin.line();
                for (var pool:beds) if (pool.contains(x,z)) return pool.line();
                return lakes.applyAsInt(x,z);
            },upstreamLength);
        }

        // An intermediate lake found along a route has no regional owner.
        // Look for its outlet here, within the original source's halo. A
        // new tile sees exactly the same complete chain regardless of order.
        private RiverRoute continueBeyond(WaterTerrain.Lake pool,int length) {
            if (pool==null || chain>=10) return null;
            // Keep the original spatial guarantee, not a series of smaller
            // circles centred on arbitrary corners of square bounding boxes.
            var search=new Search(terrain,(x,z)->pool.contains(x,z)?pool.line():lakes.applyAsInt(x,z),
                    radius,discharge,scale,seed^key(pool.x(),pool.z()));
            search.chain=chain+1;
            search.upstreamLength=upstreamLength+length;
            search.anchorX=anchorX;
            search.anchorZ=anchorZ;
            search.pondLimit=pondLimit;
            RiverRoute lower=search.outlet(pool,true);
            return lower==EMPTY ? null : lower;
        }

        private WaterTerrain.Lake flood(RiverRoute.Visit pit, int line) {
            if (line > 62 && (this.origin == null || line <= this.origin.line())) {
                var queue = new it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue();
                LongOpenHashSet seen = new LongOpenHashSet();
                queue.enqueue(key(pit.x,pit.z));
                seen.add(RiverRoute.key(pit.x, pit.z));
                int x0 = pit.x;
                int x1 = x0;
                int z0 = pit.z;
                int z1 = z0;

                while (!queue.isEmpty()) {
                    long cell=queue.dequeueLong();
                    int px=(int)(cell>>32),pz=(int)cell;
                    x0 = Math.min(x0, px);
                    x1 = Math.max(x1, px);
                    z0 = Math.min(z0, pz);
                    z1 = Math.max(z1, pz);
                    if (this.outside(px, pz) || seen.size() > this.pondLimit || this.terrain.ground(px, pz) <= 62 || this.lakes.applyAsInt(px, pz) > 0) {
                        return null;
                    }

                    for (int d = 0; d < 4; d++) {
                        int x = px + RiverRoute.DX[d];
                        int z = pz + RiverRoute.DZ[d];
                        if (this.terrain.ground(x, z) <= line && seen.add(RiverRoute.key(x, z))) {
                            queue.enqueue(key(x,z));
                        }
                    }
                }

                int size = 1 + Math.max(x1 - x0, z1 - z0);
                BitSet wet = new BitSet();
                LongIterator it = seen.iterator();

                while (it.hasNext()) {
                    long k = it.nextLong();
                    wet.set(((int)k - z0) * size + (int)(k >> 32) - x0);
                }

                return new WaterTerrain.Lake(x0, z0, size, line, wet, null);
            } else {
                return null;
            }
        }
    }

    record Step(int x, int z, int y) {
    }

    private record Visit(int x, int z, int ground, int meters, int length, RiverRoute.Visit parent) implements Comparable<RiverRoute.Visit> {
        public int compareTo(RiverRoute.Visit n) {
            int c = Integer.compare(this.meters, n.meters);
            if (c == 0) {
                c = Integer.compare(this.length, n.length);
            }

            if (c == 0) {
                c = Integer.compare(this.z, n.z);
            }

            return c != 0 ? c : Integer.compare(this.x, n.x);
        }
    }
}
