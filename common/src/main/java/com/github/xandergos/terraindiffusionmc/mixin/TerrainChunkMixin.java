package com.github.xandergos.terraindiffusionmc.mixin;

import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource;
import net.minecraft.core.Holder;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.*;
import java.util.function.Supplier;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

@Mixin(NoiseBasedChunkGenerator.class)
abstract class TerrainChunkMixin {
    @Shadow @Final @Mutable private Supplier<Aquifer.FluidPicker> globalFluidPicker;
    @Unique private boolean terrainDiffusion$ours;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void terrainDiffusion$floor(BiomeSource biomes, Holder<NoiseGeneratorSettings> settings, CallbackInfo ci) {
        terrainDiffusion$ours = biomes instanceof TerrainDiffusionBiomeSource;
        if (!terrainDiffusion$ours) return;
        // Holders may still be unbound during registry bootstrap, so resolve them lazily.
        var normal = globalFluidPicker;
        globalFluidPicker = com.google.common.base.Suppliers.memoize(() -> {
            var config = settings.value();
            int bottom = config.noiseSettings().minY();
            if (bottom != -192) return normal.get();
            int limit = bottom + 10;
            var lava = new Aquifer.FluidStatus(limit, Blocks.LAVA.defaultBlockState());
            var water = new Aquifer.FluidStatus(config.seaLevel(), config.defaultFluid());
            return (x, y, z) -> y < limit ? lava : water;
        });
    }

    // Keep vanilla's task and executor. Submit when the tile is ready,
    // before acquiring all the section locks in fillFromNoise.
    @Redirect(method="createBiomes",at=@At(value="INVOKE",target=
            "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;",remap=false))
    private CompletableFuture<ChunkAccess> terrainDiffusion$queueBiomes(Supplier<ChunkAccess> action,Executor worker,
            RandomState state,Blender blender,StructureManager structures,ChunkAccess chunk) {
        return terrainDiffusion$schedule(action,worker,chunk);
    }

    @Redirect(method="fillFromNoise",at=@At(value="INVOKE",target=
            "Ljava/util/concurrent/CompletableFuture;supplyAsync(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;",remap=false))
    private CompletableFuture<ChunkAccess> terrainDiffusion$queueNoise(Supplier<ChunkAccess> action,Executor worker,
            Blender blender,RandomState state,StructureManager structures,ChunkAccess chunk) {
        return terrainDiffusion$schedule(action,worker,chunk);
    }

    @Unique
    private CompletableFuture<ChunkAccess> terrainDiffusion$schedule(Supplier<ChunkAccess> action,Executor worker,ChunkAccess chunk) {
        if (!terrainDiffusion$ours || !LocalTerrainProvider.isActive()) return CompletableFuture.supplyAsync(action,worker);
        return LocalTerrainProvider.submitChunk(chunk.getPos().getMinBlockX(),chunk.getPos().getMinBlockZ(),action,worker);
    }

    // Carvers are a separate step, independent from the noise router.
    @Inject(method="applyCarvers", at=@At("HEAD"), cancellable=true)
    private void terrainDiffusion$skipCarvers(CallbackInfo ci) {
        if (terrainDiffusion$ours && ((NoiseBasedChunkGenerator)(Object)this).getBiomeSource()
                instanceof TerrainDiffusionBiomeSource source && !source.cavesEnabled()) ci.cancel();
    }

    // Only skip complete cells of guaranteed air. The 32-block margin leaves room for structure blending.
    @ModifyVariable(method = "doFill", at = @At("HEAD"), ordinal = 1, argsOnly = true)
    private int terrainDiffusion$clip(int count, Blender blender, StructureManager structures, RandomState noise,
                                       ChunkAccess chunk, int minCell, int cellCount) {
        if (!terrainDiffusion$ours || !LocalTerrainProvider.isActive()) return count;
        var provider = LocalTerrainProvider.getInstance();
        var generator=(NoiseBasedChunkGenerator)(Object)this;
        var settings=generator.generatorSettings();
        var config=settings.value();
        int cell=config.noiseSettings().getCellHeight();
        int ceiling=(minCell+count)*cell;
        // The two solid presets use a plain bed-Y density. Above Y=64
        // their aquifers and all vein functions are inactive. Keep vanilla
        // below, at old-chunk borders, around structures and for other routers.
        if (ceiling>64 && minCell*cell<64 && 64%cell==0 && blender==Blender.empty()
                && generator.getBiomeSource() instanceof TerrainDiffusionBiomeSource source && !source.cavesEnabled()
                && config.noiseRouter().finalDensity() instanceof com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionDensityFunction
                && !config.aquifersEnabled() && config.seaLevel()==63 && config.defaultBlock().is(Blocks.STONE)
                && terrainDiffusion$solidPreset(settings)
                && structures.startsForStructure(chunk.getPos(),structure->true).isEmpty()) {
            terrainDiffusion$solidColumns(chunk,provider,ceiling);
            return 64/cell-minCell;
        }
        int max = 63, x = chunk.getPos().getMinBlockX(), z = chunk.getPos().getMinBlockZ();
        for (int dz = 0; dz < 16; dz++) for (int dx = 0; dx < 16; dx++) {
            max = Math.max(max, provider.bedAt(x + dx, z + dz));
            max = Math.max(max, Math.max(provider.waterAt(x+dx,z+dz),provider.fallAt(x+dx,z+dz))+1);
        }
        return Math.clamp(Math.ceilDiv(max + 32, cell) - minCell, 1, count);
    }

    @Unique
    private static boolean terrainDiffusion$solidPreset(Holder<NoiseGeneratorSettings> holder) {
        var key=holder.unwrapKey().orElse(null);
        var registry=net.minecraft.core.registries.Registries.NOISE_SETTINGS;
        return net.minecraft.resources.ResourceKey.create(registry,
                com.github.xandergos.terraindiffusionmc.MinecraftApi.id("terrain_diffusion_solid")).equals(key)
                || net.minecraft.resources.ResourceKey.create(registry,
                com.github.xandergos.terraindiffusionmc.MinecraftApi.id("terrain_diffusion_deep_solid")).equals(key);
    }

    @Unique
    private static void terrainDiffusion$solidColumns(ChunkAccess chunk,LocalTerrainProvider provider,int ceiling) {
        var surface=chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        var floor=chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        var stone=Blocks.STONE.defaultBlockState();
        int x0=chunk.getPos().getMinBlockX(),z0=chunk.getPos().getMinBlockZ();
        // Sections are already locked by fillFromNoise. Each contiguous
        // column contributes just its top block to both heightmaps.
        for (int z=0;z<16;z++) for (int x=0;x<16;x++) {
            int stop=Math.min(ceiling,provider.bedAt(x+x0,z+z0));
            if (stop<=64) continue;
            for (int y=64;y<stop;y+=16) {
                var section=chunk.getSection(chunk.getSectionIndex(y));
                int end=Math.min(16,stop-y);
                for (int dy=0;dy<end;dy++) section.setBlockState(x,dy,z,stone,false);
            }
            surface.update(x,stop-1,z,stone);
            floor.update(x,stop-1,z,stone);
        }
    }

    @Inject(method = "getBaseHeight", at = @At("HEAD"), cancellable = true)
    private void terrainDiffusion$surface(int x, int z, Heightmap.Types type, LevelHeightAccessor bounds,
                                          RandomState noise, CallbackInfoReturnable<Integer> result) {
        if (!terrainDiffusion$ours || !LocalTerrainProvider.isActive()) return;
        var provider = LocalTerrainProvider.getInstance();
        int height = provider.bedAt(x, z);
        if (type.isOpaque().test(Blocks.WATER.defaultBlockState()))
            height = Math.max(height, Math.max(63, Math.max(provider.waterAt(x,z),provider.fallAt(x,z))+1));
        result.setReturnValue(height);
    }

    @Inject(method = "getBaseColumn", at = @At("RETURN"))
    private void terrainDiffusion$column(int x, int z, LevelHeightAccessor bounds, RandomState noise,
                                         CallbackInfoReturnable<NoiseColumn> result) {
        if (!terrainDiffusion$ours || !LocalTerrainProvider.isActive()) return;
        var provider = LocalTerrainProvider.getInstance();
        int surface = provider.surfaceWaterAt(x, z);
        if (surface == 0) return;
        for (int y = provider.bedAt(x, z); y <= Math.max(surface,provider.fallAt(x,z)); y++)
            if (!bounds.isOutsideBuildHeight(y)) result.getReturnValue().setBlock(y, terrainDiffusion$fluid(y>surface));
    }

    @Inject(method = "buildSurface(Lnet/minecraft/world/level/chunk/ChunkAccess;"
            + "Lnet/minecraft/world/level/levelgen/WorldGenerationContext;"
            + "Lnet/minecraft/world/level/levelgen/RandomState;Lnet/minecraft/world/level/StructureManager;"
            + "Lnet/minecraft/world/level/biome/BiomeManager;Lnet/minecraft/core/Registry;"
            + "Lnet/minecraft/world/level/levelgen/blending/Blender;)V", at = @At("RETURN"))
    private void terrainDiffusion$shore(ChunkAccess chunk, WorldGenerationContext context, RandomState noise,
                                        StructureManager structures, net.minecraft.world.level.biome.BiomeManager manager,
                                        net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome> registry,
                                        Blender blender, CallbackInfo ci) {
        if (terrainDiffusion$ours && LocalTerrainProvider.isActive())
            com.github.xandergos.terraindiffusionmc.world.ShoreSurface.apply(chunk, LocalTerrainProvider.getInstance());
    }

    @Unique private static net.minecraft.world.level.block.state.BlockState terrainDiffusion$fluid(boolean falling) {
        var water=Blocks.WATER.defaultBlockState();
        return falling ? water.setValue(net.minecraft.world.level.block.LiquidBlock.LEVEL,8) : water;
    }

    @Inject(method = "doFill", at = @At("RETURN"))
    private void terrainDiffusion$water(CallbackInfoReturnable<ChunkAccess> result) {
        if (!terrainDiffusion$ours || !LocalTerrainProvider.isActive()) return;
        var provider = LocalTerrainProvider.getInstance();
        var chunk = result.getReturnValue();
        // doFill owns the section locks. ChunkAccess.setBlockState would acquire
        // them again. Use the same section write and heightmaps as vanilla noise fill.
        var top = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        var floor = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        int startX = chunk.getPos().getMinBlockX(), startZ = chunk.getPos().getMinBlockZ();
        for (int z = startZ; z < startZ + 16; z++) for (int x = startX; x < startX + 16; x++) {
            int surface = provider.surfaceWaterAt(x, z);
            if (surface == 0) continue;
            int high = Math.max(surface,provider.fallAt(x,z));
            for (int y = provider.bedAt(x, z); y <= high; y++) {
                var water=terrainDiffusion$fluid(y>surface);
                int index = chunk.getSectionIndex(y);
                if (index < 0 || index >= chunk.getSections().length) continue;
                var section = chunk.getSection(index);
                // Include the open ocean even when the aquifer selected air.
                // Leave underground cavities and foreign blocks alone.
                var old = section.getBlockState(x & 15, y & 15, z & 15);
                if (!(old.isAir() || old.is(Blocks.STONE) || old.is(Blocks.DEEPSLATE))) continue;
                section.setBlockState(x & 15, y & 15, z & 15, water, false);
                top.update(x & 15, y, z & 15, water);
                floor.update(x & 15, y, z & 15, water);
            }
        }
    }
}
