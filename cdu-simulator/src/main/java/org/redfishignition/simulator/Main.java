package org.redfishignition.simulator;

import java.io.IOException;
import java.nio.file.Files;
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
 *   --tls-keystore PATH --tls-password-file PATH  PKCS12; password in a file
 *                          (never argv: argv is visible in the process list)
 *   --username NAME        account name (default operator)
 *   --credential-file PATH password only, one line, in a file outside the
 *                          repo (never argv, never printed). Without it the
 *                          obvious test default is used.
 *   --control-port 8481    opt-in loopback fault controls on their own plain-HTTP
 *                          port (off unless given; see ControlServer for routes)
 * </pre>
 *
 * This binds loopback only and is a development tool, not a service.
 * Passwords come from files, never argv, and are never printed.
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        SimulatorConfig.Builder builder = SimulatorConfig.builder();
        Path keystore = null;
        char[] keystorePassword = null;
        boolean customCredential = false;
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
                case "--control-port" -> builder.enableControl(Integer.parseInt(args[++i]));
                case "--tls-keystore" -> keystore = Path.of(args[++i]);
                case "--tls-password-file" ->
                        keystorePassword = readSecretFile(Path.of(args[++i])).toCharArray();
                case "--username" -> builder.username(args[++i]);
                case "--credential-file" -> {
                    builder.password(readSecretFile(Path.of(args[++i])));
                    customCredential = true;
                }
                case "--help" -> {
                    System.out.println("See the Main class javadoc / cdu-simulator README for flags.");
                    return;
                }
                default -> throw new IllegalArgumentException("unknown flag " + args[i]);
            }
        }
        if (keystore != null) {
            if (keystorePassword == null) {
                throw new IllegalArgumentException("--tls-keystore needs --tls-password-file");
            }
            builder.tls(keystore, keystorePassword);
        }

        CduSimulator sim = CduSimulator.start(builder.build());
        System.out.println("CDU simulator at " + sim.baseUri() + "/redfish/v1"
                + "  layout=" + sim.layout() + "  expand=" + sim.expandMode());
        if (sim.config().controlEnabled()) {
            System.out.println("Fault controls (loopback, unauthenticated): "
                    + sim.controlBaseUri() + "/control/state");
        }
        System.out.println("Auth: " + (sim.config().authRequired()
                ? "user " + sim.config().username()
                        + (customCredential ? ", password from credential file"
                                            : ", test-default password")
                        + (sim.config().basicAuthEnabled() ? ", Basic also accepted" : "")
                : "disabled") + "   Ctrl-C to stop.");

        CountDownLatch stop = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            sim.close();
            stop.countDown();
        }));
        stop.await();
    }

    /** One secret, one file: first line, trailing newline stripped, empty refused. */
    static String readSecretFile(Path path) throws IOException {
        String value = Files.readString(path).strip();
        if (value.isEmpty() || value.contains("\n") || value.contains("\r")) {
            throw new IllegalArgumentException(
                    path + " must hold exactly one non-empty line (the secret only)");
        }
        return value;
    }

    private Main() {
    }
}
