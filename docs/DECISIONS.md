# Decision log

Short records, newest last. A decision here can be overturned by hardware
evidence or a better argument — in a new entry, not by silent edit.

## D-01 — CDUs first, Redfish anyway

Liquid-cooling equipment is the first and, for now, only equipment class,
even though most field CDUs still speak Modbus/BACnet and Redfish CDUs are
early. Rationale: the DMTF model (2023.1, controls in 2024.4) is good,
vendors are shipping it, no Ignition Redfish driver appears to exist, and
being early with a curated model beats being late with a crawler. The
model stays transport-agnostic (DESIGN §11) so the early bet is not a
dead end.

## D-02 — Curated model + raw hatch, never a JSON crawl

Browsable tags are a designed CDU tree (DESIGN §4). Everything else is
explicit-address `Raw/` (DESIGN §5). A crawler is faster to demo and
worse to own: vendor-shaped paths, unstable types, no units, no quality
semantics, and a poll storm. Curation is the product.

## D-03 — Core has no Ignition dependencies; module last

`redfish-core` compiles and tests with a bare JDK. The Ignition module is
Phase 3 and stays out of the Maven reactor until then. Gateway SDK churn
must not slow down protocol work, and protocol bugs should be reproducible
without a gateway.

## D-04 — Simulator shares no code with the client

`cdu-simulator` does not depend on `redfish-core`. Shared model classes
would let client and simulator be wrong together, in perfect agreement,
all tests green. DMTF's public mockup is the second, foreign stack.

## D-05 — No fabricated readings

No computed delta-T, heat, or dew point in the curated tree. If the device
does not publish it, the tag does not exist. Engineers can compute in
Ignition where the computation is visible and owned. One stated exception:
`LeakDetected` boolean from `DetectorState` (DESIGN §4.4), with the raw
state beside it.

## D-06 — Read-only default; setpoints are the only writes

Writes are opt-in per device, allowlisted to the five 2024.4 secondary-loop
control excerpts, range-checked, read back. No actions (reset, pump mode),
no raw PATCH. A new driver earns trust by being boring to connect.

## D-07 — Stable paths over pretty paths

Equipment segment always present; sole connector keeps the clean loop name
only when sole at discovery, indexed names otherwise. Paths are contracts
with other people's screens and alarms; they do not reshuffle because a
fleet grew.

## D-08 — Resource-coalescing polls, verified `$expand`

One GET per resource per scan class is the invariant. `$expand`/`excerpt`
are negotiated from `ProtocolFeaturesSupported`, verified against the
first response, and abandoned stickily if the stack lies or refuses.
Per-resource GETs are the reference path (DESIGN §6).

## D-09 — TOFU fingerprint pinning for TLS

Self-signed is the field reality. Trust-on-first-use with a visible
fingerprint and hard failure on change, plus PKI and pre-pinned options.
"Verify off" exists only as a labelled bench setting (DESIGN §7).

## D-10 — Jackson 2.x, JDK HttpClient, Java 17

The gateway already carries Jackson 2; core must not drag in a second major
version. JDK `HttpClient` avoids an HTTP dependency entirely. Java 17 is
the Ignition 8.3 baseline. Tree-model JSON at the wire, typed access in the
model layer — open, OEM-extended payloads punish strict binding.

## D-11 — Coordinates and naming

Group ID `org.redfishignition`, version `0.1.0-SNAPSHOT`, neutral project
identity throughout. MIT license, copyright held by the project
contributors. Development on `dev`; `main` is a placeholder
until there is something a stranger should build.

## D-12 — Honest status as a feature

"Mock-proven only, no hardware validation" goes in the README, the design,
and any release note until a real CDU changes it. Early projects that
overclaim get designed into plants; this one would rather be trusted later.

## D-13 — Setpoint PATCH target follows the live excerpt; Disabled refuses

Phase 2 arbitration. DESIGN §8 first said the writable resource is always
the `Control` behind `DataSourceUri`; the schema notes and the simulator
showed stacks with no `Control` resources taking a partial-excerpt PATCH on
the connector. Both are real: DataSourceUri when published, connector
otherwise, read back either way, and an unverified read-back is reported as
unverified rather than rounded up to success. A Disabled loop refuses by
name — the driver never enables a loop as a side effect — while a missing
ControlMode is allowed and an unknown one refuses.

## D-14 — Uncertain is for published-but-compromised, not for aging

Aging-within-grace stays Good with its original timestamp (DESIGN §7 table,
kept). Uncertain covers Degraded, Disabled, transitional and unknown
`Status.State` values: the number is the device's statement, handled with
care. Absent/offline/blind/stale/gone are bad with no value. Status and
identity tags are exempt from state quality — `Status/State` must stay
readable precisely when it says `Absent`.

## D-15 — Collections expand only when fully subscribed; Sensors stay Raw

The poll compiler uses a collection subscription only when every discovered
member is subscribed; expanding for one pump fetches pumps nobody asked
for, and the engine's verified-`$expand` fallback covers lying stacks.
Chassis sensors get an explained placeholder folder, not curated tags —
their readings already arrive through excerpts, and a second poll of the
same sensor is the waste coalescing exists to remove. The simulator is a
test-scope dependency of core: the arrow points one way, D-04 intact.

## D-16 — Module bridge written from the public SDK; live proof is its own gate

Phase 3. The 8.3 driver API is a Milo address space behind a
`DeviceExtensionPoint`; the bridge was written fresh from the public SDK
jars (8.3.10) and Inductive Automation's public SDK examples, with core
untouched and Ignition-free. It compiles, unit-tests and packages an
unsigned `.modl` (gateway scope + core, nothing else; Jackson/slf4j/SDK
provided). It has never been installed on a gateway. Assumptions a live
gateway must confirm are listed in `module/README.md` — root NodeId
shape, manually addressed `Raw/` subscriptions with no node behind them,
tag writes arriving through the address space, generated-form rendering,
and the device folder's durability. Until that gate runs against the
simulator, every bridge behaviour claim is provisional in exactly the way
D-12 means.

## D-17 — Auth and TLS faults do not retry; diagnostics exist before discovery

Transport faults retry discovery on the configured interval. An auth
failure or a TLS pin mismatch faults the device by name and stops:
credential loops trip controller lockouts, and a changed certificate
needs an operator's re-pin, not persistence. The root and
`Diagnostics/Driver/` nodes are created before discovery, so a faulted
device is browsable enough to say why. The TOFU pin is one explained file
in the device's gateway folder; a corrupted pin file is a pin that will
not match, never no pin.

## D-18 — Subscriptions are the only poll trigger; reads are last-polled

Subscription changes debounce and recompile whole into core's coalescing
plan; tag-group rates clamp at the scan floor (minimum 100 ms), and a
subscriber's period still wins over the model's slow-class advice, per
the model contract. Browsed reads return the last polled value and an
unsubscribed node reads `Bad_WaitingForInitialData` — an on-demand GET
nobody scheduled is the uncoalesced polling DESIGN section 6 exists to
prevent. `Raw/` tags are subscriptions without nodes, so browse still
never enumerates them. Writes block for the device's read-back and refuse
with distinct OPC UA codes plus words in diagnostics, because status
codes carry no prose.

## D-19 — Diagnostics as tags; CSV mapping done, applying deferred

No custom web page and no sampling-metrics override in this phase: status,
latency percentiles, session, `$expand` state, firmware, coalescing,
backoff and overload are tags screens can alarm on, and inventing
histogram shapes for a platform page would be worse than the empty
optional. CSV parsing, validation and row-to-device mapping (referenced
secrets as `provider:secret-name`, anonymous rows explicit) are done and
tested; creating config resources from them waits until the gateway's
config CRUD is checked live, because a half-applied fleet is worse than a
spreadsheet that waits. The module requires Ignition 8.3.10 exactly — the
SDK it was compiled against — and signing stays a maintainer-held step
outside the repository.

## D-20 — Deferred v1: 404 re-discovery, on-demand reads, CSV apply, page

Supersedes the deferred halves of D-18 and D-19, with the politeness rules
kept rather than waived. A 404 on a known resource triggers auto
re-discovery through a core gate: 2 s debounce, one at a time, at most
one attempt per 60 s, old tree kept on failure, vanished curated tags
leave browse and subscribed ones answer unknown by name. Unsubscribed
reads fetch once per resource, coalesced across the read, floor-held
including failures, so a read loop costs one GET per scan floor and the
timestamp says so; `maxAge` is honoured. Poll cadence keeps its phase
after a late poll (the live gate's ~0.5 Hz at 500 ms latency was queueing
plus an extra period), and diagnostics name scan-floor clamping tag by
tag. CSV provisioning applies create-only through the platform's
ConfigurationManager and its own extension-point codec — dry run by
default at the route, existing names skipped, per-row report, secrets
only as references. Diagnostics gain a server-rendered, permission-gated
page and JSON beside the tags (no JavaScript, device text escaped); the
sampling-metrics override stays unbuilt for D-19's reason. All of this is
suite-proven only until a gateway gate runs it: route mounting and
permissions, config push starting a device, node deletion under live
subscriptions, and on-demand reads through external and internal clients
are the named live checks.

## D-21 — Live gates: simulator-proven in 8.3.10, and what they killed

Supersedes the "never installed" half of D-16. Three simulator gates in
Ignition 8.3.10 (Dec 2026) proved install, TOFU TLS and pin-mismatch
refusal, browse, coalescing counted at the simulator, idle = zero
requests, fault quality, verified writes, raw paths, on-demand reads, 404
re-discovery, cadence under 500 ms latency, a 20-minute soak with exact
counts, and permission-gated routes. They also killed assumptions, which is
what gates are for: Jackson must ship in the .modl (the platform copy is
invisible to a module classloader); external nodeless Raw/ monitored items
are refused, so a read materialises an unbrowsed node; the platform revises
external sampling intervals to the scan floor before the driver sees them,
so the clamping diagnostic cannot fire for external clients; and an empty
tree was a one-way state (D-22). Auth with a gateway secret, the generated
form, and Designer/internal tags were not in the gates. Hardware remains
zero, and D-12 stands.

## D-22 — Skeptical pass: empty retries, hostile stacks, no orphan watchdog

An adversarial review against the running code, after the gates. An empty
tree re-discovers on bounded backoff (30 s floor, doubling, 15-minute cap,
jittered, never giving up; auth/TLS stop it), and discovery always fetches a
fresh service root — the cached root would have made every retry blind to a
ThermalEquipment link that appeared later. The stack on the other end is no
longer assumed friendly: response bodies are capped, discovery stops by name
at a resource cap, encoded traversal is refused in client and raw paths,
write targets are confined to the service root, an auth failure is latched
for a minute instead of looping per polled resource, infinite readings are
bad quality, a degraded leak detector is uncertain, unit Ids cannot hijack
Raw/ or Diagnostics, CSV import is size/row-capped and its export cannot
carry spreadsheet formulas, and Raw/ nodes and the on-demand cache are
bounded. Orphan polling after abrupt external OPC client death is
documented, not watchdogged: the SDK hooks all hang off a session close that
did not happen, and a last-contact watchdog could kill legitimate internal
tags. The ranked remainder is docs/KNOWN-ISSUES.md.

## D-23 — Module named for the protocol; Cooling is the first device type

The module is the **Redfish Driver**, not the Redfish Cooling Driver.
Equipment classes are device types added under it; Redfish Cooling
(CDU) is the first, and today the only one. Rationale: the protocol
layer (transport, auth/TLS, coalesced polling, quality, raw hatch) is
already equipment-agnostic, and renaming a shipped module later — after
configs, documentation and habits encode "cooling" as the module — costs
more than naming it correctly while the installed base is one lab
gateway. Future types (PDU, power) would be further entries in the
hook's extension-point list, beside Cooling, each with its own curated
model.

Ids deliberately kept. Module id `org.redfishignition.driver` was already
generic, so the rename is display-only: same id means an in-place
upgrade, no config migration, TOFU pins and devices untouched. Device
type id `org.redfishignition.RedfishCooling` stays cooling-specific
because it *is* the cooling type, and because type ids live in stored
device configs — it was right the first time and is stable forever. The
picker display "Redfish Cooling (CDU)" likewise already says what the
type is. Only the module name, its description, the doc page and the
`.modl` filename (`Redfish-Driver-unsigned.modl`) changed.

No scope change, stated plainly so the name cannot be cited as one: v1
is CDUs, DESIGN section 12 non-goals stand (PDUs and power included), no
stubs or speculative refactor were added. The seams a second type would
touch are named in DESIGN section 2 instead of pre-built.

## D-24 — Rack power is the second device type; metering first, switching deferred

**Redfish Power (PDU)** joins Cooling in the extension-point list: rack
PDUs and rack transfer switches, one type for both. They are the same
schema (`PowerDistribution`), one service may publish both (DMTF's own
mockup does), and discovery classifies each unit by the collection that
linked it — a picker asking the operator to declare what is on the wire
would be a second source of truth that can disagree with the service.
Type id `org.redfishignition.RedfishPower`, stable forever. Floor PDUs,
switchgear, power shelves and electrical buses are named as unclaimed in
diagnostics and never walked; UPS has no shipped DMTF type and is not
claimed either. This supersedes the power line in DESIGN section 12 and
D-23's "none are built" — by decision entry, as D-23 required, not by
scope creep. The reasoning for power second: inside the rack is where
Redfish schema, shipping firmware and installed base actually overlap,
and a PDU is the sensor-explosion case the coalescing engine exists for.

Metering first. Outlet switching, breaker control / shunt trip, transfer
control, restore policy, metrics reset and configuration writes are all
deferred until their semantics — opt-in shape, allowlist, confirmation,
audit — are decided, not merely implemented (`docs/POWER-WRITES.md`
records a candidate design and states it is not approved). The power
config form has **no writes field at all**: a disabled toggle would still
be a promise, and a live one borrowed from cooling setpoints could drop a
rack with a checkbox nobody reviewed for that purpose. No writer object
exists on a power device; every tag write refuses by name in core's
`PowerWrites` and puts nothing on the wire, and `writes_enabled=true` on
a power CSV row is a named row error.

Model calls arbitrated in the core chunk stand: published load percent
only, schema units unrescaled, a tripped breaker makes telemetry
Uncertain-with-value while the state tag reads Tripped with good quality,
the excerpt is the poll source when a Sensor twin disagrees, and
sensor-per-reading stacks pay per-sensor GETs honestly when `$expand` is
not honoured. CSV gains optional `device_type` (absent = cooling, so old
sheets import unchanged); the store encodes a power row as the power
config shape, never as cooling with a flag off.

Proof, stated at its real weight: simulator and DMTF-mockup only,
hardware zero (D-12 stands). Against the dynamic simulator a fully
subscribed 913-tag PDU scans in 8 GETs counted at the simulator; DMTF's
197-resource public-pdu mockup (115 Sensors) discovers with no special
cases into 566 tags over 36 source resources. The power device has not
yet been live-gated in a gateway; that is its own gate. (Gate run
Dec 22, 2026, simulator, Ignition 8.3.10: all steps passed — 913 tags
at 8.00 requests a second whole-tree, ATS transfer, writes refused
with nothing sent. Hardware still zero.)

## D-25 — Members are work units; overload is arithmetic, stated

The expand-ignored ceiling (KNOWN-ISSUES issue 3) was an engine shape,
not a pool size: a collection claimed as one unit, its members read
serially by one worker, the phase grid charging the overrun again, and
oldest-phase claiming handing the head of the map full cadence under
overload. Measured first (one 913-tag PDU, 1 s, 50 ms: outlets a third
of asked, cap 4 no better than cap 2), then fixed in the poll engine
shared by both device types, because a stack that never advertises
`$expand` is the likely first real PDU and embedded controllers are
small enough that the fix had to stay polite.

A collection is one work unit only while expansion actually inlines it.
Absent, disabled or broken expansion, a member missing from a verified
expansion (stickily), or a sick collection endpoint (members
individually for one backoff) all make members work units of their own:
own cadence, own backoff, own quality, claimed stalest first across the
configured cap (1–4), never above it. Workers are time-sliced and
rejoin the shared pool queue at the tail, because an overloaded device
always has work due and a drain-until-idle worker would hold a thread
forever; the first slice shape waited for the next tick to respawn and
measured about 40% idle in every cycle, which is why the tests tick at
the gateway's 250 ms. Phase cadence itself stands (D-20): no catch-up
bursts, no back-to-back re-polling of a controller that just showed it
cannot keep up — fairness came from claim order, not from hammering.
Rejected: a bigger pool by reflex (the single-device case was already
pool-idle), raising the cap ceiling (the controller's call, and 15–60 s
vendor polling guidance says the ask is usually wrong, not the cap),
completion-based cadence (drifts, and charges queueing delay twice),
and dropping slow tags silently (the operator subscribed them).

When physics says no, the driver says so: fetch units (expanded
collection once, per-resource member once), asked vs capacity GET/s at
recent p95, demand factor, sustainable period, the arithmetic in words,
shared-pool pressure beside it, AGING at one and a half periods and
STALE past grace on the tick. `OverloadFactor` changed meaning to that
demand factor; p95 over scan floor read 0.2 on a device needing five
seconds a sweep, and a diagnostic that flatters is worse than none.
Proof at its real weight: simulator soaks and suite only, hardware
zero, expand-ignored not yet run in a gateway (KNOWN-ISSUES issue 3
carries the table and the residual ceiling).

## D-26 — Vendor quirks are measured shapes, not vendor branches

The documented Vertiv and CPI trees (SCHEMA-NOTES-POWER.md) became original
fixtures and a scorecard before any code changed, because "supports vendor
X" is a claim about shapes and the honest version is countable: tags landed,
tags Bad, facts absent, words wearing the wrong quality. Before: the
Vertiv-shaped tree lost all six line currents to a Bad flat tag and dropped
`ElectricalContext` and `MainsRedundancy` whole; the CPI-shaped tree already
enumerated three PDUs behind one address cleanly, while its guide-defect
variant let non-enum state words wear Good and swallowed a non-schema
`Sensors` object silently. After: 678/678 and 576/576 Good on the clean
trees, and the defects degrade by name (the table and poll numbers are in
the schema notes).

The fixes are shape rules in the shared model, never vendor detection: a
context-keyed `CurrentAmps` reads as `Current/<context>` wherever it
appears, `ElectricalContext` and redundancy health curate where published,
curated `PowerState`/`BreakerState` outside their schema enums are
Uncertain-with-value, and a stray inline `Sensors` object is a named
warning. No `Manufacturer` string is ever branched on — firmware changes
shapes without changing names, and a name branch is a lie waiting for a
rebrand. Rejected, with reasons in the scorecard: parsing string readings,
plausibility thresholds, inferring Tripped or rollups, curating OEM or
residual current from existence alone, probing unadvertised `$expand`, and
building anything for a vendor whose document is not public. Writes stay
deferred whole, quirks included. Proof at its real weight: guide-shaped
fixtures on a stub server, hardware still zero; the first real PDU gets to
disagree with every number here.
