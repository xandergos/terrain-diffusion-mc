package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.platform.PlatformPaths;
import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ModelAssetManagerTest {
    @Test
    void coarsePreparationDoesNotPrepareDetailModelsAndCanUpgradeToFull(@TempDir Path tempDir) throws Exception {
        Path oldGameDir = PlatformPaths.gameDir();
        Path oldConfigDir = PlatformPaths.configDir();
        String oldSkipInit = System.getProperty("terraindiffusion.skipModelInit");
        String oldLocalOnly = System.getProperty("terraindiffusion.localModelsOnly");
        Path models = Files.createDirectories(tempDir.resolve("terrain-diffusion-models"));
        String config = """
                {"native_resolution":30,"latent_compression":8,"coarse_pooling":1,
                 "coarse_means":[0,0,0,0,0,0],"coarse_stds":[1,1,1,1,1,1],
                 "cond_snr":[1,1,1,1,1],"frequency_mult":[1,1,1,1,1]}
                """;
        String data = """
                {"n_quantiles":1,"data_quantile_tables":[[0],[0],[0],[0],[0]],
                 "a_temp_std":0,"b_temp_std":0,"temp_std_p1":0,"temp_std_p99":1}
                """;
        Map<String, String> contents = new LinkedHashMap<>();
        contents.put("pipeline_data.json", data);
        contents.put("world_pipeline_config.json", config);
        contents.put("coarse_model.onnx", "coarse");
        contents.put("base_model.onnx", "base");
        contents.put("decoder_model.onnx", "decoder");
        Map<String, Object> assets = new LinkedHashMap<>();
        for (var entry : contents.entrySet()) {
            byte[] bytes = entry.getValue().getBytes(StandardCharsets.UTF_8);
            assets.put(entry.getKey(), Map.of("sha256",
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                    "sizeBytes", bytes.length, "url", ":invalid"));
        }
        byte[] manifest = new Gson().toJson(Map.of("repositorySlug", "test", "revision", "test", "assets", assets))
                .getBytes(StandardCharsets.UTF_8);
        Files.writeString(models.resolve("pipeline_data.json"), data);
        Files.writeString(models.resolve("world_pipeline_config.json"), config);
        Files.writeString(models.resolve("coarse_model.onnx"), "coarse");
        Files.writeString(models.resolve("base_model.onnx"), "wrong");

        PlatformPaths.configure(tempDir.resolve("config"), tempDir);
        System.clearProperty("terraindiffusion.skipModelInit");
        System.clearProperty("terraindiffusion.localModelsOnly");
        URL location = ModelAssetManager.class.getProtectionDomain().getCodeSource().getLocation();
        try (URLClassLoader loader = new URLClassLoader(new URL[] { location }, getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith(ModelAssetManager.class.getName())
                        || name.startsWith(WorldPipelineModelConfig.class.getName())
                        || name.startsWith(SyntheticMapFactory.class.getName())) {
                    synchronized (getClassLoadingLock(name)) {
                        Class<?> loaded = findLoadedClass(name);
                        if (loaded == null) loaded = findClass(name);
                        if (resolve) resolveClass(loaded);
                        return loaded;
                    }
                }
                return super.loadClass(name, resolve);
            }

            @Override
            public InputStream getResourceAsStream(String name) {
                return name.equals("model-assets-manifest.json")
                        ? new ByteArrayInputStream(manifest) : super.getResourceAsStream(name);
            }
        }) {
            Class<?> modelConfig = loader.loadClass(WorldPipelineModelConfig.class.getName());
            assertEquals(30f, modelConfig.getMethod("nativeResolution").invoke(null));
            Class<?> manager = loader.loadClass(ModelAssetManager.class.getName());
            var coarse = manager.getDeclaredMethod("ensureCoarseAssetsReady");
            coarse.setAccessible(true);
            coarse.invoke(null);
            Class<?> synthetic = loader.loadClass(SyntheticMapFactory.class.getName());
            var loadData = synthetic.getDeclaredMethod("loadDataIfNeeded");
            loadData.setAccessible(true);
            loadData.invoke(null);
            assertEquals("wrong", Files.readString(models.resolve("base_model.onnx")));
            assertFalse(Files.exists(models.resolve("decoder_model.onnx")));

            assertThrows(InvocationTargetException.class, () -> manager.getMethod("ensureAssetsReady").invoke(null));
            Files.writeString(models.resolve("base_model.onnx"), "base");
            Files.writeString(models.resolve("decoder_model.onnx"), "decoder");
            manager.getMethod("ensureAssetsReady").invoke(null);
        } finally {
            PlatformPaths.configure(oldConfigDir, oldGameDir);
            if (oldSkipInit == null) System.clearProperty("terraindiffusion.skipModelInit");
            else System.setProperty("terraindiffusion.skipModelInit", oldSkipInit);
            if (oldLocalOnly == null) System.clearProperty("terraindiffusion.localModelsOnly");
            else System.setProperty("terraindiffusion.localModelsOnly", oldLocalOnly);
        }
    }
}
