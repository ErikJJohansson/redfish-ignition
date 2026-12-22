package org.redfishignition.core.model;

import java.util.List;

/**
 * Receives extracted tag values, one batch per polled resource. Called on
 * poll threads; implementations should be quick and must not block.
 */
@FunctionalInterface
public interface ValueListener {
    void onValues(List<TagValue> values);
}
