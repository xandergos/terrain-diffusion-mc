package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import com.github.xandergos.terraindiffusionmc.pipeline.hydrology.RiverRoute.Step;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.IntBinaryOperator;
import static com.github.xandergos.terraindiffusionmc.pipeline.hydrology.RiverRoute.*;

/** A braid returns to a channel. Each distributary here must instead
 * reach a different point of the marine shoreline by a downhill path. */
final class Delta {
    private Delta() {}
    private static final int RANGE=76, SIDE=2*RANGE+1;
    private static final int[] OFF={1,SIDE,-1,-SIDE};

    static List<List<Step>> branches(WaterTerrain land,IntBinaryOperator lakes,List<Step> path,
                                     List<List<Step>> existing,Step sea,double q,int scale,long seed) {
        if (sea.y()!=62 || q<4.2 || path.size()<72 || land.ground(sea.x(),sea.z())>62) return existing;
        // A river fed by several springs still has a single estuary.
        // Selection and the two shoreline targets belong to the mouth.
        long salt=land.worldSeed(seed)^key(sea.x(),sea.z())^0x6ab7ce21ab8905c3L;
        if (Drainage.unit(salt)>0.0 || path.get(path.size()-54).y()>65) return existing;
        var occupied=new LongOpenHashSet();
        for (Step s:path) occupied.add(key(s.x(),s.z()));
        for (var arm:existing) for (Step s:arm) occupied.add(key(s.x(),s.z()));
        var arms=new ArrayList<>(existing);
        int sign=Drainage.unit(salt+1)>0 ? 1 : -1;
        double nx=0,nz=0;
        for (int i=0;i<16;i++) {
            double a=Math.PI*i/8,ux=Math.cos(a),uz=Math.sin(a);
            if (land.ground(sea.x()+(int)Math.round(16*ux),sea.z()+(int)Math.round(16*uz))<=62) {
                nx+=ux;
                nz+=uz;
            }
        }
        double norm=Math.hypot(nx,nz);
        if (norm<1) return existing;
        nx/=norm;
        nz/=norm;
        for (int i=0;i<2;i++,sign=-sign) {
            if (arms.size()>existing.size() && (q<7 || Drainage.unit(salt+5)>0.45)) break;
            long k=salt+11L*i;
            int at=Math.max(4,path.size()-1-(int)(77+11*Drainage.unit(k+2)));
            while (at<path.size()-32 && Math.hypot(path.get(at).x()-sea.x(),path.get(at).z()-sea.z())>67) at++;
            Step fork=path.get(at);
            if (fork.y()>65 || land.ground(fork.x(),fork.z())!=fork.y()+1) continue;
            double dx=sea.x()-fork.x(),dz=sea.z()-fork.z(),length=Math.hypot(dx,dz);
            if (length<28 || length>68 || (fork.y()-62)/length>0.059) continue;
            double width=50+2*scale+10*Drainage.unit(k+3);
            Step goal=mouth(land,sea,nx,nz,sign,width);
            if (goal==null) continue;
            double offset=sign*((goal.z()-sea.z())*dx-(goal.x()-sea.x())*dz)/length;
            if (offset<16) continue;
            var arm=coastalPath(land,lakes,occupied,fork,sea,goal,dx/length,dz/length,length,sign,offset,k);
            if (!arm.isEmpty()) {
                arms.add(arm);
                for (Step s:arm) occupied.add(key(s.x(),s.z()));
            }
        }
        return List.copyOf(arms);
    }

    // Select the nearest exposed shore along the coastal tangent.
    // The target depends only on the world, not the incoming path.
    private static Step mouth(WaterTerrain land,Step sea,double nx,double nz,int sign,double width) {
        Step goal=null;
        double best=Double.POSITIVE_INFINITY;
        for (int along=-12;along<=12;along++) {
            double offset=sign*(width+along);
            for (int depth=-22;depth<=22;depth++) {
                double cost=along*along+0.42*depth*depth;
                if (cost>=best) continue;
                int x=sea.x()+(int)Math.round(nx*depth-nz*offset);
                int z=sea.z()+(int)Math.round(nz*depth+nx*offset);
                if (land.ground(x,z)>62) continue;
                for (int d=0;d<4;d++) {
                    int h=land.ground(x+DX[d],z+DZ[d]);
                    if (h>=63 && h<=64 && openSea(land,x,z,nx,nz)) {
                        goal=new Step(x,z,62);
                        best=cost;
                        break;
                    }
                }
            }
        }
        return goal;
    }

    private record Visit(int index,double cost,double estimate) implements Comparable<Visit> {
        public int compareTo(Visit other) {
            int c=Double.compare(estimate,other.estimate);
            return c!=0 ? c : Integer.compare(index,other.index);
        }
    }

    // Least-cost route across the actual coastal plain. A curved lateral
    // preference varies with distance. No raising water or cutting headlands.
    private static List<Step> coastalPath(WaterTerrain land,IntBinaryOperator lakes,LongOpenHashSet occupied,
                                         Step fork,Step sea,Step goal,double dx,double dz,double length,
                                         int sign,double offset,long salt) {
        int baseX=sea.x()-RANGE,baseZ=sea.z()-RANGE;
        int start=(fork.z()-baseZ)*SIDE+fork.x()-baseX;
        int[] parent=new int[SIDE*SIDE];
        double[] best=new double[parent.length];
        Arrays.fill(best,Double.POSITIVE_INFINITY);
        var open=new PriorityQueue<Visit>();
        open.add(new Visit(start,0,0));
        best[start]=0;
        double phase=Drainage.unit(salt+7)*Math.PI;
        double run=(goal.x()-fork.x())*dx+(goal.z()-fork.z())*dz;
        if (run<0.44*length) return List.of();
        int explored=0;
        while (!open.isEmpty() && ++explored<=4500) {
            Visit v=open.remove();
            int i=v.index,x=baseX+i%SIDE,z=baseZ+i/SIDE;
            if (best[i]<v.cost) continue;
            int y=land.ground(x,z)-1;
            if (y<62) {
                var out=new ArrayList<Step>();
                out.add(new Step(x,z,62));
                for (int j=parent[i];j!=start;j=parent[j]) {
                    int u=baseX+j%SIDE,w=baseZ+j/SIDE;
                    out.add(new Step(u,w,land.ground(u,w)-1));
                }
                out.add(fork);
                Collections.reverse(out);
                return List.copyOf(out);
            }
            for (int d=0;d<4;d++) {
                int j=i+OFF[d],u=x+DX[d],w=z+DZ[d];
                int a=u-sea.x(),b=w-sea.z();
                if (a*a+b*b>=RANGE*RANGE || best[j]<=v.cost+1 || occupied.contains(key(u,w))) continue;
                double lateral=sign*(b*dx-a*dz), forward=a*dx+b*dz, f=(forward+length)/length;
                if (f< -0.1 || f>1.68 || lateral< -3 || lateral>offset+18) continue;
                int h=land.ground(u,w)-1;
                if (h>y || lakes.applyAsInt(u,w)!=0) continue;
                if (h<62 && (u!=goal.x() || w!=goal.z() || y>63)) continue;
                double t=Math.clamp((forward+length)/run,0,1);
                double target=offset*(t+0.12*Math.sin(t*Math.PI))+
                        6*Math.sin(t*Math.PI)*Math.sin(t*7+phase);
                double error=lateral-target;
                double cost=v.cost+1+0.034*error*error+0.18*Math.max(0,h-62);
                if (cost>=best[j]) continue;
                best[j]=cost;
                parent[j]=i;
                open.add(new Visit(j,cost,cost+Math.hypot(goal.x()-u,goal.z()-w)));
            }
        }
        return List.of();
    }

    private static boolean openSea(WaterTerrain t,int x,int z,double dx,double dz) {
        for (int d=3;d<=12;d+=3)
            if (t.ground(x+(int)Math.round(dx*d),z+(int)Math.round(dz*d))>62) return false;
        return true;
    }
}
