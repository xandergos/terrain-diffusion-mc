package com.github.xandergos.terraindiffusionmc.pipeline.onnx;

import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtEpDevice;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtHardwareDevice;
import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Registers only Microsoft's bundled, hash-checked native WebGPU provider. */
final class NativeWebGpu {
    private static final Logger LOG = LoggerFactory.getLogger(NativeWebGpu.class);
    private static final Map<String, String> HASHES = Map.of(
            "win-x64/native/D3D12/D3D12Core.dll", "97e081df6724064c1d1a6cc9de0e9cf5817ada128eca6e0e8201e79be15a4f9a",
            "win-x64/native/D3D12/d3d12SDKLayers.dll", "67d4065b544f19419ee765c305f5b5e6d127b126fb7e52d1958c57bbd243ee39",
            "win-x64/native/dxcompiler.dll", "d833eb71611ae86bcfe73092f8daf5d89c1c084f3b31719b53f9884da64842ba",
            "win-x64/native/onnxruntime_providers_webgpu.dll", "6bf102c322d6bad5b1b5a04b0b0c3d43191f70f428ad1d6b4c43719674fc57d9",
            "linux-x64/native/libonnxruntime_providers_webgpu.so", "5b711b9dcececc2d08ffb33d3847df4c7d24804c2d1ff93aa26d2d11891c9916",
            "linux-arm64/native/libonnxruntime_providers_webgpu.so", "f883094e682f385177cc1ff536005166d18dea8647daeb3d4ae0d030f0fce659",
            "osx-arm64/native/libonnxruntime_providers_webgpu.dylib", "5a52ebaa356ccee1e3ce115793466839571ea906b4b37cbc68aef579f4464792"
    );
    private static boolean probed;
    private static OrtEpDevice selected;

    private NativeWebGpu() {}

    static String platform(String os, String arch) {
        String system = os.toLowerCase(Locale.ROOT);
        String cpu = switch (arch.toLowerCase(Locale.ROOT)) {
            case "x86_64", "amd64" -> "x64";
            case "aarch64", "arm64" -> "arm64";
            default -> "";
        };
        if (system.startsWith("windows") && cpu.equals("x64")) return "win-x64";
        if (system.startsWith("linux") && !cpu.isEmpty()) return "linux-" + cpu;
        if ((system.startsWith("mac") || system.startsWith("darwin")) && cpu.equals("arm64")) return "osx-arm64";
        return "";
    }

    static synchronized OrtEpDevice device(OrtEnvironment env) {
        if (probed || !TerrainDiffusionConfig.tryWebGpu()) return selected;
        probed = true;
        String rid = platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        if (rid.isEmpty()) return null;
        try {
            var directory = Files.createTempDirectory("td-webgpu-");
            directory.toFile().deleteOnExit();
            if (rid.equals("win-x64")) {
                Files.createDirectory(directory.resolve("D3D12")).toFile().deleteOnExit();
            }
            Path provider = null;
            for (String resource : HASHES.keySet()) {
                if (!resource.startsWith(rid + "/native/")) continue;
                String name = resource.substring((rid + "/native/").length());
                Path file = directory.resolve(name);
                extract(resource, file);
                if (name.contains("onnxruntime_providers_webgpu")) provider = file;
            }
            if (provider == null) throw new IOException("Missing WebGPU provider for " + rid);
            env.registerExecutionProviderLibrary("terrain_webgpu", provider.toAbsolutePath().toString());
            List<OrtEpDevice> adapters = env.getEpDevices().stream()
                    .filter(d -> d.getEpName().equalsIgnoreCase("WebGpuExecutionProvider"))
                    .filter(d -> d.getDevice().getType() == OrtHardwareDevice.OrtHardwareDeviceType.GPU)
                    .toList();
            int index = TerrainDiffusionConfig.gpuIndex();
            if (index >= adapters.size()) {
                LOG.info("WebGPU registered, {} usable GPU(s), index {} unavailable. Using CPU.", adapters.size(), index);
            } else {
                selected = adapters.get(index);
                LOG.info("WebGPU adapter {} ({})", index, selected.getDevice().getVendor());
            }
        } catch (IOException | OrtException | LinkageError | RuntimeException failure) {
            LOG.warn("WebGPU initialization failed. Using CPU.", failure);
        }
        return selected;
    }

    private static void extract(String resource, Path file) throws IOException {
        MessageDigest sha;
        try { sha = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
        try (var source = NativeWebGpu.class.getResourceAsStream("/td-webgpu/runtimes/" + resource)) {
            if (source == null) throw new IOException("Missing native resource " + resource);
            // Files.copy with no REPLACE_EXISTING never follows a pre-existing destination.
            Files.copy(new DigestInputStream(source, sha), file);
        }
        file.toFile().deleteOnExit();
        if (!HexFormat.of().formatHex(sha.digest()).equals(HASHES.get(resource))) {
            Files.deleteIfExists(file);
            throw new IOException("WebGPU library failed integrity check: " + resource);
        }
    }
}
