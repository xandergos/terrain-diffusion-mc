package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import com.github.xandergos.terraindiffusionmc.pipeline.biome.BiomeCatalog;
import java.util.List;
import com.github.xandergos.terraindiffusionmc.pipeline.hydrology.RiverRoute.Step;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider.HeightmapData;

/** Wet banks and low bars between rejoining channels. Draw after the
 * channels so wetland vegetation never takes over the river itself. */
final class Wetlands {
    private Wetlands() {}
    static final int MAX_MARGIN=3*(7+2*6);

    static void paint(RiverRoute route,HeightmapData tile,int left,int top,float resolution,int scale) {
        var arms=route.arms();
        if (arms.isEmpty()) return;
        int radius=7+2*scale;
        int right=left+tile.width-1,bottom=top+tile.height-1;
        int margin=radius*3;
        if (!route.mask().intersects(left-margin,top-margin,right+margin,bottom+margin)) return;
        for (int i=0;i<arms.size();i++) {
            var arm=arms.get(i);
            // Delta branches end in the sea. A braid rejoins its parent,
            // which can itself be another arm.
            for (int j=i-1;j>=-1;j--) {
                List<Step> parent=j<0 ? route.path() : arms.get(j);
                int start=parent.indexOf(arm.getFirst());
                if (start<0) continue;
                int end=parent.lastIndexOf(arm.getLast());
                if (end<=start) continue;
                shelf(arm,0,arm.size()-1,tile,left,top,resolution,radius);
                shelf(parent,start,end,tile,left,top,resolution,radius);
                break;
            }
        }
    }

    // A continuous, world-anchored variation of bank moisture avoids
    // circular boundaries and gives the same answer on both sides of a seam.
    private static double moisture(int x,int z) {
        long k=RiverRoute.key(x>>3,z>>3);
        double tx=(x&7)*0.125,tz=(z&7)*0.125;
        long east=k+(1L<<32),south=RiverRoute.key(x>>3,(z>>3)+1);
        return (1-tz)*((1-tx)*Drainage.unit(k)+tx*Drainage.unit(east))
                +tz*((1-tx)*Drainage.unit(south)+tx*Drainage.unit(south+(1L<<32)));
    }

    private static void shelf(List<Step> path,int start,int end,HeightmapData tile,int left,int top,
                              float resolution,int radius) {
        // Follow irregular low terraces on both sides of the braid.
        // Sample by path position, so neighbouring tiles see identical lobes.
        var first=path.get(start);
        long salt=RiverRoute.key(first.x(),first.z());
        for (int i=start;i<=end;i+=4) {
            var p=path.get(i);
            int u=p.x()-left,v=p.z()-top;
            int margin=radius*3;
            if (u+margin<0 || v+margin<0 || u-margin>=tile.width || v-margin>=tile.height) continue;
            double t=(i-start)/(1.65*radius);
            int segment=(int)t;
            t-=segment;
            t=t*t*(3-2*t);
            long key=salt+segment;
            double breadth=(1-t)*Drainage.unit(key)+t*Drainage.unit(key+1);
            int r=(int)Math.round(radius*(0.99+0.57*breadth));
            u+=(int)Math.round(radius*0.68*((1-t)*Drainage.unit(key+171)+t*Drainage.unit(key+172)));
            v+=(int)Math.round(radius*0.68*((1-t)*Drainage.unit(key+361)+t*Drainage.unit(key+362)));
            for (int z=Math.max(0,v-r);z<=Math.min(v+r,tile.height-1);z++) {
                int dx=(int)Math.sqrt(r*r-(z-v)*(z-v));
                for (int x=Math.max(0,u-dx);x<=Math.min(u+dx,tile.width-1);x++) {
                    if (tile.water[z][x]!=0 || tile.heightmap[z][x]<0) continue;
                    short biome=tile.biomeIds[z][x];
                    int bank=62+(int)(tile.heightmap[z][x]/resolution)-p.y();
                    if (bank<0 || bank>2 || biome==6 || biome==7 || BiomeCatalog.cold(biome)) continue;
                    int d2=(x-u)*(x-u)+(z-v)*(z-v);
                    if (d2>0.52*r*r && d2>r*r*(0.78+0.32*moisture(x+left,z+top))) continue;
                    tile.biomeIds[z][x]=switch (biome) {
                        case 7,23,24,25 -> 7;
                        case 5,22,26,27,28,31,35,38,39,40,41,42,43,44,45,46,47,48,49,50 -> biome;
                        default -> 6;
                    };
                }
            }
        }
    }
}
