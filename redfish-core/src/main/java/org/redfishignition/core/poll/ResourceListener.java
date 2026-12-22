package org.redfishignition.core.poll;

/**
 * Receives poll outcomes. Called on poll threads; implementations should
 * be quick and must not block (extract values, hand off). Exceptions are
 * caught and logged by the engine so one listener cannot break polling.
 */
@FunctionalInterface
public interface ResourceListener {
    void onUpdate(ResourceUpdate update);
}
