# Design — Redfish Ignition

Status: December 2026 design, simulator-proven in Ignition 8.3.10
(DECISIONS D-21); no real CDU has validated any of this yet. Where this document and a real device
disagree, the device wins and this document gets corrected.

Normative references (cited, never reproduced): DMTF **DSP0266**
(Redfish Specification, protocol), **DSP0268/DSP8010** (data model and
schemas), **DSP2064** (Redfish for Liquid Cooling Equipment). Property
names below were checked against the published DMTF schema files;
anything not checked is flagged as assumed in §14.

## 1. Problem and scope

Get CDU and liquid-cooling telemetry into Ignition 8.3 as first-class
OPC tags — stable paths, engineering units, honest quality — from any
vendor's Redfish service, without scripting HTTP per site and without
dumping raw JSON into the tag database.

First equipment class: CDUs (`CoolingUnit` with `EquipmentType: CDU`),
with heat exchangers, immersion units and RPUs falling out of the same
`CoolingUnit` model where they cost nothing extra. Second, by decision
entry D-24: rack power — rack PDUs and rack transfer switches
(`PowerDistribution`), metering first, switching deferred
(`docs/POWER.md`, `docs/POWER-WRITES.md`). Everything else is a non-goal
(§12). Neither class is proven on hardware yet (D-12).

Two facts drive the whole design:

1. **Redfish is a link-following, schema-versioned, mostly-optional
   model.** Almost every property a controls engineer wants is optional
   in the schema, IDs and tree layout are vendor choices, and protocol
   features like `$expand` may or may not exist. A driver that hardcodes
   `/redfish/v1/ThermalEquipment/CDUs/1/...` works on exactly one mockup.
2. **The endpoint is a small embedded controller, often shared with the
   equipment's own control and local UI.** Polling must be coalesced,
   rate-honest and concurrency-capped. Hammering a CDU's management CPU
   to make a trend look smooth is a failure mode, not a feature.

## 2. Architecture

```
redfish-core      JDK 17 only (+ Jackson, slf4j). No Ignition types.
  transport       JDK HttpClient, sessions, TLS pinning, retries
  discovery       ServiceRoot -> ThermalEquipment -> units, by links
  model           curated, transport-agnostic CDU model (§4, §11)
  poll            resource-coalescing scan engine (§6)
  raw             URI + JSON-pointer escape hatch (§5)

cdu-simulator     Standalone dynamic Redfish CDU. No dependency on
                  redfish-core, by design (§13).

module/           Ignition 8.3 gateway module (Phase 3). Device config,
                  OPC browse/subscribe/write bridge, diagnostics pages,
                  CSV provisioning. Thin: it adapts core, it does not
                  reimplement it.
```

Layering rule: if `redfish-core` ever needs an Ignition type to compile,
the layering is wrong. The core speaks in its own value/quality/timestamp
types; the module translates at the boundary.

Device types (D-23, D-24): the module is the general Redfish Driver, and
equipment classes are device types — Ignition device extension points,
returned as a list by the module hook (`getDeviceExtensionPoints()`).
Cooling (CDU) was the first entry; Power (PDU) is the second, and it
refactored the seams D-23 named rather than pre-built: CSV rows carry an
optional `device_type` and the store encodes each type's own config
shape, discovery walks to `ThermalEquipment` or `PowerEquipment` per
type, and the power config record has no writes field at all. Core
transport, auth/TLS, poll engine, quality and the raw hatch are shared
as-is; the curated model, browse tree and write path are per device type,
because curation is exactly the part that must not be generalised into a
JSON crawl. One device runtime class serves both: the kind selects
discovery, model builder, status words and writes, nothing else. The
power model itself is `docs/POWER.md`; this document's section 4 remains
the cooling tree.

HTTP is the JDK `HttpClient` (HTTP/1.1 by default for embedded stacks;
connection reuse on, redirects off for API paths). JSON is Jackson 2.x
tree model (`JsonNode`) at the wire boundary — Redfish payloads are
open, versioned and OEM-extended, so strict POJO binding would break on
exactly the vendor differences the driver must survive. Typed access
happens in the model layer, defensively, property by property.

## 3. Discovery

Never hardcode IDs or assume collection names beyond the schema-defined
link properties.

1. `GET /redfish/v1/` (`ServiceRoot`). Read `RedfishVersion`,
   `ProtocolFeaturesSupported` (§6), and the links that matter:
   `ThermalEquipment`, `Chassis`, `SessionService`/`Links.Sessions`.
   A service with no `ThermalEquipment` link is reported as
   "no thermal equipment". An empty tree re-discovers on bounded backoff
   (D-22): it polls nothing, so nothing else could ever notice the
   equipment arriving.
2. Follow `ThermalEquipment`; follow whichever of `CDUs`,
   `HeatExchangers`, `ImmersionUnits`, `RPUs`, `CoolingLoops` are
   present. Each is a collection; members come from `Members[].@odata.id`
   (honouring `Members@odata.count` and next-link paging if present).
3. For each `CoolingUnit`, follow the links it actually publishes:
   `PrimaryCoolantConnectors`, `SecondaryCoolantConnectors`, `Pumps`,
   `Filters`, `Reservoirs`, `LeakDetection`, `EnvironmentMetrics`, and
   its containing chassis link (for `Sensors`, `Controls`, and — on
   newer services — `LeakDetectors`, §9).
4. Record, per resource: URI, `@odata.type` (schema + version), `Id`,
   `Name`, and which curated properties were present at discovery.
   Discovery output is a snapshot with a timestamp; re-discovery is
   explicit (config change, operator action, or a 404 on a known
   resource), never a silent background crawl.

Identity: the browse tree keys equipment by a sanitized, stable segment
derived from `Id` (falling back to a discovery index), and keeps the
real URI in diagnostics. If a vendor renames IDs across firmware
updates, that is visible breakage with a clear cause — preferable to
fuzzy matching that silently binds tags to the wrong pump.

Schema versions are read, not enforced. A `CoolantConnector.v1_0_x`
simply has no control excerpts (§8); unknown newer properties are
ignored by the curated model and remain reachable via `Raw/`.

## 4. Curated browse tree

One Ignition device = one Redfish service (one CDU controller, in the
common case). Paths below are relative to the device. `<unit>` is the
equipment segment (e.g. `CDU_1`); when a service exposes exactly one
unit the segment is still present, so paths do not change shape when a
second unit appears.

Types: `F8` double, `I8` long, `Bool`, `String`. Units are set as OPC
engineering units where the platform supports it, and are part of the
tag documentation regardless. All curated values are read-only except
§8 setpoints. Properties absent at discovery are not browsed; a
property that later goes `null` stays browsed and reports bad quality
(§7) — tags must not vanish because a sensor hiccupped.

### 4.1 Unit

| Path | Type | Units | Source |
|---|---|---|---|
| `<unit>/Status/Health` | String | — | `CoolingUnit.Status.Health` |
| `<unit>/Status/State` | String | — | `CoolingUnit.Status.State` |
| `<unit>/Status/HealthRollup` | String | — | `CoolingUnit.Status.HealthRollup` |
| `<unit>/Info/EquipmentType` | String | — | `EquipmentType` |
| `<unit>/Info/Manufacturer` | String | — | `Manufacturer` |
| `<unit>/Info/Model` | String | — | `Model` |
| `<unit>/Info/SerialNumber` | String | — | `SerialNumber` |
| `<unit>/Info/FirmwareVersion` | String | — | `FirmwareVersion` |
| `<unit>/Info/CoolingCapacityWatts` | F8 | W | `CoolingCapacityWatts` |

Identity/rating values are slow-class (§6): they are inventory, not
telemetry, and polling them at scan rate wastes the controller.

### 4.2 Loops (the point of the exercise)

`Primary` = facility side, `Secondary` = technology/rack side, matching
`PrimaryCoolantConnectors` / `SecondaryCoolantConnectors`. One connector
is the common case; multiple connectors index as `Primary_1`, `Primary_2`
(single connector keeps the clean name only if it is the sole member at
discovery — decision D-07).

Each measurement is a Redfish sensor excerpt (`Reading`, plus
`DataSourceUri` pointing at the full `Sensor` when published). The
curated tag is the excerpt `Reading`; thresholds and sensor detail stay
in `Raw/` until a real use case promotes them.

| Path (per loop) | Type | Units | `CoolantConnector` property |
|---|---|---|---|
| `Flow` | F8 | L/min | `FlowLitersPerMinute.Reading` |
| `SupplyTemperature` | F8 | °C | `SupplyTemperatureCelsius.Reading` |
| `ReturnTemperature` | F8 | °C | `ReturnTemperatureCelsius.Reading` |
| `DeltaTemperature` | F8 | K | `DeltaTemperatureCelsius.Reading` |
| `SupplyPressure` | F8 | kPa | `SupplyPressurekPa.Reading` |
| `ReturnPressure` | F8 | kPa | `ReturnPressurekPa.Reading` |
| `DeltaPressure` | F8 | kPa | `DeltaPressurekPa.Reading` |
| `HeatRemoved` | F8 | kW | `HeatRemovedkW.Reading` |
| `Status/Health`, `Status/State` | String | — | `Status.*` |
| `Info/ConnectorType` | String | — | `CoolantConnectorType` (`Pair`/`Supply`/`Return`/`Inline`/`Closed`) |
| `Info/RatedFlow` | F8 | L/min | `RatedFlowLitersPerMinute` |
| `Info/RatedPressure` | F8 | kPa | `RatedPressurekPa` |

No derived values in the curated tree. If the device does not publish
`DeltaTemperatureCelsius`, the driver does not invent it from supply and
return — a computed tag in Ignition, owned by the engineer, is honest;
a driver-fabricated "reading" is not (D-05). Same for heat removed.

Units are the schema's units, always SI as published. No unit conversion
in the driver; Ignition does presentation.

### 4.3 Pumps, filters, reservoirs

| Path | Type | Units | Source |
|---|---|---|---|
| `<unit>/Pumps/<p>/SpeedPercent` | F8 | % | `Pump.PumpSpeedPercent.Reading` |
| `<unit>/Pumps/<p>/SpeedRPM` | F8 | rev/min | pump sensor excerpt `SpeedRPM`, when present |
| `<unit>/Pumps/<p>/ServiceHours` | F8 | h | `Pump.ServiceHours` |
| `<unit>/Pumps/<p>/Status/*` | String | — | `Pump.Status.*` |
| `<unit>/Pumps/<p>/InletPressure` | F8 | kPa | `Pump.InletPressurekPa.Reading` |
| `<unit>/Filters/<f>/DeltaPressure` | F8 | kPa | `Filter.DeltaLiquidPressurekPa.Reading` (note "Liquid") |
| `<unit>/Filters/<f>/ServiceHours`, `RatedServiceHours` | F8 | h | `Filter.*` |
| `<unit>/Filters/<f>/Status/*` | String | — | `Filter.Status.*` |
| `<unit>/Reservoirs/<r>/LevelPercent` | F8 | % | `Reservoir.FluidLevelPercent.Reading` |
| `<unit>/Reservoirs/<r>/InternalPressure` | F8 | kPa | `Reservoir.InternalPressurekPa.Reading` |
| `<unit>/Reservoirs/<r>/CapacityLiters` | F8 | L | `Reservoir.CapacityLiters` |
| `<unit>/Reservoirs/<r>/Status/*` | String | — | `Reservoir.Status.*` |

Names verified against the schema files in Phase 1 (docs/SCHEMA-NOTES.md);
the Phase 0 table held them back rather than guess, and the code only ever
saw the verified spellings. No percent-life for filters: the schema does
not publish one, and D-05 applies.

### 4.4 Leak detection

| Path | Type | Source |
|---|---|---|
| `<unit>/LeakDetection/Status/*` | String | `LeakDetection.Status.*` |
| `<unit>/LeakDetection/<d>/DetectorState` | String | `LeakDetector.DetectorState` (`OK`/`Warning`/`Critical`, plus `Absent`/`Unavailable` on newer schemas) |
| `<unit>/LeakDetection/<d>/LeakDetected` | Bool | derived: `DetectorState` is `Warning` or `Critical` |
| `<unit>/LeakDetection/<d>/DetectorType` | String | `LeakDetectorType` (e.g. `Moisture`, `FloatSwitch`) |

`LeakDetected` is the one deliberate derivation in the tree: alarming on
a boolean is how Ignition engineers work, the mapping is stated here in
one line, and the raw state string sits next to it. `Absent`/
`Unavailable` map to bad quality, never to `false` — a blind detector
must not read as "dry" (§7).

### 4.5 Environment

From the unit's `EnvironmentMetrics` when published, verified names
(docs/SCHEMA-NOTES.md): `Temperature`, `AmbientTemperature`, `Humidity`,
`DewPoint`, `DewPointProximity`, `Power` (W — controller and pumps draw,
not heat removed) and `Energy` (kWh), each only if its excerpt is present.
Dew point matters for condensation control, so a published one is curated;
an absent one is not computed (D-05).

Chassis `Sensors` are a placeholder folder, not curated tags: their
readings already arrive through the excerpts above, and thresholds stay in
`Raw/` until a use case promotes them. Inventory is the units' `Info/`
tags; `Diagnostics/` holds real tags (Redfish version, discovery outcome,
resource URIs), not placeholders.

## 5. Raw escape hatch

```
Raw/<url-encoded-resource-path>#<json-pointer>
e.g. Raw/%2Fredfish%2Fv1%2FChassis%2F1%2FSensors%2FInlet#/Reading
```

Rules:

- The resource path must be same-origin and under the service root;
  absolute URLs, `..` escapes and non-Redfish paths are refused.
- JSON Pointer per RFC 6901 (`/Oem/Vendor/ValvePosition`, array indices
  allowed). Missing pointer = bad quality with a named reason, not zero.
- Type is inferred once from the first good value (number → F8, boolean,
  string) and then held; a later type change is bad quality, not a
  silent retype.
- Raw reads join the same coalescing engine: ten raw tags on one resource
  are still one GET per scan class.
- Raw is **read-only, always**. Writes exist only for allowlisted
  curated setpoints (§8). A generic "PATCH any JSON" tag is a footgun
  with a network cable.

Browse does not enumerate `Raw/` (that would be the JSON crawl this
project exists to avoid); raw tags are addressed explicitly, with a
diagnostics helper to test a path before committing a tag to it.

## 6. Poll engine: resource-coalescing, rate-honest

The unit of polling is the **resource**, not the tag.

- Subscriptions compile to a plan: `resource URI -> set of extractors`,
  bucketed by scan class. A scan class tick issues **at most one GET per
  resource**, however many tags read from it. A CDU's whole secondary
  loop is one `CoolantConnector` GET; that is the model working as
  DSP2064 intended, and the driver must not undo it tag by tag.
- Scan classes come from Ignition tag groups. The driver enforces a
  configurable per-device floor (default 1 s; telemetry on embedded
  controllers rarely updates faster, and pretending otherwise just
  queues). Requests faster than the floor are coalesced to the floor
  and diagnostics say so — honest rates over flattering ones.
- **Shared scheduler** across devices (bounded thread pool, no
  thread-per-device, no thread-per-tag); **per-device concurrency cap
  2 by default, configurable 1–4**. One slow CDU must not starve the
  fleet; one fast gateway must not flatten one CDU.
- Timeouts: connect and request timeouts per device (defaults in the
  seconds range, not minutes); a timed-out resource backs off
  exponentially with jitter, capped, and its tags go stale→bad per §7
  instead of the engine retrying in a tight loop.
- Keep-alive connection reuse; session token reuse (§7 auth). TLS
  handshakes per poll would dwarf the payloads.
- No polling of unsubscribed resources. Discovery data may seed initial
  values with discovery timestamps; after that, subscribed resources
  only. Idle device = zero requests beyond an optional, slow, explicit
  health probe.

### `$expand` negotiation and fallback

DSP0266 makes query parameters optional and advertises them in
`ServiceRoot.ProtocolFeaturesSupported` (`ExpandQuery` with
`ExpandAll`/`Links`/`NoLinks`/`Levels` detail, `ExcerptQuery`,
`SelectQuery`, `FilterQuery`, …). The engine:

1. Reads `ProtocolFeaturesSupported` at discovery. Absent = assume
   nothing.
2. Uses `$expand` only where it provably reduces requests for the
   current plan (e.g. a collection whose members are all subscribed),
   at the shallowest level that does the job, and `excerpt` only where
   excerpted properties cover every extractor on that resource.
3. **Verifies, then trusts.** Some stacks silently ignore unsupported
   query parameters instead of returning 501. First expanded response
   is checked for actually-inlined members; if expansion did not happen,
   the feature is marked broken for that device and the engine falls
   back to per-resource GETs. 501/507 responses do the same. Fallback is
   sticky per session and visible in diagnostics.
4. Never requires `$expand` for correctness. Per-resource GETs are the
   reference path; expansion is an optimization with an off switch.
5. A collection is one work unit only while expansion inlines it
   (D-25). Otherwise its members are work units across the device cap,
   claimed stalest first with their own backoff, workers time-sliced on
   the shared pool — and when asked GET/s times measured latency does
   not fit the cap, diagnostics name the demand factor and the
   sustainable period while quality degrades on schedule. The cap is
   never exceeded to chase a rate.

## 7. Auth, TLS, and quality

### Authentication

- **Session auth first** (DSP0266): `POST` to the sessions collection
  discovered from the service root, keep the `X-Auth-Token`, send it on
  every request, `DELETE` the session on clean shutdown. Sessions are
  a finite resource on embedded controllers — one session per device,
  reused, never one per poll.
- On 401: one re-authentication attempt, then the device is marked
  auth-failed with the status in diagnostics. No credential-guessing
  loops; lockout policies on real controllers punish them.
- HTTP Basic only as an explicit per-device option for stacks without
  sessions, and never over plain HTTP unless the operator has explicitly
  accepted that in config (lab devices exist; silent downgrade does not).
- Credentials live in Ignition's secret handling in the module phase;
  core takes them as opaque suppliers and never logs them. Tokens are
  never logged either.

### TLS: TOFU fingerprint pinning

CDU controllers will mostly present self-signed certificates. The two
bad options are "verify against public CAs" (nothing connects) and
"trust everything forever" (anyone on the segment can impersonate a
CDU). The design:

- Default: **trust on first use**. First connection records the leaf
  certificate's SHA-256 fingerprint and shows it in device diagnostics
  for the operator to confirm out of band.
- Later connections must match the pinned fingerprint. Mismatch =
  connection refused, device faulted with a named reason, operator must
  explicitly re-pin (certificate rotation is a real event; silent
  acceptance is not an option).
- Options per device: system trust store (sites with real PKI), pinned
  fingerprint supplied up front (provisioning at scale), and — labelled
  as what it is — verification off for bench work.
- Hostname verification follows the mode: meaningful with PKI, replaced
  by the pin under TOFU (self-signed certs rarely carry the right SAN).

### Quality mapping

Ignition quality must distinguish "the value is X" from the several ways
of not knowing. Mapping (module phase binds these to platform quality
codes; core keeps its own enum):

| Condition | Quality | Value |
|---|---|---|
| Fresh reading, `Status.State` enabled-ish | Good | reading |
| `Status.Health` `Warning`/`Critical` | Good (health is data, §4) | reading; health tags carry the alarm |
| Property `null` or excerpt without `Reading` | Bad — no value | none |
| `Status.State` `Absent` | Bad — absent | none |
| `Status.State` `UnavailableOffline` / `StandbyOffline` | Bad — offline | none |
| `Status.State` `StandbySpare` | Good | reading (a spare at 0 is the truth, not a fault) |
| `Status.State` `Degraded` / `Disabled` / transitional (`Starting`, `Updating`, …) / unknown | Uncertain, named | reading |
| Status, identity and diagnostics tags | follow the poll only | published string, even when it says `Absent` |
| Detector `Absent`/`Unavailable` | Bad — blind detector | none, never `false` |
| Resource 404 (was present at discovery) | Bad — gone; flag re-discovery | none |
| Auth failure / TLS pin mismatch | Bad — device fault | none |
| Poll overdue but within grace (default 3× scan period) | Good, aging timestamp | last value, original timestamp |
| Poll overdue past grace / backoff | Bad — stale | none |
| Type change on a raw tag | Bad — type mismatch | none |

Timestamps are acquisition time (response received), not gateway
processing time, and never refreshed without a new reading. Stale data
wearing a fresh timestamp is the worst lie a driver can tell.

## 8. Writes: read-only default, opt-in setpoints

Default for every device: **read-only**. Enabling writes is a per-device
config decision, and even then only these curated setpoints exist,
from the 2024.4 `CoolantConnector` control excerpts (secondary loop
only, per the schema):

| Tag | Units | Control excerpt |
|---|---|---|
| `Secondary/Setpoints/Flow` | L/min | `FlowControlLitersPerMinute` |
| `Secondary/Setpoints/SupplyTemperature` | °C | `SupplyTemperatureControlCelsius` |
| `Secondary/Setpoints/ReturnTemperature` | °C | `ReturnTemperatureControlCelsius` |
| `Secondary/Setpoints/DeltaPressure` | kPa | `DeltaPressureControlkPa` |
| `Secondary/Setpoints/DeltaTemperature` | K | `DeltaTemperatureControlCelsius` |

Mechanics, stated carefully because excerpts are easy to get wrong — and
corrected in Phase 2, when the schema notes and the simulator disagreed
with this paragraph's first draft. A control excerpt *may* carry a
`DataSourceUri` pointing at a `Control` resource, but many stacks publish
no `Control` resources at all and take the write on the connector as a
partial excerpt (`{"SupplyTemperatureControlCelsius": {"SetPoint": 32}}`,
docs/SCHEMA-NOTES.md). Both are real, so both are handled: writes `PATCH`
the `Control` when the live excerpt publishes a `DataSourceUri`, and the
connector otherwise. The `Control` body (`{"SetPoint": …}`) is unverified
against hardware, which is exactly why every write is read back and the
result reports what the device holds, not what was sent. A `DataSourceUri`
that escapes the origin is refused, never followed.

A **Disabled** loop refuses setpoint writes by name. Writing into a
disabled control either does nothing or silently arms a loop the CDU is
not running, and the driver never enables a loop as a side effect. A
missing `ControlMode` is not Disabled and is allowed; an unknown mode
string refuses. Mode, allowable min and max sit beside each setpoint as
read tags, so the refusal is never a mystery.

Guardrails:

- Range-check against the control's published allowable min/max when
  present; refuse out-of-range writes by name rather than clamping
  silently.
- Respect control-mode reality: a CDU regulating on delta-P will not
  also hold a flow setpoint. The schema notes services may adjust other
  controls to prevent conflicts; the driver surfaces each control's mode
  as a read tag and never enables a control loop as a side effect of a
  setpoint write. Mode changes, if ever supported, will be their own
  explicit, separately-gated tags.
- Read-back after write; report what the device holds, not what was sent.
- No pump `SetMode`/enable actions, no reset actions, no valve forcing
  in the first write phase. Setpoints are the use case; equipment
  start/stop from a brand-new driver is not.
- Every write logged (device, tag, old, new, result) without credentials.

## 9. Leak detector locations, pre/post-2025.4

Leak detection moved house across releases: detectors were reached via
the unit's `LeakDetection` resource; 2024.4 added `LeakDetectors` under
`Chassis`, and 2025.4 deprecated the older location in favour of the
chassis collection, with `LeakDetection` groups referencing the
detectors. (Release attributions from DMTF release material; exact
deprecation wording to re-verify in Phase 1, §14.)

Driver rule: **follow links, union the results, dedupe by URI.** Start
from `CoolingUnit.LeakDetection` and its group/detector references, add
the containing chassis's `LeakDetectors` if present, dedupe on canonical
URI. The browse tree (§4.4) is identical either way — firmware updates
that relocate detectors should not re-path anyone's leak alarms if the
detector IDs hold.

## 10. Provisioning and diagnostics

### Bulk CSV provisioning

Fleets of CDUs are provisioned from a spreadsheet in real life; the
module phase provides CSV import (and export of the same shape) rather
than click-per-device:

```csv
name,address,port,tls_mode,fingerprint,username,secret_ref,scan_floor_ms,concurrency,writes_enabled,description
cdu-a1,192.0.2.11,443,tofu,,monitor,vault:cdu-monitor,1000,2,false,Row A position 1
```

(Addresses above are documentation-range examples.) Passwords are never
in the CSV: `secret_ref` names a secret the gateway already holds.
Import is validate-then-apply with a per-row report; a bad row fails that
row, not the fleet, and never half-applies a device.

### Diagnostics

Per device, from the start — a driver you cannot interrogate is a driver
you cannot trust:

- Service root facts: Redfish version, vendor/model/firmware as
  published, `ProtocolFeaturesSupported`, and what the engine actually
  uses vs. marked broken (§6).
- Discovery snapshot: resources, types/versions, curated properties
  present/absent, last discovery time and trigger.
- Poll health: requests/s, per-resource latency (last/avg/max), errors
  by class (timeout, 4xx, 5xx, TLS, auth), backoff state, coalescing
  ratio (tags served per GET), scan-floor clamping in effect.
- Session state and age, TLS mode and pinned fingerprint.
- Last error per resource, in words, with the HTTP status and the
  Redfish extended error info when the service provides it.

## 11. Transport-agnostic model (Modbus later, not built)

Most field CDUs today speak Modbus or BACnet; Redfish CDUs are the early
edge. The curated model (§4) is therefore defined in transport-agnostic
terms — unit, loop, pump, detector, reading+quality+timestamp — with
Redfish as its first binding. A future Modbus binding would map vendor
register maps onto the same tree, so tags and screens survive a protocol
change.

That is a layering constraint, **not a roadmap commitment**. No Modbus
code, register maps or vendor profiles are built in this project until
the Redfish driver is proven on hardware and the maintainer decides the
second transport earns its keep. BACnet likewise untouched.

## 12. Non-goals

Explicitly out, so scope creep has to argue with a document:

- Servers/BMCs (`ComputerSystem`, BIOS, storage, networking, firmware)
- UPSs (no shipped DMTF type), floor PDUs, switchgear, power shelves and
  electrical buses — named as unclaimed in power diagnostics, never walked
  (D-24). Rack PDUs and rack transfer switches are in, metering only;
  outlet switching, breaker and transfer control are deferred writes, not
  non-goals (`docs/POWER-WRITES.md`)
- Event subscriptions, SSE streams, telemetry reports/metric definitions
- Firmware update, account/user/role management, certificate management
- Reset/power actions, pump mode actions, valve forcing (§8)
- Generic JSON crawling into browsable tags (`Raw/` is explicit-address)
- Unit conversion, derived thermodynamics, dew-point computation (D-05)
- Discovery by network scanning (mDNS/SSDP sweeps); devices are
  configured or provisioned (§10)
- Being a Redfish conformance tool; DMTF ships validators, use theirs

Rack power came in the way D-23 required: by decision entry (D-24), with
its own model and its own write gate, not by the module's general name
quietly expanding scope. The rest of this list stands the same way.

## 13. Testing strategy

1. **Own dynamic simulator** (`cdu-simulator`): a real HTTP service
   speaking Redfish, with physics-flavoured behaviour — flow follows
   pump speed, delta-T follows load and flow, heat removed is consistent
   with both — plus fault injection: null readings, `Absent` pumps,
   leak states, 401s, slow responses, broken `$expand` (silently ignored
   and 501 flavours), session expiry, self-signed TLS with a rotatable
   certificate. It shares **no model code** with the client; a simulator
   built from the client's own classes proves only self-agreement.
2. **Foreign stack**: DMTF's public cooling-unit mockup (and the DMTF
   mockup server) as an independent implementation of the tree. The
   client must discover and read it without special cases. Mockup data
   is static and occasionally physically inconsistent; it tests shape,
   not behaviour.
3. **Recorded fixtures**: schema-shaped payloads in tests for the
   awkward cases — pre-2024.4 connectors without controls, both leak
   detector locations, missing optional properties, OEM extensions,
   paging collections.
4. **Contract tests for the engine**: coalescing counts (N tags, one
   GET), concurrency caps, backoff, stale transitions, write refusals.
   Request counts are asserted at the simulator, not inferred.

Caveat, in the open: all of this is mock-proven. The first real CDU will
disagree with something in this document. The gate for calling any of it
validated is a real device, named by vendor/firmware in the release
notes — not a green test suite.

## 14. Verified vs. assumed (Phase 0)

Verified against published DMTF schema files / release material:

- `CoolantConnector` v1.1.0 (2024.4): `FlowLitersPerMinute`,
  `SupplyTemperatureCelsius`, `ReturnTemperatureCelsius`,
  `DeltaTemperatureCelsius`, `SupplyPressurekPa`, `ReturnPressurekPa`,
  `DeltaPressurekPa`, `HeatRemovedkW`, `RatedFlowLitersPerMinute`,
  `RatedFlowPressurekPa`, `RatedPressurekPa`, `CoolantConnectorType`
  (`Pair`/`Supply`/`Return`/`Inline`/`Closed`), and the five control
  excerpts `FlowControlLitersPerMinute`,
  `SupplyTemperatureControlCelsius`, `ReturnTemperatureControlCelsius`,
  `DeltaPressureControlkPa`, `DeltaTemperatureControlCelsius`
  (secondary-only, `ControlSingleLoopExcerpt`, `DataSourceUri` → `Control`).
- `CoolingUnit`: `EquipmentType` (`CDU`/`HeatExchanger`/`ImmersionUnit`,
  RPU added later), `PrimaryCoolantConnectors`,
  `SecondaryCoolantConnectors`, `Pumps`, `Filters`, `Reservoirs`,
  `LeakDetection`, `EnvironmentMetrics`, `CoolingCapacityWatts`,
  `Manufacturer`, `Model`, `FirmwareVersion`, filter/pump redundancy.
- `Pump`: `PumpSpeedPercent` (sensor excerpt), `ServiceHours`,
  `SpeedControlPercent`, `PumpType`; `SpeedRPM` exists on the pump
  sensor excerpt.
- `ThermalEquipment` collections incl. `CDUs`, `CoolingLoops`; `RPUs`
  added in a later release (2025.2 per secondary sources).
- `LeakDetector.DetectorState` with `OK`/`Warning`/`Critical` and newer
  `Absent`/`Unavailable`; `LeakDetectorType` incl. `Moisture`,
  `FloatSwitch`.
- DSP0266 protocol shape: session auth via `X-Auth-Token`,
  `ProtocolFeaturesSupported` with `ExpandQuery`/`ExcerptQuery`/
  `SelectQuery`/`FilterQuery`, 501 for unsupported `$` parameters,
  `excerpt` as a should-support parameter.

Assumed / to verify in Phase 1 before code depends on them:

- Exact `Filter` differential-pressure and `ServiceHours` property names.
- Exact `Reservoir` level/capacity/pressure property names.
- `EnvironmentMetrics` ambient temperature/humidity/dew-point names.
- `Control` schema writable field names (setpoint, mode) and allowable
  range property names.
- `LeakDetection` group structure and the precise 2024.4/2025.4 leak
  detector relocation/deprecation wording.
- `Sensor` excerpt fields beyond `Reading`/`DataSourceUri` that are worth
  surfacing (thresholds, `ReadingUnits`, status inside excerpts).
- `CoolingLoop` properties (coolant type/properties, quality) — loops are
  context in v1, not curated tags, until a use case says otherwise.
- Whether real CDU vendors publish `ThermalEquipment` at all, or bury
  cooling under `Chassis` only. This is the single biggest hardware
  unknown; discovery (§3) is shaped so a chassis-rooted fallback can be
  added without re-pathing tags.

## 15. Phases

- **Phase 0** — scaffold, this design, privacy tooling. (This document.)
- **Phase 1** — simulator + core transport/discovery/model, read-only,
  proven against simulator and DMTF mockup.
- **Phase 2** — poll engine hardening, raw hatch, fault-injection suite,
  setpoint writes behind their gates.
- **Phase 3** — Ignition 8.3 module: device config, browse/subscribe,
  diagnostics, CSV provisioning.
- **Hardware gate** — a real CDU, whenever one is reachable. No release
  claims before it; version stays `0.1.0-SNAPSHOT`.
