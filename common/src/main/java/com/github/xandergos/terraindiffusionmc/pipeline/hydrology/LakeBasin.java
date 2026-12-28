package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import java.util.Arrays;
import java.util.PriorityQueue;

/**
 * Resolve a regional sink against the same latent height band used by the
 * decoder. One fixed 3 by 3 cell window per sink, never a chunk-local flood.
 * Distances are in native model pixels until the water is materialized.
 */
public final class LakeBasin {
    public static final int SIDE = 96;
    static final int STRIDE = 8;
    private static final int[] OFFSETS = {-SIDE-1,-SIDE,-SIDE+1,-1,1,SIDE-1,SIDE,SIDE+1};
    private static final int N = SIDE*SIDE;
    public record Site(int x,int z,boolean broadOnly) {
        Site(int x,int z) { this(x,z,false); }
    }
    record Node(int index, double value) implements Comparable<Node> {
        public int compareTo(Node other) {
            int c = Double.compare(value, other.value);
            return c == 0 ? Integer.compare(index, other.index) : c;
        }
    }

    final int left, top;
    final short level;
    final double catchment;
    private final boolean[] footprint;
    private final int[] route;

    private LakeBasin(int left, int top, short level, boolean[] footprint, int[] route, double catchment) {
        this.left = left;
        this.top = top;
        this.level = level;
        this.footprint = footprint;
        this.route = route;
        this.catchment = catchment;
    }

    static float[] spillHeights(float[] terrain,int side) {
        int[] offsets={-side-1,-side,-side+1,-1,1,side-1,side,side+1};
        // Flood inward from the perimeter. The first visit is the minimum
        // possible maximum elevation along any escape route to the boundary.
        float[] escape = new float[terrain.length];
        Arrays.fill(escape, Float.NaN);
        // Keep only the advancing rim in the heap. A cell beneath the
        // current water surface has the very same spill level and can be
        // visited in FIFO order. Avoid a Node allocation for every sample.
        var rim=new it.unimi.dsi.fastutil.ints.IntHeapPriorityQueue(4*side,
                (a,b)->Float.compare(escape[a],escape[b]));
        var submerged=new it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue(side);
        for (int i=0;i<terrain.length;i++) if (i<side || i>=terrain.length-side || i%side==0 || i%side==side-1) {
            escape[i] = terrain[i];
            rim.enqueue(i);
        }
        while (!rim.isEmpty() || !submerged.isEmpty()) {
            int i = submerged.isEmpty() ? rim.dequeueInt() : submerged.dequeueInt();
            for (int d : offsets) {
                int j = i+d;
                if (j<0 || j>=terrain.length || !Float.isNaN(escape[j])) continue;
                if (terrain[j]<=escape[i]) {
                    escape[j]=escape[i];
                    submerged.enqueue(j);
                } else {
                    escape[j]=terrain[j];
                    rim.enqueue(j);
                }
            }
        }
        return escape;
    }

    static boolean retains(double fullness) { return fullness<0.91; }

    public static LakeBasin resolve(Site site, float[] terrain, double mouthX, double mouthZ, double fullness) {
        int left = (site.x-1)*256, top = (site.z-1)*256;
        int mx = (int)((mouthX-left)/STRIDE), mz = (int)((mouthZ-top)/STRIDE);
        int start = mz*SIDE + mx;
        float[] escape=spillHeights(terrain,SIDE);
        // Score connected storage volume, not just the nine pixels around
        // a low point. A small pit inside a wide crater belongs to the same
        // water body until its saddle actually separates the contours.
        int[] queue=new int[N];
        boolean[] seen=new boolean[N];
        int[] near={1,-1,SIDE,-SIDE};
        double best=0;
        int sink=-1,area=0;
        for (int k=SIDE+1;k<N-SIDE-1;k++) {
            if (seen[k] || escape[k]<=0 || terrain[k]>=escape[k]) continue;
            int n=1,pit=k;
            queue[0]=k;
            seen[k]=true;
            double volume=0;
            for (int i=0;i<n;i++) {
                int j=queue[i];
                if (terrain[j]<terrain[pit] || terrain[j]==terrain[pit] && j<pit) pit=j;
                volume+=escape[j]-terrain[j];
                for (int d:near) {
                    int q=j+d;
                    if (!seen[q] && terrain[q]<escape[k] && escape[q]==escape[k]) {
                        seen[q]=true;
                        queue[n++]=q;
                    }
                }
            }
            double depth=escape[pit]-terrain[pit];
            if (depth<3 || terrain[pit]<=0) continue;
            if (site.broadOnly && (pit%SIDE/32!=1 || pit/SIDE/32!=1 || n<48 || depth<10)) continue;
            double dx=(pit%SIDE-mx)/24.0,dz=(pit/SIDE-mz)/24.0;
            double score=(volume+depth*4)/(1+dx*dx+dz*dz);
            if (score>best) { best=score; sink=pit; area=n; }
        }
        if (sink < 0) return new LakeBasin(left,top,(short)0,null,null,0);
        double bottom=terrain[sink],depth=escape[sink]-bottom;
        double fraction=area>=48 ? Math.clamp(0.61+0.39*fullness,0.82,0.994) : Math.min(0.89,fullness);
        // Large receiving basins can store much more water. The detailed
        // block contour is still the final upper bound, including islands.
        double cap=site.broadOnly ? 720 : 315;
        short level=(short)Math.floor(bottom+Math.min(cap,depth*fraction));
        boolean[] wet = new boolean[N];
        int[] fifo = new int[N];
        int first=0, last=0;
        fifo[last++]=sink;
        wet[sink]=true;
        while (first<last) {
            int i=fifo[first++];
            if (edge(i)) continue;
            for (int d : OFFSETS) {
                int j=i+d;
                if (!wet[j] && terrain[j]<level) {
                    wet[j]=true;
                    fifo[last++]=j;
                }
            }
        }
        // Let decoded shore detail decide the last two samples. The exterior
        // remains masked to prevent flooding the next valley across a saddle.
        boolean[] footprint = wet;
        for (int margin=0;margin<2;margin++) {
            boolean[] expanded = footprint.clone();
            for (int i=0;i<N;i++) if (footprint[i] && !edge(i))
                for (int d : OFFSETS) expanded[i+d]=true;
            footprint=expanded;
        }
        // The fine survey uses two native pixels per side. Normalize the
        // area here so outlets from either survey use the same units.
        double catchment=BasinRunoff.area(escape,SIDE)[sink]*(STRIDE/2.0)*(STRIDE/2.0);
        return new LakeBasin(left,top,level,footprint,join(terrain,start,sink),catchment);
    }

    private static boolean edge(int k) {
        return k<SIDE || k>=N-SIDE || k%SIDE==0 || k%SIDE==SIDE-1;
    }

    // The outlet predicted by the coarse field can miss the actual depression.
    // Follow the least uphill path, retaining a connection down to the deep bed.
    private static int[] join(float[] heights, int start, int sink) {
        double[] cost = new double[N];
        Arrays.fill(cost,Double.POSITIVE_INFINITY);
        var queue = new PriorityQueue<Node>();
        int[] parent = new int[N];
        cost[start]=0;
        queue.add(new Node(start,0));
        while (!queue.isEmpty()) {
            var node = queue.remove();
            int i = node.index;
            if (i==sink) break;
            if (edge(i) || node.value>cost[i]) continue;
            for (int d : OFFSETS) {
                int j=i+d;
                double length = Math.abs(d)==1 || Math.abs(d)==SIDE ? 1 : Math.sqrt(2);
                double rise = Math.max(0,heights[j]-heights[i]);
                double candidate = node.value + length + 0.21*rise + 0.008*rise*rise;
                if (candidate<cost[j]) {
                    parent[j]=i;
                    cost[j]=candidate;
                    queue.add(new Node(j,candidate));
                }
            }
        }
        int count=1;
        for (int i=sink;i!=start;i=parent[i]) count++;
        int[] path=new int[count];
        for (int i=sink;count>0;i=parent[i]) path[--count]=i;
        return path;
    }

    boolean contains(int x, int z, int scale) {
        int c = Math.floorDiv(x-left*scale,STRIDE*scale), r = Math.floorDiv(z-top*scale,STRIDE*scale);
        return c>=0 && r>=0 && c<SIDE && r<SIDE && footprint[r*SIDE+c];
    }
    int length() { return route.length; }
    double x(int k) { return left + ((route[k]%SIDE)+0.5)*STRIDE; }
    double z(int k) { return top + ((route[k]/SIDE)+0.5)*STRIDE; }
}
