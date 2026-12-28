package com.github.xandergos.terraindiffusionmc.pipeline.hydrology;

import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import java.util.Arrays;

/**
 * Multiple flow direction over the native conditioning field. Discharge, not a
 * single parent pointer, travels across the grid. The channel mask extracts
 * persistent threads from the distributed runoff. Coordinates are absolute.
 */
final class Drainage {
    // Limit only the history used for local discharge. A channel can cross any
    // number of windows. The remaining margin covers interpolation and lake rims.
    static final int RUN = 18, TRACE = 4, HALO = RUN + TRACE + 9;
    final int left, top, cols, rows, cell;
    final long seed;
    final int[] delta;
    final double[] low, mean, rain, head, px, pz, flow;
    // At most eight facets per site. Fractions include diffuse (sub-channel) flow.
    final double[] fraction;
    final int[] strands;
    final boolean[] wet;
    final double[] tangentX, tangentZ;
    final double[] inflow;

    Drainage(long seed, int scale, int left, int top, int cols, int rows, FloatTensor grid) {
        this.seed = seed;
        this.cell = 256 * scale;
        this.left = left;
        this.top = top;
        this.cols = cols;
        this.rows = rows;
        delta = new int[]{-cols-1, -cols, -cols+1, -1, 1, cols-1, cols, cols+1};
        int n = rows * cols;
        low = new double[n]; mean = new double[n]; rain = new double[n];
        head = new double[n]; px = new double[n]; pz = new double[n];
        flow = new double[n]; fraction = new double[n * 8]; strands = new int[n];
        inflow = new double[n]; tangentX = new double[n]; tangentZ = new double[n];
        for (int i = 0; i < n; i++) {
            double weight = Math.max(1.0e-6, grid.data[6 * n + i]);
            double a = grid.data[i] / weight, b = grid.data[n + i] / weight;
            mean[i] = a * Math.abs(a);
            double p5 = Math.min(mean[i], b * Math.abs(b));
            low[i] = p5 * 0.72 + mean[i] * 0.28;
            rain[i] = mean[i] <= 0 ? 0 : Math.clamp(grid.data[4*n + i] / weight / 810, 0.13, 3.5);
            px[i] = (left + i % cols + 0.5) * cell;
            pz[i] = (top + i / cols + 0.5) * cell;
        }
        prepareValleys();
        distribute();
        accumulate();
        selectStrands();
        wet = channelMask();
        tangents();
    }

    long key(int i) {
        return seed ^ (left + i % cols) * 0x9E3779B97F4A7C15L ^ (top + i / cols) * 0xD6E8FEB86659FD93L;
    }
    static double unit(long x) {
        x = (x ^ (x >>> 30)) * 0xBF58476D1CE4E5B9L;
        x = (x ^ (x >>> 27)) * 0x94D049BB133111EBL;
        return ((x ^ (x >>> 31)) >>> 11) * 0x1.0p-52 - 1;
    }

    private void prepareValleys() {
        // The percentile detects valley bottoms. A larger relief window avoids
        // terminating the stream in every noisy local dip of this statistic.
        int[] kernel = {1, 4, 6, 4, 1};
        for (int z = 2; z < rows - 2; z++) for (int x = 2; x < cols - 2; x++) {
            int i = z * cols + x;
            double smooth = 0;
            for (int dz = -2; dz <= 2; dz++) for (int dx = -2; dx <= 2; dx++) {
                int j = i + dz * cols + dx;
                smooth += kernel[dz + 2] * kernel[dx + 2] * Math.max(0, mean[j] > 0 ? low[j] : low[i]) / 256;
            }
            // Include mean height on the coastal shelf, even for negative p5.
            // A small continuous bias drains exactly flat terraces without cycles.
            double tilt = 0.0002 * (Math.sin((left + x) * 0.071 + unit(seed))
                    + Math.cos((top + z) * 0.059 + unit(seed+1)));
            head[i] = mean[i] <= 0 ? mean[i] : 0.002 + 0.39 * Math.max(0,low[i])
                    + 0.48 * smooth + 0.13 * mean[i] + tilt;
            double gx = low[i-1] - low[i+1], gz = low[i-cols] - low[i+cols];
            double draw = 0.24 / Math.sqrt(gx * gx + gz * gz + 2500);
            px[i] += cell * (draw * gx + 0.17 * unit(key(i)));
            pz[i] += cell * (draw * gz + 0.17 * unit(key(i)+1));
        }
    }

    private void distribute() {
        for (int z = 3; z < rows - 3; z++) for (int x = 3; x < cols - 3; x++) {
            int i = z * cols + x;
            if (mean[i] <= 0) continue;
            double sum = 0;
            double exponent = 1.28 + 0.84 * Math.min(1, (mean[i] - low[i]) / 550);
            for (int d = 0; d < 8; d++) {
                int j = i + delta[d];
                if (head[j] >= head[i]) continue;
                // Limit the coastal gradient to sea level. Offshore depth cannot
                // divert a neighbouring catchment across a coastal headland.
                double drop = head[i] - Math.max(0,head[j]);
                double length = Math.hypot(px[j] - px[i], pz[j] - pz[i]);
                double contour = (d == 0 || d == 2 || d == 5 || d == 7) ? 0.70710678 : 1;
                double amount = contour * Math.pow(drop * cell / length, exponent);
                fraction[8*i+d] = amount;
                sum += amount;
            }
            if (sum > 0) for (int d = 0; d < 8; d++) fraction[8*i+d] /= sum;
        }
    }

    // Propagate pulses, not cumulative totals, to count each parcel of rain once.
    private void accumulate() {
        double[] a = rain.clone(), b = new double[a.length];
        System.arraycopy(a, 0, flow, 0, a.length);
        for (int hop = 0; hop < RUN; hop++) {
            Arrays.fill(b, 0);
            for (int i = 0; i < a.length; i++) {
                if (a[i] == 0) continue;
                for (int d = 0; d < 8; d++) {
                    double part = fraction[8*i+d];
                    if (part > 0) b[i + delta[d]] += a[i] * part;
                }
            }
            for (int i = 0; i < a.length; i++) flow[i] += b[i];
            double[] swap = a; a = b; b = swap;
        }
    }

    private void selectStrands() {
        double[] support = new double[8];
        for (int i = 0; i < flow.length; i++) {
            if (mean[i] <= 0) continue;
            double peak = 0;
            for (int d = 0; d < 8; d++) {
                double share = fraction[i*8+d];
                if (share == 0) { support[d] = 0; continue; }
                int j = i + delta[d];
                // Prefer convergent valleys where other hillslopes also deliver water.
                double converging = Math.max(0, flow[j] - rain[j] - flow[i] * share);
                support[d] = share * (1 + 1.1 * converging / (2 + converging));
                peak = Math.max(peak, support[d]);
            }
            if (peak == 0) continue;
            double relative = Math.clamp(1.09 - 0.021 * flow[i] + 0.075 * unit(key(i)+91), 0.81, 0.998);
            for (int d = 0; d < 8; d++) {
                double share = fraction[8*i + d];
                if (support[d] == peak || (support[d] >= peak * relative && share >= 0.20 && share * flow[i] > 1.53))
                    strands[i] |= 1 << d;
            }
        }
    }

    private boolean[] channelMask() {
        // Greatest bounded upstream witness. A node is visible if it has a spring
        // upstream or four consecutive incoming strands. Advancing either witness by
        // one step always gives a witness for EVERY receiver, even after a fork.
        // No discharge threshold can truncate an established stream at a tile edge.
        boolean[] current = new boolean[flow.length], source = new boolean[flow.length];
        Arrays.fill(current, true);
        for (int i = 0; i < flow.length; i++) {
            double supply = flow[i] - rain[i];
            source[i] = supply >= 0.63 && flow[i] >= 1.78 + 0.38 * unit(key(i)+9);
        }
        for (int hop = 0; hop < TRACE; hop++) {
            var next = source.clone();
            for (int i = 0; i < current.length; i++) if (current[i])
                for (int bits = strands[i]; bits != 0; bits &= bits-1)
                    next[i + delta[Integer.numberOfTrailingZeros(bits)]] = true;
            current = next;
        }
        return current;
    }

    private void tangents() {
        // Discharge-weighted directions shared on both sides of each confluence.
        for (int i = 0; i < flow.length; i++) if (wet[i])
            for (int bits = strands[i]; bits != 0; bits &= bits-1) {
                int d = Integer.numberOfTrailingZeros(bits), j = i + delta[d];
                double dx = px[j] - px[i], dz = pz[j] - pz[i];
                double q = fraction[8*i+d] * flow[i];
                double weight = q / Math.hypot(dx, dz);
                tangentX[i] += dx * weight; tangentZ[i] += dz * weight;
                tangentX[j] += dx * weight; tangentZ[j] += dz * weight;
                inflow[j] += q;
            }
        for (int i = 0; i < flow.length; i++) {
            double len = Math.max(1.e-9, Math.hypot(tangentX[i], tangentZ[i]));
            tangentX[i] /= len;
            tangentZ[i] /= len;
        }
    }
}
