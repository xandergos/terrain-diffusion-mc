package com.github.xandergos.terraindiffusionmc.explorer;

import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Stroke;
import java.awt.geom.Line2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Computes coarse-map elevation histograms and summary statistics, and renders them
 * as CSV, JSON, SVG, or PNG. Shared by {@link CoarseHistogramCli} and {@link ExplorerServer}.
 */
public final class CoarseElevationHistogram {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private CoarseElevationHistogram() {
    }

    public record Options(
            int channel,
            int bins,
            Float minOverride,
            Float maxOverride,
            boolean signedSqrt,
            boolean landOnly,
            boolean oceanOnly) {
        public Options {
            if (channel != 0 && channel != 1) {
                throw new IllegalArgumentException("Histogram channel must be 0 (Elev) or 1 (p5), got " + channel);
            }
            if (bins < 1 || bins > 512) {
                throw new IllegalArgumentException("bins must be in [1, 512], got " + bins);
            }
            if (landOnly && oceanOnly) {
                throw new IllegalArgumentException("Cannot specify both landOnly and oceanOnly");
            }
        }
    }

    public record Bin(
            double left,
            double right,
            double center,
            int count,
            double fraction,
            double density) {
    }

    public record Result(
            String seed,
            int ci0,
            int ci1,
            int cj0,
            int cj1,
            int channel,
            String channelName,
            String unit,
            boolean signedSqrt,
            String filter,
            int totalPixels,
            int sampleCount,
            int nanCount,
            int landCount,
            int oceanCount,
            double landFraction,
            double oceanFraction,
            double min,
            double max,
            double mean,
            double std,
            double median,
            Map<String, Double> percentiles,
            double binMin,
            double binMax,
            double binWidth,
            List<Bin> bins) {
    }

    public static Result compute(
            FloatTensor coarseSlice,
            String seed,
            int ci0, int ci1, int cj0, int cj1,
            Options opts) {
        int H = ci1 - ci0;
        int W = cj1 - cj0;
        int plane = H * W;
        if (coarseSlice == null || coarseSlice.data.length < 7 * plane) {
            throw new IllegalArgumentException("Invalid coarse tensor slice for shape [7, " + H + ", " + W + "]");
        }

        int landCount = 0;
        int oceanCount = 0;
        int nanCount = 0;
        double[] buffer = new double[plane];
        int n = 0;

        for (int i = 0; i < plane; i++) {
            float w = coarseSlice.data[6 * plane + i];
            float rawSqrt = (w > 1e-8f) ? coarseSlice.data[opts.channel * plane + i] / w : Float.NaN;
            if (!Float.isFinite(rawSqrt)) {
                nanCount++;
                continue;
            }
            double val = opts.signedSqrt
                    ? rawSqrt
                    : Math.signum(rawSqrt) * (double) rawSqrt * (double) rawSqrt;
            if (!Double.isFinite(val)) {
                nanCount++;
                continue;
            }
            if (val >= 0.0) {
                landCount++;
            } else {
                oceanCount++;
            }
            if (opts.landOnly && val < 0.0) {
                continue;
            }
            if (opts.oceanOnly && val >= 0.0) {
                continue;
            }
            buffer[n++] = val;
        }

        double[] values = Arrays.copyOf(buffer, n);
        Arrays.sort(values);

        int validTotal = landCount + oceanCount;
        double landFrac = validTotal > 0 ? (double) landCount / validTotal : 0.0;
        double oceanFrac = validTotal > 0 ? (double) oceanCount / validTotal : 0.0;

        double min = 0.0, max = 0.0, mean = 0.0, std = 0.0, median = 0.0;
        Map<String, Double> pcts = new LinkedHashMap<>();
        int[] pctKeys = {1, 5, 10, 25, 50, 75, 90, 95, 99};

        if (n > 0) {
            min = values[0];
            max = values[n - 1];
            double sum = 0.0;
            for (double v : values) {
                sum += v;
            }
            mean = sum / n;
            double var = 0.0;
            for (double v : values) {
                double d = v - mean;
                var += d * d;
            }
            std = Math.sqrt(var / n);
            median = percentileSorted(values, 50.0);
            for (int p : pctKeys) {
                pcts.put("p" + p, round3(percentileSorted(values, p)));
            }
        } else {
            for (int p : pctKeys) {
                pcts.put("p" + p, 0.0);
            }
        }

        double binMin = opts.minOverride != null ? opts.minOverride : (n > 0 ? min : -1000.0);
        double binMax = opts.maxOverride != null ? opts.maxOverride : (n > 0 ? max : 1000.0);
        if (binMax <= binMin) {
            binMax = binMin + 1.0;
        }
        double binWidth = (binMax - binMin) / opts.bins;
        int[] counts = new int[opts.bins];
        for (double v : values) {
            if (v < binMin || v > binMax) {
                continue;
            }
            int idx = (int) Math.floor((v - binMin) / binWidth);
            if (idx >= opts.bins) {
                idx = opts.bins - 1;
            }
            if (idx < 0) {
                idx = 0;
            }
            counts[idx]++;
        }

        List<Bin> bins = new ArrayList<>(opts.bins);
        double denom = Math.max(1, n);
        for (int b = 0; b < opts.bins; b++) {
            double left = binMin + b * binWidth;
            double right = left + binWidth;
            double center = 0.5 * (left + right);
            int c = counts[b];
            double frac = c / denom;
            double density = (binWidth > 0.0 && n > 0) ? (c / (n * binWidth)) : 0.0;
            bins.add(new Bin(round3(left), round3(right), round3(center), c, round6(frac), round8(density)));
        }

        String filter = opts.landOnly ? "land" : (opts.oceanOnly ? "ocean" : "all");
        String channelName = opts.channel == 0 ? "Elev" : "p5";
        String unit = opts.signedSqrt ? "sqrt(m)" : "m";

        return new Result(
                seed, ci0, ci1, cj0, cj1,
                opts.channel, channelName, unit, opts.signedSqrt, filter,
                plane, n, nanCount, landCount, oceanCount,
                round6(landFrac), round6(oceanFrac),
                round3(min), round3(max), round3(mean), round3(std), round3(median),
                pcts, round3(binMin), round3(binMax), round3(binWidth), bins);
    }

    public static String toJson(Result result) {
        return GSON.toJson(result);
    }

    public static String toCsv(Result result) {
        StringBuilder sb = new StringBuilder();
        sb.append("bin_left,bin_right,bin_center,count,fraction,density\n");
        for (Bin b : result.bins) {
            sb.append(String.format(Locale.ROOT, "%.3f,%.3f,%.3f,%d,%.6f,%.8f%n",
                    b.left, b.right, b.center, b.count, b.fraction, b.density));
        }
        return sb.toString();
    }

    public static String toSvg(Result result, int width, int height) {
        int padL = 68, padR = 28, padT = 82, padB = 56;
        int plotW = width - padL - padR;
        int plotH = height - padT - padB;

        int maxCount = 1;
        for (Bin b : result.bins) {
            if (b.count > maxCount) {
                maxCount = b.count;
            }
        }
        double yMax = niceCeil(maxCount * 1.12);
        double spanX = Math.max(1e-9, result.binMax - result.binMin);

        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"%d\" height=\"%d\" viewBox=\"0 0 %d %d\" font-family=\"system-ui, -apple-system, 'Segoe UI', sans-serif\">%n",
                width, height, width, height));
        sb.append(String.format(Locale.ROOT, "<rect width=\"%d\" height=\"%d\" fill=\"#ffffff\"/>%n", width, height));

        // Title & summary subtitle
        String title = String.format(Locale.ROOT, "Coarse %s Distribution (%s) — seed %s",
                result.channelName, result.unit, result.seed);
        String subtitle = String.format(Locale.ROOT,
                "ci=[%d, %d) cj=[%d, %d)  ·  n=%d (%s)  ·  land %.1f%% / ocean %.1f%%  ·  mean %.1f ± %.1f  ·  median %.1f  ·  [%.0f, %.0f]",
                result.ci0, result.ci1, result.cj0, result.cj1,
                result.sampleCount, result.filter,
                result.landFraction * 100.0, result.oceanFraction * 100.0,
                result.mean, result.std, result.median,
                result.min, result.max);
        sb.append(String.format(Locale.ROOT,
                "<text x=\"%d\" y=\"28\" font-size=\"16\" font-weight=\"700\" fill=\"#0f172a\">%s</text>%n",
                padL, esc(title)));
        sb.append(String.format(Locale.ROOT,
                "<text x=\"%d\" y=\"48\" font-size=\"11\" fill=\"#475569\">%s</text>%n",
                padL, esc(subtitle)));

        // Horizontal gridlines & Y ticks
        int yTicks = 5;
        for (int t = 0; t <= yTicks; t++) {
            double val = yMax * t / yTicks;
            double y = padT + plotH - (val / yMax) * plotH;
            sb.append(String.format(Locale.ROOT,
                    "<line x1=\"%d\" y1=\"%.1f\" x2=\"%d\" y2=\"%.1f\" stroke=\"#e2e8f0\" stroke-width=\"1\"/>%n",
                    padL, y, padL + plotW, y));
            sb.append(String.format(Locale.ROOT,
                    "<text x=\"%d\" y=\"%.1f\" text-anchor=\"end\" font-size=\"11\" fill=\"#64748b\">%.0f</text>%n",
                    padL - 8, y + 4, val));
        }

        // Histogram bars
        for (Bin b : result.bins) {
            if (b.count <= 0) {
                continue;
            }
            double x0 = padL + ((b.left - result.binMin) / spanX) * plotW;
            double x1 = padL + ((b.right - result.binMin) / spanX) * plotW;
            double bh = (b.count / yMax) * plotH;
            double y = padT + plotH - bh;
            double bw = Math.max(0.8, x1 - x0 - (plotW / result.bins.size() > 4 ? 0.8 : 0.0));
            String fill = b.center < 0.0 ? "#3b82f6" : "#1f9d6b";
            sb.append(String.format(Locale.ROOT,
                    "<rect x=\"%.2f\" y=\"%.2f\" width=\"%.2f\" height=\"%.2f\" fill=\"%s\" fill-opacity=\"0.88\"/>%n",
                    x0, y, bw, bh, fill));
        }

        // Sea-level line (0)
        if (result.binMin <= 0.0 && result.binMax >= 0.0) {
            double x0 = padL + ((0.0 - result.binMin) / spanX) * plotW;
            sb.append(String.format(Locale.ROOT,
                    "<line x1=\"%.2f\" y1=\"%d\" x2=\"%.2f\" y2=\"%d\" stroke=\"#0f172a\" stroke-width=\"1.4\" stroke-dasharray=\"4,3\"/>%n",
                    x0, padT, x0, padT + plotH));
            sb.append(String.format(Locale.ROOT,
                    "<text x=\"%.2f\" y=\"%d\" text-anchor=\"middle\" font-size=\"10\" font-weight=\"600\" fill=\"#0f172a\">0 (%s)</text>%n",
                    x0, padT - 6, esc(result.unit)));
        }

        // Percentile markers: p5, median (p50), p95
        appendMarkerSvg(sb, result.percentiles.getOrDefault("p5", 0.0), "p5", "#64748b", result.binMin, spanX, padL, padT, plotW, plotH, true);
        appendMarkerSvg(sb, result.median, "p50", "#ea580c", result.binMin, spanX, padL, padT, plotW, plotH, false);
        appendMarkerSvg(sb, result.percentiles.getOrDefault("p95", 0.0), "p95", "#64748b", result.binMin, spanX, padL, padT, plotW, plotH, true);

        // Axes
        sb.append(String.format(Locale.ROOT,
                "<line x1=\"%d\" y1=\"%d\" x2=\"%d\" y2=\"%d\" stroke=\"#334155\" stroke-width=\"1.2\"/>%n",
                padL, padT + plotH, padL + plotW, padT + plotH));
        sb.append(String.format(Locale.ROOT,
                "<line x1=\"%d\" y1=\"%d\" x2=\"%d\" y2=\"%d\" stroke=\"#334155\" stroke-width=\"1.2\"/>%n",
                padL, padT, padL, padT + plotH));

        // X ticks
        int xTicks = 8;
        for (int t = 0; t <= xTicks; t++) {
            double val = result.binMin + spanX * t / xTicks;
            double x = padL + (val - result.binMin) / spanX * plotW;
            sb.append(String.format(Locale.ROOT,
                    "<line x1=\"%.1f\" y1=\"%d\" x2=\"%.1f\" y2=\"%d\" stroke=\"#334155\" stroke-width=\"1\"/>%n",
                    x, padT + plotH, x, padT + plotH + 5));
            String fmt = result.signedSqrt ? "%.1f" : "%.0f";
            sb.append(String.format(Locale.ROOT,
                    "<text x=\"%.1f\" y=\"%d\" text-anchor=\"middle\" font-size=\"11\" fill=\"#475569\">" + fmt + "</text>%n",
                    x, padT + plotH + 19, val));
        }

        // Axis labels
        sb.append(String.format(Locale.ROOT,
                "<text x=\"%.1f\" y=\"%d\" text-anchor=\"middle\" font-size=\"12\" font-weight=\"600\" fill=\"#1e293b\">%s (%s)</text>%n",
                padL + plotW / 2.0, height - 14, esc(result.channelName), esc(result.unit)));
        sb.append(String.format(Locale.ROOT,
                "<text x=\"18\" y=\"%.1f\" text-anchor=\"middle\" font-size=\"12\" font-weight=\"600\" fill=\"#1e293b\" transform=\"rotate(-90 18 %.1f)\">Coarse Pixel Count</text>%n",
                padT + plotH / 2.0, padT + plotH / 2.0));

        // Compact legend
        int lx = width - padR - 170;
        int ly = padT + 10;
        sb.append(String.format(Locale.ROOT,
                "<rect x=\"%d\" y=\"%d\" width=\"10\" height=\"10\" fill=\"#3b82f6\"/>"
                        + "<text x=\"%d\" y=\"%d\" font-size=\"10\" fill=\"#334155\">Ocean (&lt; 0)</text>",
                lx, ly, lx + 15, ly + 9));
        sb.append(String.format(Locale.ROOT,
                "<rect x=\"%d\" y=\"%d\" width=\"10\" height=\"10\" fill=\"#1f9d6b\"/>"
                        + "<text x=\"%d\" y=\"%d\" font-size=\"10\" fill=\"#334155\">Land (≥ 0)</text>",
                lx + 84, ly, lx + 99, ly + 9));

        sb.append("</svg>\n");
        return sb.toString();
    }

    public static byte[] toPng(Result result, int width, int height) throws IOException {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        g.setColor(Color.WHITE);
        g.fillRect(0, 0, width, height);

        int padL = 72, padR = 28, padT = 82, padB = 58;
        int plotW = width - padL - padR;
        int plotH = height - padT - padB;

        int maxCount = 1;
        for (Bin b : result.bins) {
            if (b.count > maxCount) {
                maxCount = b.count;
            }
        }
        double yMax = niceCeil(maxCount * 1.12);
        double spanX = Math.max(1e-9, result.binMax - result.binMin);

        Font titleFont = new Font(Font.SANS_SERIF, Font.BOLD, 16);
        Font subFont = new Font(Font.SANS_SERIF, Font.PLAIN, 11);
        Font tickFont = new Font(Font.SANS_SERIF, Font.PLAIN, 11);
        Font labelFont = new Font(Font.SANS_SERIF, Font.BOLD, 12);
        Font smallBold = new Font(Font.SANS_SERIF, Font.BOLD, 10);

        g.setFont(titleFont);
        g.setColor(new Color(0x0f172a));
        g.drawString(String.format(Locale.ROOT, "Coarse %s Distribution (%s) — seed %s",
                result.channelName, result.unit, result.seed), padL, 28);

        g.setFont(subFont);
        g.setColor(new Color(0x475569));
        g.drawString(String.format(Locale.ROOT,
                "ci=[%d, %d) cj=[%d, %d)  |  n=%d (%s)  |  land %.1f%% / ocean %.1f%%  |  mean %.1f ± %.1f  |  median %.1f  |  [%.0f, %.0f]",
                result.ci0, result.ci1, result.cj0, result.cj1,
                result.sampleCount, result.filter,
                result.landFraction * 100.0, result.oceanFraction * 100.0,
                result.mean, result.std, result.median,
                result.min, result.max), padL, 48);

        // Horizontal gridlines & Y ticks
        g.setFont(tickFont);
        int yTicks = 5;
        for (int t = 0; t <= yTicks; t++) {
            double val = yMax * t / yTicks;
            double y = padT + plotH - (val / yMax) * plotH;
            g.setColor(new Color(0xe2e8f0));
            g.draw(new Line2D.Double(padL, y, padL + plotW, y));
            String s = String.format(Locale.ROOT, "%.0f", val);
            FontMetrics fm = g.getFontMetrics();
            g.setColor(new Color(0x64748b));
            g.drawString(s, padL - 8 - fm.stringWidth(s), (float) (y + 4));
        }

        // Bars
        Color oceanColor = new Color(59, 130, 246, 224);
        Color landColor = new Color(31, 157, 107, 224);
        for (Bin b : result.bins) {
            if (b.count <= 0) {
                continue;
            }
            double x0 = padL + ((b.left - result.binMin) / spanX) * plotW;
            double x1 = padL + ((b.right - result.binMin) / spanX) * plotW;
            double bh = (b.count / yMax) * plotH;
            double y = padT + plotH - bh;
            double bw = Math.max(0.8, x1 - x0 - ((double) plotW / result.bins.size() > 4 ? 0.8 : 0.0));
            g.setColor(b.center < 0.0 ? oceanColor : landColor);
            g.fill(new Rectangle2D.Double(x0, y, bw, bh));
        }

        Stroke baseStroke = g.getStroke();
        if (result.binMin <= 0.0 && result.binMax >= 0.0) {
            double x0 = padL + ((0.0 - result.binMin) / spanX) * plotW;
            g.setColor(new Color(0x0f172a));
            g.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, new float[]{4f, 3f}, 0f));
            g.draw(new Line2D.Double(x0, padT, x0, padT + plotH));
            g.setStroke(baseStroke);
            g.setFont(smallBold);
            String txt = "0 (" + result.unit + ")";
            FontMetrics fm = g.getFontMetrics();
            g.drawString(txt, (float) (x0 - fm.stringWidth(txt) / 2.0), padT - 6);
        }

        drawMarkerPng(g, result.percentiles.getOrDefault("p5", 0.0), "p5", new Color(0x64748b), result.binMin, spanX, padL, padT, plotW, plotH, true, smallBold, baseStroke);
        drawMarkerPng(g, result.median, "p50", new Color(0xea580c), result.binMin, spanX, padL, padT, plotW, plotH, false, smallBold, baseStroke);
        drawMarkerPng(g, result.percentiles.getOrDefault("p95", 0.0), "p95", new Color(0x64748b), result.binMin, spanX, padL, padT, plotW, plotH, true, smallBold, baseStroke);

        // Axes
        g.setStroke(new BasicStroke(1.2f));
        g.setColor(new Color(0x334155));
        g.draw(new Line2D.Double(padL, padT + plotH, padL + plotW, padT + plotH));
        g.draw(new Line2D.Double(padL, padT, padL, padT + plotH));

        // X ticks
        g.setFont(tickFont);
        int xTicks = 8;
        String xFmt = result.signedSqrt ? "%.1f" : "%.0f";
        for (int t = 0; t <= xTicks; t++) {
            double val = result.binMin + spanX * t / xTicks;
            double x = padL + (val - result.binMin) / spanX * plotW;
            g.setColor(new Color(0x334155));
            g.draw(new Line2D.Double(x, padT + plotH, x, padT + plotH + 5));
            String s = String.format(Locale.ROOT, xFmt, val);
            FontMetrics fm = g.getFontMetrics();
            g.setColor(new Color(0x475569));
            g.drawString(s, (float) (x - fm.stringWidth(s) / 2.0), padT + plotH + 20);
        }

        // Axis labels
        g.setFont(labelFont);
        g.setColor(new Color(0x1e293b));
        String xLabel = result.channelName + " (" + result.unit + ")";
        FontMetrics xfm = g.getFontMetrics();
        g.drawString(xLabel, (float) (padL + plotW / 2.0 - xfm.stringWidth(xLabel) / 2.0), height - 15);

        String yLabel = "Coarse Pixel Count";
        Graphics2D gr = (Graphics2D) g.create();
        gr.rotate(-Math.PI / 2.0, 18, padT + plotH / 2.0);
        FontMetrics yfm = gr.getFontMetrics();
        gr.drawString(yLabel, (float) (18 - yfm.stringWidth(yLabel) / 2.0), (float) (padT + plotH / 2.0));
        gr.dispose();

        // Legend
        int lx = width - padR - 172;
        int ly = padT + 8;
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 10));
        g.setColor(new Color(0x3b82f6));
        g.fillRect(lx, ly, 10, 10);
        g.setColor(new Color(0x334155));
        g.drawString("Ocean (< 0)", lx + 15, ly + 9);
        g.setColor(new Color(0x1f9d6b));
        g.fillRect(lx + 84, ly, 10, 10);
        g.setColor(new Color(0x334155));
        g.drawString("Land (>= 0)", lx + 99, ly + 9);

        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }

    private static void appendMarkerSvg(StringBuilder sb, double val, String label, String color,
                                        double binMin, double spanX, int padL, int padT, int plotW, int plotH, boolean dotted) {
        if (val < binMin || val > binMin + spanX) {
            return;
        }
        double x = padL + ((val - binMin) / spanX) * plotW;
        String dash = dotted ? " stroke-dasharray=\"2,3\"" : "";
        sb.append(String.format(Locale.ROOT,
                "<line x1=\"%.2f\" y1=\"%d\" x2=\"%.2f\" y2=\"%d\" stroke=\"%s\" stroke-width=\"1.2\"%s/>%n",
                x, padT + 14, x, padT + plotH, color, dash));
        sb.append(String.format(Locale.ROOT,
                "<text x=\"%.2f\" y=\"%d\" text-anchor=\"middle\" font-size=\"10\" fill=\"%s\" font-weight=\"600\">%s</text>%n",
                x, padT + 10, color, esc(label)));
    }

    private static void drawMarkerPng(Graphics2D g, double val, String label, Color color,
                                      double binMin, double spanX, int padL, int padT, int plotW, int plotH,
                                      boolean dotted, Font font, Stroke baseStroke) {
        if (val < binMin || val > binMin + spanX) {
            return;
        }
        double x = padL + ((val - binMin) / spanX) * plotW;
        g.setColor(color);
        if (dotted) {
            g.setStroke(new BasicStroke(1.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, new float[]{2f, 3f}, 0f));
        } else {
            g.setStroke(new BasicStroke(1.5f));
        }
        g.draw(new Line2D.Double(x, padT + 16, x, padT + plotH));
        g.setStroke(baseStroke);
        g.setFont(font);
        FontMetrics fm = g.getFontMetrics();
        g.drawString(label, (float) (x - fm.stringWidth(label) / 2.0), padT + 11);
    }

    private static double percentileSorted(double[] sorted, double p) {
        if (sorted.length == 0) {
            return 0.0;
        }
        if (sorted.length == 1) {
            return sorted[0];
        }
        double pos = (p / 100.0) * (sorted.length - 1);
        int lo = (int) Math.floor(pos);
        int hi = Math.min(sorted.length - 1, lo + 1);
        return sorted[lo] + (pos - lo) * (sorted[hi] - sorted[lo]);
    }

    private static double niceCeil(double val) {
        if (val <= 1.0) {
            return 1.0;
        }
        double exp = Math.floor(Math.log10(val));
        double base = Math.pow(10.0, exp);
        double frac = val / base;
        if (frac <= 1.0) return 1.0 * base;
        if (frac <= 2.0) return 2.0 * base;
        if (frac <= 2.5) return 2.5 * base;
        if (frac <= 5.0) return 5.0 * base;
        return 10.0 * base;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private static double round6(double v) {
        return Math.round(v * 1_000_000.0) / 1_000_000.0;
    }

    private static double round8(double v) {
        return Math.round(v * 100_000_000.0) / 100_000_000.0;
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
