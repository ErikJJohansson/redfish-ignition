package org.redfishignition.core.poll;

import java.time.Duration;
import java.util.Objects;
import java.util.function.DoubleSupplier;

/**
 * Poll engine tuning. Defaults follow DESIGN section 6: a 1 s scan floor
 * (embedded controllers rarely update faster, and pretending otherwise
 * just queues), grace of 3 scan periods before data is stale, capped
 * exponential backoff so a dead controller is not hammered.
 */
public final class PollConfig {

    private final Duration scanFloor;
    private final double staleGraceMultiplier;
    private final Duration backoffBase;
    private final Duration backoffCap;
    private final double jitterFraction;
    private final DoubleSupplier jitterSupplier;
    private final Duration tickInterval;
    private final boolean useExpand;
    private final boolean useEtags;

    private PollConfig(Builder b) {
        this.scanFloor = b.scanFloor;
        this.staleGraceMultiplier = b.staleGraceMultiplier;
        this.backoffBase = b.backoffBase;
        this.backoffCap = b.backoffCap;
        this.jitterFraction = b.jitterFraction;
        this.jitterSupplier = b.jitterSupplier;
        this.tickInterval = b.tickInterval;
        this.useExpand = b.useExpand;
        this.useEtags = b.useEtags;
    }

    public Duration scanFloor() { return scanFloor; }
    public double staleGraceMultiplier() { return staleGraceMultiplier; }
    public Duration backoffBase() { return backoffBase; }
    public Duration backoffCap() { return backoffCap; }
    public double jitterFraction() { return jitterFraction; }
    public DoubleSupplier jitterSupplier() { return jitterSupplier; }
    public Duration tickInterval() { return tickInterval; }
    public boolean useExpand() { return useExpand; }
    public boolean useEtags() { return useEtags; }

    public static PollConfig defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private Duration scanFloor = Duration.ofSeconds(1);
        private double staleGraceMultiplier = 3.0;
        private Duration backoffBase = Duration.ofSeconds(1);
        private Duration backoffCap = Duration.ofSeconds(60);
        private double jitterFraction = 0.2;
        private DoubleSupplier jitterSupplier = Math::random;
        private Duration tickInterval = Duration.ofMillis(250);
        private boolean useExpand = true;
        private boolean useEtags = true;

        public Builder scanFloor(Duration d) { this.scanFloor = d; return this; }
        public Builder staleGraceMultiplier(double m) { this.staleGraceMultiplier = m; return this; }
        public Builder backoffBase(Duration d) { this.backoffBase = d; return this; }
        public Builder backoffCap(Duration d) { this.backoffCap = d; return this; }
        public Builder jitterFraction(double f) { this.jitterFraction = f; return this; }
        /** Source of [0,1) jitter. Injectable so tests are deterministic. */
        public Builder jitterSupplier(DoubleSupplier s) { this.jitterSupplier = s; return this; }
        public Builder tickInterval(Duration d) { this.tickInterval = d; return this; }
        public Builder useExpand(boolean use) { this.useExpand = use; return this; }
        public Builder useEtags(boolean use) { this.useEtags = use; return this; }

        public PollConfig build() {
            Objects.requireNonNull(scanFloor, "scanFloor");
            Objects.requireNonNull(backoffBase, "backoffBase");
            Objects.requireNonNull(backoffCap, "backoffCap");
            Objects.requireNonNull(tickInterval, "tickInterval");
            Objects.requireNonNull(jitterSupplier, "jitterSupplier");
            if (scanFloor.isNegative() || tickInterval.isZero() || tickInterval.isNegative()) {
                throw new IllegalArgumentException("scan floor must be >= 0 and tick interval > 0");
            }
            if (backoffCap.compareTo(backoffBase) < 0) {
                throw new IllegalArgumentException("backoff cap is below backoff base");
            }
            if (staleGraceMultiplier <= 0) {
                throw new IllegalArgumentException("stale grace multiplier must be > 0");
            }
            return new PollConfig(this);
        }
    }
}
