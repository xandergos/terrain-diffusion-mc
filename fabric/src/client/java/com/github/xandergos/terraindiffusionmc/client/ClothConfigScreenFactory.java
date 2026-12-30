package com.github.xandergos.terraindiffusionmc.client;

import com.github.xandergos.terraindiffusionmc.config.ConfigValues;
import com.github.xandergos.terraindiffusionmc.config.InferenceDevice;
import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import me.shedaniel.clothconfig2.api.ConfigBuilder;
import me.shedaniel.clothconfig2.api.ConfigCategory;
import me.shedaniel.clothconfig2.api.ConfigEntryBuilder;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Isolated Cloth Config screen builder. This class must only be referenced after
 * confirming {@code FabricLoader.getInstance().isModLoaded("cloth-config")}.
 */
public final class ClothConfigScreenFactory {
    private ClothConfigScreenFactory() {
    }

    public static Screen create(Screen parent) {
        TerrainDiffusionConfig.reload();
        ConfigValues current = TerrainDiffusionConfig.currentValues();

        AtomicBoolean validateModel = new AtomicBoolean(current.validateModel());
        AtomicInteger tileSize = new AtomicInteger(current.tileSize());
        AtomicReference<InferenceDevice> inferenceDevice = new AtomicReference<>(current.inferenceDevice());
        AtomicBoolean offloadModels = new AtomicBoolean(current.offloadModels());
        AtomicInteger explorerPort = new AtomicInteger(current.explorerPort());
        AtomicInteger spawnInitialSize = new AtomicInteger(current.spawnSearchInitialSize());
        AtomicInteger spawnMaxSize = new AtomicInteger(current.spawnSearchMaxSize());
        AtomicReference<Double> baseElevationScale = new AtomicReference<>(current.baseElevationScale());

        ConfigBuilder builder = ConfigBuilder.create()
                .setParentScreen(parent)
                .setTitle(Component.translatable("terrain-diffusion-mc.config.title"));

        builder.setSavingRunnable(() -> TerrainDiffusionConfig.save(new ConfigValues(
                inferenceDevice.get(),
                offloadModels.get(),
                validateModel.get(),
                explorerPort.get(),
                tileSize.get(),
                spawnInitialSize.get(),
                spawnMaxSize.get(),
                baseElevationScale.get()
        )));

        ConfigEntryBuilder entryBuilder = builder.entryBuilder();

        ConfigCategory general = builder.getOrCreateCategory(
                Component.translatable("terrain-diffusion-mc.config.category.general"));
        general.addEntry(entryBuilder.startBooleanToggle(
                        Component.translatable("terrain-diffusion-mc.config.validate_model"),
                        current.validateModel())
                .setDefaultValue(ConfigValues.DEFAULT_VALIDATE_MODEL)
                .setTooltip(Component.translatable("terrain-diffusion-mc.config.validate_model.tooltip"))
                .requireRestart()
                .setSaveConsumer(validateModel::set)
                .build());
        general.addEntry(entryBuilder.startIntField(
                        Component.translatable("terrain-diffusion-mc.config.tile_size"),
                        current.tileSize())
                .setDefaultValue(ConfigValues.DEFAULT_TILE_SIZE)
                .setTooltip(Component.translatable("terrain-diffusion-mc.config.tile_size.tooltip"))
                .setErrorSupplier(value -> ConfigValues.isValidTileSize(value)
                        ? Optional.empty()
                        : Optional.of(Component.translatable("terrain-diffusion-mc.config.tile_size.error")))
                .requireRestart()
                .setSaveConsumer(tileSize::set)
                .build());

        ConfigCategory inference = builder.getOrCreateCategory(
                Component.translatable("terrain-diffusion-mc.config.category.inference"));
        inference.addEntry(entryBuilder.startEnumSelector(
                        Component.translatable("terrain-diffusion-mc.config.inference.device"),
                        InferenceDevice.class,
                        current.inferenceDevice())
                .setDefaultValue(ConfigValues.DEFAULT_INFERENCE_DEVICE)
                .setEnumNameProvider(value -> Component.translatable(
                        "terrain-diffusion-mc.config.inference.device." + ((InferenceDevice) value).asConfigString()))
                .setTooltip(Component.translatable("terrain-diffusion-mc.config.inference.device.tooltip"))
                .requireRestart()
                .setSaveConsumer(inferenceDevice::set)
                .build());
        inference.addEntry(entryBuilder.startBooleanToggle(
                        Component.translatable("terrain-diffusion-mc.config.inference.offload_models"),
                        current.offloadModels())
                .setDefaultValue(ConfigValues.DEFAULT_OFFLOAD_MODELS)
                .setTooltip(Component.translatable("terrain-diffusion-mc.config.inference.offload_models.tooltip"))
                .requireRestart()
                .setSaveConsumer(offloadModels::set)
                .build());

        ConfigCategory explorer = builder.getOrCreateCategory(
                Component.translatable("terrain-diffusion-mc.config.category.explorer"));
        explorer.addEntry(entryBuilder.startIntField(
                        Component.translatable("terrain-diffusion-mc.config.explorer.port"),
                        current.explorerPort())
                .setDefaultValue(ConfigValues.DEFAULT_EXPLORER_PORT)
                .setMin(ConfigValues.MIN_PORT)
                .setMax(ConfigValues.MAX_PORT)
                .setTooltip(Component.translatable("terrain-diffusion-mc.config.explorer.port.tooltip"))
                .setSaveConsumer(explorerPort::set)
                .build());

        ConfigCategory spawnSearch = builder.getOrCreateCategory(
                Component.translatable("terrain-diffusion-mc.config.category.spawn_search"));
        spawnSearch.addEntry(entryBuilder.startIntField(
                        Component.translatable("terrain-diffusion-mc.config.spawn_search.initial_size"),
                        current.spawnSearchInitialSize())
                .setDefaultValue(ConfigValues.DEFAULT_SPAWN_SEARCH_INITIAL_SIZE)
                .setMin(ConfigValues.MIN_SPAWN_SEARCH_SIZE)
                .setMax(ConfigValues.MAX_SPAWN_SEARCH_SIZE)
                .setTooltip(Component.translatable("terrain-diffusion-mc.config.spawn_search.initial_size.tooltip"))
                .setSaveConsumer(spawnInitialSize::set)
                .build());
        spawnSearch.addEntry(entryBuilder.startIntField(
                        Component.translatable("terrain-diffusion-mc.config.spawn_search.max_size"),
                        current.spawnSearchMaxSize())
                .setDefaultValue(ConfigValues.DEFAULT_SPAWN_SEARCH_MAX_SIZE)
                .setMin(ConfigValues.MIN_SPAWN_SEARCH_SIZE)
                .setMax(ConfigValues.MAX_SPAWN_SEARCH_SIZE)
                .setTooltip(Component.translatable("terrain-diffusion-mc.config.spawn_search.max_size.tooltip"))
                .setSaveConsumer(spawnMaxSize::set)
                .build());

        ConfigCategory terrain = builder.getOrCreateCategory(
                Component.translatable("terrain-diffusion-mc.config.category.terrain"));
        terrain.addEntry(entryBuilder.startDoubleField(
                        Component.translatable("terrain-diffusion-mc.config.terrain.base_elevation_scale"),
                        current.baseElevationScale())
                .setDefaultValue(ConfigValues.DEFAULT_BASE_ELEVATION_SCALE)
                .setMin(ConfigValues.MIN_BASE_ELEVATION_SCALE)
                .setMax(ConfigValues.MAX_BASE_ELEVATION_SCALE)
                .setTooltip(Component.translatable("terrain-diffusion-mc.config.terrain.base_elevation_scale.tooltip"))
                .setErrorSupplier(value -> ConfigValues.isValidBaseElevationScale(value)
                        ? Optional.empty()
                        : Optional.of(Component.translatable("terrain-diffusion-mc.config.terrain.base_elevation_scale.error")))
                .setSaveConsumer(baseElevationScale::set)
                .build());

        return builder.build();
    }
}
