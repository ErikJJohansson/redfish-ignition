package org.redfishignition.core.testutil;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-test stub Redfish service: JDK HttpServer on loopback serving a
 * fixture tree, with scripted sessions, faults, delays, ETags and the
 * three {@code $expand} behaviours real stacks exhibit (honoured,
 * silently ignored, refused). Request counts are asserted here, at the
 * server, never inferred from client state.
 *
 * <p>Deliberately not the cdu-simulator: core tests must not depend on a
 * sibling module's schedule, and the simulator must not share code with
 * the client (decision D-04).
 */
public final class StubRedfishServer implements AutoCloseable {

    public enum ExpandMode {HONOR, IGNORE, REJECT_501}

    public static final String USERNAME = "monitor";
    public static final String FAKE_PASSWORD = "fake-test-password-not-real";

    private record Fault(int status, String body) {
    }

    private final ObjectMapper mapper = Fixtures.mapper();
    private final Map<String, JsonNode> tree = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();
    private final List<String> queries = new ArrayList<>();
    private final Set<String> tokens = ConcurrentHashMap.newKeySet();
    private final Map<String, String> sessionUris = new ConcurrentHashMap<>(); // uri -> token
    private final Map<String, Queue<Fault>> queuedFaults = new ConcurrentHashMap<>();
    private final Map<String, Fault> stickyFaults = new ConcurrentHashMap<>();
    private final Map<String, Long> delays = new ConcurrentHashMap<>();
    private final Map<String, String> etags = new ConcurrentHashMap<>();
    private final Map<String, JsonNode> patchBodies = new ConcurrentHashMap<>();
    private final AtomicInteger tokenSequence = new AtomicInteger();
    private final AtomicInteger currentConcurrency = new AtomicInteger();
    private final AtomicInteger peakConcurrency = new AtomicInteger();

    private HttpServer server;
    private ExecutorService executor;
    private volatile boolean sessionsEnabled = true;
    private volatile boolean requireAuth = true;
    private volatile ExpandMode expandMode = ExpandMode.IGNORE;
    private final Set<String> expandOmits = ConcurrentHashMap.newKeySet();
    private volatile String sessionsPath = "/redfish/v1/SessionService/Sessions";
    private volatile String lastAuthHeaderName;

    public StubRedfishServer(Map<String, JsonNode> tree) {
        this.tree.putAll(tree);
    }

    public StubRedfishServer start() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
        return this;
    }

    public URI baseUri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    // ---- scripting ----------------------------------------------------------

    public void sessionsEnabled(boolean enabled) { this.sessionsEnabled = enabled; }
    public void requireAuth(boolean required) { this.requireAuth = required; }
    public void expandMode(ExpandMode mode) { this.expandMode = mode; }

    /** Members a partial $expand leaves bare, however honoured it claims to be. */
    public void expandOmits(String... paths) { expandOmits.addAll(List.of(paths)); }
    public void sessionsPath(String path) { this.sessionsPath = path; }
    public Map<String, JsonNode> tree() { return tree; }
    public void put(String path, JsonNode body) { tree.put(path, body); }
    public void remove(String path) { tree.remove(path); }
    public void expireAllSessions() { tokens.clear(); sessionUris.clear(); }
    public void delay(String path, long millis) { delays.put(path, millis); }
    public void etag(String path, String etag) { etags.put(path, etag); }
    public void clearFault(String path) { stickyFaults.remove(path); queuedFaults.remove(path); }

    public void failWith(String path, int status) {
        stickyFaults.put(path, new Fault(status, null));
    }

    public void failWith(String path, int status, String bodyJson) {
        stickyFaults.put(path, new Fault(status, bodyJson));
    }

    public void failTimes(String path, int status, int times) {
        Queue<Fault> queue = queuedFaults.computeIfAbsent(path, k -> new ConcurrentLinkedQueue<>());
        for (int i = 0; i < times; i++) {
            queue.add(new Fault(status, null));
        }
    }

    // ---- assertions -----------------------------------------------------------

    public int count(String method, String path) {
        AtomicInteger count = counts.get(method + " " + path);
        return count == null ? 0 : count.get();
    }

    public int gets(String path) {
        return count("GET", path);
    }

    public int totalRequests() {
        return counts.values().stream().mapToInt(AtomicInteger::get).sum();
    }

    public synchronized long queriesContaining(String fragment) {
        return queries.stream().filter(q -> q.contains(fragment)).count();
    }

    public int peakConcurrency() {
        return peakConcurrency.get();
    }

    public String lastAuthHeaderName() {
        return lastAuthHeaderName;
    }

    /** Last PATCH body sent to a path, for setpoint-write assertions. */
    public JsonNode lastPatch(String path) {
        return patchBodies.get(path);
    }

    public void resetCounts() {
        counts.clear();
        synchronized (this) {
            queries.clear();
        }
        peakConcurrency.set(0);
    }

    // ---- handling ---------------------------------------------------------------

    private void handle(HttpExchange exchange) throws IOException {
        int now = currentConcurrency.incrementAndGet();
        peakConcurrency.accumulateAndGet(now, Math::max);
        try {
            route(exchange);
        } finally {
            currentConcurrency.decrementAndGet();
            exchange.close();
        }
    }

    private void route(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = stripTrailingSlash(exchange.getRequestURI().getPath());
        String query = exchange.getRequestURI().getRawQuery();
        counts.computeIfAbsent(method + " " + path, k -> new AtomicInteger()).incrementAndGet();
        if (query != null) {
            synchronized (this) {
                queries.add(path + "?" + query);
            }
        }
        Long delay = delays.getOrDefault(path, delays.get("*"));
        if (delay != null && delay > 0) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] requestBody = exchange.getRequestBody().readAllBytes();

        if (method.equals("POST") && path.equals(sessionsPath)) {
            createSession(exchange, requestBody);
            return;
        }
        if (method.equals("DELETE") && sessionUris.containsKey(path)) {
            tokens.remove(sessionUris.remove(path));
            respond(exchange, 204, null);
            return;
        }
        boolean rootGet = method.equals("GET") && path.equals("/redfish/v1");
        if (requireAuth && !rootGet && !authenticated(exchange)) {
            respond(exchange, 401, errorBody("Base.1.18.NoValidSession",
                    "There is no valid session established with the implementation."));
            return;
        }
        Queue<Fault> queue = queuedFaults.get(path);
        Fault fault = queue == null ? null : queue.poll();
        if (fault == null) {
            fault = stickyFaults.get(path);
        }
        if (fault != null) {
            respond(exchange, fault.status(),
                    fault.body() != null ? fault.body()
                            : errorBody("Base.1.18.GeneralError", "scripted fault"));
            return;
        }
        // Query-specific entries first, so paging fixtures can live at
        // "/redfish/v1/Chassis?skip=1" beside the plain collection.
        JsonNode body = query == null ? null : tree.get(path + "?" + query);
        if (body == null) {
            body = tree.get(path);
        }
        if (body == null) {
            respond(exchange, 404, errorBody("Base.1.18.InvalidObject",
                    "The requested resource does not exist."));
            return;
        }
        if (method.equals("PATCH")) {
            // Partial-update merge, the way a setpoint PATCH lands: object
            // fields merge recursively, scalars replace. The merged resource
            // is what the next GET (the writer's read-back) sees.
            JsonNode patch = requestBody.length == 0 ? null : mapper.readTree(requestBody);
            if (patch == null || !patch.isObject() || !body.isObject()) {
                respond(exchange, 400, errorBody("Base.1.18.MalformedJSON",
                        "PATCH body must be a JSON object"));
                return;
            }
            patchBodies.put(path, patch);
            ObjectNode merged = body.deepCopy();
            merge(merged, (ObjectNode) patch);
            tree.put(path, merged);
            respond(exchange, 200, mapper.writeValueAsString(merged));
            return;
        }
        if (query != null && query.contains("$expand")) {
            if (expandMode == ExpandMode.REJECT_501) {
                respond(exchange, 501, errorBody("Base.1.18.QueryParameterUnsupported",
                        "Querying is not supported by the implementation."));
                return;
            }
            if (expandMode == ExpandMode.HONOR) {
                body = expanded(body);
            }
            // IGNORE: answer as if the parameter was never sent, like a
            // depressing number of real stacks.
        }
        String etag = etags.get(path);
        if (etag != null) {
            if (etag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                respond(exchange, 304, null);
                return;
            }
            exchange.getResponseHeaders().set("ETag", etag);
        }
        respond(exchange, 200, mapper.writeValueAsString(body));
    }

    private static void merge(ObjectNode target, ObjectNode patch) {
        patch.fields().forEachRemaining(entry -> {
            JsonNode existing = target.get(entry.getKey());
            if (existing != null && existing.isObject() && entry.getValue().isObject()) {
                merge((ObjectNode) existing, (ObjectNode) entry.getValue());
            } else {
                target.set(entry.getKey(), entry.getValue().deepCopy());
            }
        });
    }

    private JsonNode expanded(JsonNode collection) {
        JsonNode copy = collection.deepCopy();
        JsonNode members = copy.get("Members");
        if (members != null && members.isArray() && copy.isObject()) {
            ArrayNode inlined = mapper.createArrayNode();
            for (JsonNode member : members) {
                JsonNode id = member.get("@odata.id");
                JsonNode full = id == null || expandOmits.contains(id.asText())
                        ? null : tree.get(id.asText());
                inlined.add(full == null ? member : full.deepCopy());
            }
            ((ObjectNode) copy).set("Members", inlined);
        }
        return copy;
    }

    private void createSession(HttpExchange exchange, byte[] requestBody) throws IOException {
        if (!sessionsEnabled) {
            respond(exchange, 404, errorBody("Base.1.18.InvalidObject", "no sessions here"));
            return;
        }
        JsonNode body = requestBody.length == 0 ? null : mapper.readTree(requestBody);
        String user = body == null ? null : text(body, "UserName");
        String pass = body == null ? null : text(body, "Password");
        if (!USERNAME.equals(user) || !FAKE_PASSWORD.equals(pass)) {
            respond(exchange, 401, errorBody("Base.1.18.NoValidSession", "invalid credentials"));
            return;
        }
        int n = tokenSequence.incrementAndGet();
        String token = "stub-session-token-" + n;
        String uri = sessionsPath + "/" + n;
        tokens.add(token);
        sessionUris.put(uri, token);
        exchange.getResponseHeaders().set("X-Auth-Token", token);
        exchange.getResponseHeaders().set("Location", uri);
        ObjectNode session = mapper.createObjectNode();
        session.put("@odata.type", "#Session.v1_6_0.Session");
        session.put("Id", String.valueOf(n));
        session.put("UserName", user);
        session.put("@odata.id", uri);
        respond(exchange, 201, mapper.writeValueAsString(session));
    }

    private boolean authenticated(HttpExchange exchange) {
        String token = exchange.getRequestHeaders().getFirst("X-Auth-Token");
        if (token != null && tokens.contains(token)) {
            lastAuthHeaderName = "X-Auth-Token";
            return true;
        }
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (authorization != null && authorization.startsWith("Basic ")) {
            String decoded = new String(Base64.getDecoder()
                    .decode(authorization.substring("Basic ".length())), StandardCharsets.UTF_8);
            if (decoded.equals(USERNAME + ":" + FAKE_PASSWORD)) {
                lastAuthHeaderName = "Authorization";
                return true;
            }
        }
        return false;
    }

    private String errorBody(String code, String message) throws IOException {
        ObjectNode root = mapper.createObjectNode();
        ObjectNode error = root.putObject("error");
        error.put("code", code);
        error.put("message", message);
        ArrayNode info = error.putArray("@Message.ExtendedInfo");
        ObjectNode entry = info.addObject();
        entry.put("MessageId", code);
        entry.put("Message", message);
        entry.put("Severity", "Critical");
        entry.put("Resolution", "None");
        return mapper.writeValueAsString(root);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static String stripTrailingSlash(String path) {
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        if (body == null) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Override
    public void close() {
        if (server != null) {
            server.stop(0);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }
}
