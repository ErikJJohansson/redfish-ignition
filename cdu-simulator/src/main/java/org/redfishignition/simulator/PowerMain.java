package org.redfishignition.simulator;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

/**
 * Manual power simulator session: real clock, loopback, Ctrl-C to stop.
 *
 * <pre>
 *   --kind RACK_PDU|RACK_ATS     default RACK_PDU
 *   --mains POLYPHASE|PER_PHASE  PDU mains shape (default POLYPHASE)
 *   --sensor-resources           every electrical reading also a Sensor resource
 *   --port 8443  --no-auth  --basic-auth
 *   --expand SUPPORTED|NOT_SUPPORTED_501|SILENTLY_IGNORED
 *   --latency-ms 250
 *   --tls-keystore PATH --tls-password-file PATH
 *   --username NAME --credential-file PATH
 *   --control-port 8482          opt-in loopback fault controls
 * </pre>
 *
 * Secrets from files, never argv, same as {@link Main}. A development tool,
 * not a service; do not leave it running.
 */
public final class PowerMain {

    public static void main(String[] args) throws Exception {
        PowerSimulatorConfig.Builder builder = PowerSimulatorConfig.builder();
        Path keystore = null;
        char[] keystorePassword = null;
        boolean customCredential = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--kind" -> builder.kind(PowerSimulatorConfig.Kind.valueOf(args[++i]));
                case "--mains" -> builder.mainsLayout(PowerSimulatorConfig.MainsLayout.valueOf(args[++i]));
                case "--sensor-resources" -> builder.sensorResources(true);
                case "--port" -> builder.port(Integer.parseInt(args[++i]));
                case "--no-auth" -> builder.authRequired(false);
                case "--basic-auth" -> builder.basicAuthEnabled(true);
                case "--expand" -> builder.expandMode(ExpandMode.valueOf(args[++i]));
                case "--latency-ms" -> builder.latency(Duration.ofMillis(Long.parseLong(args[++i])));
                case "--control-port" -> builder.enableControl(Integer.parseInt(args[++i]));
                case "--tls-keystore" -> keystore = Path.of(args[++i]);
                case "--tls-password-file" ->
                        keystorePassword = Main.readSecretFile(Path.of(args[++i])).toCharArray();
                case "--username" -> builder.username(args[++i]);
                case "--credential-file" -> {
                    builder.password(Main.readSecretFile(Path.of(args[++i])));
                    customCredential = true;
                }
                case "--help" -> {
                    System.out.println("See the PowerMain javadoc / cdu-simulator README for flags.");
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
        PowerSimulator sim = PowerSimulator.start(builder.build());
        System.out.println("Power simulator (" + sim.config().kind() + ") at "
                + sim.baseUri() + "/redfish/v1  unit=" + sim.unitUri()
                + "  expand=" + sim.expandMode());
        if (sim.config().controlEnabled()) {
            System.out.println("Fault controls (loopback, unauthenticated): "
                    + sim.controlBaseUri() + "/control/state");
        }
        System.out.println("Auth: " + (sim.config().authRequired()
                ? "user " + sim.config().username()
                        + (customCredential ? ", password from credential file"
                                            : ", test-default password")
                : "disabled") + "   Ctrl-C to stop.");
        CountDownLatch stop = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            sim.close();
            stop.countDown();
        }));
        stop.await();
    }

    private PowerMain() { }
}
