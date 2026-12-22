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
