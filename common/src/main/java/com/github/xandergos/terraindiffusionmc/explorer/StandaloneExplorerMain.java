package com.github.xandergos.terraindiffusionmc.explorer;

import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.platform.PlatformPaths;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs the Terrain Diffusion web explorer directly from the terminal without a
 * Minecraft instance. Supports both full inference and lightweight {@code --coarse-only}
 * mode, plus standalone {@link TerrainDiffusionBiomeSource} registry bootstrapping.
 */
public final class StandaloneExplorerMain {
    private StandaloneExplorerMain() {
    }

    public static void main(String[] args) throws Exception {
        Path gameDir = Path.of(".").toAbsolutePath().normalize();
        Path configDir = null;
        String host = "127.0.0.1";
        int port = 19801;
        long seed = 0L;
        int scale = WorldScaleManager.DEFAULT_SCALE;
        String device = "auto";
        boolean offloadModels = true;
        boolean coarseOnly = false;
        boolean localOnly = false;
        boolean noValidate = false;
        List<Path> datapacks = new ArrayList<>();

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--game-dir" -> gameDir = Path.of(nextArg(args, ++i, a)).toAbsolutePath().normalize();
                case "--config-dir" -> configDir = Path.of(nextArg(args, ++i, a)).toAbsolutePath().normalize();
                case "--host" -> host = nextArg(args, ++i, a);
                case "--port" -> port = Integer.parseInt(nextArg(args, ++i, a));
                case "--seed" -> seed = parseSeed(nextArg(args, ++i, a));
                case "--scale" -> scale = WorldScaleManager.clampScale(Integer.parseInt(nextArg(args, ++i, a)));
                case "--device" -> device = nextArg(args, ++i, a);
                case "--no-offload" -> offloadModels = false;
                case "--coarse-only" -> coarseOnly = true;
                case "--local-only" -> localOnly = true;
                case "--no-validate" -> noValidate = true;
                case "--datapack" -> datapacks.add(Path.of(nextArg(args, ++i, a)).toAbsolutePath().normalize());
                case "--help", "-h" -> {
                    printUsage();
                    return;
                }
                default -> throw new IllegalArgumentException("Unknown flag: " + a + " (pass --help for usage)");
            }
        }

        Map<String, String> configOverrides = new LinkedHashMap<>();
        configOverrides.put("inference.device", device);
        configOverrides.put("inference.offload_models", Boolean.toString(offloadModels));
        configOverrides.put("explorer.port", Integer.toString(port));
        if (noValidate) {
            configOverrides.put("validate_model", "false");
        }
        Path effectiveConfigDir = CoarseHistogramCli.prepareConfigDir(configDir, "td-explorer-config", configOverrides);
        System.setProperty("java.awt.headless", "true");
        // Configure paths BEFORE referencing model/config classes.
        PlatformPaths.configure(effectiveConfigDir, gameDir);
        if (localOnly) {
            System.setProperty("terraindiffusion.localModelsOnly", "true");
        }

        WorldScaleManager.setScaleForTesting(scale);

        System.out.println("Initializing standalone Terrain Diffusion pipeline ("
                + (coarseOnly ? "coarse-only" : "full") + ", device=" + device + ", scale=" + scale + ")...");
        if (coarseOnly) {
            LocalTerrainProvider.initCoarseOnly(seed);
        } else {
            LocalTerrainProvider.init(seed);
        }

        System.out.println("Bootstrapping Minecraft 1.21.1 registries for TerrainDiffusionBiomeSource preview...");
        TerrainDiffusionBiomeSource biomeSource = StandaloneBiomeBootstrap.createBiomeSource(datapacks);
        ExplorerServer.setBiomeSource(biomeSource);
        ExplorerServer.setScaleEditable(true);

        int boundPort = ExplorerServer.start(host, port);
        String displayHost = "0.0.0.0".equals(host) ? "127.0.0.1" : host;
        System.out.println("Terrain Explorer running at http://" + displayHost + ":" + boundPort
                + " (seed=" + seed + ", unsigned=" + Long.toUnsignedString(seed) + ", scale=" + scale + "x"
                + (coarseOnly ? ", coarse-only" : "") + ")");
        System.out.println("Press Ctrl+C to stop.");

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            ExplorerServer.stop();
            LocalTerrainProvider.shutdown();
        }, "terrain-explorer-shutdown"));

        Thread.currentThread().join();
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
        System.out.println("Usage: StandaloneExplorerMain [options]");
        System.out.println("  --game-dir <path>      Directory containing terrain-diffusion-models/");
        System.out.println("  --config-dir <path>    Config directory (defaults to a temp dir)");
        System.out.println("  --host <ip>            Bind host (default 127.0.0.1)");
        System.out.println("  --port <port>          HTTP port (default 19801)");
        System.out.println("  --seed <long>          Initial world seed (signed or unsigned 64-bit, default 0)");
        System.out.println("  --scale <1..6>         World scale in blocks per native pixel (default 2)");
        System.out.println("  --device <cpu|gpu|auto> Inference device (default auto)");
        System.out.println("  --no-offload           Keep inactive GPU models resident");
        System.out.println("  --coarse-only          Load only coarse_model.onnx (fast startup, no detail view)");
        System.out.println("  --local-only           Skip manifest check when model files exist locally");
        System.out.println("  --no-validate          Skip SHA-256 verification of pre-existing models");
        System.out.println("  --datapack <path>      Load an extra datapack directory for biome preview (repeatable)");
    }
}
