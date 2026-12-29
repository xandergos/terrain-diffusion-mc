package com.github.xandergos.terraindiffusionmc.explorer;

import com.github.xandergos.terraindiffusionmc.config.ConfigValues;
import com.github.xandergos.terraindiffusionmc.config.TomlConfigIO;
import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.platform.PlatformPaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Standalone CLI utility for computing elevation histograms from a generated coarse map
 * without starting Minecraft. Loads only {@code coarse_model.onnx} for fast execution.
 */
public final class CoarseHistogramCli {
    private CoarseHistogramCli() {
    }

    public static void main(String[] args) throws Exception {
        long seed = 0L;
        int centerI = 0, centerJ = 0, size = 100;
        Integer ci0Arg = null, ci1Arg = null, cj0Arg = null, cj1Arg = null;
        int channel = 0;
        int bins = 80;
        Float minOverride = null, maxOverride = null;
        boolean signedSqrt = false, landOnly = false, oceanOnly = false;
        Path gameDir = Path.of(".").toAbsolutePath().normalize();
        Path configDir = null;
        String device = "auto";
        boolean localOnly = false;
        boolean noValidate = false;
        String outPrefix = "coarse-elevation-histogram";
        String formatStr = "svg,png,csv,json";
        int width = 960, height = 520;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--seed" -> seed = parseSeed(nextArg(args, ++i, a));
                case "--size" -> size = Integer.parseInt(nextArg(args, ++i, a));
                case "--center-i" -> centerI = Integer.parseInt(nextArg(args, ++i, a));
                case "--center-j" -> centerJ = Integer.parseInt(nextArg(args, ++i, a));
                case "--ci0" -> ci0Arg = Integer.parseInt(nextArg(args, ++i, a));
                case "--ci1" -> ci1Arg = Integer.parseInt(nextArg(args, ++i, a));
                case "--cj0" -> cj0Arg = Integer.parseInt(nextArg(args, ++i, a));
                case "--cj1" -> cj1Arg = Integer.parseInt(nextArg(args, ++i, a));
                case "--channel" -> channel = Integer.parseInt(nextArg(args, ++i, a));
                case "--bins" -> bins = Integer.parseInt(nextArg(args, ++i, a));
                case "--min" -> minOverride = Float.parseFloat(nextArg(args, ++i, a));
                case "--max" -> maxOverride = Float.parseFloat(nextArg(args, ++i, a));
                case "--signed-sqrt" -> signedSqrt = true;
                case "--land-only" -> landOnly = true;
                case "--ocean-only" -> oceanOnly = true;
                case "--game-dir" -> gameDir = Path.of(nextArg(args, ++i, a)).toAbsolutePath().normalize();
                case "--config-dir" -> configDir = Path.of(nextArg(args, ++i, a)).toAbsolutePath().normalize();
                case "--device" -> device = nextArg(args, ++i, a);
                case "--local-only" -> localOnly = true;
                case "--no-validate" -> noValidate = true;
                case "--out" -> outPrefix = nextArg(args, ++i, a);
                case "--format", "--formats" -> formatStr = nextArg(args, ++i, a);
                case "--width" -> width = Integer.parseInt(nextArg(args, ++i, a));
                case "--height" -> height = Integer.parseInt(nextArg(args, ++i, a));
                case "--help", "-h" -> {
                    printUsage();
                    return;
                }
                default -> throw new IllegalArgumentException("Unknown flag: " + a + " (pass --help for usage)");
            }
        }

        int half = size / 2;
        int ci0 = ci0Arg != null ? ci0Arg : centerI - half;
        int ci1 = ci1Arg != null ? ci1Arg : centerI + (size - half);
        int cj0 = cj0Arg != null ? cj0Arg : centerJ - half;
        int cj1 = cj1Arg != null ? cj1Arg : centerJ + (size - half);
        if (ci1 <= ci0 || cj1 <= cj0) {
            throw new IllegalArgumentException("Invalid coarse bounds: ci=[" + ci0 + "," + ci1 + ") cj=[" + cj0 + "," + cj1 + ")");
        }

        Map<String, String> configOverrides = new LinkedHashMap<>();
        configOverrides.put("inference.device", device);
        if (noValidate) {
            configOverrides.put("validate_model", "false");
        }
        Path effectiveConfigDir = prepareConfigDir(configDir, "td-histogram-config", configOverrides);
        // Avoid macOS AppKit hang when rendering PNG histograms with AWT/ImageIO.
        System.setProperty("java.awt.headless", "true");
        // Configure platform paths and runtime overrides BEFORE touching model/config classes.
        PlatformPaths.configure(effectiveConfigDir, gameDir);
        if (localOnly) {
            System.setProperty("terraindiffusion.localModelsOnly", "true");
        }

        Set<String> formats = new LinkedHashSet<>();
        for (String f : formatStr.toLowerCase(Locale.ROOT).split(",")) {
            String trimmed = f.trim();
            if (!trimmed.isEmpty()) {
                formats.add(trimmed);
            }
        }

        try {
            LocalTerrainProvider.initCoarseOnly(seed);
            FloatTensor slice = LocalTerrainProvider.getPipelineCoarse(ci0, cj0, ci1, cj1);
            CoarseElevationHistogram.Options opts = new CoarseElevationHistogram.Options(
                    channel, bins, minOverride, maxOverride, signedSqrt, landOnly, oceanOnly);
            CoarseElevationHistogram.Result res = CoarseElevationHistogram.compute(
                    slice, Long.toString(seed), ci0, ci1, cj0, cj1, opts);

            Path basePath = Path.of(outPrefix).toAbsolutePath().normalize();
            if (basePath.getParent() != null) {
                Files.createDirectories(basePath.getParent());
            }

            System.out.printf(Locale.ROOT,
                    "Coarse %s histogram (%s) | seed=%d | ci=[%d,%d) cj=[%d,%d) | n=%d (filter=%s, nan=%d)%n",
                    res.channelName(), res.unit(), seed, ci0, ci1, cj0, cj1,
                    res.sampleCount(), res.filter(), res.nanCount());
            System.out.printf(Locale.ROOT,
                    "  land=%.2f%% (%d) | ocean=%.2f%% (%d)%n",
                    res.landFraction() * 100.0, res.landCount(), res.oceanFraction() * 100.0, res.oceanCount());
            System.out.printf(Locale.ROOT,
                    "  min=%.2f | p5=%.2f | p25=%.2f | median=%.2f | p75=%.2f | p95=%.2f | max=%.2f | mean=%.2f ± %.2f%n",
                    res.min(),
                    res.percentiles().getOrDefault("p5", 0.0),
                    res.percentiles().getOrDefault("p25", 0.0),
                    res.median(),
                    res.percentiles().getOrDefault("p75", 0.0),
                    res.percentiles().getOrDefault("p95", 0.0),
                    res.max(), res.mean(), res.std());

            if (formats.contains("json")) {
                Path p = Path.of(basePath + ".json");
                Files.writeString(p, CoarseElevationHistogram.toJson(res), StandardCharsets.UTF_8);
                System.out.println("  wrote " + p);
            }
            if (formats.contains("csv")) {
                Path p = Path.of(basePath + ".csv");
                Files.writeString(p, CoarseElevationHistogram.toCsv(res), StandardCharsets.UTF_8);
                System.out.println("  wrote " + p);
            }
            if (formats.contains("svg")) {
                Path p = Path.of(basePath + ".svg");
                Files.writeString(p, CoarseElevationHistogram.toSvg(res, width, height), StandardCharsets.UTF_8);
                System.out.println("  wrote " + p);
            }
            if (formats.contains("png")) {
                Path p = Path.of(basePath + ".png");
                Files.write(p, CoarseElevationHistogram.toPng(res, width, height));
                System.out.println("  wrote " + p);
            }
        } finally {
            LocalTerrainProvider.shutdown();
        }
        System.exit(0);
    }

    static Path prepareConfigDir(Path requestedConfigDir, String tempPrefix, Map<String, String> overrides)
            throws IOException {
        Path effectiveDir = Files.createTempDirectory(tempPrefix);
        Path targetFile = effectiveDir.resolve(TomlConfigIO.FILE_NAME);
        ConfigValues base = ConfigValues.defaults();
        if (requestedConfigDir != null) {
            Path existingToml = requestedConfigDir.resolve(TomlConfigIO.FILE_NAME);
            Path existingLegacy = requestedConfigDir.resolve(TomlConfigIO.LEGACY_FILE_NAME);
            if (Files.exists(existingToml)) {
                base = TomlConfigIO.read(existingToml);
            } else if (Files.exists(existingLegacy)) {
                base = TomlConfigIO.readLegacyProperties(existingLegacy);
            }
        }
        ConfigValues merged = TomlConfigIO.applyStringOverrides(base, overrides);
        TomlConfigIO.write(targetFile, merged);
        return effectiveDir;
    }

    private static long parseSeed(String raw) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return Long.parseUnsignedLong(raw.trim());
        }
    }

    private static String nextArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
    }

    private static void printUsage() {
        System.out.println("Usage: CoarseHistogramCli [options]");
        System.out.println("  --seed <long>          World seed (signed or unsigned 64-bit, default 0)");
        System.out.println("  --size <N>             Square coarse window size centered at (center-i, center-j) (default 100)");
        System.out.println("  --center-i / --center-j  Coarse center indices (default 0, 0)");
        System.out.println("  --ci0/--ci1/--cj0/--cj1  Explicit coarse bounds");
        System.out.println("  --channel <0|1>        Coarse channel: 0=Elev (default), 1=p5");
        System.out.println("  --bins <N>             Histogram bin count (default 80)");
        System.out.println("  --min / --max <float>  Optional fixed histogram bounds");
        System.out.println("  --signed-sqrt          Plot raw model signed-sqrt units instead of meters");
        System.out.println("  --land-only            Include only >= 0 values");
        System.out.println("  --ocean-only           Include only < 0 values");
        System.out.println("  --out <prefix>         Output path prefix (default coarse-elevation-histogram)");
        System.out.println("  --format <list>        Comma-separated formats: svg,png,csv,json (default all)");
        System.out.println("  --width / --height     SVG/PNG dimensions (default 960x520)");
        System.out.println("  --game-dir <path>      Directory containing terrain-diffusion-models/");
        System.out.println("  --config-dir <path>    Config directory (defaults to a temp dir)");
        System.out.println("  --device <cpu|gpu|auto> Inference device (default auto)");
        System.out.println("  --local-only           Skip manifest check when files exist locally");
        System.out.println("  --no-validate          Skip SHA-256 verification of pre-existing models");
    }
}
