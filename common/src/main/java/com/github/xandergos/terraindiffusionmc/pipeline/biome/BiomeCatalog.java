package com.github.xandergos.terraindiffusionmc.pipeline.biome;

import com.github.xandergos.terraindiffusionmc.MinecraftApi;
import java.util.ArrayList;
import java.util.List;

/** Single set of IDs shared by generation, the tile cache and the map. */
public final class BiomeCatalog {
    private BiomeCatalog() {}
    public record Entry(short id, String path, int rgb, boolean custom) {}
    private static final Entry[] BY_ID = new Entry[117];
    public static final List<Entry> ALL;
    static {
        List<Entry> list = new ArrayList<>();
        list.add(new Entry((short) 1, "plains", 0x97bf67, false));
        list.add(new Entry((short) 2, "sunflower_plains", 0xedd34a, false));
        list.add(new Entry((short) 3, "snowy_plains", 0xeaf7fa, false));
        list.add(new Entry((short) 4, "ice_spikes", 0x9ecff5, false));
        list.add(new Entry((short) 5, "desert", 0xf0d997, false));
        list.add(new Entry((short) 6, "swamp", 0x697742, false));
        list.add(new Entry((short) 7, "mangrove_swamp", 0x3b5541, false));
        list.add(new Entry((short) 8, "forest", 0x387f42, false));
        list.add(new Entry((short) 9, "flower_forest", 0xd881ac, false));
        list.add(new Entry((short) 10, "birch_forest", 0x92ae5b, false));
        list.add(new Entry((short) 11, "dark_forest", 0x254525, false));
        list.add(new Entry((short) 12, "old_growth_birch_forest", 0x689b4a, false));
        list.add(new Entry((short) 13, "old_growth_pine_taiga", 0x345949, false));
        list.add(new Entry((short) 14, "old_growth_spruce_taiga", 0x213f38, false));
        list.add(new Entry((short) 15, "taiga", 0x417867, false));
        list.add(new Entry((short) 16, "snowy_taiga", 0xb3d5d4, false));
        list.add(new Entry((short) 17, "savanna", 0xc5bf65, false));
        list.add(new Entry((short) 18, "savanna_plateau", 0xb09d4b, false));
        list.add(new Entry((short) 19, "windswept_hills", 0x87917f, false));
        list.add(new Entry((short) 20, "windswept_gravelly_hills", 0x8b8886, false));
        list.add(new Entry((short) 21, "windswept_forest", 0x64896a, false));
        list.add(new Entry((short) 22, "windswept_savanna", 0xb58350, false));
        list.add(new Entry((short) 23, "jungle", 0x419231, false));
        list.add(new Entry((short) 24, "sparse_jungle", 0x77ac41, false));
        list.add(new Entry((short) 25, "bamboo_jungle", 0x1f6b23, false));
        list.add(new Entry((short) 26, "badlands", 0xbe5b34, false));
        list.add(new Entry((short) 28, "wooded_badlands", 0x916039, false));
        list.add(new Entry((short) 29, "meadow", 0x68bc8f, false));
        list.add(new Entry((short) 30, "grove", 0xa5c2c2, false));
        list.add(new Entry((short) 31, "dry_grassland", 0xd4bb79, true));
        list.add(new Entry((short) 32, "snowy_slopes", 0xd7e9f4, false));
        list.add(new Entry((short) 33, "frozen_peaks", 0xb6d7f0, false));
        list.add(new Entry((short) 34, "jagged_peaks", 0xc6c8cd, false));
        list.add(new Entry((short) 35, "stony_peaks", 0x878482, false));
        list.add(new Entry((short) 36, "river", 0x187ddd, false));
        list.add(new Entry((short) 37, "frozen_river", 0x82c9ff, false));
        list.add(new Entry((short) 38, "beach", 0xf7e7b5, false));
        list.add(new Entry((short) 39, "snowy_beach", 0xe3dbce, false));
        list.add(new Entry((short) 40, "stony_shore", 0x9c9b8e, false));
        list.add(new Entry((short) 41, "warm_ocean", 0x26b9bf, false));
        list.add(new Entry((short) 42, "lukewarm_ocean", 0x148eaf, false));
        list.add(new Entry((short) 43, "deep_lukewarm_ocean", 0x176487, false));
        list.add(new Entry((short) 44, "ocean", 0x2564af, false));
        list.add(new Entry((short) 45, "deep_ocean", 0x173b79, false));
        list.add(new Entry((short) 46, "cold_ocean", 0x465eae, false));
        list.add(new Entry((short) 47, "deep_cold_ocean", 0x272e67, false));
        list.add(new Entry((short) 48, "frozen_ocean", 0x839dc4, false));
        list.add(new Entry((short) 49, "deep_frozen_ocean", 0x556e99, false));
        list.add(new Entry((short) 50, "mushroom_fields", 0xb171bb, false));
        list.add(new Entry((short) 51, "cherry_grove", 0xf4b6d6, false));
        list.add(new Entry((short) 52, "lush_caves", 0x5da32b, false));
        list.add(new Entry((short) 53, "dripstone_caves", 0x9d705e, false));
        list.add(new Entry((short) 54, "deep_dark", 0x0b333a, false));
        if (MinecraftApi.HAS_PALE_GARDEN) list.add(new Entry((short) 55, "pale_garden", 0xb7beba, false));
        list.add(new Entry((short) 108, "forest_sparse", 0x71a256, true));
        list.add(new Entry((short) 115, "taiga_sparse", 0x79a388, true));
        list.add(new Entry((short) 116, "snowy_taiga_sparse", 0x93b9bd, true));
        ALL = List.copyOf(list);
        for (var entry : ALL) BY_ID[entry.id] = entry;
        BY_ID[27] = BY_ID[35]; // legacy eroded_badlands
    }
    public static Entry get(short id) {
        return id > 0 && id < BY_ID.length && BY_ID[id] != null ? BY_ID[id] : BY_ID[1];
    }
    public static boolean cold(short id) {
        return switch (id) {
            case 3, 4, 16, 30, 32, 33, 34, 37, 39, 48, 49, 116 -> true;
            default -> false;
        };
    }
}
