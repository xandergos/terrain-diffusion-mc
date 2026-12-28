package com.github.xandergos.terraindiffusionmc.pipeline.onnx;

import com.github.xandergos.terraindiffusionmc.pipeline.LocalTerrainProvider;
import ai.onnxruntime.*;
import com.github.xandergos.terraindiffusionmc.config.TerrainDiffusionConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Owned by the world's single inference worker. Sessions are lazy and survive
 * stage changes. Direct tensors are reused by shape, including the output.
 */
public final class OnnxModel implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OnnxModel.class);
    private static volatile String lastProvider = "pending";
    private final OrtEnvironment environment;
    private final String name;
    private final Path weights;
    private Path model;
    private final Buffers[] batches = new Buffers[5];
    private OrtEpDevice accelerator;
    private OrtSession session;
    private boolean closed;
    private long lastUse;

    public OnnxModel(Path model, String name) {
        this.weights = model.toAbsolutePath();
        this.model = ExternalWeights.graph(weights);
        this.name = name;
        InferencePrivacy.disableTelemetry();
        environment = OrtEnvironment.getEnvironment(OrtLoggingLevel.ORT_LOGGING_LEVEL_ERROR);
        // The JVM shares the native environment. Opt out before any provider or model is opened.
        try {
            environment.setTelemetry(false);
        } catch (OrtException | LinkageError error) {
            throw new IllegalStateException("ONNX telemetry could not be disabled. Inference stopped.", error);
        }
        accelerator = NativeWebGpu.device(environment);
    }

    public static String getResolvedInferenceProvider() { return lastProvider; }

    private void open() throws OrtException {
        try (var options = new OrtSession.SessionOptions()) {
            options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL);
            options.setIntraOpNumThreads(TerrainDiffusionConfig.cpuThreads());
            options.setInterOpNumThreads(1);
            options.addConfigEntry("session.intra_op.allow_spinning", "0");
            options.setCPUArenaAllocator(false);
            options.setMemoryPatternOptimization(true);
            if (!name.equals("base")) options.setSymbolicDimensionValue("batch", 1);
            if (name.equals("decoder")) {
                options.setSymbolicDimensionValue("height", 256);
                options.setSymbolicDimensionValue("width", 256);
            }
            if (accelerator != null) {
                options.addExecutionProvider(List.of(accelerator), Map.of());
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT);
            } else {
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            }
            // Native file loading avoids allocating the two-gigabyte model on the Java heap.
            try {
                session = environment.createSession(model.toString(), options);
            } catch (OrtException graphError) {
                if (model.equals(weights) || accelerator != null) throw graphError;
                LOG.warn("Cannot open the indexed graph for {}. Retrying the verified original.", name);
                model = weights;
                try { session = environment.createSession(weights.toString(), options); }
                catch (OrtException failure) { failure.addSuppressed(graphError); throw failure; }
            }
            LOG.info("ONNX {} ready on {}", name, accelerator == null ? "CPU" : "WebGPU");
        }
    }

    /** The inference worker fills the entire tensor with absolute writes before predict. */
    public FloatBuffer input(int batch) {
        LocalTerrainProvider.generationCheckpoint();
        if (closed) throw new IllegalStateException("Closed model " + name);
        if (batch < 1 || batch > 4 || (batch != 1 && !name.equals("base"))) {
            throw new IllegalArgumentException("Invalid batch " + batch + " for " + name);
        }
        try {
            Buffers buffer = batches[batch];
            if (buffer == null) buffer = batches[batch] = new Buffers(environment, name, batch);
            return buffer.x;
        } catch (OrtException failure) {
            throw new IllegalStateException("ONNX input allocation failed for " + name, failure);
        }
    }

    /** The caller consumes this buffer before the next invocation with the same batch. */
    public FloatBuffer predict(int batch, float noise, float[] conditioning) {
        if (closed || batches[batch] == null) throw new IllegalStateException("Missing input for " + name);
        try {
            Buffers buffer = batches[batch];
            buffer.fill(batch, noise, conditioning);
            try {
                return execute(buffer);
            } catch (OrtException | LinkageError | RuntimeException gpuFailure) {
                if (accelerator == null) throw gpuFailure;
                LOG.warn("WebGPU failed for {}. Retrying the same input on CPU.", name, gpuFailure);
                accelerator = null;
                closeSession();
                try { return execute(buffer); }
                catch (OrtException | LinkageError | RuntimeException cpuFailure) {
                    cpuFailure.addSuppressed(gpuFailure);
                    throw cpuFailure;
                }
            }
        } catch (OrtException | LinkageError failure) {
            closeSession();
            throw new IllegalStateException("ONNX inference failed for " + name, failure);
        }
    }

    private FloatBuffer execute(Buffers io) throws OrtException {
        if (session == null) open();
        try (OrtSession.Result ignored = session.run(io.inputs, io.outputs)) {
            lastUse=System.nanoTime();
            lastProvider = accelerator == null ? "CPU" : "WebGPU";
            return io.result;
        }
    }

    private void closeSession() {
        if (session == null) return;
        try { session.close(); }
        catch (OrtException failure) { LOG.warn("Error releasing {}", name, failure); }
        session = null;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        release();
    }

    boolean releaseIfIdle(long now,long delay) {
        if (closed || session==null || now-lastUse<delay) return false;
        release();
        return true;
    }

    private void release() {
        closeSession();
        for (int i = 1; i < batches.length; i++) {
            if (batches[i] != null) batches[i].close();
            batches[i] = null;
        }
    }

    private static final class Buffers implements AutoCloseable {
        private final Map<String, OnnxTensor> inputs = new LinkedHashMap<>();
        private final Map<String, OnnxTensor> outputs = new LinkedHashMap<>();
        private final FloatBuffer x, labels, result;
        private final FloatBuffer[] cond;

        Buffers(OrtEnvironment env, String model, int batch) throws OrtException {
            boolean coarse = model.equals("coarse");
            boolean decoder = model.equals("decoder");
            int side = decoder ? 256 : 64;
            try {
                x = bind(env, inputs, "x", batch, coarse ? 11 : 5, side, side);
                labels = bind(env, inputs, "noise_labels", batch);
                cond = new FloatBuffer[coarse ? 5 : decoder ? 0 : 1];
                for (int i = 0; i < cond.length; i++) {
                    cond[i] = bind(env, inputs, "cond_" + i, coarse ? new long[]{batch} : new long[]{batch, 58});
                }
                result = bind(env, outputs, "output", batch, coarse ? 6 : decoder ? 1 : 5, side, side);
            } catch (OrtException | RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        private static FloatBuffer bind(OrtEnvironment env, Map<String, OnnxTensor> tensors, String name,
                                        long... shape) throws OrtException {
            int bytes = Float.BYTES;
            for (long n : shape) bytes = Math.multiplyExact(bytes, Math.toIntExact(n));
            FloatBuffer buffer = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()).asFloatBuffer();
            tensors.put(name, OnnxTensor.createTensor(env, buffer, shape));
            return buffer;
        }

        void fill(int batch, float noise, float[] condition) {
            for (int b = 0; b < batch; b++) labels.put(b, noise);
            if (cond.length == 0) return;
            if (condition.length != cond.length * cond[0].capacity()) throw new IllegalArgumentException("Unexpected conditioning size");
            for (int i = 0; i < cond.length; i++) {
                int n = cond[i].capacity();
                cond[i].put(0, condition, i * n, n);
            }
        }

        @Override public void close() {
            inputs.values().forEach(OnnxTensor::close);
            outputs.values().forEach(OnnxTensor::close);
            inputs.clear();
            outputs.clear();
        }
    }
}
