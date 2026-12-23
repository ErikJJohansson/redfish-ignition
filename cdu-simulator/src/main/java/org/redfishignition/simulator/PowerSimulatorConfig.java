package org.redfishignition.simulator;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;

/**
 * What a simulated rack PDU / rack transfer switch is before it starts.
 * Behaviour a test changes mid-run (trips, source loss, latency) lives on
 * {@link PowerSimulator}. Credentials, loopback and TLS rules match the CDU
 * simulator: obvious test defaults, PKCS12 supplied by the caller, never a
 * service to expose.
 */
public final class PowerSimulatorConfig {

    public enum Kind {
        /** 400/230 V three-phase 32 A rack PDU: 6 breakers, 36 outlets. */
        RACK_PDU,
        /** 230 V dual-source rack automatic transfer switch: 2 breakers, 12 outlets. */
        RACK_ATS
    }

    /**
     * How the mains are modelled — the first thing real firmware disagrees
     * about (docs/SCHEMA-NOTES-POWER.md). {@code POLYPHASE} is one mains
     * {@code Circuit} carrying {@code PolyPhase*} excerpt objects, the
     * schema's canonical shape. {@code PER_PHASE} publishes one mains
     * circuit per phase instead, the shape at least one shipping vendor
     * uses. ATS sources are always one circuit per source; the layout only
     * changes the PDU.
     */
    public enum MainsLayout { POLYPHASE, PER_PHASE }

    private final Kind kind;
    private final MainsLayout mainsLayout;
    private final boolean sensorResources;
    private final int port;
    private final String username;
    private final String credential;
    private final boolean authRequired;
    private final boolean basicAuthEnabled;
    private final Duration sessionTtl;
    private final ExpandMode expandMode;
    private final Duration latency;
    private final Clock clock;
    private final Path tlsKeystore;
    private final char[] tlsKeystorePassword;
    private final int controlPort;
    private final Duration transferTime;
    private final Duration retransferDelay;

    private PowerSimulatorConfig(Builder b) {
        kind = b.kind; mainsLayout = b.mainsLayout; sensorResources = b.sensorResources;
        port = b.port; username = b.username; credential = b.credential;
        authRequired = b.authRequired; basicAuthEnabled = b.basicAuthEnabled;
        sessionTtl = b.sessionTtl; expandMode = b.expandMode; latency = b.latency;
        clock = b.clock; tlsKeystore = b.tlsKeystore;
        tlsKeystorePassword = b.tlsKeystorePassword == null ? null : b.tlsKeystorePassword.clone();
        controlPort = b.controlPort; transferTime = b.transferTime;
        retransferDelay = b.retransferDelay;
    }

    public static Builder builder() { return new Builder(); }

    public Kind kind() { return kind; }
    public MainsLayout mainsLayout() { return mainsLayout; }

    /**
     * Sensor-resource explosion, on request: every outlet/branch/mains
     * electrical reading also exists as a {@code Sensor} resource under
     * the Chassis {@code Sensors} collection (DMTF-mockup style), and the inline excerpts carry
     * {@code DataSourceUri} to it. Off (default), excerpts stand alone and
     * only the environmental sensors are resources. Both shapes exist in
     * the wild; a client that polls the sensors it was already handed
     * inline should be caught by a request count, which needs this switch.
     */
    public boolean sensorResources() { return sensorResources; }

    public int port() { return port; }
    public String username() { return username; }
    public String password() { return credential; }
    public boolean authRequired() { return authRequired; }
    public boolean basicAuthEnabled() { return basicAuthEnabled; }
    public Duration sessionTtl() { return sessionTtl; }
    public ExpandMode expandMode() { return expandMode; }
    public Duration latency() { return latency; }
    public Clock clock() { return clock; }
    public Path tlsKeystore() { return tlsKeystore; }
    public char[] tlsKeystorePassword() {
        return tlsKeystorePassword == null ? null : tlsKeystorePassword.clone();
    }
    public int controlPort() { return controlPort; }
    public boolean controlEnabled() { return controlPort >= 0; }

    /** ATS dead time between source loss and the other source carrying load. */
    public Duration transferTime() { return transferTime; }
    /** How long the preferred source must be back before retransfer. */
    public Duration retransferDelay() { return retransferDelay; }

    public static final class Builder {
        private Kind kind = Kind.RACK_PDU;
        private MainsLayout mainsLayout = MainsLayout.POLYPHASE;
        private boolean sensorResources;
        private int port;
        private String username = SimulatorConfig.DEFAULT_USERNAME;
        private String credential = SimulatorConfig.DEFAULT_PASSWORD;
        private boolean authRequired = true;
        private boolean basicAuthEnabled;
        private Duration sessionTtl = Duration.ofSeconds(600);
        private ExpandMode expandMode = ExpandMode.SUPPORTED;
        private Duration latency = Duration.ZERO;
        private Clock clock;
        private Path tlsKeystore;
        private char[] tlsKeystorePassword;
        private int controlPort = -1;
        // A real rack ATS transfers in single-digit milliseconds; 100 ms of
        // simulated time keeps the dead interval observable in a test that
        // advances a manual clock, without pretending to be a datasheet.
        private Duration transferTime = Duration.ofMillis(100);
        private Duration retransferDelay = Duration.ofSeconds(30);

        public Builder kind(Kind kind) { this.kind = Objects.requireNonNull(kind); return this; }
        public Builder mainsLayout(MainsLayout layout) { this.mainsLayout = Objects.requireNonNull(layout); return this; }
        public Builder sensorResources(boolean on) { this.sensorResources = on; return this; }
        public Builder port(int port) { this.port = port; return this; }
        public Builder username(String username) { this.username = Objects.requireNonNull(username); return this; }
        public Builder password(String value) { this.credential = Objects.requireNonNull(value); return this; }
        public Builder authRequired(boolean required) { this.authRequired = required; return this; }
        public Builder basicAuthEnabled(boolean enabled) { this.basicAuthEnabled = enabled; return this; }
        public Builder sessionTtl(Duration ttl) { this.sessionTtl = Objects.requireNonNull(ttl); return this; }
        public Builder expandMode(ExpandMode mode) { this.expandMode = Objects.requireNonNull(mode); return this; }
        public Builder latency(Duration latency) { this.latency = Objects.requireNonNull(latency); return this; }
        public Builder clock(Clock clock) { this.clock = clock; return this; }
        public Builder enableControl(int port) { this.controlPort = port; return this; }
        public Builder transferTime(Duration d) { this.transferTime = Objects.requireNonNull(d); return this; }
        public Builder retransferDelay(Duration d) { this.retransferDelay = Objects.requireNonNull(d); return this; }

        /** HTTPS from a caller-provided PKCS12 keystore, same rule as the CDU simulator. */
        public Builder tls(Path keystore, char[] keystorePassword) {
            this.tlsKeystore = Objects.requireNonNull(keystore);
            this.tlsKeystorePassword = Objects.requireNonNull(keystorePassword).clone();
            return this;
        }

        public PowerSimulatorConfig build() {
            if (port < 0 || port > 65535 || controlPort < -1 || controlPort > 65535) {
                throw new IllegalArgumentException("port out of range");
            }
            if (sessionTtl.isNegative() || sessionTtl.isZero() || latency.isNegative()
                    || transferTime.isNegative() || retransferDelay.isNegative()) {
                throw new IllegalArgumentException("durations must not be negative");
            }
            return new PowerSimulatorConfig(this);
        }
    }
}
