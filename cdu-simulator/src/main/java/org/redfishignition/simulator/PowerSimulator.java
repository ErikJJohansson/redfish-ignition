package org.redfishignition.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An in-process Redfish rack PDU or rack ATS: real HTTP on loopback, loads
 * that add up, breakers that trip, sources that fail over, and a
 * fault-injection API. The power sibling of {@link CduSimulator}, sharing
 * its rules (no client code, D-04; loopback; manual clock; request log)
 * but not its equipment.
 *
 * <p><b>Switching is refused over Redfish, on purpose.</b> The tree
 * advertises {@code #Outlet.PowerControl} and {@code #Circuit.BreakerControl}
 * because shipping firmware does, and every action POST answers 501. The
 * driver ships metering first; a simulator that quietly switched outlets
 * would let a write path grow unreviewed behind a test. Tests that need an
 * outlet off use {@link #setOutletRelay(int, boolean)} or the loopback
 * control harness — simulator-only doors, named as such.
 */
public final class PowerSimulator implements AutoCloseable {

    private record Session(String id, String token, String userName, Instant created, Instant expires) { }

    private static final Pattern EXPAND = Pattern.compile("^([.*~])(?:\\(\\$levels=(\\d+)\\))?$");
    private static final int MAX_EXPAND_LEVELS = 4;

    private final PowerSimulatorConfig config;
    private final Clock clock;
    private final PowerPhysics physics;
    private final Faults faults;
    private final RequestLog requests = new RequestLog();
    private final Map<String, Session> sessionsByToken = new ConcurrentHashMap<>();
    private final AtomicInteger sessionSequence = new AtomicInteger();

    private volatile ExpandMode expandMode;
    private volatile Duration sessionTtl;
    private Instant lastPhysicsSync;
    private HttpServer server;
    private ExecutorService executor;
    private PowerControlServer control;

    public PowerSimulator(PowerSimulatorConfig config) {
        this.config = Objects.requireNonNull(config, "config");
        this.clock = config.clock() != null ? config.clock() : Clock.systemUTC();
        this.physics = new PowerPhysics(config);
        this.faults = new Faults(config.latency());
        this.expandMode = config.expandMode();
        this.sessionTtl = config.sessionTtl();
        this.lastPhysicsSync = clock.instant();
    }

    public static PowerSimulator start(PowerSimulatorConfig config) throws IOException {
        PowerSimulator sim = new PowerSimulator(config);
        sim.start();
        return sim;
    }

    public synchronized void start() throws IOException {
        if (server != null) {
            throw new IllegalStateException("simulator already started");
        }
        InetSocketAddress address =
                new InetSocketAddress(InetAddress.getLoopbackAddress(), config.port());
        if (config.tlsKeystore() != null) {
            HttpsServer https = HttpsServer.create(address, 0);
            https.setHttpsConfigurator(new HttpsConfigurator(sslContext()));
            server = https;
        } else {
            server = HttpServer.create(address, 0);
        }
        executor = Executors.newFixedThreadPool(8, runnable -> {
            Thread thread = new Thread(runnable, "power-simulator");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
        if (config.controlEnabled()) {
            control = new PowerControlServer(this);
            control.start(config.controlPort());
        }
    }

    @Override
    public synchronized void close() {
        if (control != null) {
            control.close();
            control = null;
        }
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    public int port() {
        if (server == null) {
            throw new IllegalStateException("simulator not started");
        }
        return server.getAddress().getPort();
    }

    public URI baseUri() {
        return URI.create((config.tlsKeystore() != null ? "https" : "http")
                + "://127.0.0.1:" + port());
    }

    public int controlPort() {
        if (control == null) {
            throw new IllegalStateException("control server not enabled (enableControl / --control-port)");
        }
        return control.port();
    }

    public URI controlBaseUri() {
        return URI.create("http://127.0.0.1:" + controlPort());
    }

    public PowerSimulatorConfig config() { return config; }
    public ExpandMode expandMode() { return expandMode; }
    public RequestLog requests() { return requests; }
    PowerPhysics physics() { return physics; }
    Faults faults() { return faults; }
    Duration sessionTtl() { return sessionTtl; }

    /** The PowerDistribution URI, so tests need not hardcode the collection name. */
    public String unitUri() { return new PowerResources(this).unit(); }

    List<String> sessionIds() {
        pruneExpiredSessions();
        return sessionsByToken.values().stream().map(Session::id).sorted().toList();
    }

    ObjectNode sessionNodeFor(String id) {
        return sessionsByToken.values().stream()
                .filter(s -> s.id().equals(id)).findFirst()
                .map(this::sessionNode).orElseGet(() -> Resources.base(
                        "#Session.v1_7_0.Session", id, "Session " + id,
                        PowerResources.SESSIONS + "/" + id));
    }

    // --- time ----------------------------------------------------------------------

    public synchronized void advance(Duration duration) {
        if (clock instanceof ManualClock manual) {
            manual.advance(duration);
            syncPhysics();
        } else {
            syncPhysics();
            physics.advance(duration);
        }
    }

    private synchronized void syncPhysics() {
        Instant now = clock.instant();
        Duration delta = Duration.between(lastPhysicsSync, now);
        if (!delta.isNegative() && !delta.isZero()) {
            physics.advance(delta);
        }
        lastPhysicsSync = now;
    }

    // --- load and fault injection ------------------------------------------------------

    /** Scale every unforced outlet load (1.0 = the fixture operating point). */
    public void setLoadScale(double scale) { physics.setLoadScale(scale); }

    /** Pin one outlet to exact watts; {@code null} returns it to its profile. */
    public void setOutletWatts(int outletId, Double watts) {
        physics.outlet(outletId).forcedWatts = watts;
    }

    /**
     * Simulator-only relay door for tests. Not a Redfish write and not a
     * preview of one: the Redfish action stays 501 (class javadoc).
     */
    public void setOutletRelay(int outletId, boolean on) {
        physics.outlet(outletId).relayOn = on;
    }

    public void tripBreaker(String branchId) {
        physics.branch(branchId);
        physics.breakerStates.put(branchId, "Tripped");
    }

    public void openBreaker(String branchId) {
        physics.branch(branchId);
        physics.breakerStates.put(branchId, "Off");
    }

    public void resetBreaker(String branchId) {
        physics.branch(branchId);
        physics.breakerStates.remove(branchId);
    }

    /**
     * Drive a branch past its breaker: pin its first outlet so the branch
     * sits near {@code percent} of rating, then let the threshold decide.
     * Above 130% the breaker trips at the next sync; 85-130% warns.
     */
    public synchronized void setBranchLoadPercent(String branchId, double percent) {
        PowerPhysics.Branch branch = physics.branch(branchId);
        syncPhysics();
        List<PowerPhysics.Outlet> outlets = physics.branchOutlets(branchId);
        PowerPhysics.Outlet first = outlets.get(0);
        double others = outlets.stream().skip(1).mapToDouble(physics::outletWatts).sum();
        double volts = physics.phaseVolts(branch.phase());
        double targetWatts = percent / 100.0 * branch.ratedAmps() * volts * first.powerFactor;
        first.relayOn = true;
        first.forcedWatts = Math.max(0.0, targetWatts - others);
        physics.advance(Duration.ZERO); // threshold check, no time passes
    }

    /** Source loss / return. On an ATS this runs the transfer state machine. */
    public synchronized void setSourcePresent(String sourceId, boolean present) {
        syncPhysics();
        physics.setSourcePresent(sourceId, present);
    }

    /** Voltage sag or swell on a source (0.9 = 207 V). Loads are constant-power. */
    public void setSourceVoltageFactor(String sourceId, double factor) {
        physics.source(sourceId).voltageFactor = factor;
    }

    public void setRetransferEnabled(boolean enabled) { physics.retransferEnabled = enabled; }
    public void setAutoTransferEnabled(boolean enabled) { physics.autoTransferEnabled = enabled; }
    public String activeSourceId() { return physics.activeSourceId(); }
    public int transferCount() { return physics.transferCount(); }

    public void setSensorNull(String sensorId, boolean nullReading) {
        requireEnvSensor(sensorId);
        if (nullReading) { physics.nullSensors.add(sensorId); }
        else { physics.nullSensors.remove(sensorId); }
    }

    public void setSensorAbsent(String sensorId, boolean absent) {
        requireEnvSensor(sensorId);
        if (absent) { physics.absentSensors.add(sensorId); }
        else { physics.absentSensors.remove(sensorId); }
    }

    private static void requireEnvSensor(String sensorId) {
        if (!PowerResources.ENV_SENSORS.contains(sensorId)) {
            throw new IllegalArgumentException("no environmental sensor " + sensorId);
        }
    }

    public void setLatency(Duration latency) { faults.globalLatency = Objects.requireNonNull(latency); }
    public void setLatency(String uri, Duration latency) { faults.latencyByUri.put(uri, latency); }
    public void clearLatency(String uri) { faults.latencyByUri.remove(uri); }
    public void setError(String uri, int status) { faults.errorByUri.put(uri, status); }
    public void clearError(String uri) { faults.errorByUri.remove(uri); }
    public void failNext(String uri, int count, int status) {
        faults.failNextByUri.put(uri, new int[]{count, status});
    }

    public void setForce401(String uri, boolean force) {
        if (force) { faults.force401Uris.add(uri); } else { faults.force401Uris.remove(uri); }
    }

    public void setRejectAllTokens(boolean reject) { faults.rejectAllTokens = reject; }
    public void expireAllSessions() { sessionsByToken.clear(); }
    public void setSessionTtl(Duration ttl) { this.sessionTtl = Objects.requireNonNull(ttl); }
    public void setExpandMode(ExpandMode mode) { this.expandMode = Objects.requireNonNull(mode); }

    /**
     * Every fault restored; sessions and the request log kept, energy
     * counters not rewound (a kWh counter that goes backwards is a different
     * fault, and nobody has asked for it yet).
     */
    public synchronized void resetFaults() {
        syncPhysics();
        physics.resetFaults();
        faults.errorByUri.clear();
        faults.failNextByUri.clear();
        faults.force401Uris.clear();
        faults.rejectAllTokens = false;
        faults.latencyByUri.clear();
        faults.globalLatency = config.latency();
    }

    // --- HTTP ---------------------------------------------------------------------------
    // Deliberately the CDU simulator's protocol behaviour (sessions, expand
    // flavours, injected errors), re-stated rather than extracted: the two
    // simulators are test equipment, and a shared server base class is a
    // refactor to do when a third one exists.

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String uri = normalize(exchange.getRequestURI().getPath());
        String query = exchange.getRequestURI().getRawQuery();
        requests.begin();
        int status = 500;
        try {
            Duration latency = faults.latencyFor(uri);
            if (!latency.isZero()) {
                Thread.sleep(latency.toMillis());
            }
            status = dispatch(exchange, method, uri, parseQuery(query));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            status = 500;
        } catch (Exception e) {
            try {
                status = sendError(exchange, 500, "Base.1.18.GeneralError",
                        "Simulator fault: " + e.getClass().getSimpleName());
            } catch (Exception ignored) {
                // Connection already gone; the count still records the attempt.
            }
        } finally {
            requests.end(method, uri, query, status);
            exchange.close();
        }
    }

    private int dispatch(HttpExchange exchange, String method, String uri,
                         Map<String, String> query) throws IOException {
        if (uri.equals("/redfish")) {
            ObjectNode node = Resources.JSON.createObjectNode();
            node.put("v1", "/redfish/v1/");
            return send(exchange, 200, node);
        }
        boolean login = method.equals("POST") && uri.equals(PowerResources.SESSIONS);
        boolean publicRoot = method.equals("GET") && uri.equals(PowerResources.ROOT);
        if (config.authRequired() && !login && !publicRoot && !authenticated(exchange)) {
            return sendError(exchange, 401, "Base.1.18.NoValidSession",
                    "No valid session or credentials");
        }
        if (faults.force401Uris.contains(uri) && !login) {
            return sendError(exchange, 401, "Base.1.18.NoValidSession", "Session rejected");
        }
        Integer forced = faults.errorByUri.get(uri);
        if (forced != null) {
            return sendError(exchange, forced, "Base.1.18.GeneralError", "Injected fault on " + uri);
        }
        int failNext = faults.consumeFailNext(uri);
        if (failNext != 0) {
            return sendError(exchange, failNext, "Base.1.18.GeneralError",
                    "Injected transient fault on " + uri);
        }
        if (login) {
            return createSession(exchange);
        }
        if (uri.startsWith(PowerResources.SESSIONS + "/")) {
            return sessionResource(exchange, method,
                    uri.substring(PowerResources.SESSIONS.length() + 1));
        }
        if (uri.contains("/Actions/")) {
            // Switching, breaker reset and metrics reset alike. Metering
            // first is a product decision; the simulator enforces it so no
            // client path can grow against a door that was left open here.
            return sendError(exchange, 501, "Base.1.18.ActionNotSupported",
                    "Actions are refused by this simulator; metering only");
        }
        if (!method.equals("GET")) {
            return sendError(exchange, 405, "Base.1.18.GeneralError",
                    method + " not supported on " + uri + "; this service is read-only");
        }
        return get(exchange, uri, query);
    }

    private int get(HttpExchange exchange, String uri, Map<String, String> query) throws IOException {
        for (String param : query.keySet()) {
            if (param.startsWith("$") && !param.equals("$expand") && !param.equals("$select")) {
                return sendError(exchange, 501, "Base.1.18.QueryParameterUnsupported",
                        param + " is not supported by this service");
            }
        }
        syncPhysics();
        Map<String, Supplier<ObjectNode>> routes = new PowerResources(this).routes();
        Supplier<ObjectNode> route = routes.get(uri);
        if (route == null) {
            return sendError(exchange, 404, "Base.1.18.ResourceMissingAtURI",
                    "No resource at " + uri);
        }
        ObjectNode node = route.get();
        if (query.containsKey("only")) {
            JsonNode members = node.get("Members");
            if (members == null || members.size() != 1) {
                return sendError(exchange, 400, "Base.1.18.QueryParameterValueError",
                        "only requires a collection with exactly one member");
            }
            node = routes.get(members.get(0).get("@odata.id").asText()).get();
        }
        if (query.containsKey("$expand")) {
            if (expandMode == ExpandMode.NOT_SUPPORTED_501) {
                return sendError(exchange, 501, "Base.1.18.QueryParameterUnsupported",
                        "$expand is not supported by this service");
            }
            if (expandMode == ExpandMode.SUPPORTED) {
                Matcher m = EXPAND.matcher(query.get("$expand"));
                if (!m.matches()) {
                    return sendError(exchange, 400, "Base.1.18.QueryParameterValueError",
                            "Unsupported $expand value: " + query.get("$expand"));
                }
                int levels = m.group(2) == null ? 1
                        : Math.min(Integer.parseInt(m.group(2)), MAX_EXPAND_LEVELS);
                expand(node, m.group(1), levels, routes);
            }
            // SILENTLY_IGNORED: plain resource, HTTP 200, no apology.
        }
        if (query.containsKey("$select")) {
            node = select(node, query.get("$select"));
        }
        return send(exchange, 200, node);
    }

    private void expand(ObjectNode node, String kind, int levels,
                        Map<String, Supplier<ObjectNode>> routes) {
        if (levels <= 0) {
            return;
        }
        List<String> fields = new ArrayList<>();
        node.fieldNames().forEachRemaining(fields::add);
        for (String field : fields) {
            if (kind.equals(".") && field.equals("Links")) {
                continue;
            }
            if (kind.equals("~") && !field.equals("Links")) {
                continue;
            }
            JsonNode value = node.get(field);
            if (value.isObject()) {
                ObjectNode expanded = expandLink((ObjectNode) value, kind, levels, routes);
                if (expanded != null) {
                    node.set(field, expanded);
                } else {
                    expand((ObjectNode) value, kind.equals("~") ? "*" : kind, levels, routes);
                }
            } else if (value.isArray()) {
                ArrayNode array = (ArrayNode) value;
                for (int i = 0; i < array.size(); i++) {
                    JsonNode element = array.get(i);
                    if (element.isObject()) {
                        ObjectNode expanded = expandLink((ObjectNode) element, kind, levels, routes);
                        if (expanded != null) {
                            array.set(i, expanded);
                        } else {
                            expand((ObjectNode) element, kind, levels, routes);
                        }
                    }
                }
            }
        }
    }

    private ObjectNode expandLink(ObjectNode value, String kind, int levels,
                                  Map<String, Supplier<ObjectNode>> routes) {
        if (value.size() != 1 || !value.has("@odata.id")) {
            return null;
        }
        Supplier<ObjectNode> target = routes.get(value.get("@odata.id").asText());
        if (target == null) {
            return null;
        }
        ObjectNode node = target.get();
        expand(node, kind, levels - 1, routes);
        return node;
    }

    private static ObjectNode select(ObjectNode node, String select) {
        ObjectNode out = Resources.JSON.createObjectNode();
        for (String keep : List.of("@odata.type", "@odata.id", "Id")) {
            if (node.has(keep)) {
                out.set(keep, node.get(keep));
            }
        }
        for (String field : select.split(",")) {
            String name = field.trim();
            if (node.has(name)) {
                out.set(name, node.get(name));
            }
        }
        return out;
    }

    // --- sessions ------------------------------------------------------------------------

    private boolean authenticated(HttpExchange exchange) {
        String token = exchange.getRequestHeaders().getFirst("X-Auth-Token");
        if (token != null && !faults.rejectAllTokens) {
            pruneExpiredSessions();
            if (sessionsByToken.containsKey(token)) {
                return true;
            }
        }
        if (config.basicAuthEnabled()) {
            String header = exchange.getRequestHeaders().getFirst("Authorization");
            if (header != null && header.startsWith("Basic ")) {
                String decoded = new String(
                        Base64.getDecoder().decode(header.substring(6)), StandardCharsets.UTF_8);
                return decoded.equals(config.username() + ":" + config.password());
            }
        }
        return false;
    }

    private int createSession(HttpExchange exchange) throws IOException {
        JsonNode body = readBody(exchange);
        String user = body.path("UserName").asText("");
        String supplied = body.path("Password").asText("");
        if (!user.equals(config.username()) || !supplied.equals(config.password())) {
            return sendError(exchange, 401, "Base.1.18.NoValidSession", "Invalid credentials");
        }
        Instant now = clock.instant();
        Session session = new Session(String.valueOf(sessionSequence.incrementAndGet()),
                UUID.randomUUID().toString(), user, now, now.plus(sessionTtl));
        sessionsByToken.put(session.token(), session);
        exchange.getResponseHeaders().set("X-Auth-Token", session.token());
        exchange.getResponseHeaders().set("Location", PowerResources.SESSIONS + "/" + session.id());
        return send(exchange, 201, sessionNode(session));
    }

    private int sessionResource(HttpExchange exchange, String method, String id) throws IOException {
        pruneExpiredSessions();
        Session session = sessionsByToken.values().stream()
                .filter(s -> s.id().equals(id)).findFirst().orElse(null);
        if (session == null) {
            return sendError(exchange, 404, "Base.1.18.ResourceMissingAtURI", "No session " + id);
        }
        if (method.equals("DELETE")) {
            sessionsByToken.remove(session.token());
            exchange.sendResponseHeaders(204, -1);
            return 204;
        }
        if (method.equals("GET")) {
            return send(exchange, 200, sessionNode(session));
        }
        return sendError(exchange, 405, "Base.1.18.GeneralError", method + " not supported here");
    }

    private ObjectNode sessionNode(Session session) {
        ObjectNode node = Resources.base("#Session.v1_7_0.Session", session.id(),
                "Session " + session.id(), PowerResources.SESSIONS + "/" + session.id());
        node.put("UserName", session.userName());
        node.put("CreatedTime", session.created().toString());
        return node;
    }

    private void pruneExpiredSessions() {
        Instant now = clock.instant();
        sessionsByToken.values().removeIf(s -> !now.isBefore(s.expires()));
    }

    // --- plumbing ---------------------------------------------------------------------------

    private SSLContext sslContext() throws IOException {
        try {
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            char[] storePass = config.tlsKeystorePassword();
            try (InputStream in = Files.newInputStream(config.tlsKeystore())) {
                keyStore.load(in, storePass);
            }
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(keyStore, storePass);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys.getKeyManagers(), null, null);
            return context;
        } catch (Exception e) {
            throw new IOException("cannot load TLS keystore " + config.tlsKeystore(), e);
        }
    }

    private static String normalize(String path) {
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> query = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return query;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            query.put(URLDecoder.decode(key, StandardCharsets.UTF_8),
                    URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return query;
    }

    private static JsonNode readBody(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readAllBytes();
        if (bytes.length == 0) {
            return Resources.JSON.createObjectNode();
        }
        try {
            return Resources.JSON.readTree(bytes);
        } catch (IOException e) {
            return Resources.JSON.createObjectNode();
        }
    }

    static int send(HttpExchange exchange, int status, JsonNode body) throws IOException {
        byte[] bytes = Resources.JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("OData-Version", "4.0");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
        return status;
    }

    private static int sendError(HttpExchange exchange, int status, String code, String message)
            throws IOException {
        ObjectNode body = Resources.JSON.createObjectNode();
        ObjectNode error = body.putObject("error");
        error.put("code", code);
        error.put("message", message);
        ObjectNode extended = error.putArray("@Message.ExtendedInfo").addObject();
        extended.put("@odata.type", "#Message.v1_1_2.Message");
        extended.put("MessageId", code);
        extended.put("Message", message);
        extended.put("Severity", status >= 500 ? "Critical" : "Warning");
        extended.put("Resolution", "None");
        if (status == 401) {
            exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"Redfish\"");
        }
        return send(exchange, status, body);
    }
}
