package com.github.xandergos.terraindiffusionmc.pipeline.onnx;

import com.github.xandergos.terraindiffusionmc.pipeline.model.ModelAssetManager;

/** One set of models per running server, shared by terrain and map previews. */
public final class PipelineModels implements AutoCloseable {
    private final OnnxModel coarseModel;
    private final OnnxModel baseModel;
    private final OnnxModel decoderModel;

    public PipelineModels() {
        ModelAssetManager.ensureAssetsReady();
        coarseModel = open("coarse");
        try {
            baseModel = open("base");
            try {
                decoderModel = open("decoder");
            } catch (RuntimeException | Error failure) {
                baseModel.close();
                throw failure;
            }
        } catch (RuntimeException | Error failure) {
            coarseModel.close();
            throw failure;
        }
    }

    private static OnnxModel open(String name) {
        return new OnnxModel(ModelAssetManager.resolveAssetPath(name + "_model.onnx"), name);
    }

    public OnnxModel getCoarseModel() { return coarseModel; }
    public OnnxModel getBaseModel() { return baseModel; }
    public OnnxModel getDecoderModel() { return decoderModel; }

    public boolean releaseIdle(long now,long delay) {
        boolean freed=baseModel.releaseIfIdle(now,delay);
        freed|=decoderModel.releaseIfIdle(now,delay);
        freed|=coarseModel.releaseIfIdle(now,delay);
        if (freed) returnFreePages();
        return freed;
    }

    // Optional hint to the already loaded Linux allocator, after the last tensor release.
    private static void returnFreePages() {
        try {
            if (com.sun.jna.Platform.isLinux())
                com.sun.jna.NativeLibrary.getProcess().getFunction("malloc_trim")
                        .invokeInt(new Object[]{new com.sun.jna.NativeLong(0)});
        } catch (LinkageError | RuntimeException unsupported) {
            // Some Linux C libraries do not expose this call.
        }
    }

    @Override public void close() {
        decoderModel.close();
        baseModel.close();
        coarseModel.close();
        returnFreePages();
    }
}
