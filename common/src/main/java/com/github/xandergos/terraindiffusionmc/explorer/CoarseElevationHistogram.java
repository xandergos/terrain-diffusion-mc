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

    // =========================================================================
    // Constants
    // =========================================================================

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final int EXPECTED_CHANNELS = 7;
    private static final int WEIGHT_CHANNEL_INDEX = 6;
    private static final float MIN_VALID_WEIGHT = 1e-8f;
    private static final int[] PERCENTILE_KEYS = { 1, 5, 10, 25, 50, 75, 90, 95, 99 };

    private static final double DEFAULT_EMPTY_MIN = -1000.0;
    private static final double DEFAULT_EMPTY_MAX = 1000.0;
    private static final double MIN_SPAN_X = 1e-9;
    private static final double Y_HEADROOM_FACTOR = 1.12;
    private static final int Y_TICK_COUNT = 5;
    private static final int X_TICK_COUNT = 8;
    private static final double MIN_BAR_WIDTH = 0.8;
    private static final double BAR_GAP_WIDTH = 0.8;
    private static final double BAR_GAP_THRESHOLD = 4.0;

    private static final double ROUND_3_FACTOR = 1_000.0;
    private static final double ROUND_6_FACTOR = 1_000_000.0;
    private static final double ROUND_8_FACTOR = 100_000_000.0;

    private static final int COLOR_OCEAN = 0x3b82f6;
    private static final int COLOR_LAND = 0x1f9d6b;
    private static final int COLOR_TEXT_PRIMARY = 0x0f172a;
    private static final int COLOR_TEXT_LABEL = 0x1e293b;
    private static final int COLOR_AXIS = 0x334155;
    private static final int COLOR_TEXT_SECONDARY = 0x475569;
    private static final int COLOR_MARKER_MUTED = 0x64748b;
    private static final int COLOR_GRID = 0xe2e8f0;
    private static final int COLOR_MARKER_MEDIAN = 0xea580c;
    private static final int BAR_ALPHA_PNG = 224;

    private static final ChartLayout SVG_LAYOUT = new ChartLayout(
            68, 28, 82, 56, 170, 10, 14, 10, 19, 14, "  ·  ", "Land (≥ 0)");
    private static final ChartLayout PNG_LAYOUT = new ChartLayout(
            72, 28, 82, 58, 172, 8, 16, 11, 20, 15, "  |  ", "Land (>= 0)");

    private CoarseElevationHistogram() {
    }

    // =========================================================================
    // Public API types
    // =========================================================================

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

    /**
     * Histogram bin retaining full-precision {@code left}/{@code right}/{@code center} bounds
     * (so zero-aligned edges remain exact even when {@link Result#binMin}/{@link Result#binMax}
     * are rounded to 3 decimal places).
     */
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

    // =========================================================================
    // Histogram computation
    // =========================================================================

    private record ExtractedSamples(double[] sortedValues, int landCount, int oceanCount, int nanCount) {
    }

    private record SummaryStats(
            double min,
            double max,
            double mean,
            double std,
            double median,
            Map<String, Double> percentiles) {
    }

    private record BinGrid(double min, double max, double width, int zeroBinIndex) {
        private static final int UNALIGNED = -1;

        boolean isZeroAligned() {
            return zeroBinIndex >= 0;
        }

        int binIndexFor(double value, int binCount) {
            int raw = isZeroAligned()
                    ? zeroBinIndex + (int) Math.floor(value / width)
                    : (int) Math.floor((value - min) / width);
            return Math.max(0, Math.min(binCount - 1, raw));
        }
    }

    /**
     * Computes elevation distribution statistics and histogram bins from a coarse tensor slice
     * with shape {@code [7, ci1 - ci0, cj1 - cj0]}.
     *
     * <p>When automatic bounds span zero ({@code min < 0 < max}) and {@code bins >= 2}, bin edges
     * are aligned to {@code 0.0} and rounded outward via {@link Math#nextUp(double)} so no bar
     * merges ocean ({@code < 0}) and land ({@code >= 0}) pixels.
     */
    public static Result compute(
            FloatTensor coarseSlice,
            String seed,
            int ci0, int ci1, int cj0, int cj1,
            Options opts) {
        int height = ci1 - ci0;
        int width = cj1 - cj0;
        int plane = height * width;
        if (coarseSlice == null || coarseSlice.data.length < EXPECTED_CHANNELS * plane) {
            throw new IllegalArgumentException(
                    "Invalid coarse tensor slice for shape [7, " + height + ", " + width + "]");
        }

        ExtractedSamples samples = extractSamples(coarseSlice, plane, opts);
        SummaryStats stats = computeStatistics(samples.sortedValues());
        BinGrid grid = buildBinGrid(stats.min(), stats.max(), opts, samples.sortedValues().length > 0);
        List<Bin> bins = buildBins(samples.sortedValues(), grid, opts.bins());

        int validTotal = samples.landCount() + samples.oceanCount();
        double landFrac = validTotal > 0 ? (double) samples.landCount() / validTotal : 0.0;
        double oceanFrac = validTotal > 0 ? (double) samples.oceanCount() / validTotal : 0.0;
        String filter = opts.landOnly() ? "land" : (opts.oceanOnly() ? "ocean" : "all");
        String channelName = opts.channel() == 0 ? "Elev" : "p5";
        String unit = opts.signedSqrt() ? "sqrt(m)" : "m";

        return new Result(
                seed, ci0, ci1, cj0, cj1,
                opts.channel(), channelName, unit, opts.signedSqrt(), filter,
                plane, samples.sortedValues().length, samples.nanCount(),
                samples.landCount(), samples.oceanCount(),
                roundTo(landFrac, ROUND_6_FACTOR), roundTo(oceanFrac, ROUND_6_FACTOR),
                roundTo(stats.min(), ROUND_3_FACTOR), roundTo(stats.max(), ROUND_3_FACTOR),
                roundTo(stats.mean(), ROUND_3_FACTOR), roundTo(stats.std(), ROUND_3_FACTOR),
                roundTo(stats.median(), ROUND_3_FACTOR), stats.percentiles(),
                grid.min(), grid.max(),
                grid.width(), bins);
    }

    private static ExtractedSamples extractSamples(FloatTensor coarseSlice, int plane, Options opts) {
        int landCount = 0;
        int oceanCount = 0;
        int nanCount = 0;
        double[] buffer = new double[plane];
        int count = 0;

        for (int i = 0; i < plane; i++) {
            float weight = coarseSlice.data[WEIGHT_CHANNEL_INDEX * plane + i];
            float rawSqrt = (weight > MIN_VALID_WEIGHT)
                    ? coarseSlice.data[opts.channel() * plane + i] / weight
                    : Float.NaN;
            if (!Float.isFinite(rawSqrt)) {
                nanCount++;
                continue;
            }
            double val = opts.signedSqrt()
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
            if ((opts.landOnly() && val < 0.0) || (opts.oceanOnly() && val >= 0.0)) {
                continue;
            }
            buffer[count++] = val;
        }

        double[] sorted = Arrays.copyOf(buffer, count);
        Arrays.sort(sorted);
        return new ExtractedSamples(sorted, landCount, oceanCount, nanCount);
    }

    private static SummaryStats computeStatistics(double[] sorted) {
        Map<String, Double> percentiles = new LinkedHashMap<>();
        if (sorted.length == 0) {
            for (int p : PERCENTILE_KEYS) {
                percentiles.put("p" + p, 0.0);
            }
            return new SummaryStats(0.0, 0.0, 0.0, 0.0, 0.0, percentiles);
        }

        int n = sorted.length;
        double sum = 0.0;
        for (double v : sorted) {
            sum += v;
        }
        double mean = sum / n;
        double variance = 0.0;
        for (double v : sorted) {
            double d = v - mean;
            variance += d * d;
        }
        double std = Math.sqrt(variance / n);
        double median = percentileSorted(sorted, 50.0);
        for (int p : PERCENTILE_KEYS) {
            percentiles.put("p" + p, roundTo(percentileSorted(sorted, p), ROUND_3_FACTOR));
        }
        return new SummaryStats(sorted[0], sorted[n - 1], mean, std, median, percentiles);
    }

    private static BinGrid buildBinGrid(double dataMin, double dataMax, Options opts, boolean hasSamples) {
        double binMin = opts.minOverride() != null
                ? opts.minOverride()
                : (hasSamples ? dataMin : DEFAULT_EMPTY_MIN);
        double binMax = opts.maxOverride() != null
                ? opts.maxOverride()
                : (hasSamples ? dataMax : DEFAULT_EMPTY_MAX);
        if (binMax <= binMin) {
            binMax = binMin + 1.0;
        }

        boolean canAlignZero = opts.minOverride() == null
                && opts.maxOverride() == null
                && binMin < 0.0
                && binMax > 0.0
                && opts.bins() >= 2;
        if (canAlignZero) {
            double approxWidth = (binMax - binMin) / opts.bins();
            int negBins = Math.max(1, Math.min(opts.bins() - 1, (int) Math.round(-binMin / approxWidth)));
            int posBins = opts.bins() - negBins;
            double width = Math.nextUp(Math.max(-binMin / negBins, binMax / posBins));
            return new BinGrid(-negBins * width, posBins * width, width, negBins);
        }
        return new BinGrid(binMin, binMax, (binMax - binMin) / opts.bins(), BinGrid.UNALIGNED);
    }

    private static List<Bin> buildBins(double[] sortedValues, BinGrid grid, int binCount) {
        int[] counts = new int[binCount];
        for (double v : sortedValues) {
            if (v < grid.min() || v > grid.max()) {
                continue;
            }
            counts[grid.binIndexFor(v, binCount)]++;
        }

        int n = sortedValues.length;
        double denom = Math.max(1, n);
        List<Bin> bins = new ArrayList<>(binCount);
        for (int b = 0; b < binCount; b++) {
            double left = grid.min() + b * grid.width();
            double right = left + grid.width();
            double center = 0.5 * (left + right);
            int c = counts[b];
            double frac = c / denom;
            double density = (grid.width() > 0.0 && n > 0) ? (c / (n * grid.width())) : 0.0;
            bins.add(new Bin(
                    left, right, center, c,
                    roundTo(frac, ROUND_6_FACTOR),
                    roundTo(density, ROUND_8_FACTOR)));
        }
        return bins;
    }

    // =========================================================================
    // Serialization & chart rendering
    // =========================================================================

    private record ChartLayout(
            int padL,
            int padR,
            int padT,
            int padB,
            int legendOffsetX,
            int legendOffsetY,
            int markerLineTopOffset,
            int markerLabelOffset,
            int xTickLabelOffset,
            int xAxisLabelBottomMargin,
            String subtitleSeparator,
            String landLegendLabel) {
    }

    private record PlotMetrics(int plotW, int plotH, double yMax, double spanX) {
        double xFor(double value, Result result, ChartLayout layout) {
            return layout.padL() + ((value - result.binMin()) / spanX) * plotW;
        }
    }

    private record BarBounds(double x, double y, double width, double height, boolean isOcean) {
    }

    public static String toJson(Result result) {
        return GSON.toJson(result);
    }

    public static String toCsv(Result result) {
        StringBuilder sb = new StringBuilder();
        sb.append("bin_left,bin_right,bin_center,count,fraction,density\n");
        for (Bin b : result.bins()) {
            sb.append(String.format(Locale.ROOT, "%.3f,%.3f,%.3f,%d,%.6f,%.8f%n",
                    b.left(), b.right(), b.center(), b.count(), b.fraction(), b.density()));
        }
        return sb.toString();
    }

    public static String toSvg(Result result, int width, int height) {
        ChartLayout layout = SVG_LAYOUT;
        PlotMetrics metrics = computePlotMetrics(result, width, height, layout);
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"%d\" height=\"%d\" viewBox=\"0 0 %d %d\" font-family=\"system-ui, -apple-system, 'Segoe UI', sans-serif\">%n",
                width, height, width, height));
        sb.append(String.format(Locale.ROOT, "<rect width=\"%d\" height=\"%d\" fill=\"#ffffff\"/>%n", width, height));

        // Title & summary subtitle
        sb.append(String.format(Locale.ROOT,
                "<text x=\"%d\" y=\"28\" font-size=\"16\" font-weight=\"700\" fill=\"%s\">%s</text>%n",
                layout.padL(), hexColor(COLOR_TEXT_PRIMARY), esc(formatTitle(result))));
        sb.append(String.format(Locale.ROOT,
                "<text x=\"%d\" y=\"48\" font-size=\"11\" fill=\"%s\">%s</text>%n",
                layout.padL(), hexColor(COLOR_TEXT_SECONDARY),
                esc(formatSubtitle(result, layout.subtitleSeparator()))));

        // Horizontal gridlines & Y ticks
        for (int t = 0; t <= Y_TICK_COUNT; t++) {
            double val = metrics.yMax() * t / Y_TICK_COUNT;
            double y = layout.padT() + metrics.plotH() - (val / metrics.yMax()) * metrics.plotH();
            sb.append(String.format(Locale.ROOT,
                    "<line x1=\"%d\" y1=\"%.1f\" x2=\"%d\" y2=\"%.1f\" stroke=\"%s\" stroke-width=\"1\"/>%n",
                    layout.padL(), y, layout.padL() + metrics.plotW(), y, hexColor(COLOR_GRID)));
            sb.append(String.format(Locale.ROOT,
                    "<text x=\"%d\" y=\"%.1f\" text-anchor=\"end\" font-size=\"11\" fill=\"%s\">%.0f</text>%n",
                    layout.padL() - 8, y + 4, hexColor(COLOR_MARKER_MUTED), val));
        }

        // Histogram bars
        for (Bin b : result.bins()) {
            if (b.count() <= 0) {
                continue;
            }
            BarBounds bar = computeBarBounds(b, result, layout, metrics);
            String fill = hexColor(bar.isOcean() ? COLOR_OCEAN : COLOR_LAND);
            sb.append(String.format(Locale.ROOT,
                    "<rect x=\"%.2f\" y=\"%.2f\" width=\"%.2f\" height=\"%.2f\" fill=\"%s\" fill-opacity=\"0.88\"/>%n",
                    bar.x(), bar.y(), bar.width(), bar.height(), fill));
        }

        // Sea-level line (0)
        if (spansZero(result)) {
            double x0 = metrics.xFor(0.0, result, layout);
            sb.append(String.format(Locale.ROOT,
                    "<line x1=\"%.2f\" y1=\"%d\" x2=\"%.2f\" y2=\"%d\" stroke=\"%s\" stroke-width=\"1.4\" stroke-dasharray=\"4,3\"/>%n",
                    x0, layout.padT(), x0, layout.padT() + metrics.plotH(), hexColor(COLOR_TEXT_PRIMARY)));
            sb.append(String.format(Locale.ROOT,
                    "<text x=\"%.2f\" y=\"%d\" text-anchor=\"middle\" font-size=\"10\" font-weight=\"600\" fill=\"%s\">0 (%s)</text>%n",
                    x0, layout.padT() - 6, hexColor(COLOR_TEXT_PRIMARY), esc(result.unit())));
        }

        // Percentile markers: p5, median (p50), p95
        appendMarkerSvg(sb, result.percentiles().getOrDefault("p5", 0.0), "p5", COLOR_MARKER_MUTED,
                result, layout, metrics, true);
        appendMarkerSvg(sb, result.median(), "p50", COLOR_MARKER_MEDIAN,
                result, layout, metrics, false);
        appendMarkerSvg(sb, result.percentiles().getOrDefault("p95", 0.0), "p95", COLOR_MARKER_MUTED,
                result, layout, metrics, true);

        // Axes & X ticks
        sb.append(String.format(Locale.ROOT,
                "<line x1=\"%d\" y1=\"%d\" x2=\"%d\" y2=\"%d\" stroke=\"%s\" stroke-width=\"1.2\"/>%n",
                layout.padL(), layout.padT() + metrics.plotH(),
                layout.padL() + metrics.plotW(), layout.padT() + metrics.plotH(), hexColor(COLOR_AXIS)));
        sb.append(String.format(Locale.ROOT,
                "<line x1=\"%d\" y1=\"%d\" x2=\"%d\" y2=\"%d\" stroke=\"%s\" stroke-width=\"1.2\"/>%n",
                layout.padL(), layout.padT(), layout.padL(), layout.padT() + metrics.plotH(), hexColor(COLOR_AXIS)));
        String xFmt = result.signedSqrt() ? "%.1f" : "%.0f";
        for (int t = 0; t <= X_TICK_COUNT; t++) {
            double val = result.binMin() + metrics.spanX() * t / X_TICK_COUNT;
            double x = metrics.xFor(val, result, layout);
            sb.append(String.format(Locale.ROOT,
                    "<line x1=\"%.1f\" y1=\"%d\" x2=\"%.1f\" y2=\"%d\" stroke=\"%s\" stroke-width=\"1\"/>%n",
                    x, layout.padT() + metrics.plotH(), x, layout.padT() + metrics.plotH() + 5, hexColor(COLOR_AXIS)));
            sb.append(String.format(Locale.ROOT,
                    "<text x=\"%.1f\" y=\"%d\" text-anchor=\"middle\" font-size=\"11\" fill=\"%s\">" + xFmt + "</text>%n",
                    x, layout.padT() + metrics.plotH() + layout.xTickLabelOffset(),
                    hexColor(COLOR_TEXT_SECONDARY), val));
        }

        // Axis labels & legend
        sb.append(String.format(Locale.ROOT,
                "<text x=\"%.1f\" y=\"%d\" text-anchor=\"middle\" font-size=\"12\" font-weight=\"600\" fill=\"%s\">%s (%s)</text>%n",
                layout.padL() + metrics.plotW() / 2.0, height - layout.xAxisLabelBottomMargin(),
                hexColor(COLOR_TEXT_LABEL), esc(result.channelName()), esc(result.unit())));
        sb.append(String.format(Locale.ROOT,
                "<text x=\"18\" y=\"%.1f\" text-anchor=\"middle\" font-size=\"12\" font-weight=\"600\" fill=\"%s\" transform=\"rotate(-90 18 %.1f)\">Coarse Pixel Count</text>%n",
                layout.padT() + metrics.plotH() / 2.0, hexColor(COLOR_TEXT_LABEL),
                layout.padT() + metrics.plotH() / 2.0));

        int lx = width - layout.padR() - layout.legendOffsetX();
        int ly = layout.padT() + layout.legendOffsetY();
        sb.append(String.format(Locale.ROOT,
                "<rect x=\"%d\" y=\"%d\" width=\"10\" height=\"10\" fill=\"%s\"/>"
                        + "<text x=\"%d\" y=\"%d\" font-size=\"10\" fill=\"%s\">Ocean (&lt; 0)</text>",
                lx, ly, hexColor(COLOR_OCEAN), lx + 15, ly + 9, hexColor(COLOR_AXIS)));
        sb.append(String.format(Locale.ROOT,
                "<rect x=\"%d\" y=\"%d\" width=\"10\" height=\"10\" fill=\"%s\"/>"
                        + "<text x=\"%d\" y=\"%d\" font-size=\"10\" fill=\"%s\">%s</text>",
                lx + 84, ly, hexColor(COLOR_LAND), lx + 99, ly + 9, hexColor(COLOR_AXIS),
                esc(layout.landLegendLabel())));
        sb.append("</svg>\n");
        return sb.toString();
    }

    public static byte[] toPng(Result result, int width, int height) throws IOException {
        ChartLayout layout = PNG_LAYOUT;
        PlotMetrics metrics = computePlotMetrics(result, width, height, layout);

        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, width, height);

        Font titleFont = new Font(Font.SANS_SERIF, Font.BOLD, 16);
        Font subFont = new Font(Font.SANS_SERIF, Font.PLAIN, 11);
        Font tickFont = new Font(Font.SANS_SERIF, Font.PLAIN, 11);
        Font labelFont = new Font(Font.SANS_SERIF, Font.BOLD, 12);
        Font smallBold = new Font(Font.SANS_SERIF, Font.BOLD, 10);

        g.setFont(titleFont);
        g.setColor(new Color(COLOR_TEXT_PRIMARY));
        g.drawString(formatTitle(result), layout.padL(), 28);
        g.setFont(subFont);
        g.setColor(new Color(COLOR_TEXT_SECONDARY));
        g.drawString(formatSubtitle(result, layout.subtitleSeparator()), layout.padL(), 48);

        // Horizontal gridlines & Y ticks
        g.setFont(tickFont);
        for (int t = 0; t <= Y_TICK_COUNT; t++) {
            double val = metrics.yMax() * t / Y_TICK_COUNT;
            double y = layout.padT() + metrics.plotH() - (val / metrics.yMax()) * metrics.plotH();
            g.setColor(new Color(COLOR_GRID));
            g.draw(new Line2D.Double(layout.padL(), y, layout.padL() + metrics.plotW(), y));
            String s = String.format(Locale.ROOT, "%.0f", val);
            g.setColor(new Color(COLOR_MARKER_MUTED));
            g.drawString(s, layout.padL() - 8 - g.getFontMetrics().stringWidth(s), (float) (y + 4));
        }

        // Histogram bars
        Color oceanColor = withAlpha(COLOR_OCEAN, BAR_ALPHA_PNG);
        Color landColor = withAlpha(COLOR_LAND, BAR_ALPHA_PNG);
        for (Bin b : result.bins()) {
            if (b.count() <= 0) {
                continue;
            }
            BarBounds bar = computeBarBounds(b, result, layout, metrics);
            g.setColor(bar.isOcean() ? oceanColor : landColor);
            g.fill(new Rectangle2D.Double(bar.x(), bar.y(), bar.width(), bar.height()));
        }

        // Sea-level line & percentile markers
        Stroke baseStroke = g.getStroke();
        if (spansZero(result)) {
            double x0 = metrics.xFor(0.0, result, layout);
            g.setColor(new Color(COLOR_TEXT_PRIMARY));
            g.setStroke(new BasicStroke(
                    1.4f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, new float[] { 4f, 3f }, 0f));
            g.draw(new Line2D.Double(x0, layout.padT(), x0, layout.padT() + metrics.plotH()));
            g.setStroke(baseStroke);
            g.setFont(smallBold);
            String txt = "0 (" + result.unit() + ")";
            g.drawString(txt, (float) (x0 - g.getFontMetrics().stringWidth(txt) / 2.0), layout.padT() - 6);
        }

        drawMarkerPng(g, result.percentiles().getOrDefault("p5", 0.0), "p5", COLOR_MARKER_MUTED,
                result, layout, metrics, true, smallBold, baseStroke);
        drawMarkerPng(g, result.median(), "p50", COLOR_MARKER_MEDIAN,
                result, layout, metrics, false, smallBold, baseStroke);
        drawMarkerPng(g, result.percentiles().getOrDefault("p95", 0.0), "p95", COLOR_MARKER_MUTED,
                result, layout, metrics, true, smallBold, baseStroke);

        // Axes & X ticks
        g.setStroke(new BasicStroke(1.2f));
        g.setColor(new Color(COLOR_AXIS));
        g.draw(new Line2D.Double(
                layout.padL(), layout.padT() + metrics.plotH(),
                layout.padL() + metrics.plotW(), layout.padT() + metrics.plotH()));
        g.draw(new Line2D.Double(layout.padL(), layout.padT(), layout.padL(), layout.padT() + metrics.plotH()));

        g.setFont(tickFont);
        String xFmt = result.signedSqrt() ? "%.1f" : "%.0f";
        for (int t = 0; t <= X_TICK_COUNT; t++) {
            double val = result.binMin() + metrics.spanX() * t / X_TICK_COUNT;
            double x = metrics.xFor(val, result, layout);
            g.setColor(new Color(COLOR_AXIS));
            g.draw(new Line2D.Double(x, layout.padT() + metrics.plotH(), x, layout.padT() + metrics.plotH() + 5));
            String s = String.format(Locale.ROOT, xFmt, val);
            g.setColor(new Color(COLOR_TEXT_SECONDARY));
            g.drawString(s, (float) (x - g.getFontMetrics().stringWidth(s) / 2.0),
                    layout.padT() + metrics.plotH() + layout.xTickLabelOffset());
        }

        // Axis labels & legend
        g.setFont(labelFont);
        g.setColor(new Color(COLOR_TEXT_LABEL));
        String xLabel = result.channelName() + " (" + result.unit() + ")";
        g.drawString(xLabel, (float) (layout.padL() + metrics.plotW() / 2.0 - g.getFontMetrics().stringWidth(xLabel) / 2.0),
                height - layout.xAxisLabelBottomMargin());

        String yLabel = "Coarse Pixel Count";
        Graphics2D gr = (Graphics2D) g.create();
        gr.rotate(-Math.PI / 2.0, 18, layout.padT() + metrics.plotH() / 2.0);
        FontMetrics yfm = gr.getFontMetrics();
        gr.drawString(yLabel, (float) (18 - yfm.stringWidth(yLabel) / 2.0),
                (float) (layout.padT() + metrics.plotH() / 2.0));
        gr.dispose();

        int lx = width - layout.padR() - layout.legendOffsetX();
        int ly = layout.padT() + layout.legendOffsetY();
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 10));
        g.setColor(new Color(COLOR_OCEAN));
        g.fillRect(lx, ly, 10, 10);
        g.setColor(new Color(COLOR_AXIS));
        g.drawString("Ocean (< 0)", lx + 15, ly + 9);
        g.setColor(new Color(COLOR_LAND));
        g.fillRect(lx + 84, ly, 10, 10);
        g.setColor(new Color(COLOR_AXIS));
        g.drawString(layout.landLegendLabel(), lx + 99, ly + 9);

        g.dispose();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }

    private static PlotMetrics computePlotMetrics(Result result, int width, int height, ChartLayout layout) {
        int plotW = width - layout.padL() - layout.padR();
        int plotH = height - layout.padT() - layout.padB();
        int maxCount = 1;
        for (Bin b : result.bins()) {
            if (b.count() > maxCount) {
                maxCount = b.count();
            }
        }
        double yMax = niceCeil(maxCount * Y_HEADROOM_FACTOR);
        double spanX = Math.max(MIN_SPAN_X, result.binMax() - result.binMin());
        return new PlotMetrics(plotW, plotH, yMax, spanX);
    }

    private static BarBounds computeBarBounds(Bin bin, Result result, ChartLayout layout, PlotMetrics metrics) {
        double x0 = metrics.xFor(bin.left(), result, layout);
        double x1 = metrics.xFor(bin.right(), result, layout);
        double barH = (bin.count() / metrics.yMax()) * metrics.plotH();
        double y = layout.padT() + metrics.plotH() - barH;
        double gap = ((double) metrics.plotW() / result.bins().size() > BAR_GAP_THRESHOLD) ? BAR_GAP_WIDTH : 0.0;
        double barW = Math.max(MIN_BAR_WIDTH, x1 - x0 - gap);
        return new BarBounds(x0, y, barW, barH, bin.center() < 0.0);
    }

    private static boolean spansZero(Result result) {
        return result.binMin() <= 0.0 && result.binMax() >= 0.0;
    }

    private static String formatTitle(Result result) {
        return String.format(Locale.ROOT, "Coarse %s Distribution (%s) — seed %s",
                result.channelName(), result.unit(), result.seed());
    }

    private static String formatSubtitle(Result result, String separator) {
        return String.format(Locale.ROOT,
                "ci=[%d, %d) cj=[%d, %d)%sn=%d (%s)%sland %.1f%% / ocean %.1f%%%smean %.1f ± %.1f%smedian %.1f%s[%.0f, %.0f]",
                result.ci0(), result.ci1(), result.cj0(), result.cj1(), separator,
                result.sampleCount(), result.filter(), separator,
                result.landFraction() * 100.0, result.oceanFraction() * 100.0, separator,
                result.mean(), result.std(), separator,
                result.median(), separator,
                result.min(), result.max());
    }

    private static void appendMarkerSvg(
            StringBuilder sb, double val, String label, int rgb,
            Result result, ChartLayout layout, PlotMetrics metrics, boolean dotted) {
        if (val < result.binMin() || val > result.binMin() + metrics.spanX()) {
            return;
        }
        double x = metrics.xFor(val, result, layout);
        String color = hexColor(rgb);
        String dash = dotted ? " stroke-dasharray=\"2,3\"" : "";
        sb.append(String.format(Locale.ROOT,
                "<line x1=\"%.2f\" y1=\"%d\" x2=\"%.2f\" y2=\"%d\" stroke=\"%s\" stroke-width=\"1.2\"%s/>%n",
                x, layout.padT() + layout.markerLineTopOffset(), x, layout.padT() + metrics.plotH(), color, dash));
        sb.append(String.format(Locale.ROOT,
                "<text x=\"%.2f\" y=\"%d\" text-anchor=\"middle\" font-size=\"10\" fill=\"%s\" font-weight=\"600\">%s</text>%n",
                x, layout.padT() + layout.markerLabelOffset(), color, esc(label)));
    }

    private static void drawMarkerPng(
            Graphics2D g, double val, String label, int rgb,
            Result result, ChartLayout layout, PlotMetrics metrics,
            boolean dotted, Font font, Stroke baseStroke) {
        if (val < result.binMin() || val > result.binMin() + metrics.spanX()) {
            return;
        }
        double x = metrics.xFor(val, result, layout);
        g.setColor(new Color(rgb));
        g.setStroke(dotted
                ? new BasicStroke(1.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, new float[] { 2f, 3f }, 0f)
                : new BasicStroke(1.5f));
        g.draw(new Line2D.Double(x, layout.padT() + layout.markerLineTopOffset(), x, layout.padT() + metrics.plotH()));
        g.setStroke(baseStroke);
        g.setFont(font);
        g.drawString(label, (float) (x - g.getFontMetrics().stringWidth(label) / 2.0),
                layout.padT() + layout.markerLabelOffset());
    }

    // =========================================================================
    // Pure math & string utilities
    // =========================================================================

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

    private static double roundTo(double value, double factor) {
        return Math.round(value * factor) / factor;
    }

    private static String hexColor(int rgb) {
        return String.format(Locale.ROOT, "#%06x", rgb);
    }

    private static Color withAlpha(int rgb, int alpha) {
        return new Color((rgb >> 16) & 0xff, (rgb >> 8) & 0xff, rgb & 0xff, alpha);
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
