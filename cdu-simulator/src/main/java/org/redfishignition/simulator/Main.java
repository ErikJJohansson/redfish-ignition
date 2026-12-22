package org.redfishignition.simulator;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

/**
 * Manual simulator session: real clock, loopback, Ctrl-C to stop.
 *
 * <pre>
 *   --port 8443            default: ephemeral, printed at startup
 *   --no-auth              skip sessions entirely (bench poking)
 *   --basic-auth           also accept HTTP Basic
 *   --layout CURRENT|PRE_2024_4|CHASSIS_ONLY
 *   --expand SUPPORTED|NOT_SUPPORTED_501|SILENTLY_IGNORED
 *   --latency-ms 250       embedded-controller slowness on every response
 *   --load-kw 900          initial rack load
 *   --pumps 3
 *   --tls-keystore PATH --tls-password PW    PKCS12, caller-provided
 * </pre>
 *
 * Credentials are the test defaults (operator / sim-password). This binds
 * loopback only and is a development tool, not a service.
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        SimulatorConfig.Builder builder = SimulatorConfig.builder();
        Path keystore = null;
        char[] keystorePassword = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--port" -> builder.port(Integer.parseInt(args[++i]));
                case "--no-auth" -> builder.authRequired(false);
                case "--basic-auth" -> builder.basicAuthEnabled(true);
                case "--layout" -> builder.layout(Layout.valueOf(args[++i]));
                case "--expand" -> builder.expandMode(ExpandMode.valueOf(args[++i]));
                case "--latency-ms" -> builder.latency(Duration.ofMillis(Long.parseLong(args[++i])));
                case "--load-kw" -> builder.initialLoadKw(Double.parseDouble(args[++i]));
                case "--pumps" -> builder.pumpCount(Integer.parseInt(args[++i]));
                case "--tls-keystore" -> keystore = Path.of(args[++i]);
                case "--tls-password" -> keystorePassword = args[++i].toCharArray();
                case "--help" -> {
                    System.out.println("See the Main class javadoc / cdu-simulator README for flags.");
                    return;
                }
                default -> throw new IllegalArgumentException("unknown flag " + args[i]);
            }
        }
        if (keystore != null) {
            if (keystorePassword == null) {
                throw new IllegalArgumentException("--tls-keystore needs --tls-password");
            }
            builder.tls(keystore, keystorePassword);
        }

        CduSimulator sim = CduSimulator.start(builder.build());
        System.out.println("CDU simulator at " + sim.baseUri() + "/redfish/v1"
                + "  layout=" + sim.layout() + "  expand=" + sim.expandMode());
        System.out.println("Test credentials: " + SimulatorConfig.DEFAULT_USERNAME
                + " / " + SimulatorConfig.DEFAULT_PASSWORD + "   Ctrl-C to stop.");

        CountDownLatch stop = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            sim.close();
            stop.countDown();
        }));
        stop.await();
    }

    private Main() {
    }
}
