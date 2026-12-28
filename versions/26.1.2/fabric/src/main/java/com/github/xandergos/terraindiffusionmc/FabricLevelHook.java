package com.github.xandergos.terraindiffusionmc;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;

final class FabricLevelHook {
    static void bind() {
        ServerLevelEvents.LOAD.register((server, level) -> TerrainDiffusionMc.load(level));
    }
}
