package com.github.xandergos.terraindiffusionmc.pipeline;

import com.github.xandergos.terraindiffusionmc.config.ConfigValues;

/**
 * Stateless meter-space elevation transform that lowers broad regional foothill aprons
 * while preserving local positive peak relief above the regional coarse baseline.
 *
 * <p>Uses an asymmetric C1 positive-relief formula on land ({@code m > 0}):
 * {@code m' = alpha * m + (1 - alpha) * smoothPos(m - max(0, m_coarse))}, where
 * {@code smoothPos(d) = d > 0 ? d * d / (d + SMOOTH_KNEE_METERS) : 0}.
 * This guarantees ocean invariance ({@code m <= 0}), coastline continuity ({@code m -> 0+}),
 * strictly positive inland valley drainage ({@code m' >= alpha * m > 0}), and no ceiling
 * inflation ({@code m' <= m}).
 */
public final class ElevationProminenceTransform {

    public static final float SMOOTH_KNEE_METERS = 50.0f;

    private ElevationProminenceTransform() {
    }

    /**
     * Returns true when {@code baseElevationScale} reduces to the exact identity transform.
     */
    public static boolean isIdentity(float baseElevationScale) {
        return baseElevationScale >= (float) ConfigValues.MAX_BASE_ELEVATION_SCALE;
    }

    /**
     * C1 smooth positive part {@code d * d / (d + k)} for {@code d > 0}, else {@code 0}.
     */
    public static float smoothPos(float d) {
        return d > 0f ? (d * d) / (d + SMOOTH_KNEE_METERS) : 0f;
    }

    /**
     * Applies the meter-space prominence transform to a single native pixel.
     *
     * @param rawMeters          raw decoded elevation in meters
     * @param coarseMeters       bilinearly sampled nonnegative coarse regional elevation in meters
     * @param baseElevationScale regional baseline damping factor in {@code [0.1, 1.0]}
     * @return transformed elevation in meters
     */
    public static float apply(float rawMeters, float coarseMeters, float baseElevationScale) {
        if (isIdentity(baseElevationScale) || rawMeters <= 0f) {
            return rawMeters;
        }
        float mCoarsePos = Math.max(0f, coarseMeters);
        float relief = smoothPos(rawMeters - mCoarsePos);
        return baseElevationScale * rawMeters + (1.0f - baseElevationScale) * relief;
    }
}
