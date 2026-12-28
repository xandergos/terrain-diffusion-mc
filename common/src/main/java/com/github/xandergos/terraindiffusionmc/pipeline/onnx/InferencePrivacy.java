package com.github.xandergos.terraindiffusionmc.pipeline.onnx;

import com.sun.jna.Function;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Platform;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.Kernel32Util;

import java.nio.file.Path;

/**
 * ORT 1DS may emit a startup event before OrtEnvironment.setTelemetry can run.
 * Set the native process flag first. Java properties and System.getenv's cached
 * map are not the environment seen by the native libraries. Nothing is persisted.
 */
final class InferencePrivacy {
    private static final String FLAG = "ORT_DISABLE_TELEMETRY";

    private InferencePrivacy() {}

    static synchronized void disableTelemetry() {
        try {
            NativeLibrary crt;
            if (Platform.isWindows()) {
                // Both the Win32 environment and the CRT's private copy are used on Windows.
                if (!Kernel32.INSTANCE.SetEnvironmentVariable(FLAG, "1")
                        || !"1".equals(Kernel32Util.getEnvironmentVariable(FLAG))) throw refused();
                String windows = Kernel32Util.getEnvironmentVariable("SystemRoot");
                if (windows == null || !Path.of(windows).isAbsolute()) throw refused();
                crt = NativeLibrary.getInstance(Path.of(windows, "System32", "ucrtbase.dll").toString());
                if (crt.getFunction("_putenv_s").invokeInt(new Object[]{FLAG, "1"}) != 0) throw refused();
            } else {
                crt = NativeLibrary.getProcess();
                if (!disabled(crt) && crt.getFunction("setenv").invokeInt(new Object[]{FLAG, "1", 1}) != 0)
                    throw refused();
            }
            if (!disabled(crt)) throw refused();
        } catch (LinkageError | RuntimeException failure) {
            throw new IllegalStateException("ONNX telemetry opt-out unavailable. Inference stopped.", failure);
        }
    }

    private static boolean disabled(NativeLibrary library) {
        Function getenv = library.getFunction("getenv");
        return "1".equals(getenv.invokeString(new Object[]{FLAG}, false));
    }

    private static IllegalStateException refused() {
        return new IllegalStateException("Cannot set or verify " + FLAG);
    }
}
