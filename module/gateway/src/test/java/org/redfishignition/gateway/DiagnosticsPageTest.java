package org.redfishignition.gateway;

import org.junit.jupiter.api.Test;
import org.redfishignition.core.poll.PollEngine;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The page is plain on purpose; what must hold is honesty and escaping. */
class DiagnosticsPageTest {

    private static final Instant NOW = Instant.parse("2026-12-21T00:00:00Z");

    @Test
    void emptyFleetSaysSo() {
        String html = DiagnosticsPage.render(List.of(), NOW);
        assertTrue(html.contains("No Redfish devices"), html);
        assertTrue(html.contains("refresh"), "meta refresh, no JavaScript");
        assertFalse(html.contains("<script"), html);
    }

    @Test
    void devicePublishedTextCannotRunScript() {
        Map<String, Object> diagnostics = new LinkedHashMap<>();
        diagnostics.put("Status", "Connected");
        diagnostics.put("FirmwareVersions", "1=<script>alert(1)</script>");
        diagnostics.put("LastError", "\"><img src=x onerror=alert(2)>");
        diagnostics.put("Requests", 1234L);
        RedfishDevice.Snapshot device = new RedfishDevice.Snapshot(
                "cdu-<b>a1</b>", "Connected - 1 unit(s), 121 tags", diagnostics,
                List.of(new PollEngine.ResourceDiagnostics(
                        "/redfish/v1/ThermalEquipment/CDUs/1", Duration.ofSeconds(1),
                        NOW, 2, "timeout <b>now</b>", NOW.plusSeconds(4), 3, false, null)),
                Map.of("CDU_1/Secondary/Flow", "50 ms asked, polled at 1000 ms (scan floor)"));
        String html = DiagnosticsPage.render(List.of(device), NOW);
        assertFalse(html.contains("<script>alert"), html);
        assertFalse(html.contains("onerror=alert(2)>"), html);
        assertTrue(html.contains("&lt;script&gt;"), html);
        assertTrue(html.contains("1234"), html);
        assertTrue(html.contains("50 ms asked, polled at 1000 ms"), "clamping in words");
        assertTrue(html.contains("1000 ms"), html);
        assertTrue(html.contains("Polled resources (1)"), html);
    }

    @Test
    void idleDeviceIsZeroRequestsInWords() {
        RedfishDevice.Snapshot device = new RedfishDevice.Snapshot("cdu-idle",
                "Connected - 1 unit(s), 121 tags", Map.of("Status", "Connected"),
                List.of(), Map.of());
        assertTrue(DiagnosticsPage.render(List.of(device), NOW)
                .contains("Idle: no subscriptions, zero requests."));
        assertEquals("cdu-idle", DiagnosticsPage.asJson(device).get("name"));
    }
}
