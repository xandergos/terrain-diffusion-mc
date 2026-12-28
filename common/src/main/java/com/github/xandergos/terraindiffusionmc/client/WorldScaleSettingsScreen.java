package com.github.xandergos.terraindiffusionmc.client;

import com.github.xandergos.terraindiffusionmc.MinecraftApi;
import com.github.xandergos.terraindiffusionmc.world.WorldScaleManager;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationContext;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.presets.WorldPreset;

/** An edit is local to this screen until Done. The dimension type travels in the save. */
public final class WorldScaleSettingsScreen extends Screen {
    private final CreateWorldScreen parent;
    private String value;
    private boolean deep;
    private boolean caves;
    private StringWidget error;

    public WorldScaleSettingsScreen(CreateWorldScreen parent, WorldCreationContext context) {
        super(Component.translatable("td.world.title"));
        this.parent = parent;
        var type = context.selectedDimensions().dimensions().get(LevelStem.OVERWORLD).type();
        value = Integer.toString(WorldScaleManager.readScale(type));
        deep = type.value().minY() == -192;
        var source = context.selectedDimensions().dimensions().get(LevelStem.OVERWORLD).generator().getBiomeSource();
        caves = !(source instanceof com.github.xandergos.terraindiffusionmc.world.TerrainDiffusionBiomeSource td)
                || td.cavesEnabled();
    }

    private Component cavesLabel() {
        return Component.translatable(caves ? "td.world.caves.on" : "td.world.caves.off");
    }

    private Component depth() { return Component.translatable("td.world.depth", deep ? -192 : -64); }

    @Override protected void init() {
        int x = width / 2, y = height / 2;
        addRenderableWidget(new StringWidget(0, y - 89, width, 12, title, font));
        var label = Component.translatable("td.world.scale");
        addRenderableWidget(new StringWidget(0, y - 67, width, 12, label, font));
        var input = new EditBox(font, x - 40, y - 51, 80, 20, label);
        input.setMaxLength(3);
        input.setValue(value);
        addRenderableWidget(input);
        setInitialFocus(input);
        addRenderableWidget(Button.builder(depth(), b -> {
            deep = !deep;
            b.setMessage(depth());
        }).bounds(x - 100, y - 25, 200, 20).build());
        addRenderableWidget(Button.builder(cavesLabel(), b -> {
            caves = !caves;
            b.setMessage(cavesLabel());
        }).bounds(x - 100, y, 200, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("gui.done"), b -> apply())
                .bounds(x - 100, y + 45, 96, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("gui.cancel"), b -> onClose())
                .bounds(x + 4, y + 45, 96, 20).build());
        error = addRenderableWidget(new StringWidget(0, y + 26, width, 11, Component.empty(), font));
        input.setResponder(s -> { value = s; error.setMessage(Component.empty()); });
    }

    private void apply() {
        String s = value.trim();
        if (!s.matches("[1-6]")) {
            error.setMessage(Component.translatable("td.world.invalid").withColor(0xff5555));
            return;
        }
        var preset = ResourceKey.create(Registries.WORLD_PRESET,
                MinecraftApi.id(WorldScaleManager.variant(Integer.parseInt(s), deep, caves)));
        parent.getUiState().updateDimensions((registries, current) -> {
            WorldPreset selected = registries.lookupOrThrow(Registries.WORLD_PRESET).getOrThrow(preset).value();
            var dimensions = new java.util.HashMap<>(current.dimensions());
            dimensions.put(LevelStem.OVERWORLD, selected.createWorldDimensions().dimensions().get(LevelStem.OVERWORLD));
            return new WorldDimensions(dimensions);
        });
        onClose();
    }

    @Override public void onClose() { minecraft.setScreen(parent); }
}
