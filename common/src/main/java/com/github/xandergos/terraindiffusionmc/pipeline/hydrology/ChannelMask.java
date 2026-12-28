package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import com.github.xandergos.terraindiffusionmc.pipeline.biome.BiomeCatalog;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;
import com.github.xandergos.terraindiffusionmc.pipeline.hydrology.RiverRoute.Step;
import it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntBinaryOperator;
import static com.github.xandergos.terraindiffusionmc.pipeline.hydrology.RiverRoute.*;

/** The surface follows the ground. The excavation below it varies with
 * discharge, grade, the cross-section, and pools along the channel. */
final class ChannelMask {
    private final int[] positions;
    private final int left,top,right,bottom;
    private final List<Step> sill, widening;

    private ChannelMask(Long2FloatOpenHashMap wet,List<Step> sill,List<Step> widening) {
        this.sill=List.copyOf(sill);
        this.widening=List.copyOf(widening);
        int x0=Integer.MAX_VALUE,z0=x0,x1=Integer.MIN_VALUE,z1=x1;
        for (var it=wet.keySet().iterator();it.hasNext();) {
            long k=it.nextLong();
            int x=(int)(k>>32),z=(int)k;
            x0=Math.min(x0,x); x1=Math.max(x1,x);
            z0=Math.min(z0,z); z1=Math.max(z1,z);
        }
        for (var edge:List.of(sill,widening)) for (Step s:edge) {
            x0=Math.min(x0,s.x()); x1=Math.max(x1,s.x());
            z0=Math.min(z0,s.z()); z1=Math.max(z1,s.z());
        }
        // Include the adjacent receiver and inlet for falls at tile seams.
        x0--;x1++;z0--;z1++;
        left=x0; right=x1; top=z0; bottom=z1;
        positions=new int[wet.size()];
        int i=0;
        for (var it=wet.long2FloatEntrySet().fastIterator();it.hasNext();) {
            var entry=it.next();
            long k=entry.getLongKey();
            int x=(int)(k>>32)-left,z=(int)k-top;
            if ((x|z)>=16384) throw new IllegalStateException("Channel exceeds source range");
            // Each coordinate fits in 14 bits even at scale six. The
            // remaining nibble stores depth without another per-pixel array.
            positions[i++]=(x<<18)|(z<<4)|Math.clamp((int)entry.getFloatValue(),1,6);
        }
    }

    boolean intersects(int x,int z,int east,int south) {
        return right>=x && bottom>=z && left<=east && top<=south;
    }

    int bytes() {
        return 160 + Integer.BYTES*positions.length+32*(sill.size()+widening.size());
    }

    void paint(HeightmapData tile,int x0,int z0,float resolution) {
        if (right<x0 || bottom<z0 || left>=x0+tile.width || top>=z0+tile.height) return;
        for (int packed:positions) {
            int x=(packed>>>18)+left-x0,z=((packed>>>4)&16383)+top-z0;
            if (x<0 || z<0 || x>=tile.width || z>=tile.height) continue;
            if (tile.heightmap[z][x]<0 || tile.water[z][x]>0 && tile.channel[z][x]==0) continue;
            tile.water[z][x]=(short)(62+(int)(tile.heightmap[z][x]/resolution));
            tile.channel[z][x]=(byte)Math.max(tile.channel[z][x],packed&15);
            tile.biomeIds[z][x]=(short)(BiomeCatalog.cold(tile.biomeIds[z][x])?37:36);
        }
    }

    void deepen(HeightmapData tile,int x0,int z0,float resolution) {
        for (var s:sill) cut(tile,x0,z0,resolution,s,true);
    }

    void banks(HeightmapData tile,int x0,int z0,float resolution) {
        for (var s:widening) cut(tile,x0,z0,resolution,s,false);
    }

    private static void cut(HeightmapData tile,int x0,int z0,float res,Step s,boolean pass) {
        int x=s.x()-x0,z=s.z()-z0;
        if (x<0 || z<0 || x>=tile.width || z>=tile.height || tile.heightmap[z][x]<0) return;
        int line=tile.water[z][x];
        if (line>0 && (tile.channel[z][x]==0 || line<=s.y() || !pass)) return;
        int depth=64+(int)(tile.heightmap[z][x]/res)-s.y();
        if (depth<2 || depth>4) return;
        tile.water[z][x]=(short)s.y();
        tile.channel[z][x]=(byte)depth;
        tile.biomeIds[z][x]=(short)(BiomeCatalog.cold(tile.biomeIds[z][x])?37:36);
    }

    static double radius(double q,int scale) {
        return Math.clamp(Math.sqrt(q*Math.sqrt(scale))*1.36,1.35,14);
    }

    // Distance controls maturation. Local grade constricts even a mature
    // river in its rapids. A lake outlet already has a collecting basin.
    static double widthAt(double reach,int distance,double grade,int scale,boolean outlet) {
        double f=-Math.expm1(-distance/(310.0+38*scale));
        if (outlet) f=0.49+0.51*f;
        double slope=1.0/(1+Math.max(0,grade-0.007)*13.0);
        double r=0.66+(reach-0.66)*f*slope;
        double minimum=0.66+1.34*Math.clamp((distance-300)/470.0,0,1);
        if (outlet) minimum=Math.max(minimum,Math.min(2.6,reach*0.68));
        return Math.max(minimum,r);
    }

    static ChannelMask build(WaterTerrain terrain,List<Step> path,List<List<Step>> arms,
                             double q,int scale,long seed,boolean outlet,IntBinaryOperator waterline) {
        return build(terrain,path,arms,q,scale,seed,outlet,waterline,0);
    }

    static ChannelMask build(WaterTerrain terrain,List<Step> path,List<List<Step>> arms,
                             double q,int scale,long seed,boolean outlet,IntBinaryOperator waterline,int prior) {
        var wet=new Long2FloatOpenHashMap();
        var axis=new LongOpenHashSet();
        var core=new LongOpenHashSet();
        var sill=new ArrayList<Step>();
        var widening=new ArrayList<Step>();
        double reach=radius(q,scale);
        int forks=0;
        for (var arm:arms) {
            var end=arm.getLast();
            if (end.y()==62 && terrain.ground(end.x(),end.z())<=62) forks++;
        }
        for (int branch=-1;branch<arms.size();branch++) {
            var steps=branch<0 ? path : arms.get(branch);
            boolean outletArm=branch>=0 && branch>=arms.size()-forks;
            for (int i=0;i<steps.size();i++) {
                Step s=steps.get(i);
                int rise=terrain.ground(s.x(),s.z())-1-s.y();
                if (rise<0) {
                    // A shallow pool can contract to a slot between two
                    // shelves. Keep a navigable connection at its sill.
                    if (branch<0 && (outlet || i+prior>=480) && rise==-1)
                        widen(s,terrain,waterline,widening);
                    continue;
                }
                if (rise>0) sill.add(s);
                int lo=Math.max(0,i-26),hi=Math.min(steps.size()-1,i+26);
                double grade=(steps.get(lo).y()-steps.get(hi).y())/(double)Math.max(1,hi-lo);
                if (branch<0 && (rise>0 || i+prior>=400 || outlet) || branch>=0 && reach>=3.2)
                    widen(s,terrain,waterline,widening);
                if (rise>0) continue;
                int period=39*scale;
                double t=(i%period)/(double)period;
                long k=seed+branch*41L+i/period;
                double variation=(1-t)*Drainage.unit(k)+t*Drainage.unit(k+1);
                double r=branch<0 ? widthAt(reach,prior+i,grade,scale,outlet) : Math.max(1.05,reach*0.45);
                if (outletArm) r=Math.clamp(reach*0.52,2.1,5.25);
                if (branch<0 && forks>0) {
                    double split=Math.clamp((i+85.0-path.size())/36,0,1);
                    r*=1-split*(1-1/Math.sqrt(1+0.60*forks));
                }
                r*=1+0.13*variation;
                if (branch<0 && (prior+i>=700 || outlet)) r=Math.max(2,r);
                // Pool-riffle spacing grows with channel width. The thalweg
                // stays navigable. A shallower shelf borders either bank.
                double phase=(i+prior)/(28+4.4*reach);
                int pool=(int)phase;
                double blend=phase-pool;
                blend*=blend*(3-2*blend);
                long sample=seed+branch*53L+pool+119;
                double scour=(1-blend)*Drainage.unit(sample)+blend*Drainage.unit(sample+1);
                double depth=2+Math.min(4,Math.max(0,r-1.6)*(0.31+0.20*scour)/(1+grade*6));
                int w=Math.min(Math.min(i,steps.size()-1-i),Math.min(16,(int)(r*1.6)));
                double cx=0,cz=0,weights=0;
                for (int j=-w;j<=w;j++) {
                    var qj=steps.get(i+j);
                    int weight=w+1-Math.abs(j);
                    cx+=(qj.x()-s.x())*weight;
                    cz+=(qj.z()-s.z())*weight;
                    weights+=weight;
                }
                cx=Math.clamp(cx/weights,-0.6*r,0.6*r);
                cz=Math.clamp(cz/weights,-0.6*r,0.6*r);
                axis.add(key(s.x(),s.z()));
                // Sub-block discs, restricted to the same contour.
                int minZ=(int)Math.ceil(cz-r),maxZ=(int)Math.floor(cz+r);
                for (int v=minZ;v<=maxZ;v++) {
                    double half=Math.sqrt(Math.max(0,r*r-(v-cz)*(v-cz)));
                    for (int u=(int)Math.ceil(cx-half);u<=cx+half;u++) {
                        int x=s.x()+u,z=s.z()+v;
                        if (terrain.ground(x,z)!=s.y()+1) continue;
                        long key=key(x,z);
                        double side=Math.hypot(u-cx,v-cz)/r;
                        float weight=(float)(1.48+(depth-1)*(1-side*side));
                        if (branch<0 && r>=1.55 && Math.abs(u)+Math.abs(v)==1) {
                            core.add(key);
                            weight=Math.max(2,weight);
                        }
                        if (weight>wet.get(key)) wet.put(key,weight);
                    }
                }
                long centre=key(s.x(),s.z());
                wet.put(centre,Math.max(wet.get(centre),(float)(depth+0.5)));
                if (r>=1.55 || branch>=0 && reach>=3) {
                    for (int dv=-1;dv<=1;dv++) for (int du=-1;du<=1;du++) {
                        int x=s.x()+du,z=s.z()+dv;
                        if (terrain.ground(x,z)!=s.y()+1) continue;
                        long neighbour=key(x,z);
                        core.add(neighbour);
                        if (wet.get(neighbour)<2) wet.put(neighbour,2);
                    }
                }
            }
        }
        var border=new LongOpenHashSet();
        for (var it=wet.keySet().iterator();it.hasNext();) {
            long pos=it.nextLong();
            int x=(int)(pos>>32),z=(int)pos;
            for (int d=0;d<4;d++) {
                long other=key(x+DX[d],z+DZ[d]);
                if (!wet.containsKey(other)) { border.add(pos); border.add(other); }
            }
        }
        var add=new LongOpenHashSet();
        var remove=new LongOpenHashSet();
        for (var it=border.iterator();it.hasNext();) {
            long pos=it.nextLong();
            if (axis.contains(pos) || core.contains(pos)) continue;
            int x=(int)(pos>>32),z=(int)pos,h=terrain.ground(x,z);
            int count=0,same=0;
            for (int v=-1;v<=1;v++) for (int u=-1;u<=1;u++) {
                if ((v==0 && u==0) || !wet.containsKey(key(x+u,z+v))) continue;
                count++;
                if ((v==0 || u==0) && terrain.ground(x+u,z+v)==h) same++;
            }
            if (count<=2) remove.add(pos);
            else if (count>=5 && same>=2 && h>62 && !wet.containsKey(pos)) add.add(pos);
        }
        for (var it=remove.iterator();it.hasNext();) wet.remove(it.nextLong());
        for (var it=add.iterator();it.hasNext();) wet.put(it.nextLong(),0.55f);
        // On a bend at a one-block drop the inner diagonal often exposes
        // a dry step to the upstream source. Extend the lower pool by just
        // one block. The bank and reverse reachability passes below still
        // remove any candidate that would open a new spill or dead end.
        for (var it=axis.iterator();it.hasNext();) {
            long pos=it.nextLong();
            int x=(int)(pos>>32),z=(int)pos,h=terrain.ground(x,z);
            for (int d=0;d<4;d++) {
                int u=x+DX[d],v=z+DZ[d];
                long side=key(u,v);
                if (wet.containsKey(side) || h<=63 || terrain.ground(u,v)!=h-1 || waterline.applyAsInt(u,v)>0) continue;
                for (int a=0;a<4;a++) {
                    int tx=u+DX[a],tz=v+DZ[a];
                    if (axis.contains(key(tx,tz)) && terrain.ground(tx,tz)==h-1) {
                        wet.put(side,1f);
                        break;
                    }
                }
            }
        }
        var check=new LongArrayFIFOQueue();
        for (var it=wet.keySet().iterator();it.hasNext();) {
            long pos=it.nextLong();
            if (!axis.contains(pos)) check.enqueue(pos);
        }
        while (!check.isEmpty()) {
            long pos=check.dequeueLong();
            if (!wet.containsKey(pos)) continue;
            int x=(int)(pos>>32),z=(int)pos,h=terrain.ground(x,z);
            boolean supported=true;
            for (int d=0;d<4;d++) {
                int u=x+DX[d],v=z+DZ[d],bank=terrain.ground(u,v);
                if (bank>=h || (bank==h-1 && wet.containsKey(key(u,v)))) continue;
                if (waterline.applyAsInt(u,v)==h-1) continue;
                supported=false;
                break;
            }
            // A one-block drop beside a mature thread is a step, not
            // an unsupported wall. Never expand next to a cliff.
            if (!supported && core.contains(pos)) {
                supported=true;
                for (int d=0;d<4;d++) {
                    if (terrain.ground(x+DX[d],z+DZ[d])<h-1) { supported=false; break; }
                }
            }
            if (supported) continue;
            wet.remove(pos);
            for (int d=0;d<4;d++) {
                int u=x+DX[d],v=z+DZ[d];
                long other=key(u,v);
                if (wet.containsKey(other) && !axis.contains(other) && terrain.ground(u,v)>h)
                    check.enqueue(other);
            }
        }
        for (var it=axis.iterator();it.hasNext();) check.enqueue(it.nextLong());
        while (!check.isEmpty()) {
            long pos=check.dequeueLong();
            int x=(int)(pos>>32),z=(int)pos;
            for (int d=0;d<4;d++) {
                long other=key(x+DX[d],z+DZ[d]);
                if (!wet.containsKey(other) || axis.contains(other)) continue;
                int drop=terrain.ground(x+DX[d],z+DZ[d])-terrain.ground(x,z);
                if (drop==0 || drop==1) {
                    if (drop==1 && wet.get(other)<2) wet.put(other,2);
                    axis.add(other);
                    check.enqueue(other);
                }
            }
        }
        wet.keySet().retainAll(axis);
        // A bank can never overwrite painted water. At this point axis
        // contains every surviving wet column. Reuse it to discard those
        // cuts and keep only the first valid cut on each remaining bank.
        widening.removeIf(bank -> !axis.add(key(bank.x(),bank.z())));
        return new ChannelMask(wet,sill,widening);
    }

    // Allow at most one neighbour on each side. Do not start a side spill
    // into a lower dry valley, alter a lake or tunnel through high ground.
    private static void widen(Step s,WaterTerrain land,IntBinaryOperator water,List<Step> out) {
        for (int d=0;d<4;d++) {
            int x=s.x()+DX[d], z=s.z()+DZ[d];
            int rise=land.ground(x,z)-1-s.y();
            if (rise<0 || rise>2 || water.applyAsInt(x,z)!=0) continue;
            boolean safe=true;
            for (int j=0;j<4;j++) {
                int u=x+DX[j],v=z+DZ[j];
                if (land.ground(u,v)<=s.y() && water.applyAsInt(u,v)<s.y()) { safe=false; break; }
            }
            if (safe) out.add(new Step(x,z,s.y()));
        }
    }
}
