package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.MinecraftApi;
import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.level.levelgen.structure.structures.JigsawStructure;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(JigsawStructure.class)
abstract class UndergroundStructureMixin {
    @Shadow @Final private Holder<StructureTemplatePool> startPool;

    @ModifyVariable(method = "findGenerationPoint", at = @At("STORE"), ordinal = 0)
    private int terrainDiffusion$mountainChambers(int vanilla, Structure.GenerationContext ctx) {
        if (!(ctx.chunkGenerator().getBiomeSource() instanceof TerrainDiffusionBiomeSource)
                || !LocalTerrainProvider.isActive()) return vanilla;
        boolean city = startPool.is(ResourceKey.create(Registries.TEMPLATE_POOL, MinecraftApi.vanilla("ancient_city/city_center")));
        if (!city && !startPool.is(ResourceKey.create(Registries.TEMPLATE_POOL, MinecraftApi.vanilla("trial_chambers/chamber/end"))))
            return vanilla;
        int x = ctx.chunkPos().getMinBlockX(), z = ctx.chunkPos().getMinBlockZ();
        // Restrict the roof check to the current decoded region. Retain vanilla biome checks and spacing.
        int roof = LocalTerrainProvider.getInstance().heightAt(x, z);
        int cover = city ? 112 : 80;
        if (roof < 64 + cover) return vanilla;
        long hash = ctx.seed() ^ x * 341873128712L ^ z * 132897987541L;
        hash ^= hash >>> 31;
        if ((hash & 3) == 0) return vanilla;
        return 64 + (int)Math.floorMod(hash >>> 2, roof - cover - 63L);
    }
}
