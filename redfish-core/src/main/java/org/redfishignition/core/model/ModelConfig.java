package org.redfishignition.core.model;

import java.util.Objects;

/**
 * Per-device model decisions. Read-only is the default and stays the
 * default: enabling writes is an explicit per-device choice, and even
 * then only the allowlisted secondary-loop setpoints exist (D-06).
 */
public record ModelConfig(boolean writesEnabled, String serviceRootPath,
                          double readBackTolerance) {

    public ModelConfig {
        Objects.requireNonNull(serviceRootPath, "serviceRootPath");
        if (readBackTolerance < 0 || Double.isNaN(readBackTolerance)) {
            throw new IllegalArgumentException("read-back tolerance must be >= 0");
        }
    }

    public static ModelConfig defaults() {
        return new ModelConfig(false, "/redfish/v1/", 0.001);
    }

    public ModelConfig withWritesEnabled(boolean enabled) {
        return new ModelConfig(enabled, serviceRootPath, readBackTolerance);
    }

    public ModelConfig withServiceRootPath(String path) {
        return new ModelConfig(writesEnabled, path, readBackTolerance);
    }

    /** Service root without a trailing slash, e.g. {@code /redfish/v1}. */
    public String serviceRootNoSlash() {
        return serviceRootPath.endsWith("/")
                ? serviceRootPath.substring(0, serviceRootPath.length() - 1)
                : serviceRootPath;
    }
}
