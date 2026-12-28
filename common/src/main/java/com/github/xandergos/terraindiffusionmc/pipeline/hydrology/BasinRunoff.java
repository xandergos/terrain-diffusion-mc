package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import java.util.Arrays;

/**
 * Contributing area on the filled survey grid. A lake and its level
 * spillway form one vertex. Flow crosses that vertex exactly once, even
 * with several inlets or several equivalent outlets. Only a strictly
 * lower vertex may receive a fraction of the discharge.
 */
final class BasinRunoff {
    private BasinRunoff() {}

    static double[] area(float[] surface,int side) {
        int n=surface.length;
        int[] group=new int[n], members=new int[n], begin=new int[n+1];
        Arrays.fill(group,-1);
        int[] delta={-side-1,-side,-side+1,-1,1,side-1,side,side+1};
        int count=0,end=0;
        long[] order=new long[n];
        for (int i=0;i<n;i++) {
            if (group[i]>=0) continue;
            float y=surface[i];
            order[count]=((long)Float.floatToIntBits(Math.max(0,y))<<32)|count;
            begin[count]=end;
            group[i]=count;
            members[end++]=i;
            for (int k=begin[count];k<end;k++) {
                int p=members[k];
                for (int d:delta) {
                    int q=p+d;
                    if (q<0 || q>=n || group[q]>=0 || surface[q]!=y || Math.abs(q%side-p%side)>1) continue;
                    group[q]=count;
                    members[end++]=q;
                }
            }
            count++;
        }
        begin[count]=end;
        Arrays.sort(order,0,count);
        double[] flux=new double[count],area=new double[n];
        double[] parts=new double[8];
        for (int k=count-1;k>=0;k--) {
            int g=(int)order[k];
            float y=surface[members[begin[g]]];
            if (y<=0) continue;
            // Each contributing sample supplies one unit, including rain on a lake.
            double incoming=flux[g]+begin[g+1]-begin[g];
            double sum=0;
            // Most vertices are single samples. Compute their eight
            // downhill weights only once and preserve the summation order.
            int first=members[begin[g]];
            if (begin[g+1]==begin[g]+1 && first>=side && first<n-side
                    && first%side!=0 && first%side!=side-1) {
                area[first]=incoming;
                for (int i=0;i<8;i++) {
                    int d=delta[i];
                    float alt=surface[first+d];
                    double drop=y-Math.max(0,alt);
                    parts[i]=alt>=y?0:drop*drop*(Math.abs(d)==1 || Math.abs(d)==side ? 1.0 : 1/Math.sqrt(8));
                    sum+=parts[i];
                }
                for (int i=0;i<8;i++) if (parts[i]>0)
                    flux[group[first+delta[i]]]+=incoming*(parts[i]/sum);
                continue;
            }
            for (int j=begin[g];j<begin[g+1];j++) {
                int p=members[j];
                area[p]=incoming;
                for (int d:delta) sum+=weight(surface,p,d,side);
            }
            if (sum<=0) continue;
            for (int j=begin[g];j<begin[g+1];j++) {
                int p=members[j];
                for (int d:delta) {
                    double part=weight(surface,p,d,side);
                    if (part>0) flux[group[p+d]]+=incoming*(part/sum);
                }
            }
        }
        return area;
    }

    private static double weight(float[] y,int p,int d,int side) {
        int q=p+d;
        if (q<0 || q>=y.length || y[q]>=y[p] || Math.abs(q%side-p%side)>1) return 0;
        double drop=y[p]-Math.max(0,y[q]);
        return drop*drop*(Math.abs(d)==1 || Math.abs(d)==side ? 1.0 : 1/Math.sqrt(8));
    }
}
