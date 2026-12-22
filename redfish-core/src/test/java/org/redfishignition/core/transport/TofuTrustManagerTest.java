package org.redfishignition.core.transport;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TofuTrustManagerTest {

    // SHA-256 of "abc", the standard test vector.
    private static final String ABC =
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    private static final String OTHER =
            "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"; // SHA-256 of "a"

    @Test
    void fingerprintIsSha256Hex() {
        assertEquals(ABC, Fingerprints.sha256Hex("abc".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void normalizeAcceptsPastedShapes() {
        String colonSeparated = "BA:78:16:BF:8F:01:CF:EA:41:41:40:DE:5D:AE:22:23:"
                + "B0:03:61:A3:96:17:7A:9C:B4:10:FF:61:F2:00:15:AD";
        assertEquals(ABC, Fingerprints.normalize(colonSeparated));
        assertEquals(ABC, Fingerprints.normalize("sha256:" + ABC.toUpperCase()));
        assertTrue(Fingerprints.matches(colonSeparated, ABC));
    }

    @Test
    void firstUseRecordsAndCallsBack() throws Exception {
        FingerprintStore.InMemory store = new FingerprintStore.InMemory();
        List<String> firstUse = new ArrayList<>();
        TofuTrustManager manager = TofuTrustManager.tofu("cdu-a1", store, firstUse::add);

        assertEquals(ABC, manager.checkFingerprint(ABC));
        assertEquals(List.of(ABC), firstUse);
        assertEquals(ABC, store.pinnedFingerprint("cdu-a1").orElseThrow());

        // Second connection, same certificate: quiet success.
        assertEquals(ABC, manager.checkFingerprint(ABC));
        assertEquals(1, firstUse.size());
    }

    @Test
    void changedCertificateIsAHardFailure() throws Exception {
        FingerprintStore.InMemory store = new FingerprintStore.InMemory();
        TofuTrustManager manager = TofuTrustManager.tofu("cdu-a1", store, null);
        manager.checkFingerprint(ABC);

        TlsPinMismatchException e = assertThrows(TlsPinMismatchException.class,
                () -> manager.checkFingerprint(OTHER));
        assertEquals(ABC, e.expectedFingerprint());
        assertEquals(OTHER, e.observedFingerprint());
        assertEquals(ErrorClass.TLS, e.errorClass());
        assertTrue(e.getMessage().contains("re-pin"));
        assertEquals(OTHER, manager.lastMismatch().observedFingerprint());
        // The pin did not move.
        assertEquals(ABC, store.pinnedFingerprint("cdu-a1").orElseThrow());
    }

    @Test
    void explicitRepinAfterRotation() throws Exception {
        FingerprintStore.InMemory store = new FingerprintStore.InMemory();
        TofuTrustManager manager = TofuTrustManager.tofu("cdu-a1", store, null);
        manager.checkFingerprint(ABC);
        store.clearFingerprint("cdu-a1"); // the operator's explicit act
        assertEquals(OTHER, manager.checkFingerprint(OTHER));
    }

    @Test
    void prePinnedModeRecordsNothingAndRefusesMismatch() throws Exception {
        TofuTrustManager manager = TofuTrustManager.pinned(ABC);
        assertEquals(ABC, manager.checkFingerprint(ABC));
        assertThrows(TlsPinMismatchException.class, () -> manager.checkFingerprint(OTHER));
    }
}
