package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import java.util.ArrayList;
import java.util.List;

final class SpillBasins {
    private static final int GRID = 64;
    private static final int SIDE = 192;
    private static final int[] NEAR = new int[]{1, 192, -1, -192};

    private SpillBasins() {
    }

    // Survey heights are signed integral metres. A monotone bucket
    // queue therefore gives the same minimum spill level as the more
    // general floating-point priority flood, in linear time.
    static float[] spillHeights(float[] heights,int side) {
        int min=Short.MAX_VALUE,max=Short.MIN_VALUE;
        for (float h:heights) {
            min=Math.min(min,(int)h);
            max=Math.max(max,(int)h);
        }
        int[] head=new int[max-min+1], next=new int[heights.length];
        float[] escape=new float[heights.length];
        java.util.Arrays.fill(escape,Float.NaN);
        int[] offsets={-side-1,-side,-side+1,-1,1,side-1,side,side+1};
        // List links are one-based so zero means an empty bucket.
        for (int i=0;i<heights.length;i++) {
            if (i>=side && i<heights.length-side && i%side!=0 && i%side!=side-1) continue;
            int k=(int)heights[i]-min;
            next[i]=head[k];
            head[k]=i+1;
            escape[i]=heights[i];
        }
        for (int k=0;k<head.length;k++) {
            while (head[k]!=0) {
                int i=head[k]-1;
                head[k]=next[i];
                for (int d:offsets) {
                    int j=i+d;
                    // Both vertical borders have already been visited.
                    if (j<0 || j>=escape.length || !Float.isNaN(escape[j])) continue;
                    int level=Math.max(k,(int)heights[j]-min);
                    escape[j]=level+min;
                    next[j]=head[level];
                    head[level]=j+1;
                }
            }
        }
        return escape;
    }

    static List<WaterTerrain.Lake> find(WaterTerrain land, int u, int v, int scale, double rain) {
        if (rain < 0.15) {
            return List.of();
        } else {
            int span = 128 * scale;
            int left = (u - 1) * span;
            int top = (v - 1) * span;
            float[] h = new float[36864];

            for (int j = 0; j < 3; j++) {
                for (int i = 0; i < 3; i++) {
                    short[] samples = land.surveyHeights(u + i - 1, v + j - 1);

                    for (int r = 0; r < 64; r++) {
                        for (int c = 0; c < 64; c++) {
                            h[(j * 64 + r) * 192 + i * 64 + c] = samples[r * 64 + c];
                        }
                    }
                }
            }

            LocalTerrainProvider.generationCheckpoint();
            double[] runoff=null;
            float[] spill = spillHeights(h, SIDE);
            boolean[] visited = new boolean[h.length];
            int[] queue = new int[h.length];
            ArrayList<WaterTerrain.Lake> lakes = new ArrayList<>();

            for (int z = 64; z < 128; z++) {
                for (int x = 64; x < 128; x++) {
                    int k = z * 192 + x;
                    if (!visited[k] && !(h[k] >= spill[k]) && !(spill[k] <= 0.0F)) {
                        int n = 1;
                        int pit = k;
                        queue[0] = k;
                        visited[k] = true;

                        for (int front = 0; front < n; front++) {
                            int i = queue[front];
                            if (h[i] < h[pit] || h[i] == h[pit] && i < pit) {
                                pit = i;
                            }

                            for (int d : NEAR) {
                                int j = i + d;
                                if (!visited[j] && spill[j] == spill[k] && !(h[j] >= spill[j])) {
                                    queue[n++] = j;
                                    visited[j] = true;
                                }
                            }
                        }

                        if (pit % 192 / 64 == 1 && pit / 192 / 64 == 1 && !(h[pit] <= 0.0F)) {
                            float depth = spill[k] - h[pit];
                            // A hanging valley can be narrower than two grid samples.
                            // Require convergent flow before testing a small mountain pit.
                            boolean small=n<2 || n*rain<0.50 || depth<land.resolution()*0.58;
                            if (small && depth>=1 && (n>=2 || h[pit]>850 || depth>=land.resolution()*0.22)) {
                                if (runoff==null) runoff=BasinRunoff.area(spill,SIDE);
                                // Even if the depth rounds to less than one block, the
                                // actual contour can enclose a lake. Strong throughflow
                                // must get the same shoreline check at every scale.
                                if (runoff[pit]>=512 || h[pit]>850 && depth>=land.resolution()*0.32
                                        && runoff[pit]*rain>=6) small=false;
                            }
                            if (!small) {
                                int gx = left + (2 * (pit % 192) + 1) * scale;
                                int gz = top + (2 * (pit / 192) + 1) * scale;
                                int ceiling = 62 + (int)((h[pit] + Math.min(720.0, depth + Math.max(18.0, depth * 0.1))) / land.resolution());
                                // A small kettle can spill into a much larger valley. Limit
                                // the fine contour probe to its surveyed footprint plus a
                                // dry rim, and never close a contour against the crop.
                                int minX=192,minZ=192,maxX=0,maxZ=0;
                                for (int j=0;j<n;j++) {
                                    int a=queue[j]%192,b=queue[j]/192;
                                    minX=Math.min(minX,a); maxX=Math.max(maxX,a);
                                    minZ=Math.min(minZ,b); maxZ=Math.max(maxZ,b);
                                }
                                int cells=1+Math.max(maxX-minX,maxZ-minZ);
                                int side=Math.min(192,cells+2*Math.max(8,cells/3));
                                int a=Math.clamp((minX+maxX+1-side)/2,0,192-side);
                                int b=Math.clamp((minZ+maxZ+1-side)/2,0,192-side);
                                WaterTerrain.Lake body=land.bowl(left+a*2*scale,top+b*2*scale,side*2*scale,gx,gz,ceiling);
                                if (body!=null) {
                                    // Several small minima can resolve to the same exact lake.
                                    int first=body.cells().nextSetBit(0);
                                    int bx=body.x()+first%body.side(),bz=body.z()+first/body.side();
                                    boolean duplicate=false;
                                    for (var other:lakes) if (other.line()==body.line() && other.contains(bx,bz)) {
                                        duplicate=true; break;
                                    }
                                    if (!duplicate) {
                                        if (runoff==null) runoff=BasinRunoff.area(spill,SIDE);
                                        lakes.add(body.withCatchment(runoff[pit]));
                                    }
                                }
                            }
                        }
                    }
                }
            }

            return List.copyOf(lakes);
        }
    }
}
