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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleConsumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An in-process Redfish CDU: real HTTP on loopback, dynamic physics, and a
 * fault-injection API for tests. Embed it, point the client at
 * {@link #baseUri()}, break things on purpose, assert what the client does
 * and what it asked for ({@link #requests()}).
 *
 * <pre>{@code
 * ManualClock clock = new ManualClock();
 * try (CduSimulator sim = CduSimulator.start(SimulatorConfig.builder().clock(clock).build())) {
 *     // client talks to sim.baseUri(), logs in as operator / sim-password
 *     sim.failPump(1);
 *     sim.advance(Duration.ofMinutes(2));   // spare pump has taken over
 * }
 * }</pre>
 *
 * <p>Shares no model code with the client, on purpose (design D-04): a
 * simulator built from the client's classes proves only self-agreement.
 * Loopback only, test credentials only, and it runs inside tests or a
 * manual {@link Main} session — never left running as a service.
 */
public final class CduSimulator implements AutoCloseable {

    private record Session(String id, String token, String userName, Instant created, Instant expires) {
    }

    private static final Pattern EXPAND = Pattern.compile("^([.*~])(?:\\(\\$levels=(\\d+)\\))?$");
    private static final Set<String> DETECTOR_STATES =
            Set.of("OK", "Warning", "Critical", "Unavailable", "Absent");
    private static final int MAX_EXPAND_LEVELS = 4;

    private final SimulatorConfig config;
    private final Clock clock;
    private final CduPhysics physics;
    private final Faults faults;
    private final RequestLog requests = new RequestLog();
    private final Map<String, Session> sessionsByToken = new ConcurrentHashMap<>();
    private final AtomicInteger sessionSequence = new AtomicInteger();

    private volatile Layout layout;
    private volatile ExpandMode expandMode;
    private volatile Duration sessionTtl;
    private Instant lastPhysicsSync;
    private HttpServer server;
    private ExecutorService executor;
    private ControlServer control;

    public CduSimulator(SimulatorConfig config) {
        this.config = Objects.requireNonNull(config, "config");
        this.clock = config.clock() != null ? config.clock() : Clock.systemUTC();
        this.physics = new CduPhysics(config);
        this.faults = new Faults(config.latency());
        this.layout = config.layout();
        this.expandMode = config.expandMode();
        this.sessionTtl = config.sessionTtl();
        this.lastPhysicsSync = clock.instant();
    }

    public static CduSimulator start(SimulatorConfig config) throws IOException {
        CduSimulator sim = new CduSimulator(config);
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
            Thread thread = new Thread(runnable, "cdu-simulator");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
        if (config.controlEnabled()) {
            control = new ControlServer(this);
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

    /** e.g. {@code http://127.0.0.1:51234} — no trailing path. */
    public URI baseUri() {
        String scheme = config.tlsKeystore() != null ? "https" : "http";
        return URI.create(scheme + "://127.0.0.1:" + port());
    }

    public SimulatorConfig config() { return config; }

    /** Actual control port; throws when control was not explicitly enabled. */
    public int controlPort() {
        if (control == null) {
            throw new IllegalStateException("control server not enabled (enableControl / --control-port)");
        }
        return control.port();
    }

    /** e.g. {@code http://127.0.0.1:8481} — plain HTTP even when Redfish is TLS. */
    public URI controlBaseUri() {
        return URI.create("http://127.0.0.1:" + controlPort());
    }
    public Layout layout() { return layout; }
    public ExpandMode expandMode() { return expandMode; }
    public CduPhysics physics() { return physics; }
    public RequestLog requests() { return requests; }
    Faults faults() { return faults; }
    Duration sessionTtl() { return sessionTtl; }

    boolean expandAdvertised() {
        Boolean override = config.expandAdvertisedOverride();
        return override != null ? override : expandMode != ExpandMode.NOT_SUPPORTED_501;
    }

    List<String> sessionIds() {
        pruneExpiredSessions();
        return sessionsByToken.values().stream().map(Session::id).sorted().toList();
    }

    /** Session resource for the route map, so $expand works on Sessions too. */
    ObjectNode sessionNodeFor(String id) {
        return sessionsByToken.values().stream()
                .filter(s -> s.id().equals(id)).findFirst()
                .map(this::sessionNode).orElseGet(() -> Resources.base(
                        "#Session.v1_7_0.Session", id, "Session " + id, Uris.session(id)));
    }

    // --- time --------------------------------------------------------------------

    /**
     * Move simulated time forward: physics integrates, sessions age. With a
     * {@link ManualClock} this is the only way time passes; with the system
     * clock it jumps the physics ahead of the wall clock (sessions keep
     * wall-clock expiry in that case).
     */
    public synchronized void advance(Duration duration) {
        if (clock instanceof ManualClock manual) {
            manual.advance(duration);
            syncPhysics();
        } else {
            syncPhysics();
            physics.advance(duration);
        }
    }

    /** Current readings, after catching physics up to the clock. */
    public synchronized PhysicsSnapshot snapshot() {
        syncPhysics();
        return physics.snapshot();
    }

    private synchronized void syncPhysics() {
        Instant now = clock.instant();
        Duration delta = Duration.between(lastPhysicsSync, now);
        if (!delta.isNegative() && !delta.isZero()) {
            physics.advance(delta);
        }
        lastPhysicsSync = now;
    }

    // --- load and setpoints (also reachable over PATCH for setpoints) --------------

    public void setHeatLoadKw(double kw) { physics.setHeatLoadKw(kw); }
    public void setSineProfile(double amplitudeKw, Duration period) {
        physics.setSineProfile(amplitudeKw, period);
    }
    public void setSupplySetpointCelsius(double celsius) { physics.setSupplySetpointCelsius(celsius); }
    public void setFlowSetpointLitersPerMinute(double lpm) { physics.setFlowSetpointLitersPerMinute(lpm); }

    // --- fault injection ------------------------------------------------------------

    /** Trip a pump; a healthy spare takes over after a short delay, flow dips first. */
    public void failPump(int id) { physics.failPump(id); }
    public void restorePump(int id) { physics.restorePump(id); }

    /** Detector goes Critical and the reservoir starts draining. */
    public void triggerLeak(String detectorId) { setDetectorState(detectorId, "Critical"); }

    public void setDetectorState(String detectorId, String state) {
        if (Resources.DETECTORS.stream().noneMatch(d -> d.id().equals(detectorId))) {
            throw new IllegalArgumentException("no detector " + detectorId);
        }
        if (!DETECTOR_STATES.contains(state)) {
            throw new IllegalArgumentException("bad DetectorState " + state);
        }
        if ("OK".equals(state)) {
            faults.leakStates.remove(detectorId);
        } else {
            faults.leakStates.put(detectorId, state);
        }
        physics.setLeakActive(faults.anyLeak("Critical") || faults.anyLeak("Warning"));
    }

    public void clearLeak(String detectorId) { setDetectorState(detectorId, "OK"); }

    /** Sensor stays Enabled but publishes {@code Reading: null} (and so does its excerpt). */
    public void setSensorNull(String sensorId, boolean nullReading) {
        requireSensor(sensorId);
        if (nullReading) { faults.nullSensors.add(sensorId); } else { faults.nullSensors.remove(sensorId); }
    }

    /** Sensor reports {@code Status.State: Absent} with a null reading. */
    public void setSensorAbsent(String sensorId, boolean absent) {
        requireSensor(sensorId);
        if (absent) { faults.absentSensors.add(sensorId); } else { faults.absentSensors.remove(sensorId); }
    }

    public void setFilterDirty(boolean dirty) { physics.setFilterDirty(dirty); }

    /** Connector reports UnavailableOffline and nulls every excerpt on it. */
    public void setSecondaryOffline(boolean offline) { faults.secondaryOffline = offline; }
    public void setPrimaryOffline(boolean offline) { faults.primaryOffline = offline; }

    /** BMC-grade slowness: fixed delay on every response, or on one URI. */
    public void setLatency(Duration latency) { faults.globalLatency = Objects.requireNonNull(latency); }
    public void setLatency(String uri, Duration latency) { faults.latencyByUri.put(uri, latency); }
    public void clearLatency(String uri) { faults.latencyByUri.remove(uri); }

    /** Every request to this URI fails with this status until cleared. */
    public void setError(String uri, int status) { faults.errorByUri.put(uri, status); }
    public void clearError(String uri) { faults.errorByUri.remove(uri); }

    /** The next {@code count} requests to this URI fail, then it behaves. */
    public void failNext(String uri, int count, int status) {
        faults.failNextByUri.put(uri, new int[]{count, status});
    }

    /** This URI answers 401 however good the token is. */
    public void setForce401(String uri, boolean force) {
        if (force) { faults.force401Uris.add(uri); } else { faults.force401Uris.remove(uri); }
    }

    /** All session tokens stop working (controller rebooted, session table gone). */
    public void setRejectAllTokens(boolean reject) { faults.rejectAllTokens = reject; }

    public void expireAllSessions() { sessionsByToken.clear(); }
    public void setSessionTtl(Duration ttl) { this.sessionTtl = Objects.requireNonNull(ttl); }

    /**
     * Restore every injected fault at once (detectors, sensors, connectors,
     * pumps, filter, latency, HTTP and auth faults). Sessions survive —
     * a reset must not log the client out — the request log keeps its
     * counts, and physics is not rewound: a drained reservoir stays drained.
     */
    public void resetFaults() {
        faults.nullSensors.clear();
        faults.absentSensors.clear();
        faults.leakStates.clear();
        faults.primaryOffline = false;
        faults.secondaryOffline = false;
        faults.errorByUri.clear();
        faults.failNextByUri.clear();
        faults.force401Uris.clear();
        faults.rejectAllTokens = false;
        faults.latencyByUri.clear();
        faults.globalLatency = config.latency();
        physics.setLeakActive(false);
        physics.setFilterDirty(false);
        for (int id = 1; id <= config.pumpCount(); id++) {
            physics.restorePump(id);
        }
    }

    public void setExpandMode(ExpandMode mode) { this.expandMode = Objects.requireNonNull(mode); }
    public void setLayout(Layout layout) { this.layout = Objects.requireNonNull(layout); }

    private static void requireSensor(String sensorId) {
        if (Resources.SENSORS.stream().noneMatch(d -> d.id().equals(sensorId))) {
            throw new IllegalArgumentException("no sensor " + sensorId);
        }
    }

    // --- HTTP -------------------------------------------------------------------------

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
        boolean login = method.equals("POST") && uri.equals(Uris.SESSIONS);
        boolean publicRoot = method.equals("GET") && uri.equals(Uris.ROOT);
        if (config.authRequired() && !login && !publicRoot && !authenticated(exchange)) {
            return sendError(exchange, 401, "Base.1.18.NoValidSession",
                    "No valid session or credentials");
        }
        if (faults.force401Uris.contains(uri) && !login) {
            return sendError(exchange, 401, "Base.1.18.NoValidSession", "Session rejected");
        }
        Integer forced = faults.errorByUri.get(uri);
        if (forced != null) {
            return sendError(exchange, forced, "Base.1.18.GeneralError",
                    "Injected fault on " + uri);
        }
        int failNext = faults.consumeFailNext(uri);
        if (failNext != 0) {
            return sendError(exchange, failNext, "Base.1.18.GeneralError",
                    "Injected transient fault on " + uri);
        }

        if (login) {
            return createSession(exchange);
        }
        if (uri.startsWith(Uris.SESSIONS + "/")) {
            return sessionResource(exchange, method, uri.substring(Uris.SESSIONS.length() + 1));
        }
        if (method.equals("PATCH") && uri.equals(Uris.SECONDARY) && layout != Layout.CHASSIS_ONLY) {
            return patchSecondary(exchange);
        }
        if (uri.contains("/Actions/")) {
            return sendError(exchange, 501, "Base.1.18.ActionNotSupported",
                    "Actions are not simulated; use the fault-injection API");
        }
        if (!method.equals("GET")) {
            return sendError(exchange, 405, "Base.1.18.GeneralError",
                    method + " not supported on " + uri);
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
        Resources resources = new Resources(this, snapshot());
        Map<String, Supplier<ObjectNode>> routes = resources.routes();
        Supplier<ObjectNode> route = routes.get(uri);
        if (route == null) {
            return sendError(exchange, 404, "Base.1.18.ResourceMissingAtURI",
                    "No resource at " + uri);
        }
        ObjectNode node = route.get();

        if (query.containsKey("only")) {
            if (!config.onlyMemberSupported()) {
                return sendError(exchange, 501, "Base.1.18.QueryParameterUnsupported",
                        "only is not supported by this service");
            }
            JsonNode members = node.get("Members");
            if (members == null || members.size() != 1) {
                return sendError(exchange, 400, "Base.1.18.QueryParameterValueError",
                        "only requires a collection with exactly one member");
            }
            String memberUri = members.get(0).get("@odata.id").asText();
            Supplier<ObjectNode> member = routes.get(memberUri);
            if (member == null) {
                return sendError(exchange, 404, "Base.1.18.ResourceMissingAtURI", memberUri);
            }
            node = member.get();
        }

        if (query.containsKey("excerpt")) {
            if (!config.excerptSupported()) {
                return sendError(exchange, 501, "Base.1.18.QueryParameterUnsupported",
                        "excerpt is not supported by this service");
            }
            // Basic excerpt: identity plus the excerpt objects (anything
            // carrying a Reading or SetPoint). Real services define their
            // own excerpt types; this is enough to test a client asking.
            node = excerptOnly(node);
        } else if (query.containsKey("$expand")) {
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
            // SILENTLY_IGNORED: fall through with the plain resource, HTTP 200.
        }

        if (query.containsKey("$select")) {
            if (!config.selectSupported()) {
                return sendError(exchange, 501, "Base.1.18.QueryParameterUnsupported",
                        "$select is not supported by this service");
            }
            node = select(node, query.get("$select"));
        }
        return send(exchange, 200, node);
    }

    /**
     * Inline navigation links up to {@code levels} deep. {@code .} skips the
     * {@code Links} object, {@code ~} expands only inside it, {@code *} does
     * both — the DSP0266 flavours. A link whose target is not in the tree
     * (an action target, say) stays a link.
     */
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

    private static ObjectNode excerptOnly(ObjectNode node) {
        ObjectNode out = Resources.JSON.createObjectNode();
        node.fields().forEachRemaining(entry -> {
            String name = entry.getKey();
            JsonNode value = entry.getValue();
            if (name.startsWith("@odata.") || name.equals("Id") || name.equals("Name")
                    || (value.isObject() && (value.has("Reading") || value.has("SetPoint")))) {
                out.set(name, value);
            }
        });
        return out;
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

    // --- sessions ---------------------------------------------------------------------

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
        Session session = new Session(
                String.valueOf(sessionSequence.incrementAndGet()),
                UUID.randomUUID().toString(), user, now, now.plus(sessionTtl));
        sessionsByToken.put(session.token(), session);
        exchange.getResponseHeaders().set("X-Auth-Token", session.token());
        exchange.getResponseHeaders().set("Location", Uris.session(session.id()));
        return send(exchange, 201, sessionNode(session));
    }

    private int sessionResource(HttpExchange exchange, String method, String id) throws IOException {
        pruneExpiredSessions();
        Session session = sessionsByToken.values().stream()
                .filter(s -> s.id().equals(id)).findFirst().orElse(null);
        if (session == null) {
            return sendError(exchange, 404, "Base.1.18.ResourceMissingAtURI",
                    "No session " + id);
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
                "Session " + session.id(), Uris.session(session.id()));
        node.put("UserName", session.userName());
        node.put("CreatedTime", session.created().toString());
        return node;
    }

    private void pruneExpiredSessions() {
        Instant now = clock.instant();
        sessionsByToken.values().removeIf(s -> !now.isBefore(s.expires()));
    }

    // --- setpoint writes ----------------------------------------------------------------

    /**
     * PATCH a control excerpt on the secondary connector, the way the schema
     * notes say setpoints are written:
     * {@code {"SupplyTemperatureControlCelsius": {"SetPoint": 30}}}.
     * Range-checked against the published allowable limits; a disabled
     * loop's setpoint is stored but controls nothing. Returns the updated
     * connector so read-back is one round trip, though a careful client
     * will GET anyway.
     */
    private int patchSecondary(HttpExchange exchange) throws IOException {
        record Writable(double min, double max, DoubleConsumer setter) {
        }
        Map<String, Writable> writables = Map.of(
                "SupplyTemperatureControlCelsius",
                new Writable(20, 40, physics::setSupplySetpointCelsius),
                "FlowControlLitersPerMinute",
                new Writable(300, 1800, physics::setFlowSetpointLitersPerMinute),
                "DeltaPressureControlkPa",
                new Writable(80, 350, physics::setDeltaPressureSetpointKpa),
                "DeltaTemperatureControlCelsius",
                new Writable(5, 18, physics::setDeltaTemperatureSetpointCelsius),
                "ReturnTemperatureControlCelsius",
                new Writable(25, 55, physics::setReturnTemperatureSetpointCelsius));
        JsonNode body = readBody(exchange);
        if (!body.isObject() || body.size() == 0) {
            return sendError(exchange, 400, "Base.1.18.PropertyMissing",
                    "PATCH body must name at least one control excerpt");
        }
        List<Runnable> apply = new ArrayList<>();
        var fields = body.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            Writable writable = writables.get(entry.getKey());
            if (writable == null) {
                return sendError(exchange, 400, "Base.1.18.PropertyNotWritable",
                        entry.getKey() + " is not writable on this connector");
            }
            JsonNode setPoint = entry.getValue().get("SetPoint");
            if (setPoint == null || !setPoint.isNumber()) {
                return sendError(exchange, 400, "Base.1.18.PropertyValueTypeError",
                        entry.getKey() + ".SetPoint must be a number");
            }
            double value = setPoint.asDouble();
            if (value < writable.min() || value > writable.max()) {
                return sendError(exchange, 400, "Base.1.18.PropertyValueOutOfRange",
                        entry.getKey() + " SetPoint " + value + " outside "
                                + writable.min() + ".." + writable.max());
            }
            apply.add(() -> writable.setter().accept(value));
        }
        apply.forEach(Runnable::run);
        Resources resources = new Resources(this, snapshot());
        return send(exchange, 200, resources.routes().get(Uris.SECONDARY).get());
    }

    // --- plumbing -------------------------------------------------------------------------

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
        if (path.length() > 1 && path.endsWith("/")) {
            return path.substring(0, path.length() - 1);
        }
        return path;
    }

    private static Map<String, String> parseQuery(String rawQuery) {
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

    private static int send(HttpExchange exchange, int status, JsonNode body) throws IOException {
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
