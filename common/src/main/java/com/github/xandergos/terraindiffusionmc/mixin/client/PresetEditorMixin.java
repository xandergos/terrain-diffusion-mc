package com.github.xandergos.terraindiffusionmc.mixin.client;

import com.github.xandergos.terraindiffusionmc.MinecraftApi;
import com.github.xandergos.terraindiffusionmc.client.WorldScaleSettingsScreen;
import net.minecraft.client.gui.screens.worldselection.PresetEditor;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(WorldCreationUiState.class)
abstract class PresetEditorMixin {
    @Inject(method = "getPresetEditor", at = @At("HEAD"), cancellable = true)
    private void terrainDiffusion$editor(CallbackInfoReturnable<PresetEditor> cir) {
        var preset = ((WorldCreationUiState)(Object)this).getWorldType().preset();
        if (preset != null && preset.is(ResourceKey.create(Registries.WORLD_PRESET, MinecraftApi.id("terrain_diffusion"))))
            cir.setReturnValue(WorldScaleSettingsScreen::new);
    }
}
