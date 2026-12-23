package org.redfishignition.gateway;

import org.redfishignition.core.transport.FingerprintStore;
import org.redfishignition.core.transport.Fingerprints;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;

/**
 * Where a TOFU pin lives: one small file in the device's own folder on the
 * gateway ({@code DeviceContext.getDeviceFolderPath()}), so the pin
 * survives restarts, belongs to exactly one device, and an operator can
 * find it, read it, and delete it to re-pin. A pin held only in memory
 * would re-trust on every restart, which is trust-everything with extra
 * steps.
 *
 * <p>The file holds the fingerprint and nothing else — a fingerprint is
 * public information about a certificate, not a secret. Writes go through
 * a temp file and an atomic move where the filesystem allows it, because
 * a half-written pin after a power cut would fault a healthy device with
 * a confusing reason.
 *
 * <p>A pin file that exists but does not parse is treated as a pin that
 * will not match, never as no pin: silently forgetting a corrupted pin
 * and trusting whoever answers next is the failure TOFU exists to prevent.
 * Core compares normalized fingerprints, so the unparseable text simply
 * never matches and the device faults by name.
 */
public final class FileFingerprintStore implements FingerprintStore {

    private static final Logger LOG = LoggerFactory.getLogger(FileFingerprintStore.class);

    public static final String FILE_NAME = "tls-pinned-fingerprint.txt";

    private final Path file;

    public FileFingerprintStore(Path deviceFolder) {
        this.file = deviceFolder.resolve(FILE_NAME);
    }

    public Path file() {
        return file;
    }

    @Override
    public synchronized Optional<String> pinnedFingerprint(String deviceKey) {
        try {
            if (!Files.isRegularFile(file)) {
                return Optional.empty();
            }
            String text = Files.readString(file, StandardCharsets.UTF_8).trim();
            // First non-comment line is the pin; the file we write carries
            // a short explanation above it for whoever finds it at 3 a.m.
            for (String line : text.split("\\R")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                    return Optional.of(Fingerprints.normalize(trimmed));
                }
            }
            return Optional.empty();
        } catch (IOException e) {
            // Unreadable pin file: report a pin that cannot match rather
            // than no pin at all (see class notes).
            LOG.error("cannot read TLS pin file {}: {}", file, e.getMessage());
            return Optional.of("unreadable-pin-file");
        }
    }

    @Override
    public synchronized void recordFingerprint(String deviceKey, String fingerprint) {
        String pin = Fingerprints.normalize(fingerprint);
        String content = """
                # Redfish Ignition: TOFU-pinned TLS leaf fingerprint (SHA-256)
                # for this device. First connection recorded it; a different
                # certificate is refused until an operator re-pins. To re-pin
                # after a legitimate certificate rotation, stop the device,
                # delete this file (or switch the device to Pinned mode with
                # the new fingerprint), and start it again.
                """ + pin + "\n";
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(FILE_NAME + ".tmp");
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException atomicRefused) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            LOG.info("pinned TLS fingerprint for {} in {}", deviceKey, file);
        } catch (IOException e) {
            // Failing to persist a pin must be loud: the device is connected
            // on a trust decision the gateway will forget on restart.
            LOG.error("could not persist TLS pin to {}: {} - the pin will not survive a restart",
                    file, e.getMessage());
        }
    }

    @Override
    public synchronized void clearFingerprint(String deviceKey) {
        try {
            Files.deleteIfExists(file);
            LOG.info("cleared TLS pin for {} ({})", deviceKey, file);
        } catch (IOException e) {
            LOG.error("could not delete TLS pin file {}: {}", file, e.getMessage());
        }
    }
}
