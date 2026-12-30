package com.github.xandergos.terraindiffusionmc.pipeline;

import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OnnxModelCoreMLOptionsTest {

    @Test
    void buildCoreMLProviderOptionsUsesNewApiAndCreatesCacheDirectory(@TempDir Path tempDir) {
        Path cacheDir = tempDir.resolve("coreml-cache").resolve("coarse-1.32.0-deadbeef");
        assertFalse(Files.exists(cacheDir));

        Map<String, String> opts = OnnxModel.buildCoreMLProviderOptions(cacheDir);

        assertTrue(Files.isDirectory(cacheDir));
        assertEquals("MLProgram", opts.get("ModelFormat"));
        assertEquals("CPUAndNeuralEngine", opts.get("MLComputeUnits"));
        assertEquals("0", opts.get("RequireStaticInputShapes"));
        assertEquals("0", opts.get("EnableOnSubgraphs"));
        assertEquals(cacheDir.toAbsolutePath().toString(), opts.get("ModelCacheDirectory"));
    }

    @Test
    void buildCoreMLProviderOptionsOmitsCacheDirectoryWhenNull() {
        Map<String, String> opts = OnnxModel.buildCoreMLProviderOptions(null);

        assertEquals("MLProgram", opts.get("ModelFormat"));
        assertEquals("CPUAndNeuralEngine", opts.get("MLComputeUnits"));
        assertEquals("0", opts.get("RequireStaticInputShapes"));
        assertEquals("0", opts.get("EnableOnSubgraphs"));
        assertFalse(opts.containsKey("ModelCacheDirectory"));
    }

    @Test
    void sessionOptionsAcceptsNewCoreMLProviderOptionsMapOnMacOS(@TempDir Path tempDir) throws OrtException {
        boolean isMac = System.getProperty("os.name", "").toLowerCase().contains("mac");
        boolean isArm64 = System.getProperty("os.arch", "").toLowerCase().contains("aarch64");
        if (!isMac || !isArm64) {
            return;
        }
        Map<String, String> coremlOpts = OnnxModel.buildCoreMLProviderOptions(tempDir.resolve("coreml"));
        try (OrtSession.SessionOptions sessionOptions = new OrtSession.SessionOptions()) {
            assertDoesNotThrow(() -> sessionOptions.addCoreML(coremlOpts));
        }
    }
}
