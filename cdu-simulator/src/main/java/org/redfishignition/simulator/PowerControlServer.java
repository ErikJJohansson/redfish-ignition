package org.redfishignition.simulator;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Opt-in fault controls for a live power gate, on their own plain-HTTP
 * loopback port — same boundary as the CDU {@link ControlServer}: never
 * routes on the Redfish server, unauthenticated, loopback plus explicit
 * opt-in, control traffic never in the Redfish request log.
 *
 * <pre>
 *   GET    /control/state
 *   GET    /control/requests                  POST /control/requests/reset
 *   POST   /control/breaker-trip/{branch}     DELETE resets the breaker
 *   POST   /control/breaker-open/{branch}     DELETE resets the breaker
 *   POST   /control/overcurrent/{branch}?percent=140
 *   POST   /control/outlet-off/{id}           DELETE relay back on (sim-only)
 *   POST   /control/source-loss/{source}      DELETE source returns
 *   POST   /control/sensor-null/{sensor}      DELETE restores
 *   POST   /control/sensor-absent/{sensor}    DELETE restores
 *   POST   /control/latency?ms=500            DELETE restores startup latency
 *   POST   /control/sessions/wipe
 *   POST   /control/reset                     faults restored; log/sessions kept
 * </pre>
 *
 * Outlet-off here is the simulator's own relay door for gate work. It is not
 * Redfish switching, which the simulator refuses (see {@link PowerSimulator}).
 */
final class PowerControlServer {

    private final PowerSimulator sim;
    private HttpServer server;
    private ExecutorService executor;

    PowerControlServer(PowerSimulator sim) { this.sim = sim; }

    void start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        executor = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "power-simulator-control");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(executor);
        server.createContext("/control", this::handle);
        server.start();
    }

    void close() {
        if (server != null) { server.stop(0); server = null; }
        if (executor != null) { executor.shutdownNow(); executor = null; }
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
            Map<String, String> query =
                    PowerSimulator.parseQuery(exchange.getRequestURI().getRawQuery());
            exchange.getRequestBody().readAllBytes();
            route(exchange, method, path, query);
        } catch (IllegalArgumentException e) {
            PowerSimulator.send(exchange, 400, error(String.valueOf(e.getMessage())));
        } finally {
            exchange.close();
        }
    }

    private void route(HttpExchange exchange, String method, String path,
                       Map<String, String> query) throws IOException {
        String[] parts = path.split("/");
        if (parts.length < 3) {
            PowerSimulator.send(exchange, 404, error("no control route " + path));
            return;
        }
        boolean post = method.equals("POST");
        boolean delete = method.equals("DELETE");
        String arg = parts.length > 3 ? parts[3] : null;
        switch (parts[2]) {
            case "state" -> {
                if (method.equals("GET")) { PowerSimulator.send(exchange, 200, state()); return; }
            }
            case "requests" -> {
                if ("reset".equals(arg) && post) {
                    sim.requests().reset();
                    PowerSimulator.send(exchange, 200, requests());
                    return;
                }
                if (arg == null && method.equals("GET")) {
                    PowerSimulator.send(exchange, 200, requests());
                    return;
                }
            }
            case "breaker-trip" -> {
                if (post) { sim.tripBreaker(arg); }
                else if (delete) { sim.resetBreaker(arg); }
                else { break; }
                PowerSimulator.send(exchange, 200, state()); return;
            }
            case "breaker-open" -> {
                if (post) { sim.openBreaker(arg); }
                else if (delete) { sim.resetBreaker(arg); }
                else { break; }
                PowerSimulator.send(exchange, 200, state()); return;
            }
            case "overcurrent" -> {
                if (post) {
                    sim.setBranchLoadPercent(arg,
                            Double.parseDouble(query.getOrDefault("percent", "140")));
                } else if (delete) {
                    sim.resetFaults();
                } else { break; }
                PowerSimulator.send(exchange, 200, state()); return;
            }
            case "outlet-off" -> {
                if (post) { sim.setOutletRelay(Integer.parseInt(arg), false); }
                else if (delete) { sim.setOutletRelay(Integer.parseInt(arg), true); }
                else { break; }
                PowerSimulator.send(exchange, 200, state()); return;
            }
            case "source-loss" -> {
                if (post) { sim.setSourcePresent(arg, false); }
                else if (delete) { sim.setSourcePresent(arg, true); }
                else { break; }
                PowerSimulator.send(exchange, 200, state()); return;
            }
            case "sensor-null" -> {
                if (post || delete) { sim.setSensorNull(arg, post); }
                else { break; }
                PowerSimulator.send(exchange, 200, state()); return;
            }
            case "sensor-absent" -> {
                if (post || delete) { sim.setSensorAbsent(arg, post); }
                else { break; }
                PowerSimulator.send(exchange, 200, state()); return;
            }
            case "latency" -> {
                if (post) {
                    sim.setLatency(Duration.ofMillis(Long.parseLong(query.getOrDefault("ms", "500"))));
                } else if (delete) {
                    sim.setLatency(sim.config().latency());
                } else { break; }
                PowerSimulator.send(exchange, 200, state()); return;
            }
            case "sessions" -> {
                if ("wipe".equals(arg) && post) {
                    sim.expireAllSessions();
                    PowerSimulator.send(exchange, 200, state());
                    return;
                }
            }
            case "reset" -> {
                if (post) {
                    sim.resetFaults();
                    PowerSimulator.send(exchange, 200, state());
                    return;
                }
            }
            default -> { }
        }
        PowerSimulator.send(exchange, 404, error("no control route " + method + " " + path));
    }

    private ObjectNode state() {
        PowerPhysics p = sim.physics();
        ObjectNode node = Resources.JSON.createObjectNode();
        node.put("kind", sim.config().kind().name());
        node.put("unitUri", sim.unitUri());
        node.put("powered", p.powered());
        node.put("totalWatts", Resources.round(p.totalWatts(), 1));
        node.put("totalKwh", Resources.round(p.totalKwh(), 3));
        node.put("transferCount", p.transferCount());
        if (p.activeSourceId() == null) {
            node.putNull("activeSource");
        } else {
            node.put("activeSource", p.activeSourceId());
        }
        ObjectNode breakers = node.putObject("breakers");
        p.branches.forEach(b -> breakers.put(b.id(), p.breakerState(b.id())));
        ObjectNode sources = node.putObject("sources");
        p.sources.forEach(s -> sources.put(s.id, s.present));
        node.put("expandMode", sim.expandMode().name());
        node.put("sessions", sim.sessionIds().size());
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

    private static ObjectNode error(String message) {
        ObjectNode node = Resources.JSON.createObjectNode();
        node.put("error", message);
        return node;
    }
}
