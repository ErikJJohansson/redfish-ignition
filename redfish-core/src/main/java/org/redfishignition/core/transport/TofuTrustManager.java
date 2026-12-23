package org.redfishignition.core.transport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.X509TrustManager;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.function.Consumer;

/**
 * Fingerprint-pinning trust manager (DESIGN section 7).
 *
 * <p>TOFU: no pin yet means record the leaf fingerprint and tell the
 * first-use callback, so diagnostics can show it for out-of-band
 * confirmation. A pin that does not match is a hard failure. PINNED:
 * the fingerprint was supplied up front and first use records nothing.
 *
 * <p>Chain validation beyond the leaf pin is deliberately not attempted:
 * the pin <em>is</em> the identity check for self-signed embedded
 * controllers, and hostname verification is disabled by the client in
 * these modes for the same reason. Sites with real PKI use
 * {@link TlsMode#SYSTEM} instead.
 *
 * <p>The JDK buries trust-manager failures inside SSL handshake
 * exceptions, so the most recent mismatch is kept here for the client to
 * rethrow as the typed {@link TlsPinMismatchException}.
 */
public final class TofuTrustManager implements X509TrustManager {

    private static final Logger LOG = LoggerFactory.getLogger(TofuTrustManager.class);

    private final String deviceKey;
    private final FingerprintStore store;       // null in PINNED mode
    private final String prePinned;             // null in TOFU mode
    private final Consumer<String> firstUseCallback; // nullable

    private volatile String observedFingerprint;
    private volatile TlsPinMismatchException lastMismatch;

    private TofuTrustManager(String deviceKey, FingerprintStore store, String prePinned,
                             Consumer<String> firstUseCallback) {
        this.deviceKey = deviceKey;
        this.store = store;
        this.prePinned = prePinned == null ? null : Fingerprints.normalize(prePinned);
        this.firstUseCallback = firstUseCallback;
    }

    public static TofuTrustManager tofu(String deviceKey, FingerprintStore store,
                                        Consumer<String> firstUseCallback) {
        if (store == null) {
            throw new IllegalArgumentException("TOFU mode needs a FingerprintStore");
        }
        return new TofuTrustManager(deviceKey, store, null, firstUseCallback);
    }

    public static TofuTrustManager pinned(String fingerprint) {
        if (fingerprint == null || fingerprint.isBlank()) {
            throw new IllegalArgumentException("PINNED mode needs a fingerprint");
        }
        return new TofuTrustManager(null, null, fingerprint, null);
    }

    /**
     * The pinning decision, separated from certificate plumbing so it is
     * unit-testable without a TLS stack.
     *
     * @return the fingerprint now in force
     * @throws TlsPinMismatchException when a pin exists and does not match
     */
    // Synchronized: two concurrent first connections must make one trust
    // decision, not race to record two pins.
    public synchronized String checkFingerprint(String observed) throws TlsPinMismatchException {
        String normalized = Fingerprints.normalize(observed);
        observedFingerprint = normalized;
        String pin = prePinned != null ? prePinned
                : store.pinnedFingerprint(deviceKey).orElse(null);
        if (pin == null) {
            store.recordFingerprint(deviceKey, normalized);
            LOG.info("Recorded first-use TLS fingerprint for {}: {}", deviceKey, normalized);
            if (firstUseCallback != null) {
                firstUseCallback.accept(normalized);
            }
            return normalized;
        }
        if (!Fingerprints.matches(pin, normalized)) {
            TlsPinMismatchException mismatch = new TlsPinMismatchException(pin, normalized);
            lastMismatch = mismatch;
            throw mismatch;
        }
        lastMismatch = null;
        return normalized;
    }

    /** Most recent leaf fingerprint seen, or null before any connection. */
    public String observedFingerprint() {
        return observedFingerprint;
    }

    /** Most recent mismatch, for the client to rethrow typed. */
    public TlsPinMismatchException lastMismatch() {
        return lastMismatch;
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        throw new CertificateException("client certificates are not accepted");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        if (chain == null || chain.length == 0) {
            throw new CertificateException("service presented no certificate");
        }
        String fingerprint = Fingerprints.ofCertificate(chain[0]);
        try {
            checkFingerprint(fingerprint);
        } catch (TlsPinMismatchException e) {
            throw new CertificateException(e.getMessage(), e);
        }
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
    }
}
