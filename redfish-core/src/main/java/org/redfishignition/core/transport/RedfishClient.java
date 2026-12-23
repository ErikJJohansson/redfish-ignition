package org.redfishignition.core.transport;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Semaphore;

/**
 * One client is one Redfish service: one session, one concurrency cap,
 * one TLS pin, one metrics set.
 *
 * <p>Session auth first (DSP0266): the sessions collection is discovered
 * from the service root ({@code Links.Sessions}, else via
 * {@code SessionService}), the {@code X-Auth-Token} is reused, the
 * session is DELETEd on clean close, and a 401 triggers exactly one
 * re-authentication. HTTP Basic happens only when explicitly configured
 * or when the service publishes no sessions collection. Credentials and
 * tokens are never logged.
 *
 * <p>All requests pass a per-device semaphore (default 2, 1-4): the
 * endpoint is a small embedded controller, often shared with the
 * equipment's own control loop. HTTP/1.1, keep-alive, no redirects.
 *
 * <p>Thread-safe. Session establishment is serialized; ordinary requests
 * run concurrently up to the cap.
 */
public final class RedfishClient implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RedfishClient.class);
    private static final String TOKEN_HEADER = "X-Auth-Token";

    private record Session(String token, String uri, Instant createdAt) {
    }

    private record Header(String name, String value) {
    }

    private record Wire(int status, JsonNode body, HttpHeaders headers, Instant receivedAt) {
    }

    private final ClientConfig config;
    private final Clock clock;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http;
    private final Semaphore inFlight;
    private final RequestMetrics metrics = new RequestMetrics();
    private final TofuTrustManager trustManager; // null unless TOFU/PINNED

    private final Object sessionLock = new Object();
    private volatile Session session;
    private volatile boolean sessionsAbsent;
    private volatile JsonNode cachedServiceRoot;
    // One auth failure is believed for a minute. Without this, every polled
    // resource re-attempts a login on its own backoff and a revoked account
    // becomes a credential loop against a lockout policy (D-17's reason,
    // applied mid-poll as well as at discovery).
    static final Duration AUTH_FAILURE_LATCH = Duration.ofSeconds(60);
    private volatile Instant authFailedUntil;
    private volatile String authFailure;

    public RedfishClient(ClientConfig config) {
        this(config, Clock.systemUTC());
    }

    public RedfishClient(ClientConfig config, Clock clock) {
        this.config = config;
        this.clock = clock;
        this.inFlight = new Semaphore(config.maxConcurrentRequests(), true);
        TofuTrustManager tm = null;
        HttpClient.Builder builder = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER);
        if ("https".equalsIgnoreCase(config.baseUri().getScheme())) {
            switch (config.tlsMode()) {
                case TOFU -> {
                    tm = TofuTrustManager.tofu(config.deviceKey(), config.fingerprintStore(),
                            config.firstUseCallback());
                    applyTrustManager(builder, tm);
                }
                case PINNED -> {
                    tm = TofuTrustManager.pinned(config.pinnedFingerprint());
                    applyTrustManager(builder, tm);
                }
                case INSECURE_BENCH -> {
                    LOG.warn("TLS verification OFF for {} (bench setting)", config.deviceKey());
                    applyTrustManager(builder, trustAllManager());
                }
                case SYSTEM -> {
                    // JDK default trust store and hostname verification.
                }
            }
        }
        this.trustManager = tm;
        this.http = builder.build();
    }

    private static void applyTrustManager(HttpClient.Builder builder, X509TrustManager tm) {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{tm}, null);
            builder.sslContext(context);
            // The pin is the identity check; self-signed embedded certs
            // rarely carry the right SAN (DESIGN section 7).
            SSLParameters parameters = new SSLParameters();
            parameters.setEndpointIdentificationAlgorithm(null);
            builder.sslParameters(parameters);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("cannot initialise TLS", e);
        }
    }

    private static X509TrustManager trustAllManager() {
        return new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
    }

    public ClientConfig config() {
        return config;
    }

    public RequestMetrics metrics() {
        return metrics;
    }

    public Clock clock() {
        return clock;
    }

    // ---- requests -------------------------------------------------------

    /** GET a resource; the path may carry a query string. */
    public JsonNode get(String path) throws RedfishException {
        RedfishResponse response = getResponse(path, null);
        if (response.body() == null) {
            throw new RedfishException(ErrorClass.PROTOCOL, "empty body for GET " + path);
        }
        return response.body();
    }

    /**
     * GET with optional conditional request. When {@code etag} is non-null
     * it is sent as {@code If-None-Match}; a 304 comes back as
     * {@link RedfishResponse#notModified()} with a null body.
     */
    public RedfishResponse getResponse(String path, String etag) throws RedfishException {
        String normalized = normalizePath(path);
        Wire wire = request("GET", normalized, null, etag);
        return new RedfishResponse(normalized, wire.status(), wire.body(),
                wire.headers().firstValue("ETag").orElse(etag),
                wire.status() == 304, wire.receivedAt());
    }

    /**
     * PATCH a JSON body to a service-relative path, through the same session,
     * concurrency cap and one-re-authentication rule as every other request.
     * Deliberately narrow: this exists for the model's allowlisted setpoint
     * writes (DESIGN section 8), not as a general-purpose write API, and
     * nothing in the raw hatch reaches it.
     */
    public RedfishResponse patchJson(String path, JsonNode body) throws RedfishException {
        String normalized = normalizePath(path);
        Wire wire = request("PATCH", normalized, body, null);
        return new RedfishResponse(normalized, wire.status(), wire.body(),
                wire.headers().firstValue("ETag").orElse(null), false, wire.receivedAt());
    }

    /** The service root, fetched once and cached (it is read during auth). */
    public JsonNode serviceRoot() throws RedfishException {
        JsonNode cached = cachedServiceRoot;
        if (cached != null) {
            return cached;
        }
        JsonNode root = get(config.serviceRootPath());
        cachedServiceRoot = root;
        return root;
    }

    /** Forget the cached root; the next {@link #serviceRoot()} refetches. */
    public void invalidateServiceRoot() {
        cachedServiceRoot = null;
    }

    private Wire request(String method, String path, JsonNode body, String etag)
            throws RedfishException {
        Instant latch = authFailedUntil;
        if (latch != null && clock.instant().isBefore(latch)) {
            throw new RedfishAuthException(authFailure
                    + " (authentication not retried until " + latch + ")");
        }
        ensureAuth();
        Session used = session;
        try {
            return sendWire(method, path, body, etag, authHeader(used));
        } catch (RedfishHttpException e) {
            if (e.status() != 401 || config.authMode() == AuthMode.NONE) {
                throw e;
            }
            if (used == null) {
                // Basic (configured or fallback): the same credentials
                // will fail the same way. No guessing loop.
                throw authException(e);
            }
            // Session likely expired. Exactly one re-authentication, even
            // when several concurrent polls 401 on the same dead session:
            // only the thread that still sees the failed session as current
            // replaces it; the rest reuse the fresh one. (Live gate Dec 22:
            // a session wipe under 2-way polling produced 2 logins and 2
            // live sessions before this was single-flighted.)
            synchronized (sessionLock) {
                if (session == used) {
                    LOG.info("401 from {}; re-authenticating once", config.deviceKey());
                    session = null;
                    ensureAuth();
                }
            }
            try {
                return sendWire(method, path, body, etag, authHeader());
            } catch (RedfishHttpException retry) {
                if (retry.status() == 401) {
                    throw authException(retry);
                }
                throw retry;
            }
        }
    }

    private RedfishAuthException authException(RedfishHttpException e) {
        RedfishAuthException failure = new RedfishAuthException(e.status(), e.path(),
                e.errorCode(), e.errorMessage(), e.extendedInfo());
        authFailure = failure.getMessage();
        authFailedUntil = clock.instant().plus(AUTH_FAILURE_LATCH);
        return failure;
    }

    private Header authHeader() {
        return authHeader(session);
    }

    private Header authHeader(Session current) {
        if (current != null) {
            return new Header(TOKEN_HEADER, current.token());
        }
        if (config.authMode() == AuthMode.NONE || config.credentials() == null) {
            return null;
        }
        return basicHeader();
    }

    private Header basicHeader() {
        Credentials c = config.credentials();
        String encoded = Base64.getEncoder().encodeToString(
                (c.username() + ":" + c.password()).getBytes(StandardCharsets.UTF_8));
        return new Header("Authorization", "Basic " + encoded);
    }

    private Wire sendWire(String method, String path, JsonNode body, String etag, Header auth)
            throws RedfishException {
        URI uri = URI.create(config.baseUri().getScheme() + "://"
                + config.baseUri().getRawAuthority() + path);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(config.requestTimeout())
                .header("Accept", "application/json")
                .header("User-Agent", config.userAgent());
        if (auth != null) {
            builder.header(auth.name(), auth.value());
        }
        if (etag != null) {
            builder.header("If-None-Match", etag);
        }
        if (body != null) {
            String json;
            try {
                json = mapper.writeValueAsString(body);
            } catch (JsonProcessingException e) {
                throw new RedfishException(ErrorClass.PROTOCOL, "cannot encode request body", e);
            }
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }

        boolean acquired = false;
        long started = System.nanoTime();
        try {
            inFlight.acquire();
            acquired = true;
            started = System.nanoTime();
            HttpResponse<InputStream> streamed =
                    http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            String responseBody;
            try (InputStream in = streamed.body()) {
                byte[] bytes = in.readNBytes((int) Math.min(
                        config.maxResponseBytes() + 1, Integer.MAX_VALUE));
                if (bytes.length > config.maxResponseBytes()) {
                    metrics.recordFailure(System.nanoTime() - started, ErrorClass.PROTOCOL);
                    throw new RedfishException(ErrorClass.PROTOCOL,
                            "response for " + path + " exceeds " + config.maxResponseBytes()
                                    + " bytes; refused rather than buffered");
                }
                responseBody = new String(bytes, StandardCharsets.UTF_8);
            }
            long nanos = System.nanoTime() - started;
            int status = streamed.statusCode();
            if (status == 304) {
                metrics.recordSuccess(nanos);
                return new Wire(status, null, streamed.headers(), clock.instant());
            }
            if (status >= 200 && status < 300) {
                JsonNode parsed = parseBody(responseBody, path);
                metrics.recordSuccess(nanos);
                return new Wire(status, parsed, streamed.headers(), clock.instant());
            }
            RedfishHttpException failure = httpException(status, path, responseBody);
            metrics.recordFailure(nanos, failure.errorClass());
            throw failure;
        } catch (RedfishException e) {
            throw e;
        } catch (HttpTimeoutException e) {
            metrics.recordFailure(System.nanoTime() - started, ErrorClass.TIMEOUT);
            throw new RedfishException(ErrorClass.TIMEOUT,
                    method + " " + path + " timed out after " + config.requestTimeout(), e);
        } catch (SSLException e) {
            metrics.recordFailure(System.nanoTime() - started, ErrorClass.TLS);
            if (trustManager != null && trustManager.lastMismatch() != null) {
                throw trustManager.lastMismatch();
            }
            throw new RedfishException(ErrorClass.TLS, "TLS failure for " + path + ": " + describe(e), e);
        } catch (IOException e) {
            metrics.recordFailure(System.nanoTime() - started, ErrorClass.TRANSPORT);
            throw new RedfishException(ErrorClass.TRANSPORT,
                    method + " " + path + " failed: " + describe(e), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RedfishException(ErrorClass.TRANSPORT, method + " " + path + " interrupted", e);
        } finally {
            if (acquired) {
                inFlight.release();
            }
        }
    }

    /** Never "failed: null" (live gate Dec 22, simulator stopped): the JDK
     *  HttpClient wraps connect failures in an IOException with no message
     *  and the real cause underneath. */
    static String describe(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t.getMessage() != null && !t.getMessage().isBlank()) {
                return t.getClass().getSimpleName() + ": " + t.getMessage();
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return e.getClass().getSimpleName();
    }

    private JsonNode parseBody(String text, String path) throws RedfishException {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(text);
        } catch (JsonProcessingException e) {
            throw new RedfishException(ErrorClass.PROTOCOL,
                    "response for " + path + " is not JSON: " + e.getOriginalMessage(), e);
        }
    }

    private RedfishHttpException httpException(int status, String path, String text) {
        String code = null;
        String message = null;
        List<RedfishHttpException.ExtendedInfo> extended = new ArrayList<>();
        try {
            JsonNode root = text == null || text.isBlank() ? null : mapper.readTree(text);
            if (root != null) {
                JsonNode error = root.get("error");
                JsonNode source = error != null && error.isObject() ? error : root;
                code = RedfishJson.text(source, "code");
                message = RedfishJson.text(source, "message");
                JsonNode info = source.get("@Message.ExtendedInfo");
                if (info == null && error != null) {
                    info = root.get("@Message.ExtendedInfo");
                }
                if (info != null && info.isArray()) {
                    for (JsonNode entry : info) {
                        extended.add(new RedfishHttpException.ExtendedInfo(
                                RedfishJson.text(entry, "MessageId"),
                                RedfishJson.text(entry, "Message"),
                                RedfishJson.text(entry, "Severity"),
                                RedfishJson.text(entry, "Resolution")));
                    }
                }
            }
        } catch (JsonProcessingException ignored) {
            // Non-JSON error body (proxy pages, embedded stacks). The
            // status and path still identify the failure.
        }
        return new RedfishHttpException(status, path, code, message, extended);
    }

    // ---- sessions -------------------------------------------------------

    private void ensureAuth() throws RedfishException {
        if (config.authMode() != AuthMode.SESSION || session != null || sessionsAbsent) {
            return;
        }
        synchronized (sessionLock) {
            if (session != null || sessionsAbsent) {
                return;
            }
            establishSession();
        }
    }

    private void establishSession() throws RedfishException {
        JsonNode root = fetchForAuth(config.serviceRootPath());
        if (root != null) {
            cachedServiceRoot = root;
        }
        String sessionsUri = null;
        if (root != null) {
            JsonNode links = root.get("Links");
            sessionsUri = RedfishJson.link(links, "Sessions");
            if (sessionsUri == null) {
                String sessionService = RedfishJson.link(root, "SessionService");
                if (sessionService != null) {
                    JsonNode service = fetchForAuth(normalizePath(sessionService));
                    if (service != null && RedfishJson.bool(service, "ServiceEnabled", true)) {
                        sessionsUri = RedfishJson.link(service, "Sessions");
                    }
                }
            }
        }
        if (sessionsUri == null) {
            sessionsAbsent = true;
            LOG.info("No sessions collection on {}; falling back to HTTP Basic", config.deviceKey());
            return;
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("UserName", config.credentials().username());
        body.put("Password", config.credentials().password());
        Wire wire;
        try {
            wire = sendWire("POST", normalizePath(sessionsUri), body, null, null);
        } catch (RedfishHttpException e) {
            if (e.status() == 401 || e.status() == 403) {
                throw authException(e);
            }
            throw e;
        }
        String token = wire.headers().firstValue(TOKEN_HEADER).orElse(null);
        if (token == null || token.isBlank()) {
            throw new RedfishException(ErrorClass.PROTOCOL,
                    "session creation on " + config.deviceKey() + " returned no " + TOKEN_HEADER);
        }
        String uri = wire.headers().firstValue("Location").orElse(null);
        if (uri != null && (uri.startsWith("http://") || uri.startsWith("https://"))) {
            URI absolute = URI.create(uri);
            uri = absolute.getRawPath();
        }
        if (uri == null) {
            uri = RedfishJson.odataId(wire.body());
        }
        session = new Session(token, uri, clock.instant());
        LOG.debug("Session established for {}", config.deviceKey());
    }

    /**
     * Root / SessionService reads during auth: unauthenticated first (the
     * DSP0266 expectation), Basic once if the stack demands credentials
     * even for the root. A 404 here means "not published", not fatal.
     */
    private JsonNode fetchForAuth(String path) throws RedfishException {
        try {
            return sendWire("GET", path, null, null, null).body();
        } catch (RedfishHttpException e) {
            if (e.isNotFound()) {
                return null;
            }
            if (e.status() != 401 && e.status() != 403) {
                throw e;
            }
        }
        try {
            return sendWire("GET", path, null, null, basicHeader()).body();
        } catch (RedfishHttpException e) {
            if (e.isNotFound()) {
                return null;
            }
            if (e.status() == 401 || e.status() == 403) {
                throw authException(e);
            }
            throw e;
        }
    }

    public boolean sessionActive() {
        return session != null;
    }

    public Optional<Duration> sessionAge() {
        Session current = session;
        return current == null ? Optional.empty()
                : Optional.of(Duration.between(current.createdAt(), clock.instant()));
    }

    /** One line for diagnostics: what auth is actually in use. */
    public String authState() {
        if (session != null) {
            return "session (age " + sessionAge().map(Duration::toString).orElse("?") + ")";
        }
        if (config.authMode() == AuthMode.NONE) {
            return "none";
        }
        if (config.authMode() == AuthMode.BASIC) {
            return "basic (configured)";
        }
        if (sessionsAbsent) {
            return "basic (no sessions collection published)";
        }
        return "session (not yet established)";
    }

    public Optional<String> observedFingerprint() {
        return trustManager == null ? Optional.empty()
                : Optional.ofNullable(trustManager.observedFingerprint());
    }

    /**
     * DELETE the session, best effort. Sessions are a finite resource on
     * embedded controllers; leaking them on every restart locks the
     * driver out of its own device.
     */
    @Override
    public void close() {
        Session current;
        synchronized (sessionLock) {
            current = session;
            session = null;
        }
        if (current != null && current.uri() != null) {
            try {
                sendWire("DELETE", normalizePath(current.uri()), null, null,
                        new Header(TOKEN_HEADER, current.token()));
            } catch (RedfishException e) {
                LOG.info("Session DELETE for {} failed (ignored): {}", config.deviceKey(), e.getMessage());
            }
        }
    }

    // ---- paths ----------------------------------------------------------

    /**
     * Accept service-relative paths, and absolute same-origin URLs (some
     * stacks publish them in {@code @odata.id}). Everything else is
     * refused: no cross-origin following, no {@code ..} escapes.
     */
    public String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("empty Redfish path");
        }
        String value = path.trim();
        if (value.startsWith("http://") || value.startsWith("https://")) {
            URI absolute = URI.create(value);
            if (!config.baseUri().getScheme().equalsIgnoreCase(absolute.getScheme())
                    || !config.baseUri().getRawAuthority().equalsIgnoreCase(absolute.getRawAuthority())) {
                throw new IllegalArgumentException("cross-origin Redfish URL refused: " + path);
            }
            value = absolute.getRawPath()
                    + (absolute.getRawQuery() != null ? "?" + absolute.getRawQuery() : "");
        }
        if (!value.startsWith("/") || value.startsWith("//") || value.contains("\\")) {
            throw new IllegalArgumentException("Redfish path must be service-relative: " + path);
        }
        String pathPart = value.split("\\?", 2)[0];
        for (String segment : pathPart.split("/")) {
            // Decoded once for the check: %2e%2e is .. to plenty of embedded
            // stacks, and %2f/%5c smuggle separators past a segment check.
            String decoded = segment.replaceAll("(?i)%2e", ".")
                    .replaceAll("(?i)%2f", "/").replaceAll("(?i)%5c", "\\\\");
            if (decoded.equals("..") || decoded.equals(".") || decoded.contains("/")
                    || decoded.contains("\\")) {
                throw new IllegalArgumentException("Redfish path escape refused: " + path);
            }
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F || c == ' ') {
                throw new IllegalArgumentException(
                        "control or space character in Redfish path: " + path);
            }
        }
        int fragment = value.indexOf('#');
        if (fragment >= 0) {
            value = value.substring(0, fragment);
        }
        return value;
    }
}
