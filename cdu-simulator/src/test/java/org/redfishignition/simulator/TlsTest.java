package org.redfishignition.simulator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Self-signed TLS the way a CDU controller does it. The keystore is made by
 * the JDK's own keytool in a temp dir — the simulator takes a caller-provided
 * PKCS12 and carries no certificate-generation code of its own.
 */
class TlsTest {

    @Test
    void httpsWithSelfSignedKeystore(@TempDir Path temp) throws Exception {
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        assumeTrue(Files.isExecutable(keytool), "no keytool in this JDK");
        Path keystore = temp.resolve("sim-keystore");
        Process process = new ProcessBuilder(
                keytool.toString(), "-genkeypair", "-alias", "cdu",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "30",
                "-dname", "CN=127.0.0.1", "-ext", "SAN=IP:127.0.0.1",
                "-keystore", keystore.toString(), "-storetype", "PKCS12",
                "-storepass", "sim-test-only")
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), "keytool failed: " + output);

        SimulatorConfig config = SimClient.testConfig()
                .tls(keystore, "sim-test-only".toCharArray()).build();
        try (CduSimulator sim = CduSimulator.start(config)) {
            assertTrue(sim.baseUri().toString().startsWith("https://"));
            SimClient client = new SimClient(sim, trustAllClient());
            client.login();
            assertEquals(200, client.get(Uris.UNIT).status());
            assertEquals("CDU", client.get(Uris.UNIT).body().get("EquipmentType").asText());
        }
    }

    /**
     * Test-only trust. The driver under development pins fingerprints
     * (design D-09); a simulator test just needs the handshake to happen,
     * and the certificate was born thirty seconds ago in a temp dir.
     */
    private static HttpClient trustAllClient() throws Exception {
        TrustManager[] trustAll = {new X509TrustManager() {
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
        }};
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trustAll, null);
        return HttpClient.newBuilder()
                .sslContext(context)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }
}
