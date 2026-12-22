package org.redfishignition.simulator;

/**
 * How the simulator treats the {@code $expand} query parameter. The three
 * behaviours a client meets in the field, including the rude one.
 */
public enum ExpandMode {

    /** Advertised in {@code ProtocolFeaturesSupported} and actually works. */
    SUPPORTED,

    /** Not advertised; a request that uses it anyway gets HTTP 501, per DSP0266. */
    NOT_SUPPORTED_501,

    /**
     * Advertised as supported, then quietly ignored: the response is the
     * plain unexpanded resource with HTTP 200. Some embedded stacks do
     * exactly this, which is why a client must verify the first expanded
     * response actually inlined members instead of trusting the advert.
     */
    SILENTLY_IGNORED
}
