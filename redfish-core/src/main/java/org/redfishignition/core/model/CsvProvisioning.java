package org.redfishignition.core.model;

import org.redfishignition.core.transport.TlsMode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Bulk device provisioning as a spreadsheet (DESIGN section 10), core-level
 * so the module's import screen and any CLI share one parser and one set of
 * rules:
 *
 * <pre>
 * name,address,port,tls_mode,fingerprint,username,secret_ref,scan_floor_ms,concurrency,writes_enabled,description
 * cdu-a1,192.0.2.11,443,tofu,,monitor,vault:cdu-monitor,1000,2,false,Row A position 1
 * </pre>
 *
 * <p>Passwords are never in the CSV: {@code secret_ref} names a secret the
 * gateway already holds, and a password-shaped column refuses the whole
 * file before a single row is read — a spreadsheet of CDU passwords is an
 * incident waiting for a forward button. Import is validate-then-apply: a
 * bad row fails that row with named errors, not the fleet, and never
 * half-applies a device. Header order is free; unknown columns are an error,
 * because a misspelled {@code writes_enabled} silently defaulting is worse
 * than a refused file.
 */
public final class CsvProvisioning {

    /** A fleet spreadsheet, not a denial of service. */
    public static final int MAX_BYTES = 1024 * 1024;
    public static final int MAX_ROWS = 5000;

    public static final List<String> COLUMNS = List.of(
            "name", "address", "port", "tls_mode", "fingerprint", "username", "secret_ref",
            "scan_floor_ms", "concurrency", "writes_enabled", "description", "device_type");

    /**
     * Which device type a row provisions. Absent or blank is cooling, so a
     * spreadsheet written before power existed imports unchanged; a power
     * row must say so, because pointing the cooling model at a PDU (or the
     * reverse) is a typed no-equipment outcome an operator would rather
     * learn about at import than at 2 a.m.
     */
    public enum DeviceType {
        COOLING, POWER
    }

    private static final Set<String> FORBIDDEN_COLUMNS = Set.of(
            "password", "passwd", "pass", "secret", "token", "api_key", "apikey",
            "credential", "credentials", "private_key");

    /** One validated device. {@code secretRef} is a reference, never a secret. */
    public record DeviceProvision(String name, String address, int port, TlsMode tlsMode,
                                  String fingerprint, String username, String secretRef,
                                  long scanFloorMs, int concurrency, boolean writesEnabled,
                                  String description, DeviceType deviceType) {

        /** Pre-power shape: cooling, as every existing caller meant. */
        public DeviceProvision(String name, String address, int port, TlsMode tlsMode,
                               String fingerprint, String username, String secretRef,
                               long scanFloorMs, int concurrency, boolean writesEnabled,
                               String description) {
            this(name, address, port, tlsMode, fingerprint, username, secretRef,
                    scanFloorMs, concurrency, writesEnabled, description, DeviceType.COOLING);
        }
    }

    /** Why one row (1-based line, header is line 1) did not validate. */
    public record RowError(int line, String name, List<String> errors) {
    }

    public record Result(List<DeviceProvision> devices, List<RowError> errors) {
        public boolean clean() {
            return errors.isEmpty();
        }
    }

    /** The file itself is unusable (no header, forbidden/unknown column). */
    public static final class CsvException extends IllegalArgumentException {
        public CsvException(String message) {
            super(message);
        }
    }

    private CsvProvisioning() {
    }

    public static Result parse(String csv) {
        if (csv != null && csv.length() > MAX_BYTES) {
            throw new CsvException("CSV exceeds " + MAX_BYTES + " characters; refused whole");
        }
        List<List<String>> rows = readRows(csv);
        if (rows.size() > MAX_ROWS + 1) {
            throw new CsvException("CSV has " + (rows.size() - 1) + " rows, over the "
                    + MAX_ROWS + " row limit; refused whole");
        }
        if (rows.isEmpty()) {
            throw new CsvException("empty CSV: header row required (" + COLUMNS + ")");
        }
        Map<String, Integer> columns = header(rows.get(0));
        List<DeviceProvision> devices = new ArrayList<>();
        List<RowError> errors = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        for (int i = 1; i < rows.size(); i++) {
            List<String> row = rows.get(i);
            if (row.stream().allMatch(String::isBlank)) {
                continue;
            }
            int line = i + 1;
            if (row.size() > columns.size()) {
                errors.add(new RowError(line, null, List.of(
                        row.size() + " fields for " + columns.size() + " columns")));
                continue;
            }
            Map<String, String> fields = new LinkedHashMap<>();
            columns.forEach((name, at) ->
                    fields.put(name, at < row.size() ? row.get(at).trim() : ""));
            List<String> rowErrors = new ArrayList<>();
            DeviceProvision device = validate(fields, names, rowErrors);
            if (rowErrors.isEmpty()) {
                devices.add(device);
            } else {
                errors.add(new RowError(line,
                        fields.get("name").isBlank() ? null : fields.get("name"),
                        List.copyOf(rowErrors)));
            }
        }
        return new Result(List.copyOf(devices), List.copyOf(errors));
    }

    private static Map<String, Integer> header(List<String> row) {
        Map<String, Integer> columns = new LinkedHashMap<>();
        for (int i = 0; i < row.size(); i++) {
            String name = row.get(i).trim().toLowerCase(Locale.ROOT);
            if (FORBIDDEN_COLUMNS.contains(name)) {
                throw new CsvException("column '" + name + "' refused: passwords never travel "
                        + "in provisioning CSVs; use secret_ref to name a secret the gateway "
                        + "already holds");
            }
            if (!COLUMNS.contains(name)) {
                throw new CsvException("unknown column '" + name + "'; expected " + COLUMNS);
            }
            if (columns.put(name, i) != null) {
                throw new CsvException("duplicate column '" + name + "'");
            }
        }
        for (String required : List.of("name", "address")) {
            if (!columns.containsKey(required)) {
                throw new CsvException("missing required column '" + required + "'");
            }
        }
        return columns;
    }

    private static DeviceProvision validate(Map<String, String> f, Set<String> names,
                                            List<String> errors) {
        String name = f.getOrDefault("name", "");
        if (name.isBlank()) {
            errors.add("name is required");
        } else if (!name.matches("[A-Za-z0-9][A-Za-z0-9_.-]*")) {
            errors.add("name '" + name + "' must be letters, digits, _ . - and start alphanumeric");
        } else if (!names.add(name.toLowerCase(Locale.ROOT))) {
            errors.add("duplicate device name '" + name + "' (names are case-insensitive)");
        }

        String address = f.getOrDefault("address", "");
        if (address.isBlank()) {
            errors.add("address is required");
        } else if (address.contains("://") || address.contains("/") || address.contains(" ")
                || address.contains("@")) {
            errors.add("address '" + address + "' must be a hostname or IP, no scheme/path/credentials");
        }

        int port = integer(f, "port", 443, 1, 65535, errors);
        TlsMode tlsMode = tlsMode(f.getOrDefault("tls_mode", ""), errors);

        String fingerprint = blankToNull(f.getOrDefault("fingerprint", ""));
        if (fingerprint != null) {
            String hex = fingerprint.replace(":", "").replace(" ", "");
            if (!hex.matches("(?i)[0-9a-f]{64}")) {
                errors.add("fingerprint must be a SHA-256 hex digest (64 hex digits, colons allowed)");
            } else {
                fingerprint = hex.toLowerCase(Locale.ROOT);
            }
            if (tlsMode != null && tlsMode != TlsMode.PINNED) {
                errors.add("fingerprint is only for tls_mode=pinned (tofu learns its own pin)");
            }
        } else if (tlsMode == TlsMode.PINNED) {
            errors.add("tls_mode=pinned requires a fingerprint");
        }

        String username = blankToNull(f.getOrDefault("username", ""));
        String secretRef = blankToNull(f.getOrDefault("secret_ref", ""));
        if ((username == null) != (secretRef == null)) {
            errors.add("username and secret_ref go together (both, or neither for anonymous)");
        }
        if (secretRef != null && (secretRef.contains(" ") || secretRef.contains("\t"))) {
            errors.add("secret_ref '" + secretRef + "' must be one reference, no spaces");
        }

        long scanFloorMs = integer(f, "scan_floor_ms", 1000, 100, 3_600_000, errors);
        int concurrency = integer(f, "concurrency", 2, 1, 4, errors);
        boolean writes = bool(f.getOrDefault("writes_enabled", ""), errors);
        String description = blankToNull(f.getOrDefault("description", ""));
        DeviceType deviceType = deviceType(f.getOrDefault("device_type", ""), errors);
        if (deviceType == DeviceType.POWER && writes) {
            // Not silently coerced to false: a spreadsheet asking for outlet
            // switching deserves a named refusal, not a device that quietly
            // does something else (docs/POWER-WRITES.md).
            errors.add("writes_enabled=true refused for device_type=power: rack power is "
                    + "read-only metering, switching is deferred and disabled");
        }

        return errors.isEmpty()
                ? new DeviceProvision(name, address, port, tlsMode, fingerprint, username,
                        secretRef, scanFloorMs, concurrency, writes, description, deviceType)
                : null;
    }

    private static DeviceType deviceType(String value, List<String> errors) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "", "cooling", "cdu" -> DeviceType.COOLING;
            case "power", "pdu", "rack_pdu", "transfer_switch" -> DeviceType.POWER;
            default -> {
                errors.add("device_type '" + value + "' must be cooling or power");
                yield null;
            }
        };
    }

    private static TlsMode tlsMode(String value, List<String> errors) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "", "tofu" -> TlsMode.TOFU;
            case "pinned" -> TlsMode.PINNED;
            case "system" -> TlsMode.SYSTEM;
            case "insecure_bench", "insecure" -> TlsMode.INSECURE_BENCH;
            default -> {
                errors.add("tls_mode '" + value + "' must be tofu, pinned, system or insecure_bench");
                yield null;
            }
        };
    }

    private static int integer(Map<String, String> f, String column, int fallback,
                               int min, int max, List<String> errors) {
        String value = f.getOrDefault(column, "");
        if (value.isBlank()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < min || parsed > max) {
                errors.add(column + " " + parsed + " is outside [" + min + ", " + max + "]");
                return fallback;
            }
            return parsed;
        } catch (NumberFormatException e) {
            errors.add(column + " '" + value + "' is not an integer");
            return fallback;
        }
    }

    private static boolean bool(String value, List<String> errors) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "", "false", "no", "0" -> false;
            case "true", "yes", "1" -> true;
            default -> {
                errors.add("writes_enabled '" + value + "' must be true or false");
                yield false;
            }
        };
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** Export in the same shape import reads, so a fleet round-trips. */
    public static String toCsv(List<DeviceProvision> devices) {
        StringBuilder sb = new StringBuilder(String.join(",", COLUMNS)).append('\n');
        for (DeviceProvision d : devices) {
            List<String> fields = List.of(
                    d.name(), d.address(), String.valueOf(d.port()),
                    d.tlsMode().name().toLowerCase(Locale.ROOT),
                    nullToBlank(d.fingerprint()), nullToBlank(d.username()),
                    nullToBlank(d.secretRef()), String.valueOf(d.scanFloorMs()),
                    String.valueOf(d.concurrency()), String.valueOf(d.writesEnabled()),
                    nullToBlank(d.description()),
                    d.deviceType().name().toLowerCase(Locale.ROOT));
            sb.append(String.join(",", fields.stream().map(CsvProvisioning::quote).toList()))
                    .append('\n');
        }
        return sb.toString();
    }

    private static String nullToBlank(String value) {
        return value == null ? "" : value;
    }

    private static String quote(String value) {
        // Spreadsheet formula injection: a description starting = + - or @
        // must export as text, not as something Excel evaluates on open.
        String safe = !value.isEmpty() && "=+-@\t\r".indexOf(value.charAt(0)) >= 0
                ? "'" + value : value;
        return safe.contains(",") || safe.contains("\"") || safe.contains("\n")
                ? "\"" + safe.replace("\"", "\"\"") + "\"" : safe;
    }

    // ---- RFC 4180, small and honest -------------------------------------------------

    static List<List<String>> readRows(String csv) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        String text = csv == null ? "" : csv;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    field.append(c);
                }
            } else if (c == '"' && field.length() == 0) {
                quoted = true;
            } else if (c == ',') {
                row.add(field.toString());
                field.setLength(0);
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                row.add(field.toString());
                field.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
            } else {
                field.append(c);
            }
        }
        if (quoted) {
            throw new CsvException("unterminated quoted field");
        }
        if (field.length() > 0 || !row.isEmpty()) {
            row.add(field.toString());
            rows.add(row);
        }
        return rows;
    }
}
