package org.redfishignition.simulator;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

/**
 * Everything about a simulated CDU that is decided before it starts.
 * Behaviour a test wants to change mid-run (faults, latency, load) lives on
 * {@link CduSimulator} instead.
 *
 * <p>The default credentials are obvious test defaults
 * ({@code operator} / {@code sim-password}); the simulator binds loopback
 * only and is not a service anyone should expose.
 */
public final class SimulatorConfig {

    public static final String DEFAULT_USERNAME = "operator";
    public static final String DEFAULT_PASSWORD = "sim-password";

    private final int port;
    private final String username;
    private final String credential;
    private final boolean authRequired;
    private final boolean basicAuthEnabled;
    private final Duration sessionTtl;
    private final Layout layout;
    private final ExpandMode expandMode;
    private final Boolean expandAdvertised;
    private final boolean excerptSupported;
    private final boolean selectSupported;
    private final boolean onlyMemberSupported;
    private final long seed;
    private final int pumpCount;
    private final Duration latency;
    private final double noisePercent;
    private final Clock clock;
    private final Path tlsKeystore;
    private final char[] tlsKeystorePassword;
    private final double initialLoadKw;
    private final double supplySetpointCelsius;
    private final double flowSetpointLitersPerMinute;
    private final int controlPort;

    private SimulatorConfig(Builder b) {
        this.port = b.port;
        this.username = b.username;
        this.credential = b.credential;
        this.authRequired = b.authRequired;
        this.basicAuthEnabled = b.basicAuthEnabled;
        this.sessionTtl = b.sessionTtl;
        this.layout = b.layout;
        this.expandMode = b.expandMode;
        this.expandAdvertised = b.expandAdvertised;
        this.excerptSupported = b.excerptSupported;
        this.selectSupported = b.selectSupported;
        this.onlyMemberSupported = b.onlyMemberSupported;
        this.seed = b.seed;
        this.pumpCount = b.pumpCount;
        this.latency = b.latency;
        this.noisePercent = b.noisePercent;
        this.clock = b.clock;
        this.tlsKeystore = b.tlsKeystore;
        this.tlsKeystorePassword = b.tlsKeystorePassword == null ? null : b.tlsKeystorePassword.clone();
        this.initialLoadKw = b.initialLoadKw;
        this.supplySetpointCelsius = b.supplySetpointCelsius;
        this.flowSetpointLitersPerMinute = b.flowSetpointLitersPerMinute;
        this.controlPort = b.controlPort;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static SimulatorConfig defaults() {
        return builder().build();
    }

    /** TCP port; 0 (default) picks a free ephemeral port. Loopback always. */
    public int port() { return port; }
    public String username() { return username; }
    public String password() { return credential; }
    public boolean authRequired() { return authRequired; }
    /** HTTP Basic is accepted only when this is on; sessions are the default. */
    public boolean basicAuthEnabled() { return basicAuthEnabled; }
    public Duration sessionTtl() { return sessionTtl; }
    public Layout layout() { return layout; }
    public ExpandMode expandMode() { return expandMode; }

    /**
     * Whether {@code ProtocolFeaturesSupported} advertises {@code $expand}.
     * Defaults follow the mode (supported and silently-ignored both
     * advertise; the 501 flavour does not). Override to build a stack that
     * hides a working feature, or advertises one it refuses.
     */
    public boolean expandAdvertised() {
        return expandAdvertised != null ? expandAdvertised : expandMode != ExpandMode.NOT_SUPPORTED_501;
    }

    /** Explicit advert override, or {@code null} to follow the (mutable) mode. */
    public Boolean expandAdvertisedOverride() { return expandAdvertised; }

    public boolean excerptSupported() { return excerptSupported; }
    public boolean selectSupported() { return selectSupported; }
    public boolean onlyMemberSupported() { return onlyMemberSupported; }
    public long seed() { return seed; }
    public int pumpCount() { return pumpCount; }
    /** Fixed delay added to every response; embedded controllers are slow. */
    public Duration latency() { return latency; }
    /** Sensor noise amplitude, percent of reading (temperatures get a scaled offset). */
    public double noisePercent() { return noisePercent; }
    /** Injected clock, or {@code null} for the system clock. */
    public Clock clock() { return clock; }
    public Path tlsKeystore() { return tlsKeystore; }
    public char[] tlsKeystorePassword() {
        return tlsKeystorePassword == null ? null : tlsKeystorePassword.clone();
    }
    public double initialLoadKw() { return initialLoadKw; }
    public double supplySetpointCelsius() { return supplySetpointCelsius; }
    public double flowSetpointLitersPerMinute() { return flowSetpointLitersPerMinute; }

    /**
     * Fault-control port, or -1 (default) for no control server at all.
     * Opt-in only: normal test and manual paths never open it. When enabled
     * it is a separate plain-HTTP server on loopback (0 = ephemeral), so
     * injected latency, session wipes and TLS never lock the operator out
     * of the controls, and control traffic never pollutes the Redfish
     * request log. It is unauthenticated by design for local gate work;
     * loopback plus explicit opt-in is the boundary.
     */
    public int controlPort() { return controlPort; }
    public boolean controlEnabled() { return controlPort >= 0; }

    public static final class Builder {
        private int port = 0;
        private String username = DEFAULT_USERNAME;
        private String credential = DEFAULT_PASSWORD;
        private boolean authRequired = true;
        private boolean basicAuthEnabled = false;
        private Duration sessionTtl = Duration.ofSeconds(600);
        private Layout layout = Layout.CURRENT;
        private ExpandMode expandMode = ExpandMode.SUPPORTED;
        private Boolean expandAdvertised = null;
        private boolean excerptSupported = true;
        private boolean selectSupported = true;
        private boolean onlyMemberSupported = true;
        private long seed = 42L;
        private int pumpCount = 2;
        private Duration latency = Duration.ZERO;
        private double noisePercent = 0.2;
        private Clock clock = null;
        private Path tlsKeystore = null;
        private char[] tlsKeystorePassword = null;
        private double initialLoadKw = 1180.0;
        private double supplySetpointCelsius = 32.0;
        private double flowSetpointLitersPerMinute = 1472.0;
        private int controlPort = -1;

        public Builder port(int port) { this.port = port; return this; }
        public Builder username(String username) { this.username = Objects.requireNonNull(username); return this; }
        public Builder password(String value) { this.credential = Objects.requireNonNull(value); return this; }
        public Builder authRequired(boolean authRequired) { this.authRequired = authRequired; return this; }
        public Builder basicAuthEnabled(boolean basicAuthEnabled) { this.basicAuthEnabled = basicAuthEnabled; return this; }
        public Builder sessionTtl(Duration sessionTtl) { this.sessionTtl = Objects.requireNonNull(sessionTtl); return this; }
        public Builder layout(Layout layout) { this.layout = Objects.requireNonNull(layout); return this; }
        public Builder expandMode(ExpandMode expandMode) { this.expandMode = Objects.requireNonNull(expandMode); return this; }
        public Builder expandAdvertised(Boolean expandAdvertised) { this.expandAdvertised = expandAdvertised; return this; }
        public Builder excerptSupported(boolean excerptSupported) { this.excerptSupported = excerptSupported; return this; }
        public Builder selectSupported(boolean selectSupported) { this.selectSupported = selectSupported; return this; }
        public Builder onlyMemberSupported(boolean onlyMemberSupported) { this.onlyMemberSupported = onlyMemberSupported; return this; }
        public Builder seed(long seed) { this.seed = seed; return this; }
        public Builder pumpCount(int pumpCount) { this.pumpCount = pumpCount; return this; }
        public Builder latency(Duration latency) { this.latency = Objects.requireNonNull(latency); return this; }
        public Builder noisePercent(double noisePercent) { this.noisePercent = noisePercent; return this; }
        public Builder clock(Clock clock) { this.clock = clock; return this; }
        public Builder initialLoadKw(double initialLoadKw) { this.initialLoadKw = initialLoadKw; return this; }
        public Builder supplySetpointCelsius(double celsius) { this.supplySetpointCelsius = celsius; return this; }
        public Builder flowSetpointLitersPerMinute(double lpm) { this.flowSetpointLitersPerMinute = lpm; return this; }

        /** Explicitly enable the loopback fault-control server (0 = ephemeral). Off unless called. */
        public Builder enableControl(int port) { this.controlPort = port; return this; }

        /**
         * Serve HTTPS from a PKCS12 keystore the caller provides. The
         * simulator deliberately does not generate certificates itself:
         * tests that need TLS make a throwaway self-signed keystore with
         * the JDK's {@code keytool} (see the TLS test), which keeps this
         * module free of certificate-generation code and external deps.
         */
        public Builder tls(Path keystore, char[] keystorePassword) {
            this.tlsKeystore = Objects.requireNonNull(keystore);
            this.tlsKeystorePassword = Objects.requireNonNull(keystorePassword).clone();
            return this;
        }

        public SimulatorConfig build() {
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException("port out of range: " + port);
            }
            if (pumpCount < 1 || pumpCount > 3) {
                throw new IllegalArgumentException("pumpCount must be 1..3, got " + pumpCount);
            }
            if (sessionTtl.isNegative() || sessionTtl.isZero()) {
                throw new IllegalArgumentException("sessionTtl must be positive");
            }
            if (latency.isNegative()) {
                throw new IllegalArgumentException("latency must not be negative");
            }
            if (controlPort < -1 || controlPort > 65535) {
                throw new IllegalArgumentException("controlPort out of range: " + controlPort);
            }
            if (noisePercent < 0) {
                throw new IllegalArgumentException("noisePercent must not be negative");
            }
            return new SimulatorConfig(this);
        }
    }
}
