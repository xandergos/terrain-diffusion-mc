package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionFluidPicker;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionSurfaceMaterialCleaner;
import net.minecraft.core.Holder;
import net.minecraft.world.level.StructureManager;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Supplier;

@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorMixin {
    @Mutable
    @Shadow
    @Final
    private Supplier<Aquifer.FluidPicker> globalFluidPicker;

    @Unique
    private boolean terrainDiffusion$usesTerrainDiffusionBiomeSource;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void terrainDiffusion$useColumnAwareFluidPicker(BiomeSource biomeSource,
                                                            Holder<NoiseGeneratorSettings> settings,
                                                            CallbackInfo ci) {
        if (biomeSource instanceof TerrainDiffusionBiomeSource) {
            this.terrainDiffusion$usesTerrainDiffusionBiomeSource = true;
            this.globalFluidPicker = () -> TerrainDiffusionFluidPicker.INSTANCE;
        }
    }


    @Inject(method = "buildSurface(Lnet/minecraft/server/level/WorldGenRegion;Lnet/minecraft/world/level/StructureManager;Lnet/minecraft/world/level/levelgen/RandomState;Lnet/minecraft/world/level/chunk/ChunkAccess;)V", at = @At("RETURN"))
    private void terrainDiffusion$cleanCaveSurfaceMaterial(WorldGenRegion region,
                                                           StructureManager structureManager,
                                                           net.minecraft.world.level.levelgen.RandomState randomState,
                                                           ChunkAccess chunk,
                                                           CallbackInfo ci) {
        if (this.terrainDiffusion$usesTerrainDiffusionBiomeSource) {
            TerrainDiffusionSurfaceMaterialCleaner.cleanCaveSurfaceMaterial(chunk);
        }
    }

}
