package org.redfishignition.core.model;

import org.junit.jupiter.api.Test;
import org.redfishignition.core.transport.TlsMode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CsvProvisioningTest {

    private static final String HEADER =
            "name,address,port,tls_mode,fingerprint,username,secret_ref,"
                    + "scan_floor_ms,concurrency,writes_enabled,description\n";

    @Test
    void fleetWithDefaultsQuotingAndRoundTrip() {
        CsvProvisioning.Result result = CsvProvisioning.parse(HEADER
                + "cdu-a1,192.0.2.11,443,tofu,,monitor,vault:cdu-monitor,1000,2,false,"
                + "Row A position 1\n"
                + "cdu-a2,cdu-a2.example,,,,,,,,,\"Row A, position 2\"\n"
                + "cdu-b1,198.51.100.7,8443,pinned,"
                + "aa".repeat(32) + ",monitor,vault:cdu-monitor,2000,1,true,Bench\n");
        assertTrue(result.clean(), result.errors().toString());
        assertEquals(3, result.devices().size());

        CsvProvisioning.DeviceProvision defaults = result.devices().get(1);
        assertEquals(443, defaults.port());
        assertEquals(TlsMode.TOFU, defaults.tlsMode());
        assertEquals(1000, defaults.scanFloorMs());
        assertEquals(2, defaults.concurrency());
        assertFalse(defaults.writesEnabled(), "read-only unless the spreadsheet says otherwise");
        assertNull(defaults.username());
        assertEquals("Row A, position 2", defaults.description());

        CsvProvisioning.DeviceProvision pinned = result.devices().get(2);
        assertEquals(TlsMode.PINNED, pinned.tlsMode());
        assertEquals("aa".repeat(32), pinned.fingerprint());
        assertTrue(pinned.writesEnabled());

        CsvProvisioning.Result again = CsvProvisioning.parse(
                CsvProvisioning.toCsv(result.devices()));
        assertTrue(again.clean(), again.errors().toString());
        assertEquals(result.devices(), again.devices(), "export round-trips");
    }

    @Test
    void headerOrderIsFreeAndRequiredColumnsAreRequired() {
        CsvProvisioning.Result result = CsvProvisioning.parse(
                "address,name,description\n192.0.2.11,cdu-a1,Only what matters\n");
        assertTrue(result.clean(), result.errors().toString());
        assertEquals("cdu-a1", result.devices().get(0).name());
        assertThrows(CsvProvisioning.CsvException.class,
                () -> CsvProvisioning.parse("name,description\ncdu-a1,no address\n"));
        assertThrows(CsvProvisioning.CsvException.class, () -> CsvProvisioning.parse(""));
        assertThrows(CsvProvisioning.CsvException.class,
                () -> CsvProvisioning.parse("name,address,writes_enable\ncdu-a1,192.0.2.11,true\n"),
                "a misspelled column is an error, not a silent default");
    }

    @Test
    void passwordColumnRefusesTheWholeFile() {
        for (String column : List.of("password", "Password", "secret", "token", "api_key")) {
            CsvProvisioning.CsvException e = assertThrows(CsvProvisioning.CsvException.class,
                    () -> CsvProvisioning.parse("name,address," + column
                            + "\ncdu-a1,192.0.2.11,hunter2\n"), column);
            assertTrue(e.getMessage().contains("secret_ref"), e.getMessage());
        }
    }

    @Test
    void badRowsFailAloneWithNamedErrors() {
        CsvProvisioning.Result result = CsvProvisioning.parse(HEADER
                + "cdu-good,192.0.2.11,,,,monitor,vault:x,,,,\n"
                + "CDU-GOOD,192.0.2.12,,,,,,,,\n"                       // duplicate, case-insensitive
                + "bad name!,192.0.2.13,,,,,,,,\n"
                + "cdu-scheme,https://192.0.2.14,,,,,,,,\n"
                + "cdu-port,192.0.2.15,70000,,,,,,,\n"
                + "cdu-tls,192.0.2.16,,yolo,,,,,,,\n"
                + "cdu-pin,192.0.2.17,,pinned,,,,,,,\n"                 // pinned, no fingerprint
                + "cdu-fp,192.0.2.18,,pinned,nothex,,,,,,\n"
                + "cdu-half,192.0.2.19,,,,monitor,,,,,\n"               // username, no secret_ref
                + "cdu-fast,192.0.2.20,,,,,,10,9,maybe,\n"              // floor, concurrency, bool
                + "cdu-good2,192.0.2.21,,,,,,,,\n");
        assertEquals(List.of("cdu-good", "cdu-good2"),
                result.devices().stream().map(CsvProvisioning.DeviceProvision::name).toList(),
                "a bad row fails that row, not the fleet");
        assertEquals(9, result.errors().size(), result.errors().toString());
        assertEquals(3, result.errors().get(0).line());
        assertTrue(result.errors().get(0).errors().get(0).contains("duplicate"));
        CsvProvisioning.RowError fast = result.errors().get(result.errors().size() - 1);
        assertEquals("cdu-fast", fast.name());
        assertEquals(3, fast.errors().size(), "every problem in the row, one pass: " + fast);
    }

    @Test
    void quotedEscapesAndCrlf() {
        CsvProvisioning.Result result = CsvProvisioning.parse(
                "name,address,description\r\ncdu-a1,192.0.2.11,\"the \"\"big\"\" one\"\r\n");
        assertTrue(result.clean(), result.errors().toString());
        assertEquals("the \"big\" one", result.devices().get(0).description());
        assertThrows(CsvProvisioning.CsvException.class,
                () -> CsvProvisioning.parse("name,address\ncdu-a1,\"unterminated\n"));
    }
}
