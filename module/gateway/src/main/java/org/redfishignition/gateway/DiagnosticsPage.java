package org.redfishignition.gateway;

import org.redfishignition.core.poll.PollEngine;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The diagnostics page, server-rendered from the same snapshots the tags
 * carry (docs/DESIGN.md section 10). One page for the fleet: per device,
 * status, every driver diagnostic, which tags the scan floor clamped, and
 * per-resource poll health — the table tags cannot express.
 *
 * <p>Deliberately plain: no JavaScript, no framework, no external assets,
 * a meta refresh. A diagnostics page for an embedded-controller driver
 * should work on the jump host browser at 3 a.m. and should never be the
 * reason a gateway page is slow. It does no HTTP to any device; snapshots
 * are driver state, computed in memory.
 *
 * <p>Everything a device published (names, firmware strings, error text)
 * is HTML-escaped. A CDU's firmware string is untrusted input with a
 * network cable, and it does not get to run script in an operator's
 * admin session.
 */
final class DiagnosticsPage {

    private DiagnosticsPage() {
    }

    static String render(List<RedfishDevice.Snapshot> devices, Instant now) {
        StringBuilder html = new StringBuilder(8192);
        html.append("""
                <!DOCTYPE html>
                <html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <meta http-equiv="refresh" content="5">
                <title>Redfish cooling diagnostics</title>
                <style>
                  body{font-family:system-ui,sans-serif;margin:1.5rem;max-width:72rem;
                       background:#111418;color:#e6e9ec}
                  h1{font-size:1.3rem} h2{font-size:1.1rem;margin-top:2rem}
                  h3{font-size:.95rem;color:#9fb0bd;margin:1.2rem 0 .4rem}
                  .muted{color:#9fb0bd} .bad{color:#ff9c8a} .ok{color:#8fd6a5}
                  table{border-collapse:collapse;width:100%;font-size:.85rem}
                  th,td{border-bottom:1px solid #2a3138;padding:.3rem .5rem;
                        text-align:left;vertical-align:top;word-break:break-word}
                  th{color:#9fb0bd;font-weight:600}
                  td.k{width:16rem;color:#9fb0bd}
                  code{font-family:ui-monospace,monospace;font-size:.8rem}
                </style></head><body>
                <h1>Redfish cooling diagnostics</h1>
                """);
        html.append("<p class=\"muted\">").append(devices.size())
                .append(" device(s) &middot; ").append(escape(now.toString()))
                .append(" &middot; refreshes every 5 s &middot; simulator or hardware,")
                .append(" these are driver facts; equipment quality lives on the tags</p>\n");
        if (devices.isEmpty()) {
            html.append("<p>No Redfish devices are running on this gateway. "
                    + "Create one under OPC UA device connections, or provision a fleet "
                    + "with the CSV import route.</p>\n");
        }
        for (RedfishDevice.Snapshot device : devices) {
            renderDevice(html, device);
        }
        html.append("</body></html>\n");
        return html.toString();
    }

    private static void renderDevice(StringBuilder html, RedfishDevice.Snapshot device) {
        boolean faulted = device.status() != null && device.status().startsWith("Faulted");
        html.append("<h2>").append(escape(device.name()))
                .append(" <span class=\"").append(faulted ? "bad" : "ok").append("\">")
                .append(escape(device.status())).append("</span></h2>\n");

        html.append("<table>\n");
        for (DriverDiagnostics.DiagTag tag : DriverDiagnostics.TAGS) {
            Object value = device.diagnostics().get(tag.name());
            if (value == null || "".equals(value)) {
                continue;
            }
            html.append("<tr><td class=\"k\" title=\"").append(escape(tag.description()))
                    .append("\">").append(escape(tag.name())).append("</td><td>")
                    .append(escape(String.valueOf(value))).append("</td></tr>\n");
        }
        html.append("</table>\n");

        if (!device.clampedTags().isEmpty()) {
            html.append("<h3>Scan-floor clamping</h3><table>\n");
            device.clampedTags().forEach((path, words) -> html
                    .append("<tr><td><code>").append(escape(path)).append("</code></td><td>")
                    .append(escape(words)).append("</td></tr>\n"));
            html.append("</table>\n");
        }

        html.append("<h3>Polled resources (").append(device.resources().size())
                .append(")</h3>\n");
        if (device.resources().isEmpty()) {
            html.append("<p class=\"muted\">Idle: no subscriptions, zero requests.</p>\n");
            return;
        }
        html.append("<table><tr><th>Resource</th><th>Period</th><th>Last success</th>"
                + "<th>Failures</th><th>Next due</th><th>Notes</th></tr>\n");
        for (PollEngine.ResourceDiagnostics r : device.resources()) {
            html.append("<tr><td><code>").append(escape(r.uri())).append("</code></td><td>")
                    .append(r.period() == null ? "" : r.period().toMillis() + " ms")
                    .append("</td><td>").append(escape(text(r.lastSuccess())))
                    .append("</td><td class=\"").append(r.consecutiveFailures() > 0 ? "bad" : "")
                    .append("\">").append(r.consecutiveFailures())
                    .append("</td><td>").append(escape(text(r.nextDue()))).append("</td><td>")
                    .append(escape(notes(r))).append("</td></tr>\n");
        }
        html.append("</table>\n");
    }

    private static String notes(PollEngine.ResourceDiagnostics r) {
        StringBuilder notes = new StringBuilder();
        if (r.collection()) {
            notes.append("collection ");
        }
        if (r.coveredBy() != null) {
            notes.append("via ").append(r.coveredBy()).append(' ');
        }
        if (r.lastError() != null && !r.lastError().isBlank()) {
            notes.append(r.lastError());
        }
        return notes.toString().trim();
    }

    private static String text(Instant instant) {
        return instant == null ? "" : instant.toString();
    }

    static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length());
        for (char c : value.toCharArray()) {
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    /** Snapshot as plain maps for JSON, diagnostics in catalog order. */
    static Map<String, Object> asJson(RedfishDevice.Snapshot device) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("name", device.name());
        out.put("status", device.status());
        out.put("diagnostics", device.diagnostics());
        out.put("clampedTags", device.clampedTags());
        out.put("resources", device.resources().stream().map(r -> {
            Map<String, Object> resource = new java.util.LinkedHashMap<>();
            resource.put("uri", r.uri());
            resource.put("periodMs", r.period() == null ? null : r.period().toMillis());
            resource.put("lastSuccess", text(r.lastSuccess()));
            resource.put("consecutiveFailures", r.consecutiveFailures());
            resource.put("lastError", r.lastError());
            resource.put("nextDue", text(r.nextDue()));
            resource.put("subscribers", r.subscriberCount());
            resource.put("collection", r.collection());
            resource.put("coveredBy", r.coveredBy());
            return resource;
        }).toList());
        return out;
    }
}
