package org.redfishignition.simulator;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Opt-in fault controls for a live gate, on their own plain-HTTP loopback
 * port — deliberately not routes on the Redfish server. A 500 ms latency
 * fault, a session-table wipe, TLS or an injected 401 must never lock the
 * operator out of the controls that clear them, and control traffic must
 * never pollute the Redfish request log that coalescing is proven from.
 *
 * <p>Off unless {@link SimulatorConfig.Builder#enableControl(int)} is
 * called ({@code Main --control-port}). Unauthenticated; loopback plus
 * explicit opt-in is the boundary, same as the simulator's test
 * credentials. POST injects, DELETE on the same path restores, every
 * mutation answers with the full state.
 *
 * <pre>
 *   GET    /control/state
 *   GET    /control/requests                 Redfish request log (control not counted)
 *   POST   /control/requests/reset
 *   POST   /control/leak/{detector}?state=Critical|Warning     DELETE restores OK
 *   POST   /control/blind-detector/{detector}?state=Absent|Unavailable
 *   POST   /control/secondary-offline                          DELETE restores
 *   POST   /control/pump-fail/{id}                             DELETE restores
 *   POST   /control/latency?ms=500       DELETE restores the startup latency
 *   POST   /control/sessions/wipe        one-shot: tokens gone, fresh login works
 *   POST   /control/reset                every fault restored; sessions and
 *                                        request log untouched, physics not rewound
 * </pre>
 */
final class ControlServer {

    private final CduSimulator sim;
    private HttpServer server;
    private ExecutorService executor;

    ControlServer(CduSimulator sim) {
        this.sim = sim;
    }

    void start(int port) throws IOException {
        server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        executor = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "cdu-simulator-control");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(executor);
        server.createContext("/control", this::handle);
        server.start();
    }

    void close() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    int port() {
        if (server == null) {
            throw new IllegalStateException("control server not started");
        }
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if (path.length() > 1 && path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
            exchange.getRequestBody().readAllBytes();
            route(exchange, method, path, query);
        } catch (IllegalArgumentException e) {
            send(exchange, 400, error(e.getMessage()));
        } finally {
            exchange.close();
        }
    }

    private void route(HttpExchange exchange, String method, String path,
                       Map<String, String> query) throws IOException {
        String[] parts = path.split("/"); // "", "control", ...
        if (parts.length < 3) {
            send(exchange, 404, error("no control route " + path));
            return;
        }
        switch (parts[2]) {
            case "state" -> {
                if (require(exchange, method, "GET")) send(exchange, 200, state());
            }
            case "requests" -> {
                if (parts.length == 4 && parts[3].equals("reset")) {
                    if (require(exchange, method, "POST")) {
                        sim.requests().reset();
                        send(exchange, 200, requests());
                    }
                } else if (require(exchange, method, "GET")) {
                    send(exchange, 200, requests());
                }
            }
            case "leak" -> detector(exchange, method, parts, query,
                    "Critical", "Critical", "Warning");
            case "blind-detector" -> detector(exchange, method, parts, query,
                    "Absent", "Absent", "Unavailable");
            case "secondary-offline" -> {
                if (method.equals("POST")) {
                    sim.setSecondaryOffline(true);
                    send(exchange, 200, state());
                } else if (method.equals("DELETE")) {
                    sim.setSecondaryOffline(false);
                    send(exchange, 200, state());
                } else {
                    send(exchange, 405, error(method + " not supported here"));
                }
            }
            case "pump-fail" -> {
                if (parts.length != 4) {
                    throw new IllegalArgumentException("pump-fail needs a pump id");
                }
                int id;
                try {
                    id = Integer.parseInt(parts[3]);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("bad pump id " + parts[3]);
                }
                if (method.equals("POST")) {
                    sim.failPump(id);
                    send(exchange, 200, state());
                } else if (method.equals("DELETE")) {
                    sim.restorePump(id);
                    send(exchange, 200, state());
                } else {
                    send(exchange, 405, error(method + " not supported here"));
                }
            }
            case "latency" -> {
                if (method.equals("POST")) {
                    String ms = query.get("ms");
                    if (ms == null) {
                        throw new IllegalArgumentException("latency needs ?ms=");
                    }
                    long value;
                    try {
                        value = Long.parseLong(ms);
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("bad ms " + ms);
                    }
                    if (value < 0 || value > 60_000) {
                        throw new IllegalArgumentException("ms out of range 0..60000: " + value);
                    }
                    sim.setLatency(Duration.ofMillis(value));
                    send(exchange, 200, state());
                } else if (method.equals("DELETE")) {
                    sim.setLatency(sim.config().latency());
                    send(exchange, 200, state());
                } else {
                    send(exchange, 405, error(method + " not supported here"));
                }
            }
            case "sessions" -> {
                if (parts.length == 4 && parts[3].equals("wipe")
                        && require(exchange, method, "POST")) {
                    sim.expireAllSessions();
                    send(exchange, 200, state());
                } else if (parts.length != 4 || !parts[3].equals("wipe")) {
                    send(exchange, 404, error("no control route " + path));
                }
            }
            case "reset" -> {
                if (require(exchange, method, "POST")) {
                    sim.resetFaults();
                    send(exchange, 200, state());
                }
            }
            default -> send(exchange, 404, error("no control route " + path));
        }
    }

    private void detector(HttpExchange exchange, String method, String[] parts,
                          Map<String, String> query, String defaultState,
                          String... allowed) throws IOException {
        if (parts.length != 4) {
            throw new IllegalArgumentException(parts[2] + " needs a detector id");
        }
        String id = URLDecoder.decode(parts[3], StandardCharsets.UTF_8);
        if (method.equals("POST")) {
            String state = query.getOrDefault("state", defaultState);
            if (!java.util.List.of(allowed).contains(state)) {
                throw new IllegalArgumentException(
                        parts[2] + " state must be one of " + java.util.List.of(allowed) + ", got " + state);
            }
            sim.setDetectorState(id, state); // unknown detector: 400 by name
            send(exchange, 200, state());
        } else if (method.equals("DELETE")) {
            sim.clearLeak(id);
            send(exchange, 200, state());
        } else {
            send(exchange, 405, error(method + " not supported here"));
        }
    }

    private ObjectNode state() {
        Faults faults = sim.faults();
        ObjectNode node = Resources.JSON.createObjectNode();
        ObjectNode detectors = node.putObject("detectors");
        Resources.DETECTORS.forEach(d -> detectors.put(d.id(), faults.detectorState(d.id())));
        node.put("secondaryOffline", faults.secondaryOffline);
        node.put("primaryOffline", faults.primaryOffline);
        ArrayNode pumps = node.putArray("pumps");
        sim.snapshot().pumps().forEach(p -> {
            ObjectNode pump = pumps.addObject();
            pump.put("id", p.id());
            pump.put("failed", p.failed());
            pump.put("running", p.running());
        });
        node.put("latencyMs", faults.globalLatency.toMillis());
        node.put("startupLatencyMs", sim.config().latency().toMillis());
        node.put("sessions", sim.sessionIds().size());
        ArrayNode nulls = node.putArray("nullSensors");
        faults.nullSensors.stream().sorted().forEach(nulls::add);
        ArrayNode absent = node.putArray("absentSensors");
        faults.absentSensors.stream().sorted().forEach(absent::add);
        return node;
    }

    private ObjectNode requests() {
        ObjectNode node = Resources.JSON.createObjectNode();
        node.put("total", sim.requests().total());
        node.put("peakConcurrency", sim.requests().peakConcurrency());
        ObjectNode byUri = node.putObject("byUri");
        sim.requests().countsByUri().forEach(byUri::put);
        return node;
    }

    private static boolean require(HttpExchange exchange, String method, String wanted)
            throws IOException {
        if (method.equals(wanted)) {
            return true;
        }
        send(exchange, 405, error(method + " not supported here, use " + wanted));
        return false;
    }

    private static ObjectNode error(String message) {
        ObjectNode node = Resources.JSON.createObjectNode();
        node.put("error", message);
        return node;
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> query = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return query;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            query.put(URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(eq < 0 ? "" : pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return query;
    }

    private static void send(HttpExchange exchange, int status, ObjectNode body) throws IOException {
        byte[] bytes = Resources.JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
