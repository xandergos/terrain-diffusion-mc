package com.github.xandergos.terraindiffusionmc.explorer;

import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import com.github.xandergos.terraindiffusionmc.infinitetensor.FloatTensor;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.pipeline.WorldPipelineModelConfig;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource.BiomeClimateSample;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource.NeighborhoodContext;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

/**
 * Embedded and standalone terrain explorer HTTP server. Java port of
 * {@code terrain_diffusion/inference/explorer/server.py}, extended with:
 * <ul>
 * <li>Coarse elevation histogram endpoints (JSON, CSV, SVG, PNG)</li>
 * <li>Inferred Minecraft 6D climate and biome views evaluated via
 * {@link TerrainDiffusionBiomeSource}</li>
 * <li>Biome distribution legends and biome filter dimming</li>
 * <li>Single-entry detail inference cache for instant mode switching and
 * side-by-side comparison</li>
 * </ul>
 *
 * <p>
 * All pipeline calls are routed through {@link LocalTerrainProvider}'s
 * inference thread
 * for thread safety.
 */
public final class ExplorerServer {

    private static final Logger LOG = LoggerFactory.getLogger(ExplorerServer.class);
    private static final Gson GSON = new Gson();

    private static final String[] CHANNEL_NAMES = { "Elev", "p5", "Temp", "T std", "Precip", "Precip CV" };
    private static final String[] MC_CHANNEL_KEYS = {
            "mc_biome", "mc_temp", "mc_humid", "mc_cont", "mc_erosion", "mc_weird"
    };
    private static final float NATIVE_RESOLUTION = WorldPipelineModelConfig.nativeResolution();
    private static final int COARSE_TO_NATIVE = 32 * WorldPipelineModelConfig.latentCompression();
    private static final float MC_CLIMATE_QUANT_SCALE = 10000.0f;

    private static volatile HttpServer SERVER;
    private static volatile int SERVER_PORT = -1;
    private static volatile TerrainDiffusionBiomeSource BIOME_SOURCE;
    private static volatile boolean SCALE_EDITABLE = false;
    private static volatile DetailBundle DETAIL_CACHE;

    private ExplorerServer() {
    }

    // =========================================================================
    // Biome source & lifecycle configuration
    // =========================================================================

    /**
     * Installs the active {@link TerrainDiffusionBiomeSource} used for biome and
     * 6D multi-noise climate previews. Pass {@code null} on server stop.
     */
    public static void setBiomeSource(TerrainDiffusionBiomeSource biomeSource) {
        BIOME_SOURCE = biomeSource;
        DETAIL_CACHE = null;
    }

    /**
     * Controls whether {@code POST /api/scale} may change
     * {@link WorldScaleManager}'s runtime scale.
     */
    public static void setScaleEditable(boolean editable) {
        SCALE_EDITABLE = editable;
    }

    /**
     * Start the server on {@code 127.0.0.1} using the configured port if not
     * already running.
     */
    public static synchronized int startIfNotRunning() throws IOException {
        if (SERVER != null)
            return SERVER_PORT;
        return start("127.0.0.1", TerrainDiffusionConfig.explorerPort());
    }

    /**
     * Start the server bound to {@code host:port} if not already running. Returns
     * the bound port.
     */
    public static synchronized int start(String host, int port) throws IOException {
        if (SERVER != null)
            return SERVER_PORT;
        InetSocketAddress addr = new InetSocketAddress(host, port);
        HttpServer server = HttpServer.create(addr, 0);
        server.createContext("/", ExplorerServer::handleRoot);
        server.createContext("/api/status", ExplorerServer::handleStatus);
        server.createContext("/api/seed", ExplorerServer::handleSeed);
        server.createContext("/api/new_seed", ExplorerServer::handleNewSeed);
        server.createContext("/api/scale", ExplorerServer::handleScale);
        server.createContext("/api/coarse.png", ExplorerServer::handleCoarsePng);
        server.createContext("/api/coarse_data.json", ExplorerServer::handleCoarseData);
        server.createContext("/api/coarse_biomes.json", ExplorerServer::handleCoarseBiomes);
        server.createContext("/api/coarse_stats", ExplorerServer::handleCoarseStats);
        server.createContext("/api/coarse_histogram.json", ex -> handleCoarseHistogram(ex, "json"));
        server.createContext("/api/coarse_histogram.csv", ex -> handleCoarseHistogram(ex, "csv"));
        server.createContext("/api/coarse_histogram.svg", ex -> handleCoarseHistogram(ex, "svg"));
        server.createContext("/api/coarse_histogram.png", ex -> handleCoarseHistogram(ex, "png"));
        server.createContext("/api/detail.png", ExplorerServer::handleDetailPng);
        server.createContext("/api/detail_biomes.json", ExplorerServer::handleDetailBiomes);
        server.createContext("/api/detail_raw", ExplorerServer::handleDetailRaw);
        server.createContext("/api/detail_mc_raw", ExplorerServer::handleDetailMcRaw);
        // Single-thread executor matches Python's threaded=False
        server.setExecutor(Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "terrain-explorer-http");
            t.setDaemon(true);
            return t;
        }));
        server.start();
        SERVER = server;
        SERVER_PORT = server.getAddress().getPort();
        LOG.info("Terrain explorer started at http://{}:{}", host, SERVER_PORT);
        return SERVER_PORT;
    }

    public static synchronized void stop() {
        if (SERVER != null) {
            SERVER.stop(0);
            SERVER = null;
            SERVER_PORT = -1;
            DETAIL_CACHE = null;
            LOG.info("Terrain explorer stopped.");
        }
    }

    public static boolean isRunning() {
        return SERVER != null;
    }

    public static int getPort() {
        return SERVER_PORT;
    }

    // =========================================================================
    // Cached detail inference bundle
    // =========================================================================

    private static final class DetailBundle {
        final long seed;
        final int scale;
        final int centerI;
        final int centerJ;
        final int size;
        final Integer yOverride;
        final float[] elevFlat;
        final float[] climate; // 5 * H * W or null
        final boolean hasMc;
        final short[] surfaceY;
        final short[] biomeIdx;
        final String[] palette;
        final int[] biomeCounts;
        final float[] mcTemp;
        final float[] mcHumid;
        final float[] mcCont;
        final float[] mcErosion;
        final float[] mcDepth;
        final float[] mcWeird;

        DetailBundle(long seed, int scale, int centerI, int centerJ, int size, Integer yOverride,
                float[] elevFlat, float[] climate, boolean hasMc,
                short[] surfaceY, short[] biomeIdx, String[] palette, int[] biomeCounts,
                float[] mcTemp, float[] mcHumid, float[] mcCont,
                float[] mcErosion, float[] mcDepth, float[] mcWeird) {
            this.seed = seed;
            this.scale = scale;
            this.centerI = centerI;
            this.centerJ = centerJ;
            this.size = size;
            this.yOverride = yOverride;
            this.elevFlat = elevFlat;
            this.climate = climate;
            this.hasMc = hasMc;
            this.surfaceY = surfaceY;
            this.biomeIdx = biomeIdx;
            this.palette = palette;
            this.biomeCounts = biomeCounts;
            this.mcTemp = mcTemp;
            this.mcHumid = mcHumid;
            this.mcCont = mcCont;
            this.mcErosion = mcErosion;
            this.mcDepth = mcDepth;
            this.mcWeird = mcWeird;
        }

        boolean matches(long s, int sc, int ci, int cj, int sz, Integer yOvr) {
            return seed == s && scale == sc && centerI == ci && centerJ == cj && size == sz
                    && java.util.Objects.equals(yOverride, yOvr);
        }
    }

    private static final class CoarseBiomeGrid {
        final int H, W;
        final String[] palette;
        final int[] biomeIdx;
        final int[] biomeCounts;
        final short[] surfaceY;
        final float[] elevMeters;
        final float[] tdTemp;
        final float[] tdPrecip;
        final float[] mcTemp;
        final float[] mcHumid;
        final float[] mcCont;
        final float[] mcErosion;
        final float[] mcDepth;
        final float[] mcWeird;

        CoarseBiomeGrid(int H, int W, String[] palette, int[] biomeIdx, int[] biomeCounts,
                short[] surfaceY, float[] elevMeters, float[] tdTemp, float[] tdPrecip,
                float[] mcTemp, float[] mcHumid, float[] mcCont,
                float[] mcErosion, float[] mcDepth, float[] mcWeird) {
            this.H = H;
            this.W = W;
            this.palette = palette;
            this.biomeIdx = biomeIdx;
            this.biomeCounts = biomeCounts;
            this.surfaceY = surfaceY;
            this.elevMeters = elevMeters;
            this.tdTemp = tdTemp;
            this.tdPrecip = tdPrecip;
            this.mcTemp = mcTemp;
            this.mcHumid = mcHumid;
            this.mcCont = mcCont;
            this.mcErosion = mcErosion;
            this.mcDepth = mcDepth;
            this.mcWeird = mcWeird;
        }
    }

    // =========================================================================
    // Handlers
    // =========================================================================

    /** GET / → serve index.html */
    private static void handleRoot(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            send405(ex);
            return;
        }
        try (InputStream in = ExplorerServer.class.getResourceAsStream(
                "/assets/terrain-diffusion-mc/explorer/index.html")) {
            if (in == null) {
                sendError(ex, 404, "index.html not found");
                return;
            }
            byte[] body = in.readAllBytes();
            ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
        } finally {
            ex.close();
        }
    }

    /** GET /api/status */
    private static void handleStatus(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            send405(ex);
            return;
        }
        try {
            long seed = LocalTerrainProvider.getSeed();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("seed", Long.toUnsignedString(seed));
            resp.put("seed_signed", Long.toString(seed));
            resp.put("channels", Arrays.asList(CHANNEL_NAMES));
            resp.put("mc_channels", Arrays.asList(MC_CHANNEL_KEYS));
            resp.put("native_resolution", NATIVE_RESOLUTION);
            resp.put("scale", WorldScaleManager.getCurrentScale());
            resp.put("scale_editable", SCALE_EDITABLE);
            resp.put("coarse_only", LocalTerrainProvider.isCoarseOnly());
            resp.put("biome_available", BIOME_SOURCE != null);
            sendJson(ex, 200, resp);
        } catch (Exception e) {
            sendError(ex, 500, e.getMessage());
        }
    }

    /** POST /api/seed body={seed: string|int} → {seed, seed_signed} */
    private static void handleSeed(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("POST")) {
            send405(ex);
            return;
        }
        try {
            String body = readBody(ex, 1024);
            JsonObject data = GSON.fromJson(body, JsonObject.class);
            if (data == null || !data.has("seed") || data.get("seed").isJsonNull()) {
                sendError(ex, 400, "seed required");
                return;
            }
            long newSeed = parseSeedJsonElement(data.get("seed"));
            LocalTerrainProvider.changeSeedFromExplorer(newSeed);
            DETAIL_CACHE = null;
            Map<String, Object> resp = new LinkedHashMap<>();
            long active = LocalTerrainProvider.getSeed();
            resp.put("seed", Long.toUnsignedString(active));
            resp.put("seed_signed", Long.toString(active));
            sendJson(ex, 200, resp);
        } catch (Exception e) {
            sendError(ex, 400, e.getMessage());
        }
    }

    /** POST /api/new_seed → {seed, seed_signed} */
    private static void handleNewSeed(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("POST")) {
            send405(ex);
            return;
        }
        try {
            long newSeed = LocalTerrainProvider.generateRandomSeedFromExplorer();
            DETAIL_CACHE = null;
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("seed", Long.toUnsignedString(newSeed));
            resp.put("seed_signed", Long.toString(newSeed));
            sendJson(ex, 200, resp);
        } catch (Exception e) {
            sendError(ex, 400, e.getMessage());
        }
    }

    /** POST /api/scale body={scale: 1..6} (standalone mode only) */
    private static void handleScale(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("POST")) {
            send405(ex);
            return;
        }
        if (!SCALE_EDITABLE) {
            sendError(ex, 403, "Scale cannot be changed while attached to a Minecraft world");
            return;
        }
        try {
            String body = readBody(ex, 256);
            JsonObject data = GSON.fromJson(body, JsonObject.class);
            if (data == null || !data.has("scale")) {
                sendError(ex, 400, "scale required");
                return;
            }
            int nextScale = WorldScaleManager.clampScale(data.get("scale").getAsInt());
            WorldScaleManager.setScaleForTesting(nextScale);
            DETAIL_CACHE = null;
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("scale", WorldScaleManager.getCurrentScale());
            sendJson(ex, 200, resp);
        } catch (Exception e) {
            sendError(ex, 400, e.getMessage());
        }
    }

    /**
     * GET /api/coarse.png
     * Query params:
     * channel: 0..5 OR mc_biome|mc_temp|mc_humid|mc_cont|mc_erosion|mc_weird
     * ci0, ci1, cj0, cj1
     * ch{0,2,3,4,5}_min/max
     * shade=0|1 (biome shading)
     * biome_filter=id1,id2
     */
    private static void handleCoarsePng(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            send405(ex);
            return;
        }
        try {
            Map<String, String> q = parseQuery(ex.getRequestURI());
            String channelParam = q.getOrDefault("channel", "0").trim().toLowerCase(Locale.ROOT);
            int ci0 = getInt(q, "ci0", -50), ci1 = getInt(q, "ci1", 50);
            int cj0 = getInt(q, "cj0", -50), cj1 = getInt(q, "cj1", 50);
            int H = ci1 - ci0, W = cj1 - cj0;

            float[][] rgba;
            float vmin;
            float vmax;

            if (channelParam.startsWith("mc_")) {
                CoarseBiomeGrid grid = computeCoarseBiomes(ci0, ci1, cj0, cj1, getNullableInt(q, "y"));
                if (grid == null) {
                    sendError(ex, 503, "TerrainDiffusionBiomeSource is unavailable");
                    return;
                }
                if (channelParam.equals("mc_biome")) {
                    boolean shade = getInt(q, "shade", 1) != 0;
                    Set<String> biomeFilter = parseBiomeFilter(q.get("biome_filter"));
                    rgba = renderBiomeRgba(grid.palette, grid.biomeIdx, grid.elevMeters, H, W, shade, biomeFilter);
                    vmin = 0f;
                    vmax = grid.palette.length;
                } else {
                    float[] vals = selectMcArray(channelParam,
                            grid.mcTemp, grid.mcHumid, grid.mcCont, grid.mcErosion, grid.mcDepth, grid.mcWeird);
                    if (vals == null) {
                        sendError(ex, 400, "Unknown MC channel: " + channelParam);
                        return;
                    }
                    vmin = channelParam.equals("mc_depth") ? 0f : -1f;
                    vmax = 1f;
                    rgba = applyColormap1D(vals, H, W, vmin, vmax, "rdbu_r");
                }
            } else {
                int channel = parseIntSafe(channelParam, 0);
                float[] data = coarseChannel(ci0, ci1, cj0, cj1, channel);
                float[] display = data.clone();
                if (channel == 4) {
                    for (int i = 0; i < display.length; i++) {
                        display[i] = (float) Math.log1p(Math.max(0f, display[i]));
                    }
                }
                vmin = nanMin(display);
                vmax = nanMax(display);
                if (vmax == vmin)
                    vmax = vmin + 1f;
                rgba = applyColormap1D(display, H, W, vmin, vmax, "viridis");
            }

            // Optional numeric range filter: dim non-matching pixels to 30%
            int[] filterChs = { 0, 2, 3, 4, 5 };
            boolean filterActive = false;
            for (int ch : filterChs) {
                if (q.containsKey("ch" + ch + "_min") || q.containsKey("ch" + ch + "_max")) {
                    filterActive = true;
                    break;
                }
            }
            if (filterActive) {
                boolean[] mask = new boolean[H * W];
                Arrays.fill(mask, true);
                for (int ch : filterChs) {
                    Float lo = getFloat(q, "ch" + ch + "_min");
                    Float hi = getFloat(q, "ch" + ch + "_max");
                    if (lo == null && hi == null)
                        continue;
                    float[] chData = coarseChannel(ci0, ci1, cj0, cj1, ch);
                    for (int i = 0; i < H * W; i++) {
                        if (lo != null && chData[i] < lo)
                            mask[i] = false;
                        if (hi != null && chData[i] > hi)
                            mask[i] = false;
                    }
                }
                for (int i = 0; i < H * W; i++) {
                    if (!mask[i]) {
                        rgba[0][i] *= 0.3f;
                        rgba[1][i] *= 0.3f;
                        rgba[2][i] *= 0.3f;
                    }
                }
            }

            byte[] png = toPng(rgba, H, W);
            ex.getResponseHeaders().set("Content-Type", "image/png");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.getResponseHeaders().set("X-Vmin", String.format(Locale.ROOT, "%.3f", vmin));
            ex.getResponseHeaders().set("X-Vmax", String.format(Locale.ROOT, "%.3f", vmax));
            ex.getResponseHeaders().set("Access-Control-Expose-Headers", "X-Vmin, X-Vmax");
            ex.sendResponseHeaders(200, png.length);
            ex.getResponseBody().write(png);
        } catch (Exception e) {
            LOG.error("coarse.png error", e);
            sendError(ex, 400, e.getMessage());
        } finally {
            ex.close();
        }
    }

    /**
     * GET /api/coarse_data.json — returns all 6 TD channels plus inferred MC
     * biome/climate grids.
     */
    private static void handleCoarseData(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            send405(ex);
            return;
        }
        try {
            Map<String, String> q = parseQuery(ex.getRequestURI());
            int ci0 = getInt(q, "ci0", -50), ci1 = getInt(q, "ci1", 50);
            int cj0 = getInt(q, "cj0", -50), cj1 = getInt(q, "cj1", 50);
            boolean includeMc = getInt(q, "include_mc", 1) != 0;
            int H = ci1 - ci0, W = cj1 - cj0;

            FloatTensor slice = LocalTerrainProvider.getPipelineCoarse(ci0, cj0, ci1, cj1);
            Map<String, Object> channels = new LinkedHashMap<>();
            for (int ch = 0; ch < CHANNEL_NAMES.length; ch++) {
                float[] flat = extractCoarseChannel(slice, H, W, ch);
                channels.put(CHANNEL_NAMES[ch], roundedGrid(flat, H, W, 2));
            }

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("ci0", ci0);
            resp.put("ci1", ci1);
            resp.put("cj0", cj0);
            resp.put("cj1", cj1);
            resp.put("channels", channels);

            if (includeMc && BIOME_SOURCE != null) {
                CoarseBiomeGrid grid = computeCoarseBiomesFromSlice(slice, ci0, ci1, cj0, cj1, getNullableInt(q, "y"));
                if (grid != null) {
                    Map<String, Object> mc = new LinkedHashMap<>();
                    List<String> colors = new ArrayList<>(grid.palette.length);
                    List<String> names = new ArrayList<>(grid.palette.length);
                    for (String id : grid.palette) {
                        colors.add(BiomeColors.toHex(id));
                        names.add(BiomeColors.displayName(id));
                    }
                    mc.put("palette", Arrays.asList(grid.palette));
                    mc.put("colors", colors);
                    mc.put("names", names);
                    mc.put("biome_idx", intGrid(grid.biomeIdx, H, W));
                    mc.put("surface_y", shortGrid(grid.surfaceY, H, W));
                    mc.put("temp", roundedGrid(grid.mcTemp, H, W, 3));
                    mc.put("humid", roundedGrid(grid.mcHumid, H, W, 3));
                    mc.put("cont", roundedGrid(grid.mcCont, H, W, 3));
                    mc.put("erosion", roundedGrid(grid.mcErosion, H, W, 3));
                    mc.put("depth", roundedGrid(grid.mcDepth, H, W, 3));
                    mc.put("weird", roundedGrid(grid.mcWeird, H, W, 3));
                    resp.put("mc", mc);
                }
            }

            sendJson(ex, 200, resp);
        } catch (Exception e) {
            LOG.error("coarse_data error", e);
            sendError(ex, 400, e.getMessage());
        }
    }

    /**
     * GET /api/coarse_biomes.json — biome legend & coverage breakdown for the
     * coarse window.
     */
    private static void handleCoarseBiomes(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            send405(ex);
            return;
        }
        try {
            Map<String, String> q = parseQuery(ex.getRequestURI());
            int ci0 = getInt(q, "ci0", -50), ci1 = getInt(q, "ci1", 50);
            int cj0 = getInt(q, "cj0", -50), cj1 = getInt(q, "cj1", 50);
            CoarseBiomeGrid grid = computeCoarseBiomes(ci0, ci1, cj0, cj1, getNullableInt(q, "y"));
            if (grid == null) {
                sendError(ex, 503, "TerrainDiffusionBiomeSource is unavailable");
                return;
            }
            sendJson(ex, 200, buildBiomeSummary(grid.palette, grid.biomeCounts, grid.H * grid.W));
        } catch (Exception e) {
            LOG.error("coarse_biomes error", e);
            sendError(ex, 400, e.getMessage());
        }
    }

    /** GET /api/coarse_stats */
    private static void handleCoarseStats(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            send405(ex);
            return;
        }
        try {
            Map<String, String> q = parseQuery(ex.getRequestURI());
            int ci0 = getInt(q, "ci0", -50), ci1 = getInt(q, "ci1", 50);
            int cj0 = getInt(q, "cj0", -50), cj1 = getInt(q, "cj1", 50);
            int H = ci1 - ci0, W = cj1 - cj0;

            FloatTensor slice = LocalTerrainProvider.getPipelineCoarse(ci0, cj0, ci1, cj1);
            Map<String, Object> stats = new LinkedHashMap<>();
            for (int ch = 0; ch < CHANNEL_NAMES.length; ch++) {
                float[] data = extractCoarseChannel(slice, H, W, ch);
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("name", CHANNEL_NAMES[ch]);
                entry.put("min", round3(nanMin(data)));
                entry.put("max", round3(nanMax(data)));
                stats.put(String.valueOf(ch), entry);
            }
            sendJson(ex, 200, stats);
        } catch (Exception e) {
            sendError(ex, 400, e.getMessage());
        }
    }

    /** GET /api/coarse_histogram.{json,csv,svg,png} */
    private static void handleCoarseHistogram(HttpExchange ex, String format) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            send405(ex);
            return;
        }
        try {
            Map<String, String> q = parseQuery(ex.getRequestURI());
            int ci0 = getInt(q, "ci0", -50), ci1 = getInt(q, "ci1", 50);
            int cj0 = getInt(q, "cj0", -50), cj1 = getInt(q, "cj1", 50);
            int channel = getInt(q, "channel", 0);
            if (channel != 0 && channel != 1) {
                channel = 0;
            }
            int bins = Math.max(1, Math.min(512, getInt(q, "bins", 80)));
            Float minOvr = getFloat(q, "min");
            Float maxOvr = getFloat(q, "max");
            boolean signedSqrt = getInt(q, "signed_sqrt", 0) != 0 || "true".equalsIgnoreCase(q.get("signed_sqrt"));
            boolean landOnly = getInt(q, "land_only", 0) != 0 || "true".equalsIgnoreCase(q.get("land_only"));
            boolean oceanOnly = getInt(q, "ocean_only", 0) != 0 || "true".equalsIgnoreCase(q.get("ocean_only"));
            int width = Math.max(320, Math.min(2400, getInt(q, "width", 960)));
            int height = Math.max(200, Math.min(1600, getInt(q, "height", 520)));
            boolean download = getInt(q, "download", 0) != 0;

            FloatTensor slice = LocalTerrainProvider.getPipelineCoarse(ci0, cj0, ci1, cj1);
            CoarseElevationHistogram.Options opts = new CoarseElevationHistogram.Options(
                    channel, bins, minOvr, maxOvr, signedSqrt, landOnly, oceanOnly);
            String seedStr = Long.toString(LocalTerrainProvider.getSeed());
            CoarseElevationHistogram.Result result = CoarseElevationHistogram.compute(
                    slice, seedStr, ci0, ci1, cj0, cj1, opts);

            String baseName = String.format(Locale.ROOT, "coarse_%s_seed%s_ci%d_%d_cj%d_%d.%s",
                    channel == 0 ? "elev" : "p5", seedStr, ci0, ci1, cj0, cj1, format);

            byte[] payload;
            String contentType;
            switch (format) {
                case "csv" -> {
                    payload = CoarseElevationHistogram.toCsv(result).getBytes(StandardCharsets.UTF_8);
                    contentType = "text/csv; charset=utf-8";
                }
                case "svg" -> {
                    payload = CoarseElevationHistogram.toSvg(result, width, height).getBytes(StandardCharsets.UTF_8);
                    contentType = "image/svg+xml; charset=utf-8";
                }
                case "png" -> {
                    payload = CoarseElevationHistogram.toPng(result, width, height);
                    contentType = "image/png";
                }
                default -> {
                    payload = CoarseElevationHistogram.toJson(result).getBytes(StandardCharsets.UTF_8);
                    contentType = "application/json; charset=utf-8";
                }
            }

            ex.getResponseHeaders().set("Content-Type", contentType);
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            if (download) {
                ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + baseName + "\"");
            }
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
        } catch (Exception e) {
            LOG.error("coarse_histogram error", e);
            sendError(ex, 400, e.getMessage());
        } finally {
            ex.close();
        }
    }

    /**
     * GET /api/detail.png
     * Query params: ci, cj, detail_size, pan_i, pan_j, mode, shade, biome_filter, y
     * Modes: relief, elevation, temperature, precip, mc_biome, mc_temp, mc_humid,
     * mc_cont, mc_erosion, mc_weird, mc_depth
     */
    private static void handleDetailPng(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            send405(ex);
            return;
        }
        try {
            if (LocalTerrainProvider.isCoarseOnly()) {
                sendError(ex, 503, "Detail view is unavailable in --coarse-only mode");
                return;
            }
            Map<String, String> q = parseQuery(ex.getRequestURI());
            int ci = getInt(q, "ci", 0);
            int cj = getInt(q, "cj", 0);
            int detailSize = getInt(q, "detail_size", 1024);
            int panI = getInt(q, "pan_i", 0);
            int panJ = getInt(q, "pan_j", 0);
            String mode = q.getOrDefault("mode", "relief").trim().toLowerCase(Locale.ROOT);
            Integer yOvr = getNullableInt(q, "y");

            boolean needClimateOrMc = !mode.equals("relief") && !mode.equals("elevation");
            DetailBundle b = getOrComputeDetail(ci, cj, detailSize, panI, panJ, needClimateOrMc, yOvr);
            int H = b.size, W = b.size;

            float[][] rgba;
            float vmin = 0f, vmax = 1f;
            if (mode.equals("elevation")) {
                vmin = nanMin(b.elevFlat);
                vmax = nanMax(b.elevFlat);
                if (vmax == vmin)
                    vmax = vmin + 1f;
                rgba = applyColormap1D(b.elevFlat, H, W, vmin, vmax, "terrain");
            } else if (mode.equals("temperature") && b.climate != null) {
                float[] temp = Arrays.copyOfRange(b.climate, 0, H * W);
                vmin = nanMin(temp);
                vmax = nanMax(temp);
                if (vmax == vmin)
                    vmax = vmin + 1f;
                rgba = applyColormap1D(temp, H, W, vmin, vmax, "rdbu_r");
            } else if (mode.equals("precip") && b.climate != null) {
                float[] precip = new float[H * W];
                int off = 2 * H * W;
                for (int i = 0; i < H * W; i++) {
                    precip[i] = (float) Math.log1p(Math.max(0f, b.climate[off + i]));
                }
                vmin = nanMin(precip);
                vmax = nanMax(precip);
                if (vmax == vmin)
                    vmax = vmin + 1f;
                rgba = applyColormap1D(precip, H, W, vmin, vmax, "viridis");
            } else if (mode.startsWith("mc_")) {
                if (!b.hasMc) {
                    sendError(ex, 503, "TerrainDiffusionBiomeSource or climate output is unavailable");
                    return;
                }
                if (mode.equals("mc_biome")) {
                    boolean shade = getInt(q, "shade", 1) != 0;
                    Set<String> biomeFilter = parseBiomeFilter(q.get("biome_filter"));
                    rgba = renderBiomeRgba(b.palette, b.biomeIdx, b.elevFlat, H, W, shade, biomeFilter);
                    vmin = 0f;
                    vmax = b.palette.length;
                } else {
                    float[] vals = selectMcArray(mode,
                            b.mcTemp, b.mcHumid, b.mcCont, b.mcErosion, b.mcDepth, b.mcWeird);
                    if (vals == null) {
                        sendError(ex, 400, "Unknown detail mode: " + mode);
                        return;
                    }
                    vmin = mode.equals("mc_depth") ? 0f : -1f;
                    vmax = 1f;
                    rgba = applyColormap1D(vals, H, W, vmin, vmax, "rdbu_r");
                }
            } else {
                float[][] reliefRgb = ReliefMap.getReliefMap(b.elevFlat, H, W, 90.0);
                rgba = new float[4][H * W];
                for (int i = 0; i < H * W; i++) {
                    rgba[0][i] = reliefRgb[0][i];
                    rgba[1][i] = reliefRgb[1][i];
                    rgba[2][i] = reliefRgb[2][i];
                    rgba[3][i] = 1f;
                }
            }

            byte[] png = toPng(rgba, H, W);
            ex.getResponseHeaders().set("Content-Type", "image/png");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.getResponseHeaders().set("X-Vmin", String.format(Locale.ROOT, "%.3f", vmin));
            ex.getResponseHeaders().set("X-Vmax", String.format(Locale.ROOT, "%.3f", vmax));
            ex.getResponseHeaders().set("Access-Control-Expose-Headers", "X-Vmin, X-Vmax");
            ex.sendResponseHeaders(200, png.length);
            ex.getResponseBody().write(png);
        } catch (Exception e) {
            LOG.error("detail.png error", e);
            sendError(ex, 400, e.getMessage());
        } finally {
            ex.close();
        }
    }

    /**
     * GET /api/detail_biomes.json — biome distribution legend for the active detail
     * region.
     */
    private static void handleDetailBiomes(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            send405(ex);
            return;
        }
        try {
            if (LocalTerrainProvider.isCoarseOnly()) {
                sendError(ex, 503, "Detail view is unavailable in --coarse-only mode");
                return;
            }
            Map<String, String> q = parseQuery(ex.getRequestURI());
            int ci = getInt(q, "ci", 0);
            int cj = getInt(q, "cj", 0);
            int detailSize = getInt(q, "detail_size", 1024);
            int panI = getInt(q, "pan_i", 0);
            int panJ = getInt(q, "pan_j", 0);
            Integer yOvr = getNullableInt(q, "y");

            DetailBundle b = getOrComputeDetail(ci, cj, detailSize, panI, panJ, true, yOvr);
            if (!b.hasMc) {
                sendError(ex, 503, "TerrainDiffusionBiomeSource is unavailable");
                return;
            }
            sendJson(ex, 200, buildBiomeSummary(b.palette, b.biomeCounts, b.size * b.size));
        } catch (Exception e) {
            LOG.error("detail_biomes error", e);
            sendError(ex, 400, e.getMessage());
        }
    }

    /**
     * GET /api/detail_raw — legacy binary payload:
     * int16-LE elevation (H*W*2) + float32-LE temperature (H*W*4).
     */
    private static void handleDetailRaw(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            send405(ex);
            return;
        }
        try {
            if (LocalTerrainProvider.isCoarseOnly()) {
                sendError(ex, 503, "Detail view is unavailable in --coarse-only mode");
                return;
            }
            Map<String, String> q = parseQuery(ex.getRequestURI());
            int ci = getInt(q, "ci", 0);
            int cj = getInt(q, "cj", 0);
            int detailSize = getInt(q, "detail_size", 1024);
            int panI = getInt(q, "pan_i", 0);
            int panJ = getInt(q, "pan_j", 0);
            Integer yOvr = getNullableInt(q, "y");

            DetailBundle b = getOrComputeDetail(ci, cj, detailSize, panI, panJ, true, yOvr);
            int H = b.size, W = b.size;

            ByteBuffer elevBuf = ByteBuffer.allocate(H * W * 2).order(ByteOrder.LITTLE_ENDIAN);
            for (float e : b.elevFlat) {
                short s = (short) Math.max(-32768, Math.min(32767, (int) Math.floor(e)));
                elevBuf.putShort(s);
            }

            boolean hasTemp = b.climate != null;
            byte[] payload;
            if (hasTemp) {
                ByteBuffer tempBuf = ByteBuffer.allocate(H * W * 4).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < H * W; i++)
                    tempBuf.putFloat(b.climate[i]);
                payload = new byte[elevBuf.capacity() + tempBuf.capacity()];
                System.arraycopy(elevBuf.array(), 0, payload, 0, elevBuf.capacity());
                System.arraycopy(tempBuf.array(), 0, payload, elevBuf.capacity(), tempBuf.capacity());
            } else {
                payload = elevBuf.array();
            }

            ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.getResponseHeaders().set("X-Height", String.valueOf(H));
            ex.getResponseHeaders().set("X-Width", String.valueOf(W));
            ex.getResponseHeaders().set("X-Has-Temp", hasTemp ? "1" : "0");
            ex.getResponseHeaders().set("Access-Control-Expose-Headers", "X-Height, X-Width, X-Has-Temp");
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
        } catch (Exception e) {
            LOG.error("detail_raw error", e);
            sendError(ex, 400, e.getMessage());
        } finally {
            ex.close();
        }
    }

    /**
     * GET /api/detail_mc_raw — compact combined binary bundle for instant linked
     * hover
     * across TD Elevation, TD Temp, TD Precip, MC 6D climate, and inferred MC
     * Biome.
     *
     * <p>
     * Binary layout (little-endian):
     * <ol>
     * <li>uint32 paletteJsonLen</li>
     * <li>UTF-8 JSON: {@code {palette:[id], names:[name], colors:[#hex]}}</li>
     * <li>int16[gH*gW] elevMeters</li>
     * <li>float32[gH*gW] tdTemp</li>
     * <li>float32[gH*gW] tdPrecip</li>
     * <li>int16[gH*gW] surfaceY</li>
     * <li>uint16[gH*gW] biomeIdx</li>
     * <li>int16[6*gH*gW] quantized MC climate (scale=10000): temp, humid, cont,
     * erosion, depth, weird</li>
     * </ol>
     */
    private static void handleDetailMcRaw(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equalsIgnoreCase("GET")) {
            send405(ex);
            return;
        }
        try {
            if (LocalTerrainProvider.isCoarseOnly()) {
                sendError(ex, 503, "Detail view is unavailable in --coarse-only mode");
                return;
            }
            Map<String, String> q = parseQuery(ex.getRequestURI());
            int ci = getInt(q, "ci", 0);
            int cj = getInt(q, "cj", 0);
            int detailSize = getInt(q, "detail_size", 1024);
            int panI = getInt(q, "pan_i", 0);
            int panJ = getInt(q, "pan_j", 0);
            Integer yOvr = getNullableInt(q, "y");

            DetailBundle b = getOrComputeDetail(ci, cj, detailSize, panI, panJ, true, yOvr);
            int H = b.size, W = b.size;
            int defaultStride = (H * W > 262144) ? 2 : 1;
            int stride = Math.max(1, Math.min(8, getInt(q, "stride", defaultStride)));
            int gH = (H + stride - 1) / stride;
            int gW = (W + stride - 1) / stride;
            int gN = gH * gW;

            Map<String, Object> meta = new LinkedHashMap<>();
            List<String> names = new ArrayList<>();
            List<String> colors = new ArrayList<>();
            if (b.hasMc) {
                for (String id : b.palette) {
                    names.add(BiomeColors.displayName(id));
                    colors.add(BiomeColors.toHex(id));
                }
                meta.put("palette", Arrays.asList(b.palette));
            } else {
                meta.put("palette", List.of());
            }
            meta.put("names", names);
            meta.put("colors", colors);
            byte[] metaBytes = GSON.toJson(meta).getBytes(StandardCharsets.UTF_8);

            boolean hasClim = b.climate != null;
            boolean hasMc = b.hasMc;
            int totalBytes = 4 + metaBytes.length
                    + gN * 2
                    + (hasClim ? gN * 8 : 0)
                    + (hasMc ? gN * 16 : 0);

            ByteBuffer buf = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN);
            buf.putInt(metaBytes.length);
            buf.put(metaBytes);

            for (int r = 0; r < gH; r++) {
                int sr = r * stride;
                for (int c = 0; c < gW; c++) {
                    int sc = c * stride;
                    float e = b.elevFlat[sr * W + sc];
                    buf.putShort((short) Math.max(-32768, Math.min(32767, (int) Math.floor(e))));
                }
            }
            if (hasClim) {
                int plane = H * W;
                for (int r = 0; r < gH; r++) {
                    int sr = r * stride;
                    for (int c = 0; c < gW; c++) {
                        buf.putFloat(b.climate[sr * W + c * stride]);
                    }
                }
                for (int r = 0; r < gH; r++) {
                    int sr = r * stride;
                    for (int c = 0; c < gW; c++) {
                        buf.putFloat(Math.max(0f, b.climate[2 * plane + sr * W + c * stride]));
                    }
                }
            }
            if (hasMc) {
                for (int r = 0; r < gH; r++) {
                    int sr = r * stride;
                    for (int c = 0; c < gW; c++) {
                        buf.putShort(b.surfaceY[sr * W + c * stride]);
                    }
                }
                for (int r = 0; r < gH; r++) {
                    int sr = r * stride;
                    for (int c = 0; c < gW; c++) {
                        buf.putShort(b.biomeIdx[sr * W + c * stride]);
                    }
                }
                float[][] mcPlanes = { b.mcTemp, b.mcHumid, b.mcCont, b.mcErosion, b.mcDepth, b.mcWeird };
                for (float[] plane : mcPlanes) {
                    for (int r = 0; r < gH; r++) {
                        int sr = r * stride;
                        for (int c = 0; c < gW; c++) {
                            int qv = Math.round(plane[sr * W + c * stride] * MC_CLIMATE_QUANT_SCALE);
                            buf.putShort((short) Math.max(-32768, Math.min(32767, qv)));
                        }
                    }
                }
            }

            byte[] payload = buf.array();
            ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.getResponseHeaders().set("X-Height", String.valueOf(H));
            ex.getResponseHeaders().set("X-Width", String.valueOf(W));
            ex.getResponseHeaders().set("X-Grid-H", String.valueOf(gH));
            ex.getResponseHeaders().set("X-Grid-W", String.valueOf(gW));
            ex.getResponseHeaders().set("X-Stride", String.valueOf(stride));
            ex.getResponseHeaders().set("X-Has-Climate", hasClim ? "1" : "0");
            ex.getResponseHeaders().set("X-Has-Mc", hasMc ? "1" : "0");
            ex.getResponseHeaders().set("Access-Control-Expose-Headers",
                    "X-Height, X-Width, X-Grid-H, X-Grid-W, X-Stride, X-Has-Climate, X-Has-Mc");
            ex.sendResponseHeaders(200, payload.length);
            ex.getResponseBody().write(payload);
        } catch (Exception e) {
            LOG.error("detail_mc_raw error", e);
            sendError(ex, 400, e.getMessage());
        } finally {
            ex.close();
        }
    }

    // =========================================================================
    // Pipeline & TerrainDiffusionBiomeSource helpers
    // =========================================================================

    private static DetailBundle getOrComputeDetail(
            int ci, int cj, int detailSize, int panI, int panJ,
            boolean needClimate, Integer yOverride) throws Exception {
        long seed = LocalTerrainProvider.getSeed();
        int scale = WorldScaleManager.getCurrentScale();
        int centerI = ci * 256 + panI;
        int centerJ = cj * 256 + panJ;

        DetailBundle cached = DETAIL_CACHE;
        if (cached != null && cached.matches(seed, scale, centerI, centerJ, detailSize, yOverride)) {
            if ((!needClimate || cached.climate != null) && (BIOME_SOURCE == null || cached.hasMc || !needClimate)) {
                return cached;
            }
        }

        int half = detailSize / 2;
        int i0 = centerI - half;
        int j0 = centerJ - half;
        boolean fetchClimate = needClimate;
        LocalTerrainProvider.PreparedDetailData prepared = LocalTerrainProvider.getPreparedDetailData(
                i0, j0, detailSize, detailSize, fetchClimate, scale);
        float[] elevFlat = prepared.rawElev;
        float[] climate = prepared.rawClimate;

        TerrainDiffusionBiomeSource bs = BIOME_SOURCE;
        boolean hasMc = bs != null && prepared.hasMcInputs;
        short[] surfaceY = null;
        short[] biomeIdx = null;
        String[] palette = null;
        int[] biomeCounts = null;
        float[] mcTemp = null, mcHumid = null, mcCont = null, mcErosion = null, mcDepth = null, mcWeird = null;

        if (hasMc) {
            int H = detailSize, W = detailSize;
            int plane = H * W;
            surfaceY = new short[plane];
            biomeIdx = new short[plane];
            mcTemp = new float[plane];
            mcHumid = new float[plane];
            mcCont = new float[plane];
            mcErosion = new float[plane];
            mcDepth = new float[plane];
            mcWeird = new float[plane];
            Map<String, Integer> paletteMap = new LinkedHashMap<>();
            List<Integer> countsList = new ArrayList<>();

            for (int r = 0; r < H; r++) {
                int blockZ = (i0 + r) * scale;
                for (int c = 0; c < W; c++) {
                    int idx = r * W + c;
                    int blockX = (j0 + c) * scale;
                    short elevMeters = prepared.mcElevMeters[idx];
                    short baseBiomeId = prepared.mcBaseBiomeIds[idx];
                    float slope = prepared.mcSlope[idx];
                    float tempC = prepared.mcTempC[idx];
                    float precip = prepared.mcPrecip[idx];
                    boolean nearOcean = prepared.mcNearOcean != null && prepared.mcNearOcean[idx];
                    boolean riverEnclosed = prepared.mcRiverEnclosed != null && prepared.mcRiverEnclosed[idx];
                    boolean macroOceanIsolated = prepared.mcMacroOceanIsolated == null
                            || prepared.mcMacroOceanIsolated[idx];
                    NeighborhoodContext context = new NeighborhoodContext(
                            nearOcean, riverEnclosed, macroOceanIsolated, elevMeters >= 0);

                    BiomeClimateSample sample = yOverride != null
                            ? bs.sampleBiomeAndClimate(blockX, yOverride, blockZ, elevMeters, baseBiomeId, slope, tempC,
                                    precip, true, context)
                            : bs.sampleSurfaceBiomeAndClimate(blockX, blockZ, elevMeters, baseBiomeId, slope, tempC,
                                    precip, true, context);

                    String id = sample.biomeId().toString();
                    Integer bi = paletteMap.get(id);
                    if (bi == null) {
                        bi = paletteMap.size();
                        paletteMap.put(id, bi);
                        countsList.add(0);
                    }
                    countsList.set(bi, countsList.get(bi) + 1);
                    biomeIdx[idx] = (short) bi.intValue();
                    surfaceY[idx] = (short) sample.surfaceY();
                    mcTemp[idx] = sample.temperature();
                    mcHumid[idx] = sample.humidity();
                    mcCont[idx] = sample.continentalness();
                    mcErosion[idx] = sample.erosion();
                    mcDepth[idx] = sample.depth();
                    mcWeird[idx] = sample.weirdness();
                }
            }
            palette = paletteMap.keySet().toArray(new String[0]);
            biomeCounts = new int[countsList.size()];
            for (int i = 0; i < countsList.size(); i++)
                biomeCounts[i] = countsList.get(i);
        }

        DetailBundle bundle = new DetailBundle(seed, scale, centerI, centerJ, detailSize, yOverride,
                elevFlat, climate, hasMc, surfaceY, biomeIdx, palette, biomeCounts,
                mcTemp, mcHumid, mcCont, mcErosion, mcDepth, mcWeird);
        DETAIL_CACHE = bundle;
        return bundle;
    }

    private static CoarseBiomeGrid computeCoarseBiomes(int ci0, int ci1, int cj0, int cj1, Integer yOverride)
            throws Exception {
        if (BIOME_SOURCE == null)
            return null;
        FloatTensor slice = LocalTerrainProvider.getPipelineCoarse(ci0, cj0, ci1, cj1);
        return computeCoarseBiomesFromSlice(slice, ci0, ci1, cj0, cj1, yOverride);
    }

    /**
     * Evaluates {@link TerrainDiffusionBiomeSource} at the center block of each
     * coarse pixel
     * with {@code slope=0}, matching {@code TerrainDiffusionBiomeSource.locate()}.
     */
    private static CoarseBiomeGrid computeCoarseBiomesFromSlice(
            FloatTensor slice, int ci0, int ci1, int cj0, int cj1, Integer yOverride) {
        TerrainDiffusionBiomeSource bs = BIOME_SOURCE;
        if (bs == null)
            return null;

        int H = ci1 - ci0, W = cj1 - cj0;
        int plane = H * W;
        int blocksPerCoarse = COARSE_TO_NATIVE * WorldScaleManager.getCurrentScale();
        int halfBlock = blocksPerCoarse / 2;

        float[] elevMetersF = new float[plane];
        float[] tdTemp = new float[plane];
        float[] tdPrecip = new float[plane];
        short[] surfaceY = new short[plane];
        int[] biomeIdx = new int[plane];
        float[] mcTemp = new float[plane];
        float[] mcHumid = new float[plane];
        float[] mcCont = new float[plane];
        float[] mcErosion = new float[plane];
        float[] mcDepth = new float[plane];
        float[] mcWeird = new float[plane];
        Map<String, Integer> paletteMap = new LinkedHashMap<>();
        List<Integer> countsList = new ArrayList<>();

        for (int r = 0; r < H; r++) {
            int ci = ci0 + r;
            int blockZ = ci * blocksPerCoarse + halfBlock;
            for (int c = 0; c < W; c++) {
                int cj = cj0 + c;
                int blockX = cj * blocksPerCoarse + halfBlock;
                int px = r * W + c;
                float w = slice.data[6 * plane + px];
                float elevSqrt = (w > 1e-8f) ? slice.data[px] / w : 0f;
                float elevReal = (float) (Math.signum(elevSqrt) * elevSqrt * elevSqrt);
                float tempC = (w > 1e-8f) ? slice.data[2 * plane + px] / w : 0f;
                float precip = (w > 1e-8f) ? Math.max(0f, slice.data[4 * plane + px] / w) : 0f;
                short elevShort = clampShort(Math.round(elevReal));

                elevMetersF[px] = elevReal;
                tdTemp[px] = tempC;
                tdPrecip[px] = precip;
                boolean macroOceanIsolated = Boolean.TRUE.equals(
                        TerrainDiffusionBiomeSource.evaluateMacroOceanIsolation(blockX, blockZ));
                NeighborhoodContext context = NeighborhoodContext.coarseOnly(macroOceanIsolated);

                BiomeClimateSample sample = yOverride != null
                        ? bs.sampleBiomeAndClimate(blockX, yOverride, blockZ, elevShort, (short) 1, 0f, tempC, precip,
                                true, context)
                        : bs.sampleSurfaceBiomeAndClimate(blockX, blockZ, elevShort, (short) 1, 0f, tempC, precip,
                                true, context);

                String id = sample.biomeId().toString();
                Integer bi = paletteMap.get(id);
                if (bi == null) {
                    bi = paletteMap.size();
                    paletteMap.put(id, bi);
                    countsList.add(0);
                }
                countsList.set(bi, countsList.get(bi) + 1);
                biomeIdx[px] = bi;
                surfaceY[px] = (short) sample.surfaceY();
                mcTemp[px] = sample.temperature();
                mcHumid[px] = sample.humidity();
                mcCont[px] = sample.continentalness();
                mcErosion[px] = sample.erosion();
                mcDepth[px] = sample.depth();
                mcWeird[px] = sample.weirdness();
            }
        }

        String[] palette = paletteMap.keySet().toArray(new String[0]);
        int[] counts = new int[countsList.size()];
        for (int i = 0; i < countsList.size(); i++)
            counts[i] = countsList.get(i);

        return new CoarseBiomeGrid(H, W, palette, biomeIdx, counts, surfaceY,
                elevMetersF, tdTemp, tdPrecip, mcTemp, mcHumid, mcCont, mcErosion, mcDepth, mcWeird);
    }

    private static float[] coarseChannel(int ci0, int ci1, int cj0, int cj1, int channel) throws Exception {
        FloatTensor slice = LocalTerrainProvider.getPipelineCoarse(ci0, cj0, ci1, cj1);
        return extractCoarseChannel(slice, ci1 - ci0, cj1 - cj0, channel);
    }

    private static float[] extractCoarseChannel(FloatTensor slice, int H, int W, int channel) {
        int plane = H * W;
        float[] result = new float[plane];
        for (int i = 0; i < plane; i++) {
            float w = slice.data[6 * plane + i];
            float raw = (w > 1e-8f) ? slice.data[channel * plane + i] / w : 0f;
            result[i] = (channel <= 1) ? (float) (Math.signum(raw) * raw * raw) : raw;
        }
        return result;
    }

    private static Map<String, Object> buildBiomeSummary(String[] palette, int[] counts, int total) {
        List<Map<String, Object>> entries = new ArrayList<>(palette.length);
        double denom = Math.max(1, total);
        for (int i = 0; i < palette.length; i++) {
            String id = palette[i];
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", id);
            entry.put("name", BiomeColors.displayName(id));
            entry.put("color", BiomeColors.toHex(id));
            entry.put("count", counts[i]);
            entry.put("fraction", Math.round((counts[i] / denom) * 1_000_000.0) / 1_000_000.0);
            entries.add(entry);
        }
        entries.sort(Comparator.comparingInt((Map<String, Object> m) -> (Integer) m.get("count")).reversed());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("total", total);
        resp.put("biomes", entries);
        return resp;
    }

    // =========================================================================
    // Rendering
    // =========================================================================

    private static float[][] renderBiomeRgba(
            String[] palette, int[] biomeIdx, float[] elev, int H, int W,
            boolean shade, Set<String> filter) {
        return renderBiomeRgbaInternal(palette, i -> biomeIdx[i], elev, H, W, shade, filter);
    }

    private static float[][] renderBiomeRgba(
            String[] palette, short[] biomeIdx, float[] elev, int H, int W,
            boolean shade, Set<String> filter) {
        return renderBiomeRgbaInternal(palette, i -> biomeIdx[i] & 0xFFFF, elev, H, W, shade, filter);
    }

    @FunctionalInterface
    private interface IntAt {
        int get(int i);
    }

    private static float[][] renderBiomeRgbaInternal(
            String[] palette, IntAt idxAt, float[] elev, int H, int W,
            boolean shade, Set<String> filter) {
        float[][] colors = new float[palette.length][];
        boolean[] matches = new boolean[palette.length];
        for (int i = 0; i < palette.length; i++) {
            colors[i] = BiomeColors.rgbFloats(palette[i]);
            matches[i] = filter.isEmpty() || filter.contains(palette[i]);
        }

        float[] hs = null;
        if (shade && H >= 3 && W >= 3) {
            hs = computeQuickHillshade(elev, H, W);
        }

        int n = H * W;
        float[][] rgba = new float[4][n];
        for (int i = 0; i < n; i++) {
            int bi = idxAt.get(i);
            float[] rgb = (bi >= 0 && bi < colors.length) ? colors[bi] : new float[] { 0.5f, 0.5f, 0.5f };
            float factor = 1.0f;
            if (hs != null) {
                factor = 0.65f + 0.35f * hs[i];
            }
            if (elev[i] < 0f) {
                float depthShade = Math.max(0.55f, 1.0f - (float) Math.sqrt(-elev[i]) / 160.0f);
                factor *= depthShade;
            }
            if (bi >= 0 && bi < matches.length && !matches[bi]) {
                factor *= 0.18f;
            }
            rgba[0][i] = clamp01(rgb[0] * factor);
            rgba[1][i] = clamp01(rgb[1] * factor);
            rgba[2][i] = clamp01(rgb[2] * factor);
            rgba[3][i] = 1f;
        }
        return rgba;
    }

    /** Lightweight hillshade inspired by mc-datapack-map's Canvas tile shading. */
    private static float[] computeQuickHillshade(float[] elev, int H, int W) {
        float[] hs = new float[H * W];
        double scale = Math.max(40.0, NATIVE_RESOLUTION * 4.0);
        for (int r = 0; r < H; r++) {
            int r0 = Math.max(0, r - 1), r1 = Math.min(H - 1, r + 1);
            for (int c = 0; c < W; c++) {
                int c0 = Math.max(0, c - 1), c1 = Math.min(W - 1, c + 1);
                double dx = (elev[r * W + c1] - elev[r * W + c0]) / scale;
                double dy = (elev[r1 * W + c] - elev[r0 * W + c]) / scale;
                // NW illumination vector (-1, -1, 1.4) normalized
                double val = (-dx - dy + 1.4) / (Math.sqrt(dx * dx + dy * dy + 1.0) * 1.98997);
                hs[r * W + c] = clamp01((float) val);
            }
        }
        return hs;
    }

    private static float[] selectMcArray(
            String key, float[] mcTemp, float[] mcHumid, float[] mcCont,
            float[] mcErosion, float[] mcDepth, float[] mcWeird) {
        return switch (key) {
            case "mc_temp" -> mcTemp;
            case "mc_humid" -> mcHumid;
            case "mc_cont" -> mcCont;
            case "mc_erosion" -> mcErosion;
            case "mc_depth" -> mcDepth;
            case "mc_weird" -> mcWeird;
            default -> null;
        };
    }

    private static byte[] toPng(float[][] rgba, int H, int W) throws IOException {
        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_ARGB);
        for (int r = 0; r < H; r++) {
            for (int c = 0; c < W; c++) {
                int idx = r * W + c;
                int ri = (int) (clamp01(rgba[0][idx]) * 255f + 0.5f);
                int gi = (int) (clamp01(rgba[1][idx]) * 255f + 0.5f);
                int bi = (int) (clamp01(rgba[2][idx]) * 255f + 0.5f);
                int ai = (int) (clamp01(rgba[3][idx]) * 255f + 0.5f);
                img.setRGB(c, r, (ai << 24) | (ri << 16) | (gi << 8) | bi);
            }
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }

    private static float[][] applyColormap1D(float[] data, int H, int W, float vmin, float vmax, String cmap) {
        float[][] rgba = new float[4][H * W];
        for (int i = 0; i < H * W; i++) {
            float t = (data[i] - vmin) / (vmax - vmin);
            float[] rgb;
            switch (cmap) {
                case "terrain":
                    rgb = Colormaps.terrain(clamp01(t));
                    break;
                case "rdbu_r":
                    rgb = Colormaps.rdBuR(clamp01(t));
                    break;
                default:
                    rgb = Colormaps.viridis(clamp01(t));
                    break;
            }
            rgba[0][i] = rgb[0];
            rgba[1][i] = rgb[1];
            rgba[2][i] = rgb[2];
            rgba[3][i] = 1f;
        }
        return rgba;
    }

    // =========================================================================
    // HTTP & parsing utilities
    // =========================================================================

    private static long parseSeedJsonElement(JsonElement el) {
        if (el.isJsonPrimitive()) {
            String raw = el.getAsString().trim();
            try {
                return Long.parseLong(raw);
            } catch (NumberFormatException e) {
                return Long.parseUnsignedLong(raw);
            }
        }
        throw new IllegalArgumentException("seed must be an integer or numeric string");
    }

    private static Set<String> parseBiomeFilter(String raw) {
        if (raw == null || raw.isBlank())
            return Set.of();
        Set<String> set = new HashSet<>();
        for (String part : raw.split(",")) {
            String id = part.trim();
            if (!id.isEmpty()) {
                set.add(id.contains(":") ? id : "minecraft:" + id);
            }
        }
        return set;
    }

    private static void sendJson(HttpExchange ex, int status, Object obj) throws IOException {
        byte[] body = GSON.toJson(obj).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
        ex.close();
    }

    private static void sendError(HttpExchange ex, int status, String msg) throws IOException {
        Map<String, String> err = new HashMap<>();
        err.put("error", msg != null ? msg : "unknown error");
        sendJson(ex, status, err);
    }

    private static void send405(HttpExchange ex) throws IOException {
        sendError(ex, 405, "Method Not Allowed");
    }

    private static String readBody(HttpExchange ex, int maxBytes) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] buf = in.readNBytes(maxBytes);
            return new String(buf, StandardCharsets.UTF_8);
        }
    }

    private static Map<String, String> parseQuery(URI uri) {
        Map<String, String> map = new HashMap<>();
        String rawQuery = uri.getRawQuery();
        if (rawQuery == null || rawQuery.isEmpty())
            return map;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq >= 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            } else {
                map.put(URLDecoder.decode(pair, StandardCharsets.UTF_8), "");
            }
        }
        return map;
    }

    private static short clampShort(double v) {
        return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
    }

    private static float nanMin(float[] arr) {
        float min = Float.MAX_VALUE;
        for (float v : arr)
            if (!Float.isNaN(v) && v < min)
                min = v;
        return min == Float.MAX_VALUE ? 0f : min;
    }

    private static float nanMax(float[] arr) {
        float max = -Float.MAX_VALUE;
        for (float v : arr)
            if (!Float.isNaN(v) && v > max)
                max = v;
        return max == -Float.MAX_VALUE ? 0f : max;
    }

    private static float clamp01(float v) {
        return Math.min(1f, Math.max(0f, v));
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }

    private static List<List<Double>> roundedGrid(float[] flat, int H, int W, int decimals) {
        double factor = Math.pow(10, decimals);
        List<List<Double>> grid = new ArrayList<>(H);
        for (int r = 0; r < H; r++) {
            List<Double> row = new ArrayList<>(W);
            for (int c = 0; c < W; c++) {
                row.add(Math.round(flat[r * W + c] * factor) / factor);
            }
            grid.add(row);
        }
        return grid;
    }

    private static List<List<Integer>> intGrid(int[] flat, int H, int W) {
        List<List<Integer>> grid = new ArrayList<>(H);
        for (int r = 0; r < H; r++) {
            List<Integer> row = new ArrayList<>(W);
            for (int c = 0; c < W; c++)
                row.add(flat[r * W + c]);
            grid.add(row);
        }
        return grid;
    }

    private static List<List<Integer>> shortGrid(short[] flat, int H, int W) {
        List<List<Integer>> grid = new ArrayList<>(H);
        for (int r = 0; r < H; r++) {
            List<Integer> row = new ArrayList<>(W);
            for (int c = 0; c < W; c++)
                row.add((int) flat[r * W + c]);
            grid.add(row);
        }
        return grid;
    }

    private static int parseIntSafe(String raw, int def) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int getInt(Map<String, String> q, String key, int def) {
        String v = q.get(key);
        if (v == null)
            return def;
        return parseIntSafe(v, def);
    }

    private static Integer getNullableInt(Map<String, String> q, String key) {
        String v = q.get(key);
        if (v == null || v.isBlank())
            return null;
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Float getFloat(Map<String, String> q, String key) {
        String v = q.get(key);
        if (v == null || v.isBlank())
            return null;
        try {
            return Float.parseFloat(v);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
