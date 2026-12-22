package org.redfishignition.core.transport;

/** Coarse classification of a failed request, used for metrics. */
public enum ErrorClass {
    TIMEOUT,
    AUTH,
    HTTP_4XX,
    HTTP_5XX,
    TLS,
    TRANSPORT,
    PROTOCOL
}
