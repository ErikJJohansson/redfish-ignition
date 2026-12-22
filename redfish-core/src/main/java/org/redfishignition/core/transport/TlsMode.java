package org.redfishignition.core.transport;

/** Certificate verification mode (DESIGN section 7). */
public enum TlsMode {
    /**
     * Trust on first use: the first connection records the leaf
     * certificate's SHA-256 fingerprint; later connections must match.
     * Default, because self-signed is the field reality.
     */
    TOFU,
    /** A fingerprint supplied up front (provisioning at scale). */
    PINNED,
    /** System trust store with hostname verification, for sites with real PKI. */
    SYSTEM,
    /** No verification at all. Labelled as what it is: bench work only. */
    INSECURE_BENCH
}
