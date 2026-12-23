package org.redfishignition.gateway;

import org.redfishignition.core.transport.AuthMode;
import org.redfishignition.core.transport.ClientConfig;
import org.redfishignition.core.transport.Fingerprints;
import org.redfishignition.core.transport.TlsMode;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Validated runtime settings for one device, derived from the config form
 * record. All the rules live here, once: the extension point's form
 * validation and the device's own startup both call this, so a device
 * created by hand-written JSON gets exactly the refusals the form would
 * have given it, in words.
 *
 * <p>Defaults: a config file that omits a section or a field is not an
 * error — zero/absent numbers take the documented defaults, an absent
 * auth mode is session auth, an absent TLS mode is TOFU. Values that are
 * present and wrong (negative timeouts, concurrency 9, plain HTTP nobody
 * accepted) are errors, listed together rather than one round-trip at a
 * time.
 *
 * <p>The secret is deliberately not in here. Settings are safe to log;
 * credentials are wired separately, straight from the gateway secret.
 */
public record DeviceSettings(
        URI baseUri,
        String serviceRoot,
        boolean allowPlainHttp,
        AuthMode authMode,
        String username,
        TlsMode tlsMode,
        String pinnedFingerprint,
        Duration scanFloor,
        int concurrency,
        Duration connectTimeout,
        Duration requestTimeout,
        boolean useExpand,
        Duration discoveryRetry,
        boolean writesEnabled) {

    public static final int DEFAULT_SCAN_FLOOR_MS = 1000;
    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 5000;
    public static final int DEFAULT_REQUEST_TIMEOUT_MS = 10000;
    public static final int DEFAULT_DISCOVERY_RETRY_SECONDS = 30;
    /** Below this a "floor" is a hammer, whatever the form said. */
    public static final int MIN_SCAN_FLOOR_MS = 100;

    /** Every problem with a config, in words. Empty means it will run. */
    public static List<String> validate(RedfishDeviceConfig config) {
        List<String> errors = new ArrayList<>();
        if (config == null) {
            errors.add("device config is missing entirely");
            return errors;
        }
        var connection = config.connection();
        var security = config.security();
        var polling = config.polling();

        String address = connection == null ? null : trim(connection.address());
        if (address == null || address.isEmpty()) {
            errors.add("address is required: a hostname, an IP, or a full base URI");
        } else {
            try {
                URI uri = baseUri(connection);
                if ("http".equalsIgnoreCase(uri.getScheme()) && !connection.allowPlainHttp()) {
                    errors.add("plain HTTP refused: enable 'Allow Plain HTTP (lab only)' only where "
                            + "cleartext credentials have been explicitly accepted");
                }
            } catch (IllegalArgumentException e) {
                errors.add(e.getMessage());
            }
        }
        if (connection != null && (connection.port() < 0 || connection.port() > 65535)) {
            errors.add("port must be 0 (scheme default) or 1-65535: " + connection.port());
        }
        String root = connection == null ? null : trim(connection.serviceRoot());
        if (root != null && !root.isEmpty() && !root.startsWith("/")) {
            errors.add("service root must be an absolute path such as /redfish/v1/: " + root);
        }
        if (root != null && (root.contains("..") || root.contains("?") || root.contains("#"))) {
            errors.add("service root must be a plain path, no '..', query or fragment: " + root);
        }

        AuthMode auth = security == null || security.authMode() == null
                ? AuthMode.SESSION : security.authMode();
        String username = security == null ? null : trim(security.username());
        if (auth != AuthMode.NONE && (username == null || username.isEmpty())) {
            errors.add("authentication mode " + auth + " needs a username "
                    + "(or choose None for an anonymous lab stack)");
        }
        TlsMode tls = security == null || security.tlsMode() == null ? TlsMode.TOFU : security.tlsMode();
        String pin = security == null ? null : trim(security.pinnedFingerprint());
        if (tls == TlsMode.PINNED) {
            if (pin == null || pin.isEmpty()) {
                errors.add("pinned TLS mode needs the SHA-256 fingerprint to pin");
            } else if (!isSha256Fingerprint(pin)) {
                errors.add("pinned fingerprint is not a SHA-256 fingerprint "
                        + "(64 hex characters, colons optional)");
            }
        }

        if (polling != null) {
            if (polling.scanFloorMs() < 0) {
                errors.add("scan floor must not be negative");
            } else if (polling.scanFloorMs() > 0 && polling.scanFloorMs() < MIN_SCAN_FLOOR_MS) {
                errors.add("scan floor " + polling.scanFloorMs() + " ms is below the "
                        + MIN_SCAN_FLOOR_MS + " ms minimum: this endpoint is an embedded controller, "
                        + "and polling it faster only queues");
            }
            if (polling.concurrency() < 0 || polling.concurrency() > ClientConfig.MAX_CONCURRENCY) {
                errors.add("max concurrent requests must be 1-" + ClientConfig.MAX_CONCURRENCY
                        + " (0 means the default " + ClientConfig.DEFAULT_CONCURRENCY + "): "
                        + polling.concurrency());
            }
            if (polling.connectTimeoutMs() < 0 || polling.requestTimeoutMs() < 0) {
                errors.add("timeouts must not be negative");
            }
            if (polling.discoveryRetrySeconds() < 0) {
                errors.add("discovery retry must not be negative");
            }
        }
        return errors;
    }

    /**
     * Settings for a config that {@link #validate} accepted.
     *
     * @throws IllegalArgumentException listing every problem, if it did not
     */
    public static DeviceSettings of(RedfishDeviceConfig config) {
        List<String> errors = validate(config);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }
        var connection = config.connection();
        var security = config.security();
        var polling = config.polling();

        String root = trim(connection.serviceRoot());
        if (root == null || root.isEmpty()) {
            root = ClientConfig.DEFAULT_SERVICE_ROOT;
        }
        if (!root.endsWith("/")) {
            root = root + "/";
        }
        String pin = security == null ? null : trim(security.pinnedFingerprint());
        return new DeviceSettings(
                baseUri(connection),
                root,
                connection.allowPlainHttp(),
                security == null || security.authMode() == null ? AuthMode.SESSION : security.authMode(),
                security == null ? null : trim(security.username()),
                security == null || security.tlsMode() == null ? TlsMode.TOFU : security.tlsMode(),
                pin == null || pin.isEmpty() ? null : Fingerprints.normalize(pin),
                Duration.ofMillis(orDefault(polling == null ? 0 : polling.scanFloorMs(), DEFAULT_SCAN_FLOOR_MS)),
                orDefault(polling == null ? 0 : polling.concurrency(), ClientConfig.DEFAULT_CONCURRENCY),
                Duration.ofMillis(orDefault(polling == null ? 0 : polling.connectTimeoutMs(), DEFAULT_CONNECT_TIMEOUT_MS)),
                Duration.ofMillis(orDefault(polling == null ? 0 : polling.requestTimeoutMs(), DEFAULT_REQUEST_TIMEOUT_MS)),
                polling == null || polling.useExpand() == null || polling.useExpand(),
                Duration.ofSeconds(orDefault(polling == null ? 0 : polling.discoveryRetrySeconds(),
                        DEFAULT_DISCOVERY_RETRY_SECONDS)),
                polling != null && polling.writesEnabled());
    }

    /**
     * A bare address becomes {@code https://address:port} (http only when
     * plain HTTP was accepted and no scheme was given — no: a bare address
     * is HTTPS unless the operator both accepted plain HTTP and asked for
     * it with an explicit {@code http://} URI, so ticking a lab checkbox
     * can never silently downgrade a production device). A full URI keeps
     * its scheme, host and port; any path in it is refused, because the
     * service root is its own field and two places to say it is one place
     * too many.
     */
    static URI baseUri(RedfishDeviceConfig.Connection connection) {
        String address = trim(connection.address());
        if (address.contains("://")) {
            URI uri;
            try {
                uri = new URI(address);
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException("address is not a valid URI: " + address);
            }
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("https") && !scheme.equals("http")) {
                throw new IllegalArgumentException("address scheme must be https or http: " + address);
            }
            if (uri.getHost() == null) {
                throw new IllegalArgumentException("address URI has no host: " + address);
            }
            if (uri.getUserInfo() != null) {
                throw new IllegalArgumentException(
                        "address must not carry credentials; the password belongs in the gateway secret");
            }
            String path = uri.getPath();
            if (path != null && !path.isEmpty() && !path.equals("/")) {
                throw new IllegalArgumentException("address URI must not carry a path (" + path
                        + "); the service root is its own field");
            }
            int port = uri.getPort() > 0 ? uri.getPort()
                    : connection.port() > 0 ? connection.port() : defaultPort(scheme);
            return URI.create(scheme + "://" + uri.getHost() + ":" + port);
        }
        // Bare hostname / IP. Reject anything that is really a path or a
        // host:port in disguise, in words, instead of guessing.
        if (address.contains("/") || address.contains("?") || address.contains("#")
                || address.contains("@") || address.contains(" ")) {
            throw new IllegalArgumentException("address must be a hostname, an IP, or a full "
                    + "https:// base URI: " + address);
        }
        String host = address;
        int port = connection.port();
        int colon = address.lastIndexOf(':');
        if (colon > 0 && address.indexOf(':') == colon) {
            // Single colon: host:port. (A bare IPv6 literal has several and
            // should be given as a URI, where brackets disambiguate it.)
            String maybePort = address.substring(colon + 1);
            try {
                int parsed = Integer.parseInt(maybePort);
                if (port == 0) {
                    port = parsed;
                }
                host = address.substring(0, colon);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("address port is not a number: " + address);
            }
        } else if (colon > 0) {
            throw new IllegalArgumentException("an IPv6 address needs URI form, "
                    + "e.g. https://[2001:db8::1]:443");
        }
        if (host.isEmpty()) {
            throw new IllegalArgumentException("address has no host: " + address);
        }
        return URI.create("https://" + host + ":" + (port > 0 ? port : 443));
    }

    static boolean isSha256Fingerprint(String value) {
        String normalized = Fingerprints.normalize(value);
        return normalized != null && normalized.matches("[0-9a-f]{64}");
    }

    private static int defaultPort(String scheme) {
        return "http".equals(scheme) ? 80 : 443;
    }

    private static int orDefault(int value, int fallback) {
        return value > 0 ? value : fallback;
    }

    private static String trim(String value) {
        return value == null ? null : value.trim();
    }
}
