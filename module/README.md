# Ignition module (Phase 3)

The Ignition 8.3 gateway module: device config, OPC UA browse /
subscribe / write bridge over `redfish-core`, diagnostics tags, and the
CSV-to-device mapping. Thin by design (`../docs/DESIGN.md` section 2) —
every protocol opinion lives in core; this module owns lifecycle, nodes,
and translation at the boundary. If core ever needs an Ignition type, the
layering is wrong.

The module is the general **Redfish Driver**; equipment classes are
device types under it. **Redfish Cooling (CDU)** was the first (D-23);
**Redfish Power (PDU)** — rack PDUs and rack transfer switches in one
type, classified by the service, metering first — is the second (D-24).
The power form has no writes field at all: outlet switching, breaker and
transfer control are deferred (`../docs/POWER-WRITES.md`), every power
tag write refuses by name with nothing sent, and CSV rows select the type
with optional `device_type` (absent = cooling). Power is simulator- and
mockup-proven in core, unit-tested here, and **live-gated in Ignition
8.3.10 on Dec 22, 2026** against the simulator (913-tag PDU, 8.00
requests a second whole-tree, ATS transfer, writes refused with nothing
sent). No real PDU has answered it.

**Status, plainly: simulator-proven in Ignition 8.3.10, hardware zero,
unsigned.** Live gates (Dec 2026) installed it against the project
simulator and proved TOFU TLS, browse, coalesced polling counted at the
simulator, fault quality, verified setpoint writes, raw paths, on-demand
reads, 404 re-discovery, a 20-minute soak, and permission-gated routes.
The Dec 22, 2026 admin sitting added session/Basic auth from gateway
secrets, the generated form, internal tags, diagnostics rendering and
CSV apply; the power gate the same day covered the PDU/ATS type.
Designer rendering is still unproven, and no real CDU or PDU has answered
any of it. What remains open is listed at the bottom, in
`../docs/KNOWN-ISSUES.md`, and in `../docs/DECISIONS.md` (D-16, D-21).

## Layout

| Path | What |
|---|---|
| `gateway/` | Gateway scope: hook, device extension point, config record, the device bridge, translation, tests |
| `build/` | `.modl` packaging with the Ignition Maven plugin, license, module doc page |

Module id `org.redfishignition.driver`, device type
`org.redfishignition.RedfishCooling`, free module (MIT, no licensing).
The `.modl` contains the gateway scope, redfish-core, and Jackson.
slf4j, the SDK and Milo are the platform's; Jackson 2 ships in the
.modl, because a module classloader cannot see the platform's copy
(live gate, Dec 2026).

## Building

JDK 17, Maven 3.9+, and network access to Inductive Automation's public
Nexus for the SDK (declared in `module/pom.xml`). From the repository
root:

```sh
mvn verify
```

That builds core, the simulator, the gateway scope with its tests, and
`module/build/target/Redfish-Driver-unsigned.modl`. Compiled
against SDK **8.3.10** exactly, and the module requires 8.3.10 rather
than claiming compatibility with 8.3 releases whose driver API was never
checked.

### Signing

The Maven plugin produces an **unsigned** `.modl`; signing is a separate,
maintainer-held step and no keystore or certificate lives in this
repository. To sign a release: a code-signing certificate (self-signed or
CA-issued) in a Java keystore, its full chain in PKCS7 form, and
Inductive Automation's module-signer tool, per the SDK guide's "Module
Signing" page. For development only, a non-production gateway can load
unsigned modules with `-Dignition.allowunsignedmodules=true` in its
wrapper configuration — never on a production gateway.

## The device

Both device types, one runtime. One device = one Redfish service. Config, in the platform's generated
extension-point form:

- **Connection** — hostname/IP or full base URI, port, service root,
  and an explicit plain-HTTP lab opt-in. A bare address is HTTPS; ticking
  the lab box never downgrades it — plain HTTP takes an explicit
  `http://` URI *and* the opt-in. Credentials in the address are refused.
- **Security** — session auth (default), Basic, or none; username; the
  password as a gateway **secret** (embedded or provider-referenced,
  fetched on demand, never logged); TLS TOFU (default), pinned, system
  trust store, or labelled bench-off. The TOFU pin persists in the
  device's own gateway folder (`tls-pinned-fingerprint.txt`, with re-pin
  instructions in the file) and shows in diagnostics.
- **Polling** — scan floor (default 1 s, minimum 100 ms), concurrency
  1–4 (default 2), timeouts, verified-`$expand` on/off, discovery retry.
- **Writes** — cooling only, off by default. On, only the five
  allowlisted secondary-loop setpoints exist. The power form has no
  writes section.

Behaviour worth knowing before the first screen:

- Discovery runs on a shared pool at startup; the root and
  `Diagnostics/Driver/` nodes exist before and whether or not it
  succeeds, so a faulted device can still say why. Transport faults
  retry; **auth failures and TLS pin mismatches do not** — lockouts and
  changed certificates need an operator, not persistence.
- Subscriptions compile whole into core's coalescing plan (debounced, so
  tag creation bursts are one plan, not a refetch storm). Tag-group rates
  clamp at the scan floor; diagnostics report coalescing, backoff and
  overload. Idle device = zero HTTP requests.
- Quality: bad stays bad with no value (a blind leak detector is
  `Bad_SensorFailure`, never `false`), uncertain keeps its value, aging
  within grace stays Good with its original timestamp. OPC UA codes carry
  no prose; the words are in the log and diagnostics tags.
- Subscribed reads return the last polled value. An unsubscribed curated
  or `Raw/` node reads the device once, coalesced by resource and held to
  the scan floor (failures included), so a read loop cannot hammer the
  controller; `maxAge` is honoured, and `maxAge` 0 asks for a fresh fetch.
- A 404 on a discovered resource triggers auto re-discovery: debounced,
  one at a time, at most one attempt per minute. The tree reconciles
  (vanished curated tags leave browse), subscriptions recompile whole,
  and a failed attempt keeps the old tree. `Rediscoveries` /
  `LastRediscovery` carry the story; `ScanFloorClamping` names clamped
  tags, asked vs polled (external OPC clients get the floor revised by
  the platform before the driver sees the ask, so it cannot fire for them).
- An **empty tree retries on its own bounded backoff** (30 s floor,
  doubling to a 15-minute cap, jittered, never giving up): a tree with no
  units polls nothing, so no 404 could ever announce the equipment's
  return. `EmptyTreeRetry` says where it is. Auth and TLS-pin failures
  stop it, as everywhere.
- `Raw/` tags are manually addressed subscriptions, never browsed nodes,
  read-only always, in the same poll plan.
- Writes block for the device's answer (read, PATCH, read-back), refuse
  by name with distinct status codes, and leave the full story in
  `Diagnostics/Driver/LastWriteResult`.
- Diagnostics are tags first: status, last error, firmware, TLS pin vs
  observed, session, `$expand` state, request counts and latency
  percentiles, coalescing ratio, backoff, overload factor. The same
  snapshots also serve a permission-gated page and JSON (below), where
  per-resource poll health fits.

## Routes

Under the platform data-route prefix for this module
(`/data/org.redfishignition.driver/...`), platform permissions throughout
— no open route:

| Route | Permission | What |
|---|---|---|
| `GET /diagnostics` | READ | Fleet diagnostics page, server-rendered, no JavaScript, device text escaped |
| `GET /diagnostics.json` | READ | The same snapshots as JSON |
| `GET /csv-template` | READ | Provisioning CSV shape |
| `POST /csv-import` | WRITE | Fleet provisioning. **Dry run by default**; `?dryRun=false` applies |

CSV import is create-only (existing names skipped by name, never
overwritten), validate-then-apply with a per-row JSON report, secrets
only as `provider:secret-name` references. Devices are pushed as config
resources through the gateway's ConfigurationManager, encoded by the
platform's own extension-point codec. An API token is the intended
provisioning path; a browser POST also needs the platform CSRF token.

## Not done, named

- **Hardware and Designer.** No real CDU or PDU; Designer rendering,
  OEM/vendor payloads and `$expand`-ignored shapes live remain unproven.
  Ranked in `../docs/KNOWN-ISSUES.md`.
- **Orphan polling** after abrupt external OPC client death is platform
  session-reaping behaviour, documented with the SDK investigation in
  `../docs/KNOWN-ISSUES.md` rather than watchdogged at the risk of
  internal tags.
- The platform's sampling-metrics page (`getSamplingMetrics` is not
  overridden; the honest numbers are tags and the diagnostics page).
- UNECE-coded `EngineeringUnits` OPC properties: units are stated in
  node descriptions, never converted, until a code table is verified.
- Health probe for idle devices, mode changes, everything in DESIGN
  section 12.

## Assumptions: confirmed and open

Live gates confirmed the root NodeId shape, writes through the address
space, the durable device folder (TOFU pin across restarts), and positive
sampling intervals with the scan floor held. External nodeless `Raw/`
monitored items were refused by the platform; a read materialises an
unbrowsed node, after which subscription works. The Dec 22, 2026 admin
sitting also confirmed internal nodeless `Raw/` tags with no prior OPC
read, the generated config form (nested record, enum selects, secret
field, defaults), and measured the scan floor: the platform revises a
50 ms tag group to the 1000 ms floor before the driver sees the ask, so
`ScanFloorClamping` cannot fire as built (KNOWN-ISSUES issue 7). Still
open: what an internal item's Milo session looks like (the
orphan-polling question), and Designer rendering.
