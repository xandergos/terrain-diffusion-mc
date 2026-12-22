package com.github.xandergos.terraindiffusionmc.explorer;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Biome color palette loaded from {@code biome_colors.json} (derived from
 * {@code jacobsjo/mc-datapack-map}), with a deterministic hash fallback for
 * custom datapack biomes.
 */
public final class BiomeColors {
    private static final String RESOURCE_PATH = "/assets/terrain-diffusion-mc/explorer/biome_colors.json";
    private static final Map<String, float[]> PALETTE = loadPalette();
    private static final Map<String, float[]> FALLBACK_CACHE = new ConcurrentHashMap<>();

    private BiomeColors() {
    }

    private static Map<String, float[]> loadPalette() {
        Map<String, float[]> map = new HashMap<>();
        try (InputStream in = BiomeColors.class.getResourceAsStream(RESOURCE_PATH)) {
            if (in == null) {
                return map;
            }
            try (InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                JsonObject root = new Gson().fromJson(reader, JsonObject.class);
                if (root == null) {
                    return map;
                }
                for (Map.Entry<String, JsonElement> entry : root.entrySet()) {
                    if (!entry.getValue().isJsonObject()) {
                        continue;
                    }
                    JsonObject rgb = entry.getValue().getAsJsonObject();
                    if (rgb.has("r") && rgb.has("g") && rgb.has("b")) {
                        float r = rgb.get("r").getAsInt() / 255f;
                        float g = rgb.get("g").getAsInt() / 255f;
                        float b = rgb.get("b").getAsInt() / 255f;
                        map.put(entry.getKey(), new float[]{r, g, b});
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall back to deterministic hash colors if resource loading fails.
        }
        return map;
    }

    /** Returns normalized RGB floats in [0, 1] for the given biome ID (e.g. {@code minecraft:plains}). */
    public static float[] rgbFloats(String biomeId) {
        if (biomeId == null || biomeId.isEmpty()) {
            return new float[]{0.5f, 0.5f, 0.5f};
        }
        float[] known = PALETTE.get(biomeId);
        if (known != null) {
            return known;
        }
        return FALLBACK_CACHE.computeIfAbsent(biomeId, BiomeColors::hashColor);
    }

    /** Returns a CSS hex string like {@code #73e43f} for the given biome ID. */
    public static String toHex(String biomeId) {
        float[] rgb = rgbFloats(biomeId);
        int r = Math.min(255, Math.max(0, Math.round(rgb[0] * 255f)));
        int g = Math.min(255, Math.max(0, Math.round(rgb[1] * 255f)));
        int b = Math.min(255, Math.max(0, Math.round(rgb[2] * 255f)));
        return String.format("#%02x%02x%02x", r, g, b);
    }

    /** Formats a biome ID like {@code minecraft:snowy_plains} as {@code Snowy Plains}. */
    public static String displayName(String biomeId) {
        if (biomeId == null || biomeId.isEmpty()) {
            return "Unknown";
        }
        int colon = biomeId.indexOf(':');
        String path = colon >= 0 ? biomeId.substring(colon + 1) : biomeId;
        String[] parts = path.split("_");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].isEmpty()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(Character.toUpperCase(parts[i].charAt(0)));
            if (parts[i].length() > 1) {
                sb.append(parts[i].substring(1));
            }
        }
        return sb.toString();
    }

    private static float[] hashColor(String id) {
        int hash = 0;
        for (int i = 0; i < id.length(); i++) {
            hash = ((hash << 5) - hash) + id.charAt(i);
        }
        int r = (hash & 0xFF0000) >>> 16;
        int g = (hash & 0x00FF00) >>> 8;
        int b = (hash & 0x0000FF);
        return new float[]{r / 255f, g / 255f, b / 255f};
    }
}
