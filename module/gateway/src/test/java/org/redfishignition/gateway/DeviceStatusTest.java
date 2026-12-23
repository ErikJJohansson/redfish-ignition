package org.redfishignition.gateway;

import org.junit.jupiter.api.Test;
import org.redfishignition.core.poll.PollEngine;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeviceStatusTest {

    private static PollEngine.ResourceDiagnostics resource(int failures, String error) {
        return new PollEngine.ResourceDiagnostics("/redfish/v1/x", Duration.ofSeconds(1),
                Instant.now(), failures, error, Instant.now(), 1, false, null);
    }

    @Test
    void allResourcesFailingNamesTheError() {
        String status = RedfishDevice.allResourcesFailing(List.of(
                resource(6, "TLS certificate fingerprint mismatch: pinned a but presented b"),
                resource(6, "TLS certificate fingerprint mismatch: pinned a but presented b")));
        assertTrue(status.startsWith("Degraded - all 2 polled resources failing: TLS"), status);
    }

    @Test
    void partialOrNoFailuresStayConnected() {
        assertNull(RedfishDevice.allResourcesFailing(List.of()));
        assertNull(RedfishDevice.allResourcesFailing(List.of(resource(0, null), resource(3, "boom"))));
        assertNull(RedfishDevice.allResourcesFailing(List.of(resource(0, null))));
    }
}
