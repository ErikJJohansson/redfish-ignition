package org.redfishignition.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Minimal Redfish client for simulator tests. Not the driver; deliberately dumb. */
final class SimClient {

    record Response(int status, JsonNode body, HttpResponse<String> raw) {
        String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }
    }

    static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient http;
    private final URI base;
    private String token;

    SimClient(CduSimulator sim) {
        this(sim, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    SimClient(CduSimulator sim, HttpClient http) {
        this(sim.baseUri(), http);
    }

    SimClient(PowerSimulator sim) {
        this(sim.baseUri(), HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    SimClient(URI base, HttpClient http) {
        this.base = base;
        this.http = http;
    }

    void login() throws Exception {
        Response response = post(Uris.SESSIONS,
                "{\"UserName\":\"operator\",\"Password\":\"sim-password\"}");
        if (response.status() != 201) {
            throw new IllegalStateException("login failed: " + response.status());
        }
        token = response.header("X-Auth-Token");
    }

    String token() {
        return token;
    }

    void useToken(String token) {
        this.token = token;
    }

    Response get(String uri) throws Exception {
        return send(HttpRequest.newBuilder(resolve(uri)).GET());
    }

    Response get(String uri, String rawQuery) throws Exception {
        return send(HttpRequest.newBuilder(URI.create(base + uri + "?" + rawQuery)).GET());
    }

    Response post(String uri, String json) throws Exception {
        return send(HttpRequest.newBuilder(resolve(uri))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)));
    }

    Response patch(String uri, String json) throws Exception {
        return send(HttpRequest.newBuilder(resolve(uri))
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(json)));
    }

    Response delete(String uri) throws Exception {
        return send(HttpRequest.newBuilder(resolve(uri)).DELETE());
    }

    Response getWithBasic(String uri, String user, String password) throws Exception {
        String credentials = java.util.Base64.getEncoder()
                .encodeToString((user + ":" + password).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        HttpRequest request = HttpRequest.newBuilder(resolve(uri))
                .header("Authorization", "Basic " + credentials).GET().build();
        return wrap(http.send(request, HttpResponse.BodyHandlers.ofString()));
    }

    private URI resolve(String uri) {
        return URI.create(base + uri);
    }

    private Response send(HttpRequest.Builder builder) throws Exception {
        if (token != null) {
            builder.header("X-Auth-Token", token);
        }
        return wrap(http.send(builder.build(), HttpResponse.BodyHandlers.ofString()));
    }

    private static Response wrap(HttpResponse<String> raw) throws IOException {
        JsonNode body = raw.body() == null || raw.body().isBlank()
                ? JSON.createObjectNode() : JSON.readTree(raw.body());
        return new Response(raw.statusCode(), body, raw);
    }

    /** Simulator on a manual clock with noise off unless a test says otherwise. */
    static SimulatorConfig.Builder testConfig() {
        return SimulatorConfig.builder().clock(new ManualClock()).noisePercent(0);
    }
}
