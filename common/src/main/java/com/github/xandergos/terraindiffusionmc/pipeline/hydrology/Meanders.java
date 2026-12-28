package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import com.github.xandergos.terraindiffusionmc.pipeline.hydrology.RiverRoute.Step;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntBinaryOperator;

/** Re-route the trunk on the alluvial floor before looking for branches.
 * Pin both ends, natural lake contours, saddles and steep drops. */
final class Meanders {
    private Meanders() {}

    static ArrayList<Step> fit(WaterTerrain land, IntBinaryOperator water, List<Step> path,
                               long seed, double q, int scale) {
        var result=new ArrayList<Step>(path.size());
        int span=(int)Math.clamp(64 + 9*ChannelMask.radius(q,scale),74,184);
        int start=0;
        while (start<path.size()) {
            Step a=path.get(start);
            int end=start;
            if (land.ground(a.x(),a.z())==a.y()+1) {
                while (end+1<path.size()) {
                    Step b=path.get(end+1);
                    Step prev=path.get(end);
                    if (land.ground(b.x(),b.z())!=b.y()+1 || b.y()>prev.y() || prev.y()-b.y()>1) break;
                    end++;
                }
            }
            result.add(a);
            int i=start;
            while (i<end) {
                long k=seed+RiverRoute.key(path.get(i).x(),path.get(i).z());
                int next=Math.min(end,i+(int)(span*(1+0.29*Drainage.unit(k))));
                if (end-next<32) next=end;
                follow(result,path,i,next,land,water,k);
                i=next;
            }
            start=end+1;
        }
        return result;
    }

    // A pinched bank can block a long curve while leaving room either
    // side. Retry smaller reaches, keeping the constriction pinned in place.
    private static void follow(ArrayList<Step> out,List<Step> path,int i,int end,WaterTerrain land,
                               IntBinaryOperator water,long salt) {
        if (end-i>=32 && bend(out,path.subList(i,end+1),land,water,salt)) return;
        if (end-i<70) {
            out.addAll(path.subList(i+1,end+1));
            return;
        }
        int split=i+(int)((end-i)*(0.5+0.07*Drainage.unit(salt+11)));
        follow(out,path,i,split,land,water,salt+17);
        follow(out,path,split,end,land,water,salt+29);
    }

    private static boolean bend(ArrayList<Step> out,List<Step> old,WaterTerrain land,IntBinaryOperator lakes,long salt) {
        Step a=old.getFirst(),b=old.getLast();
        double dx=b.x()-a.x(),dz=b.z()-a.z(),length=Math.hypot(dx,dz);
        // A gentle slope can lose several blocks over a single bend.
        // Require an actual descending staircase at every sample.
        if (length<0.69*(old.size()-1) || a.y()-b.y()>0.062*length) return false;
        double nx=-dz/length,nz=dx/length;
        double left=0,right=0;
        for (Step s:old) {
            double dev=nx*(s.x()-a.x())+nz*(s.z()-a.z());
            left=Math.min(left,dev);
            right=Math.max(right,dev);
        }
        if (right-left>0.14*length) return false;
        int n=(int)Math.ceil(length*2.5);
        // Prefer the side where runoff already moved away from the chord.
        double side=Math.abs(left+right)>2 ? Math.signum(left+right) : Math.copySign(1,Drainage.unit(salt+2));
        double asymmetry=0.28*Drainage.unit(salt+3);
        double width=Math.min(44,length*(0.225+0.055*Drainage.unit(salt+4)));
        int anchor=out.size();
        for (int attempt=0;attempt<6;attempt++) {
            double amplitude=side*width*(attempt%2==0?1:-1)*Math.pow(0.65,attempt/2);
            boolean valid=true;
            for (int j=1;j<=n;j++) {
                double t=(double)j/n, u=Math.PI*(t+asymmetry*Math.sin(Math.PI*t)*0.45);
                double offset=amplitude*Math.sin(u)*Math.sin(u);
                int x=a.x()+(int)Math.round(t*dx+nx*offset);
                int z=a.z()+(int)Math.round(t*dz+nz*offset);
                Step prev=out.getLast();
                if (prev.x()==x && prev.z()==z) continue;
                int y=land.ground(x,z)-1;
                if (Math.abs(prev.x()-x)>1 || Math.abs(prev.z()-z)>1 || y<b.y()
                        || y>prev.y() || prev.y()-y>1 || lakes.applyAsInt(x,z)!=0) {
                    valid=false;
                    break;
                }
                if (x!=prev.x() && z!=prev.z()) {
                    int east=middle(land,lakes,x,prev.z(),y,prev.y());
                    int south=middle(land,lakes,prev.x(),z,y,prev.y());
                    if (east<0 && south<0) { valid=false; break; }
                    out.add(east>=0 && (south<0 || land.meters(x,prev.z())<=land.meters(prev.x(),z))
                            ? new Step(x,prev.z(),east) : new Step(prev.x(),z,south));
                }
                out.add(new Step(x,z,y));
            }
            if (valid && out.getLast().equals(b)) return true;
            out.subList(anchor,out.size()).clear();
        }
        return false;
    }

    private static int middle(WaterTerrain land,IntBinaryOperator lakes,int x,int z,int low,int high) {
        int y=land.ground(x,z)-1;
        return y>=low && y<=high && lakes.applyAsInt(x,z)==0 ? y : -1;
    }
}
