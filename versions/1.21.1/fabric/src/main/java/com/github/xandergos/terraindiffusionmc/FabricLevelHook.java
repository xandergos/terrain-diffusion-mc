package com.github.xandergos.terraindiffusionmc;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerWorldEvents;

final class FabricLevelHook {
    static void bind() {
        ServerWorldEvents.LOAD.register((server, level) -> TerrainDiffusionMc.load(level));
    }
}
