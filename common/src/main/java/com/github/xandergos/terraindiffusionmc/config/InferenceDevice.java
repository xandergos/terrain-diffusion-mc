package com.github.xandergos.terraindiffusionmc.config;

import java.util.Locale;

/**
 * Supported ONNX Runtime inference device modes.
 */
public enum InferenceDevice {
    CPU("cpu"),
    GPU("gpu"),
    AUTO("auto");

    private final String configValue;

    InferenceDevice(String configValue) {
        this.configValue = configValue;
    }

    /**
     * Lowercase string representation stored in {@code terrain-diffusion-mc.toml}.
     */
    public String asConfigString() {
        return configValue;
    }

    /**
     * Parses a device string case-insensitively, falling back to {@code GPU} if blank or unrecognized.
     */
    public static InferenceDevice parse(String raw) {
        return parse(raw, GPU);
    }

    /**
     * Parses a device string case-insensitively, falling back to {@code fallback} if blank or unrecognized.
     */
    public static InferenceDevice parse(String raw, InferenceDevice fallback) {
        if (raw == null) {
            return fallback;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (InferenceDevice device : values()) {
            if (device.configValue.equals(normalized)) {
                return device;
            }
        }
        return fallback;
    }
}
