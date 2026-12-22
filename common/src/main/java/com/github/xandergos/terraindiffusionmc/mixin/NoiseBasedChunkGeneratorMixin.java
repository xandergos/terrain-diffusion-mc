package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.SurfaceRules;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorMixin {

    @Redirect(
            method = "buildSurface(Lnet/minecraft/world/level/chunk/ChunkAccess;Lnet/minecraft/world/level/levelgen/WorldGenerationContext;Lnet/minecraft/world/level/levelgen/RandomState;Lnet/minecraft/world/level/StructureManager;Lnet/minecraft/world/level/biome/BiomeManager;Lnet/minecraft/core/Registry;Lnet/minecraft/world/level/levelgen/blending/Blender;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/NoiseGeneratorSettings;surfaceRule()Lnet/minecraft/world/level/levelgen/SurfaceRules$RuleSource;"
            )
    )
    private SurfaceRules.RuleSource composeDatapackOverworldSurfaceRule(NoiseGeneratorSettings settings) {
        SurfaceRules.RuleSource baseRule = settings.surfaceRule();
        NoiseBasedChunkGenerator self = (NoiseBasedChunkGenerator) (Object) this;
        if (self.getBiomeSource() instanceof TerrainDiffusionBiomeSource tdSource) {
            SurfaceRules.RuleSource overworldRule = tdSource.getOverworldSurfaceRule();
            if (overworldRule != null && overworldRule != baseRule) {
                return SurfaceRules.sequence(overworldRule, baseRule);
            }
        }
        return baseRule;
    }
}
