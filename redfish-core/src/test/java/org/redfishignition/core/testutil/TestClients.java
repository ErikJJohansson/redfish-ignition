package org.redfishignition.core.testutil;

import org.redfishignition.core.transport.ClientConfig;
import org.redfishignition.core.transport.Credentials;
import org.redfishignition.core.transport.RedfishClient;

import java.time.Clock;
import java.time.Duration;

/** Client wiring for tests: loopback HTTP, obviously fake credentials. */
public final class TestClients {

    private TestClients() {
    }

    public static ClientConfig.Builder config(StubRedfishServer server) {
        return ClientConfig.builder(server.baseUri())
                .deviceKey("stub-cdu")
                .credentials(Credentials.of(StubRedfishServer.USERNAME, StubRedfishServer.FAKE_PASSWORD))
                .allowPlainHttp(true)
                .connectTimeout(Duration.ofSeconds(2))
                .requestTimeout(Duration.ofSeconds(5));
    }

    public static RedfishClient client(StubRedfishServer server) {
        return new RedfishClient(config(server).build());
    }

    public static RedfishClient client(StubRedfishServer server, Clock clock) {
        return new RedfishClient(config(server).build(), clock);
    }
}
