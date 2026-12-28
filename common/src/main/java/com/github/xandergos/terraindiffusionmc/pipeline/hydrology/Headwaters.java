package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Local runoff on the decoded, dry terrain. The regional Drainage value
 * sets the size of the trunk. This survey only locates convergent hollows
 * within a subcatchment. Runoff here is never added to regional flow.
 */
record Headwaters(List<Spring> springs, WaterTerrain.Lake pool) {
    private static final int SIDE=64, N=SIDE*SIDE;
    private static final int[] OFF={-SIDE-1,-SIDE,-SIDE+1,-1,1,SIDE-1,SIDE,SIDE+1};
    private static final double DIAGONAL=1/Math.sqrt(8);
    private static final int[] INNER={6,6*SIDE,4*(SIDE-1),4*(SIDE+1)};
    private static final int[] OUTER={12,12*SIDE,8*(SIDE-1),8*(SIDE+1)};
    private static final int MAX_SPRINGS=6;
    record Spring(int x,int z,double score) {}

    // Eight possible receivers. Split water over every descending face.
    // Contour and squared slope each account for diagonal distance. Do
    // not drain a hollow through its rim just to obtain a longer stream.
    static double[] distribute(int[] heights) {
        long[] order=new long[N];
        double[] flow=new double[N];
        for (int i=0;i<N;i++) {
            order[i]=((long)heights[i]<<32)|i;
            if (heights[i]>0) flow[i]=1;
        }
        Arrays.sort(order);
        double[] weights=new double[8];
        for (int p=N-1;p>=0;p--) {
            int i=(int)order[p], h=heights[i];
            if (h<=0) break;
            if (i<SIDE || i>=N-SIDE || i%SIDE==0 || i%SIDE==SIDE-1) continue;
            double sum=0;
            for (int d=0;d<8;d++) {
                int offset=OFF[d];
                sum+=weights[d]=weight(heights,i,offset);
            }
            if (sum>0) for (int d=0;d<8;d++)
                flow[i+OFF[d]]+=flow[i]*(weights[d]/sum);
        }
        return flow;
    }

    private static double weight(int[] h,int i,int d) {
        double drop=Math.max(0,h[i]-Math.max(0,h[i+d]));
        return drop*drop*(Math.abs(d)==1 || Math.abs(d)==SIDE ? 1:DIAGONAL);
    }

    // Confluences score well, but a spring may start farther upstream.
    // Backtrack only through cells that actually contribute to the selected
    // ravine. This does not change the MFD split or add new discharge.
    private static int upstream(int i,int[] h,double[] flow,double rain) {
        for (int length=0;length<20;length++) {
            int next=-1;
            double best=0;
            for (int d:OFF) {
                int j=i+d;
                if (j%SIDE<6 || j%SIDE>=SIDE-6 || j/SIDE<6 || j/SIDE>=SIDE-6
                        || h[j]<=h[i] || flow[j]*rain<4 || banks(h,j,INNER)<8) continue;
                double total=0;
                for (int out:OFF) total+=weight(h,j,out);
                double incoming=flow[j]*weight(h,j,-d)/total;
                if (incoming>best && incoming>=0.15*flow[i]) {
                    next=j;
                    best=incoming;
                }
            }
            if (next<0) break;
            i=next;
        }
        return i;
    }

    // Opposed banks, sampled across four axes. A side slope alone is
    // not a valley, no matter how far below the nearby summit it is.
    private static int banks(int[] h,int i,int[] across) {
        int lift=0;
        for (int delta:across)
            lift=Math.max(lift,Math.min(h[i-delta],h[i+delta])-h[i]);
        return lift;
    }

    static Headwaters survey(WaterTerrain land,int left,int top,int scale,double rain) {
        int step=2*scale;
        int[] h=new int[N];
        for (int z=0;z<SIDE;z++) for (int x=0;x<SIDE;x++)
            h[z*SIDE+x]=land.meters(left+x*step+scale,top+z*step+scale);
        double[] flow=distribute(h);
        var candidates=new ArrayList<Spring>();
        int pit=-1;
        double best=0;
        float[] spill=null;
        int ceiling=0;
        for (int z=6;z<SIDE-6;z++) for (int x=6;x<SIDE-6;x++) {
            int i=z*SIDE+x;
            if (h[i]<=0 || flow[i]<8) continue;
            int near=banks(h,i,INNER);
            int far=x>=12 && x<SIDE-12 && z>=12 && z<SIDE-12 ? banks(h,i,OUTER) : near;
            int drop=0;
            for (int d:OFF) drop=Math.max(drop,h[i]-h[i+d]);
            int gx=left+x*step+scale,gz=top+z*step+scale;
            if (near<3 || (drop>0 && (far<6 || h[i]<2*land.resolution()))) continue;
            if (drop==0 && (rain<0.37 || flow[i]*rain<12)) continue;
            var point=land.climate(gx,gz);
            int temperature=point.temperature();
            if (!RiverNetwork.spring(point.biome(),temperature)) continue;
            if (drop==0) {
                // Screen for a bowl. Its final shoreline is exclusively
                // determined by the RC5 block contour search.
                double supply=flow[i]*rain/(1+Math.max(0,temperature-1200)/1300.0);
                if (supply<12) continue;
                if (spill==null) {
                    float[] heights=new float[N];
                    for (int k=0;k<N;k++) heights[k]=h[k];
                    spill=LakeBasin.spillHeights(heights,SIDE);
                }
                double depth=spill[i]-h[i];
                if (depth<1.25*land.resolution()) continue;
                double score=Math.log1p(supply)*depth;
                if (score>best) {
                    best=score;
                    pit=i;
                    double fullness=Math.clamp(0.52+0.12*rain+Math.log1p(supply)*0.066,0.55,1);
                    // Do not truncate a well-fed bowl just below its outlet.
                    // The final level still needs a fully closed block contour.
                    if (supply>=28 && rain>=0.5) fullness=1;
                    ceiling=62+(int)((h[i]+Math.min(315,depth*fullness))/land.resolution());
                    if (fullness==1) ceiling+=2;
                }
                continue;
            }
            double relief=Math.sqrt((near+2.0)*(far+4.0));
            double score=Math.log1p(Math.min(230,flow[i]))*(0.35+relief/(relief+35))*
                    (0.72+Math.min(0.28,drop/30.0));
            boolean confined=h[i]>=650 && near>=12 && far>=18;
            if (score<(confined ? 1.90 : 2.1) || (rain<0.7 && flow[i]*rain<(confined ? 8 : 15))) continue;
            candidates.add(new Spring(gx,gz,score));
        }
        candidates.sort(Comparator.comparingDouble(Spring::score).reversed());
        var chosen=new ArrayList<Spring>(MAX_SPRINGS);
        outer: for (var point:candidates) {
            for (var other:chosen)
                if (Math.hypot(point.x-other.x,point.z-other.z)<31*scale) continue outer;
            chosen.add(point);
            if ((chosen.size()==MAX_SPRINGS && point.score()<2.45) || chosen.size()==MAX_SPRINGS+2) break;
        }
        outer: for (int k=0;k<chosen.size();k++) {
            Spring spring=chosen.get(k);
            int i=(spring.x()-left)/step+SIDE*((spring.z()-top)/step);
            if (h[i]<650) continue;
            int first=upstream(i,h,flow,rain);
            if (i==first) continue;
            int x=left+(first%SIDE)*step+scale, z=top+(first/SIDE)*step+scale;
            for (int j=0;j<chosen.size();j++) {
                Spring other=chosen.get(j);
                if (j!=k && Math.hypot(x-other.x(),z-other.z())<15*scale) continue outer;
            }
            var point=land.climate(x,z);
            if (RiverNetwork.spring(point.biome(),point.temperature())) chosen.set(k,new Spring(x,z,spring.score()));
        }
        WaterTerrain.Lake pool=null;
        if (pit>=0) {
            int x=left+(pit%SIDE)*step+scale,z=top+(pit/SIDE)*step+scale;
            pool=land.localLake(left,top,step*SIDE,x,z,ceiling);
            if (pool!=null) pool=pool.withCatchment(BasinRunoff.area(spill,SIDE)[pit]);
        }
        return new Headwaters(List.copyOf(chosen),pool);
    }
}
