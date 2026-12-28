package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import com.github.xandergos.terraindiffusionmc.pipeline.noise.FastNoiseLite;
import com.github.xandergos.terraindiffusionmc.pipeline.hydrology.RiverRoute.Step;
import java.util.*;
import java.util.function.IntBinaryOperator;
import static com.github.xandergos.terraindiffusionmc.pipeline.hydrology.RiverRoute.*;

/** Test alternative connected routes on a low-gradient alluvial floor. */
final class Floodplain {
    private Floodplain() {}

    static List<List<Step>> branches(WaterTerrain terrain,IntBinaryOperator lakes,List<Step> path,
                                     double discharge,int scale,long seed) {
        if (discharge<4.0) return List.of();
        int width=(int)Math.ceil(ChannelMask.radius(discharge,scale));
        int span=Math.max(60,11*width);
        var arms=new ArrayList<List<Step>>();
        for (int i=span+(int)(width*3*Drainage.unit(seed+91)); i+span+12<path.size(); i+=span/3) {
            int end=i+(int)(span*(1.93+0.88*Drainage.unit(seed+i)));
            end=Math.min(end,path.size()-13);
            Step start=path.get(i),last=path.get(end);
            double distance=Math.hypot(start.x()-last.x(),start.z()-last.z());
            // A wide alluvial terrace stays braid-friendly across small
            // grade changes. Test the cross-section, not the fall along it.
            if (distance<0.56*span || start.y()-last.y()>distance*(discharge>=9 ? 0.052 : 0.028)) continue;
            boolean flat=true;
            int samples=0,alluvial=0;
            for (int t=i;t<=end;t++) {
                Step s=path.get(t);
                if (terrain.ground(s.x(),s.z())!=s.y()+1) { flat=false; break; }
                if ((t-i)%8!=0) continue;
                Step lo=path.get(Math.max(i,t-9)),hi=path.get(Math.min(end,t+9));
                double dx=hi.x()-lo.x(),dz=hi.z()-lo.z(),length=Math.max(1,Math.hypot(dx,dz));
                for (int sign=-1;sign<=1;sign+=2) {
                    int x=s.x()+(int)Math.round(sign*dz*width*3/length);
                    int z=s.z()-(int)Math.round(sign*dx*width*3/length);
                    if (Math.abs(terrain.ground(x,z)-1-s.y())<=1 && lakes.applyAsInt(x,z)==0) alluvial++;
                    samples++;
                }
            }
            if (!flat || alluvial<samples*0.66) continue;
            var arm=alternative(terrain,lakes,path.subList(i,end+1),width,seed+i);
            if (arm.isEmpty()) continue;
            arms.add(arm);
            if (discharge>15 && arm.size()>span && Drainage.unit(seed+end+7)>-0.18) {
                int begin=(int)(arm.size()*(0.14+0.12*Drainage.unit(seed+end+11)));
                int join=(int)(arm.size()*(0.76+0.18*Drainage.unit(seed+end+19)));
                var thread=alternative(terrain,lakes,arm.subList(begin,join),
                        Math.max(3,width*2/3),seed+end);
                if (!thread.isEmpty()) arms.add(thread);
            }
            // Leave some single-thread reaches between clusters of bars.
            double spacing=Drainage.unit(seed+end+32);
            i=end+(int)(span*(0.26+0.68*spacing));
        }
        return List.copyOf(arms);
    }

    // Relax grid corners only inside the same lowland. Reject a move if it
    // crosses a divide, a lake edge or a higher downstream cell.
    private static List<Step> relax(List<Step> path,WaterTerrain land,IntBinaryOperator lakes,int width) {
        var result=new ArrayList<Step>();
        result.add(path.getFirst());
        for (int i=1;i<path.size();i++) {
            var p=path.get(i);
            int window=Math.min(Math.min(i,path.size()-1-i),2*width);
            double u=0,v=0,sum=0;
            for (int j=-window;j<=window;j++) {
                double weight=window+1-Math.abs(j);
                u+=path.get(i+j).x()*weight;
                v+=path.get(i+j).z()*weight;
                sum+=weight;
            }
            int x=(int)Math.round(u/sum),z=(int)Math.round(v/sum);
            int y=land.ground(x,z)-1;
            if (y>result.getLast().y() || y<path.getLast().y() || lakes.applyAsInt(x,z)!=0) return path;
            Step last=result.getLast();
            int dx=x-last.x(),dz=z-last.z();
            if (dx==0 && dz==0) continue;
            if (Math.abs(dx)>1 || Math.abs(dz)>1) return path;
            if (dx!=0 && dz!=0) {
                int a=land.ground(x,last.z())-1, b=land.ground(last.x(),z)-1;
                boolean left=a>=y && a<=last.y() && lakes.applyAsInt(x,last.z())==0;
                boolean right=b>=y && b<=last.y() && lakes.applyAsInt(last.x(),z)==0;
                if (!left && !right) return path;
                result.add(left && (!right || land.meters(x,last.z())<land.meters(last.x(),z)) ?
                        new Step(x,last.z(),a) : new Step(last.x(),z,b));
            }
            result.add(new Step(x,z,y));
        }
        return result;
    }

    private record Node(int index,double cost,double estimate) implements Comparable<Node> {
        public int compareTo(Node b) {
            int order=Double.compare(estimate,b.estimate);
            return order==0 ? Integer.compare(index,b.index) : order;
        }
    }

    // Least-cost secondary channel. Entice the flow away from the trunk but
    // require a real, uninterrupted downhill route all the way to the rejoin.
    private static List<Step> alternative(WaterTerrain land,IntBinaryOperator lakes,List<Step> path,
                                          int width,long seed) {
        Step a=path.getFirst(),b=path.getLast();
        int x0=a.x(),z0=a.z(),x1=a.x(),z1=a.z();
        for (var v:path) {
            x0=Math.min(x0,v.x()); z0=Math.min(z0,v.z());
            x1=Math.max(x1,v.x()); z1=Math.max(z1,v.z());
        }
        int pad=Math.min(78,7*width);
        x0-=pad; z0-=pad;
        int w=x1+pad-x0+1,h=z1+pad-z0+1;
        double[] cost=new double[w*h];
        int[] previous=new int[cost.length];
        int[] delta={1,w,-1,-w,1+w,1-w,-1+w,-1-w};
        Arrays.fill(cost,Double.POSITIVE_INFINITY);
        var distance=new int[w*h];
        Arrays.fill(distance,10000);
        for (var v:path) distance[(v.z()-z0)*w+v.x()-x0]=0;
        for (int i=w+1;i<distance.length;i++)
            distance[i]=Math.min(distance[i],1+Math.min(distance[i-1],distance[i-w]));
        for (int i=distance.length-w-2;i>=0;i--)
            distance[i]=Math.min(distance[i],1+Math.min(distance[i+1],distance[i+w]));
        // Angular cost favours the local flow direction at the split and
        // rejoin. A perpendicular shortcut must not create a square-ended bar.
        double length=Math.hypot(b.x()-a.x(),b.z()-a.z());
        if (length==0) return List.of();
        double tx=(b.x()-a.x())/length,tz=(b.z()-a.z())/length;
        int[] corner=new int[cost.length];
        var open=new PriorityQueue<Node>();
        int start=(a.z()-z0)*w+a.x()-x0,goal=(b.z()-z0)*w+b.x()-x0;
        open.add(new Node(start,0,0));
        cost[start]=0;
        var roughness=new FastNoiseLite((int)seed);
        roughness.SetFrequency(0.245f/width);
        roughness.SetFractalType(FastNoiseLite.FractalType.FBm);
        roughness.SetFractalOctaves(3);
        int budget=120000;
        while (!open.isEmpty() && budget-->0) {
            var n=open.remove();
            int i=n.index;
            if (i==goal) {
                var result=new ArrayList<Step>();
                int separated=0;
                for (int k=i;;k=previous[k]) {
                    int x=x0+k%w,z=z0+k/w;
                    result.add(new Step(x,z,land.ground(x,z)-1));
                    if (distance[k]>=2.5*width) separated++;
                    if (k==start) break;
                    if (corner[k]!=0) {
                        int bridge=corner[k];
                        int u=x0+bridge%w,v=z0+bridge/w;
                        result.add(new Step(u,v,land.ground(u,v)-1));
                    }
                }
                if (separated<path.size()/4 || result.size()>path.size()*1.7) break;
                Collections.reverse(result);
                var curve=relax(result,land,lakes,width);
                if (FlowGraph.continuous(curve)) return List.copyOf(curve);
                return FlowGraph.continuous(result)?List.copyOf(result):List.of();
            }
            if (n.cost>cost[i] || i%w==0 || i%w==w-1 || i<w || i>=w*(h-1)) continue;
            int line=land.ground(x0+i%w,z0+i/w)-1;
            for (int d:delta) {
                int j=i+d,x=x0+j%w,z=z0+j/w,away=distance[j];
                if (cost[j]<=n.cost || away>pad-2) continue;
                int y=land.ground(x,z)-1;
                if (y>line || line-y>1 || y<b.y() || lakes.applyAsInt(x,z)!=0) continue;
                int dx=j%w-i%w,dz=j/w-i/w;
                int bridge=0;
                boolean diagonal=dx!=0 && dz!=0;
                if (diagonal) {
                    // Price a diagonal at Euclidean length but insist on a
                    // downhill, face-connected passage through its middle.
                    int midX=land.ground(x,z-dz)-1,midZ=land.ground(x-dx,z)-1;
                    boolean crossX=midX<=line && midX>=y && lakes.applyAsInt(x,z-dz)==0;
                    boolean crossZ=midZ<=line && midZ>=y && lakes.applyAsInt(x-dx,z)==0;
                    if (!crossX && !crossZ) continue;
                    bridge=crossX && (!crossZ || land.meters(x,z-dz)<=land.meters(x-dx,z)) ? i+dx : j-dx;
                }
                double stride=diagonal?Math.sqrt(2):1;
                double direction=(tx*dx+tz*dz)/stride;
                double along=((x-a.x())*tx+(z-a.z())*tz)/length;
                double interior=Math.clamp(4*along*(1-along),0,1);
                double relief=land.meters(x,z)/land.resolution()-(y-62);
                double separation=Math.max(0,1.0-away/(4.9*width));
                double resistanceField=roughness.GetNoise((float)(x*tx+z*tz),(float)((z*tx-x*tz)*1.75));
                double resistance=2.7+relief*2.7+3.7*resistanceField
                        +7.5*separation*separation*interior+(1-direction)*(8-6*interior);
                resistance=Math.max(0.4,resistance);
                double next=n.cost+resistance*stride;
                if (next>=cost[j]) continue;
                cost[j]=next;
                previous[j]=i;
                corner[j]=bridge;
                open.add(new Node(j,next,next+0.38*Math.hypot(x-b.x(),z-b.z())));
            }
        }
        return List.of();
    }
}
