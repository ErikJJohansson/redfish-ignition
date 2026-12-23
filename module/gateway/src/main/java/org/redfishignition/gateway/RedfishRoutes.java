package org.redfishignition.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.inductiveautomation.ignition.gateway.dataroutes.HttpMethod;
import com.inductiveautomation.ignition.gateway.dataroutes.PermissionType;
import com.inductiveautomation.ignition.gateway.dataroutes.RequestContext;
import com.inductiveautomation.ignition.gateway.dataroutes.RouteGroup;
import com.inductiveautomation.ignition.gateway.model.GatewayContext;
import jakarta.servlet.http.HttpServletResponse;
import org.redfishignition.core.model.CsvProvisioning;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The module's gateway routes, under the platform's data-route prefix for
 * this module id ({@code /data/org.redfishignition.driver/...}):
 *
 * <pre>
 * GET  /diagnostics       fleet diagnostics page (READ permission)
 * GET  /diagnostics.json  the same snapshots as JSON (READ)
 * GET  /csv-template      the provisioning CSV shape (READ)
 * POST /csv-import        fleet provisioning (WRITE; dry run by default,
 *                         ?dryRun=false applies)
 * </pre>
 *
 * <p>Permissions are the platform's own: READ/WRITE mean a gateway session,
 * API token or security zone holding that gateway permission — there is
 * no open route in this module, and diagnostics (addresses, fingerprints,
 * firmware) are not public information. A browser POST also needs the
 * platform's CSRF token; an API token is the intended provisioning path.
 *
 * <p>Responses are written directly, so content types are this class's
 * statement rather than a renderer's guess. Import reports are per-row
 * JSON; a file-level refusal is 400 with core's words, never a stack trace.
 * Nothing here logs a request body: a CSV should never contain a password
 * (the parser refuses the column), and this class does not test that.
 */
final class RedfishRoutes {

    private static final Logger LOG = LoggerFactory.getLogger(RedfishRoutes.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final GatewayContext context;
    private final RedfishDeviceExtensionPoint extensionPoint;
    private final RedfishPowerDeviceExtensionPoint powerExtensionPoint;

    RedfishRoutes(GatewayContext context, RedfishDeviceExtensionPoint extensionPoint,
                  RedfishPowerDeviceExtensionPoint powerExtensionPoint) {
        this.context = context;
        this.extensionPoint = extensionPoint;
        this.powerExtensionPoint = powerExtensionPoint;
    }

    void mount(RouteGroup routes) {
        routes.newRoute("/diagnostics")
                .method(HttpMethod.GET)
                .type(RouteGroup.TYPE_TEXT_HTML)
                .requirePermission(PermissionType.READ)
                .nocache()
                .handler((request, response) -> {
                    write(response, 200, "text/html; charset=utf-8",
                            DiagnosticsPage.render(snapshots(), Instant.now()));
                    return null;
                })
                .mount();
        routes.newRoute("/diagnostics.json")
                .method(HttpMethod.GET)
                .type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.READ)
                .nocache()
                .handler((request, response) -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("generatedAt", Instant.now().toString());
                    body.put("devices", snapshots().stream()
                            .map(DiagnosticsPage::asJson).toList());
                    write(response, 200, "application/json",
                            JSON.writeValueAsString(body));
                    return null;
                })
                .mount();
        routes.newRoute("/csv-template")
                .method(HttpMethod.GET)
                .type(RouteGroup.TYPE_TEXT_CSV)
                .requirePermission(PermissionType.READ)
                .handler((request, response) -> {
                    write(response, 200, "text/csv; charset=utf-8",
                            String.join(",", CsvProvisioning.COLUMNS) + "\n"
                                    + "cdu-a1,192.0.2.11,443,tofu,,monitor,"
                                    + "vault:cdu-monitor,1000,2,false,Row A position 1,cooling\n"
                                    + "pdu-a7,192.0.2.21,443,tofu,,monitor,"
                                    + "vault:pdu-monitor,1000,2,false,Row A rack 7,power\n");
                    return null;
                })
                .mount();
        routes.newRoute("/csv-import")
                .method(HttpMethod.POST)
                .type(RouteGroup.TYPE_JSON)
                .requirePermission(PermissionType.WRITE)
                .nocache()
                .handler(this::csvImport)
                .mount();
    }

    private Object csvImport(RequestContext request, HttpServletResponse response)
            throws Exception {
        // Dry run unless the caller says otherwise in so many words.
        boolean dryRun = !"false".equalsIgnoreCase(request.getRequest().getParameter("dryRun"));
        String csv = request.readBody();
        if (csv == null || csv.isBlank()) {
            write(response, 400, "application/json", JSON.writeValueAsString(
                    Map.of("error", "empty body: POST the provisioning CSV as the request body")));
            return null;
        }
        CsvImport.Report report;
        try {
            report = new CsvImport(new GatewayCsvDeviceStore(context, extensionPoint, powerExtensionPoint))
                    .importCsv(csv, dryRun);
        } catch (CsvProvisioning.CsvException e) {
            write(response, 400, "application/json",
                    JSON.writeValueAsString(Map.of("error", e.getMessage())));
            return null;
        }
        LOG.info("Redfish CSV import ({}): {} created, {} would-create, {} skipped, "
                        + "{} refused, {} failed",
                dryRun ? "dry run" : "applying",
                report.count(CsvImport.Outcome.CREATED),
                report.count(CsvImport.Outcome.WOULD_CREATE),
                report.count(CsvImport.Outcome.SKIPPED_EXISTS),
                report.count(CsvImport.Outcome.REFUSED),
                report.count(CsvImport.Outcome.FAILED));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dryRun", report.dryRun());
        body.put("rows", report.rows().stream().map(row -> Map.of(
                "name", row.name(),
                "outcome", row.outcome().name(),
                "detail", row.detail() == null ? "" : row.detail())).toList());
        write(response, 200, "application/json", JSON.writeValueAsString(body));
        return null;
    }

    private List<RedfishDevice.Snapshot> snapshots() {
        return RedfishDeviceRegistry.devices().stream()
                .map(RedfishDevice::snapshot)
                .toList();
    }

    private static void write(HttpServletResponse response, int status,
                              String contentType, String body) throws Exception {
        response.setStatus(status);
        response.setContentType(contentType);
        response.setHeader("X-Content-Type-Options", "nosniff");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
    }
}
