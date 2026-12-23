package org.redfishignition.core.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.redfishignition.core.transport.RedfishClient;
import org.redfishignition.core.transport.RedfishException;
import org.redfishignition.core.transport.RedfishHttpException;
import org.redfishignition.core.transport.RedfishJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * The only writes in the driver (DESIGN section 8, D-06): the five 2024.4
 * secondary-loop control setpoints, opt-in per device, range-checked, read
 * back. No actions, no pump modes, no valve forcing, no raw PATCH.
 *
 * <p><b>Where the PATCH goes.</b> A control excerpt may carry a
 * {@code DataSourceUri} pointing at a {@code Control} resource; many stacks
 * publish no {@code Control} resources at all and take the write on the
 * connector as a partial excerpt,
 * {@code {"SupplyTemperatureControlCelsius": {"SetPoint": 32}}}
 * (docs/SCHEMA-NOTES.md). Both are real, so both are handled: DataSourceUri
 * when the live excerpt publishes one, the connector otherwise. The Control
 * body is {@code {"SetPoint": …}} — the excerpt field name; that shape is
 * unverified against hardware, which is exactly why every write is read
 * back and the result says what the device holds, not what was sent.
 *
 * <p><b>Disabled loops refuse.</b> Writing a setpoint into a Disabled
 * control either does nothing or silently arms a loop the CDU is not
 * running, and the driver never enables a control loop as a side effect of
 * a setpoint write. The mode tag beside the setpoint shows why; mode changes,
 * if ever supported, will be their own separately-gated tags. A missing
 * ControlMode is not Disabled and is allowed; an unknown mode string refuses,
 * because a mode this driver cannot interpret is not a mode to write into.
 *
 * <p>Every attempt is logged (device, tag, old, new, outcome) without
 * credentials. Refusals are typed results, not exceptions: a refused write
 * is an ordinary answer an operator screen must be able to show.
 */
public final class SetpointWriter {

    private static final Logger LOG = LoggerFactory.getLogger(SetpointWriter.class);

    public enum Outcome {
        /** PATCH accepted and the read-back holds the requested value. */
        ACCEPTED_VERIFIED,
        /** PATCH accepted, but the device holds something else (rounding, clamping, a stale excerpt). */
        ACCEPTED_UNVERIFIED,
        REFUSED
    }

    public enum Refusal {
        NONE,
        WRITES_DISABLED,
        UNKNOWN_TAG,
        NOT_A_SETPOINT,
        NON_FINITE_VALUE,
        CONTROL_ABSENT,
        CONTROL_DISABLED,
        UNKNOWN_CONTROL_MODE,
        OUT_OF_RANGE,
        /** The service answered with an HTTP error; detail carries its words. */
        DEVICE_REFUSED,
        TRANSPORT_FAILURE
    }

    /**
     * @param previous    setpoint the device held before the write, when known
     * @param deviceValue setpoint read back after the write, when known
     * @param patchedUri  where the PATCH actually went, when one was sent
     */
    public record WriteResult(Outcome outcome, Refusal refusal, String path, double requested,
                              Double previous, Double deviceValue, String patchedUri,
                              String detail) {
        public boolean accepted() {
            return outcome != Outcome.REFUSED;
        }
    }

    private final RedfishClient client;
    private final BrowseTree tree;
    private final ObjectMapper mapper = new ObjectMapper();

    public SetpointWriter(RedfishClient client, BrowseTree tree) {
        this.client = Objects.requireNonNull(client, "client");
        this.tree = Objects.requireNonNull(tree, "tree");
    }

    public WriteResult write(String path, double value) {
        WriteResult result = attempt(path, value);
        LOG.info("setpoint write {} {} requested={} previous={} device={} -> {} {}",
                client.config().deviceKey(), path, value, result.previous(),
                result.deviceValue(), result.outcome(),
                result.refusal() == Refusal.NONE ? "" : result.refusal() + ": " + result.detail());
        return result;
    }

    private WriteResult attempt(String path, double value) {
        if (!tree.config().writesEnabled()) {
            return refused(Refusal.WRITES_DISABLED, path, value, null,
                    "device is read-only; writes are opt-in per device");
        }
        BrowseTree.SetpointTarget target = tree.setpoints().get(path);
        if (target == null) {
            return tree.tag(path).isPresent()
                    ? refused(Refusal.NOT_A_SETPOINT, path, value, null,
                            "only the five secondary-loop setpoints are writable")
                    : refused(Refusal.UNKNOWN_TAG, path, value, null,
                            "not in the curated tree (raw tags are read-only, always)");
        }
        if (!Double.isFinite(value)) {
            return refused(Refusal.NON_FINITE_VALUE, path, value, null,
                    "setpoint must be a finite number");
        }

        JsonNode connector;
        try {
            connector = client.get(target.connectorUri());
        } catch (RedfishException e) {
            return failure(path, value, null, e);
        }
        JsonNode excerpt = connector.get(target.excerptProperty());
        if (excerpt == null || !excerpt.isObject()) {
            return refused(Refusal.CONTROL_ABSENT, path, value, null,
                    target.excerptProperty() + " is not published now");
        }
        Double previous = number(excerpt.get("SetPoint"));
        String mode = RedfishJson.text(excerpt, "ControlMode");
        if ("Disabled".equals(mode)) {
            return refused(Refusal.CONTROL_DISABLED, path, value, previous,
                    "control loop is Disabled; the driver never enables a loop "
                            + "as a side effect of a setpoint write");
        }
        if (mode != null && !CduModelBuilder.KNOWN_CONTROL_MODES.contains(mode)) {
            return refused(Refusal.UNKNOWN_CONTROL_MODE, path, value, previous,
                    "unknown ControlMode: " + mode);
        }
        Double min = number(excerpt.get("AllowableMin"));
        Double max = number(excerpt.get("AllowableMax"));
        if ((min != null && value < min) || (max != null && value > max)) {
            return refused(Refusal.OUT_OF_RANGE, path, value, previous,
                    "allowable range is [" + min + ", " + max + "]"
                            + (target.units() == null ? "" : " " + target.units())
                            + "; refused, not clamped");
        }

        String dataSourceUri = RedfishJson.text(excerpt, "DataSourceUri");
        String patchedUri;
        ObjectNode body = mapper.createObjectNode();
        if (dataSourceUri != null && !dataSourceUri.isBlank()) {
            // Device-published, so not trusted with the driver's credentials
            // beyond the service root: a Control lives under it, an account
            // service or a firmware endpoint is not a setpoint target.
            String normalized;
            try {
                normalized = client.normalizePath(dataSourceUri);
            } catch (IllegalArgumentException e) {
                return refused(Refusal.DEVICE_REFUSED, path, value, previous,
                        "unusable DataSourceUri: " + e.getMessage());
            }
            String root = client.config().serviceRootPath();
            String rootTrimmed = root.endsWith("/") ? root.substring(0, root.length() - 1) : root;
            if (!normalized.equals(rootTrimmed) && !normalized.startsWith(rootTrimmed + "/")) {
                return refused(Refusal.DEVICE_REFUSED, path, value, previous,
                        "DataSourceUri " + normalized + " is outside the service root "
                                + rootTrimmed + "; refused as a write target");
            }
            patchedUri = normalized;
            body.put("SetPoint", value);
        } else {
            patchedUri = target.connectorUri();
            body.putObject(target.excerptProperty()).put("SetPoint", value);
        }
        try {
            client.patchJson(patchedUri, body);
        } catch (IllegalArgumentException e) {
            // A DataSourceUri that escapes the origin is a device defect to
            // report, not a URL to follow.
            return refused(Refusal.DEVICE_REFUSED, path, value, previous,
                    "unusable DataSourceUri: " + e.getMessage());
        } catch (RedfishException e) {
            return failure(path, value, previous, e);
        }

        Double deviceValue = null;
        String readBackProblem = null;
        try {
            JsonNode after = client.get(target.connectorUri());
            JsonNode afterExcerpt = after.get(target.excerptProperty());
            deviceValue = afterExcerpt != null && afterExcerpt.isObject()
                    ? number(afterExcerpt.get("SetPoint")) : null;
            if (deviceValue == null) {
                readBackProblem = "read-back carries no SetPoint";
            }
        } catch (RedfishException e) {
            readBackProblem = "read-back failed: " + e.getMessage();
        }
        boolean verified = deviceValue != null
                && Math.abs(deviceValue - value) <= tree.config().readBackTolerance();
        return new WriteResult(
                verified ? Outcome.ACCEPTED_VERIFIED : Outcome.ACCEPTED_UNVERIFIED,
                Refusal.NONE, path, value, previous, deviceValue, patchedUri,
                verified ? "device holds " + deviceValue
                        : readBackProblem != null ? readBackProblem
                                : "device holds " + deviceValue + ", requested " + value);
    }

    private static Double number(JsonNode node) {
        return node != null && node.isNumber() ? node.asDouble() : null;
    }

    private static WriteResult refused(Refusal refusal, String path, double value,
                                       Double previous, String detail) {
        return new WriteResult(Outcome.REFUSED, refusal, path, value, previous, null, null,
                detail);
    }

    private static WriteResult failure(String path, double value, Double previous,
                                       RedfishException e) {
        Refusal refusal = e instanceof RedfishHttpException
                ? Refusal.DEVICE_REFUSED : Refusal.TRANSPORT_FAILURE;
        return refused(refusal, path, value, previous, e.getMessage());
    }
}
