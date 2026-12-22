package org.redfishignition.core.transport;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Locale;

/** SHA-256 certificate fingerprint helpers. Fingerprints are lowercase hex. */
public final class Fingerprints {

    private Fingerprints() {
    }

    public static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String ofCertificate(X509Certificate certificate) throws CertificateEncodingException {
        return sha256Hex(certificate.getEncoded());
    }

    /**
     * Accept the shapes operators actually paste: colon- or space-separated
     * hex, any case, optional {@code sha256:} prefix.
     */
    public static String normalize(String fingerprint) {
        if (fingerprint == null) {
            return null;
        }
        String value = fingerprint.trim().toLowerCase(Locale.ROOT);
        if (value.startsWith("sha256:")) {
            value = value.substring("sha256:".length());
        }
        return value.replace(":", "").replace(" ", "").replace("-", "");
    }

    public static boolean matches(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                normalize(a).getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                normalize(b).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }
}
