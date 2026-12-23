package org.redfishignition.core.transport;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Everything needed to talk to one Redfish service. One client is one
 * device: one session, one concurrency cap, one TLS pin.
 */
public final class ClientConfig {

    public static final String DEFAULT_SERVICE_ROOT = "/redfish/v1/";
    public static final int DEFAULT_CONCURRENCY = 2;
    public static final int MAX_CONCURRENCY = 4;
    /** A Redfish resource, even expanded, is not tens of megabytes. */
    public static final long DEFAULT_MAX_RESPONSE_BYTES = 16L * 1024 * 1024;

    private final URI baseUri;
    private final String serviceRootPath;
    private final String deviceKey;
    private final Credentials credentials;
    private final AuthMode authMode;
    private final TlsMode tlsMode;
    private final FingerprintStore fingerprintStore;
    private final String pinnedFingerprint;
    private final Consumer<String> firstUseCallback;
    private final boolean allowPlainHttp;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final int maxConcurrentRequests;
    private final String userAgent;
    private final long maxResponseBytes;

    private ClientConfig(Builder b) {
        this.baseUri = b.baseUri;
        this.serviceRootPath = b.serviceRootPath;
        this.deviceKey = b.deviceKey != null ? b.deviceKey : b.baseUri.toString();
        this.credentials = b.credentials;
        this.authMode = b.authMode;
        this.tlsMode = b.tlsMode;
        this.fingerprintStore = b.fingerprintStore;
        this.pinnedFingerprint = b.pinnedFingerprint;
        this.firstUseCallback = b.firstUseCallback;
        this.allowPlainHttp = b.allowPlainHttp;
        this.connectTimeout = b.connectTimeout;
        this.requestTimeout = b.requestTimeout;
        this.maxConcurrentRequests = b.maxConcurrentRequests;
        this.userAgent = b.userAgent;
        this.maxResponseBytes = b.maxResponseBytes;
    }

    public URI baseUri() { return baseUri; }
    public String serviceRootPath() { return serviceRootPath; }
    public String deviceKey() { return deviceKey; }
    public Credentials credentials() { return credentials; }
    public AuthMode authMode() { return authMode; }
    public TlsMode tlsMode() { return tlsMode; }
    public FingerprintStore fingerprintStore() { return fingerprintStore; }
    public String pinnedFingerprint() { return pinnedFingerprint; }
    public Consumer<String> firstUseCallback() { return firstUseCallback; }
    public boolean allowPlainHttp() { return allowPlainHttp; }
    public Duration connectTimeout() { return connectTimeout; }
    public Duration requestTimeout() { return requestTimeout; }
    public int maxConcurrentRequests() { return maxConcurrentRequests; }
    public String userAgent() { return userAgent; }
    public long maxResponseBytes() { return maxResponseBytes; }

    public static Builder builder(URI baseUri) {
        return new Builder(baseUri);
    }

    public static final class Builder {
        private final URI baseUri;
        private String serviceRootPath = DEFAULT_SERVICE_ROOT;
        private String deviceKey;
        private Credentials credentials;
        private AuthMode authMode = AuthMode.SESSION;
        private TlsMode tlsMode = TlsMode.TOFU;
        private FingerprintStore fingerprintStore;
        private String pinnedFingerprint;
        private Consumer<String> firstUseCallback;
        private boolean allowPlainHttp;
        private Duration connectTimeout = Duration.ofSeconds(5);
        private Duration requestTimeout = Duration.ofSeconds(10);
        private int maxConcurrentRequests = DEFAULT_CONCURRENCY;
        private String userAgent = "redfish-ignition/0.1";
        private long maxResponseBytes = DEFAULT_MAX_RESPONSE_BYTES;

        private Builder(URI baseUri) {
            this.baseUri = Objects.requireNonNull(baseUri, "baseUri");
        }

        public Builder serviceRootPath(String path) { this.serviceRootPath = path; return this; }
        public Builder deviceKey(String key) { this.deviceKey = key; return this; }
        public Builder credentials(Credentials c) { this.credentials = c; return this; }
        public Builder authMode(AuthMode mode) { this.authMode = mode; return this; }
        public Builder tlsMode(TlsMode mode) { this.tlsMode = mode; return this; }
        public Builder fingerprintStore(FingerprintStore store) { this.fingerprintStore = store; return this; }
        public Builder pinnedFingerprint(String fingerprint) { this.pinnedFingerprint = fingerprint; return this; }
        public Builder firstUseCallback(Consumer<String> callback) { this.firstUseCallback = callback; return this; }
        /** Plain HTTP is refused unless the operator explicitly accepts it (lab devices). */
        public Builder allowPlainHttp(boolean allow) { this.allowPlainHttp = allow; return this; }
        public Builder connectTimeout(Duration d) { this.connectTimeout = d; return this; }
        public Builder requestTimeout(Duration d) { this.requestTimeout = d; return this; }
        public Builder maxConcurrentRequests(int n) { this.maxConcurrentRequests = n; return this; }
        public Builder userAgent(String ua) { this.userAgent = ua; return this; }
        /** Hard cap on one response body; a buggy or hostile stack must not OOM the gateway. */
        public Builder maxResponseBytes(long n) { this.maxResponseBytes = n; return this; }

        public ClientConfig build() {
            String scheme = baseUri.getScheme();
            if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
                throw new IllegalArgumentException("base URI scheme must be http or https: " + baseUri);
            }
            if ("http".equalsIgnoreCase(scheme) && !allowPlainHttp) {
                throw new IllegalArgumentException(
                        "plain HTTP refused; set allowPlainHttp(true) only for lab devices "
                                + "where the operator has accepted cleartext credentials");
            }
            if (baseUri.getHost() == null) {
                throw new IllegalArgumentException("base URI has no host: " + baseUri);
            }
            if (serviceRootPath == null || !serviceRootPath.startsWith("/")) {
                throw new IllegalArgumentException("service root path must start with /");
            }
            if (maxConcurrentRequests < 1 || maxConcurrentRequests > MAX_CONCURRENCY) {
                throw new IllegalArgumentException(
                        "maxConcurrentRequests must be 1-" + MAX_CONCURRENCY
                                + " (embedded controllers, DESIGN section 6): " + maxConcurrentRequests);
            }
            if (authMode != AuthMode.NONE && credentials == null) {
                throw new IllegalArgumentException("auth mode " + authMode + " needs credentials");
            }
            if ("https".equalsIgnoreCase(scheme)) {
                if (tlsMode == TlsMode.TOFU && fingerprintStore == null) {
                    throw new IllegalArgumentException(
                            "TOFU needs a FingerprintStore; an in-memory store forgets pins on restart");
                }
                if (tlsMode == TlsMode.PINNED && (pinnedFingerprint == null || pinnedFingerprint.isBlank())) {
                    throw new IllegalArgumentException("PINNED needs a fingerprint");
                }
            }
            if (maxResponseBytes < 1024) {
                throw new IllegalArgumentException("maxResponseBytes is absurdly small: " + maxResponseBytes);
            }
            Objects.requireNonNull(connectTimeout, "connectTimeout");
            Objects.requireNonNull(requestTimeout, "requestTimeout");
            return new ClientConfig(this);
        }
    }
}
