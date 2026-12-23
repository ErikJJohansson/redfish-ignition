# Redfish Ignition

A [Redfish](https://www.dmtf.org/standards/redfish) driver for
Ignition 8.3, focused first on **coolant distribution units (CDUs) and
liquid-cooling equipment**.

The module is the general **Redfish Driver**; equipment classes are
device types added under it. **Redfish Cooling (CDU)** was the first
(D-23); **Redfish Power (PDU)** — rack PDUs and rack transfer switches,
metering first, switching deferred — is the second (D-24,
[docs/POWER.md](docs/POWER.md)).

## Why

Liquid cooling is arriving in data centers faster than its controls
integration story. The DMTF modelled CDUs in Redfish in 2023.1
(`CoolingUnit`, `CoolantConnector`, `Pump`, `LeakDetection`, and friends;
see DSP2064) and added standard CDU setpoints in 2024.4, and vendors are
starting to ship it — but a controls engineer who wants those values in
Ignition today is generally writing HTTP scripts or crawling JSON into
tags by hand. There does not appear to be an existing Ignition Redfish
driver. This project is an early, deliberate attempt to be one, scoped
tightly enough to be good at the first job: CDUs.

The shape of the driver:

- **Curated tags, not a JSON crawl.** A CDU browses as a CDU: primary and
  secondary loops with flow, supply/return temperature and pressure,
  delta-T, delta-P and heat removed; pumps, filters, reservoirs, leak
  detectors, health. Stable paths, engineering units, sensible types —
  the same tree shape for every vendor.
- **A raw escape hatch.** Anything the curated model does not cover —
  OEM extensions included — is reachable by resource URI + JSON pointer,
  so curation never becomes a cage.
- **Polite, coalesced polling.** One GET per resource per scan class,
  `$expand` when the device actually supports it, low per-device
  concurrency, honest rates. Embedded management controllers are small
  computers; the driver treats them that way.
- **Read-only by default.** Setpoint writes (the 2024.4 CDU controls)
  are opt-in per device, allowlisted, and range-checked. No reset
  actions, no firmware, no user management.
- **Discovery by links, never by guessing.** The driver follows
  `ServiceRoot` links the way DSP0266 intends, so vendor ID choices and
  tree layout differences do not break it.

## Status — read this before planning around it

Early development, started December 2026.

- **Simulator-proven, hardware zero.** No real CDU, PDU or transfer
  switch has answered this code. The power type is proven against the
  dynamic power simulator and DMTF's public-pdu mockup (913 tags in
  8 GETs a scan, counted at the simulator; 566 tags over 36 source
  resources from the mockup's 197) and has **not yet been live-gated in
  a gateway**. Every power write refuses by name; there is no writes
  setting on the power form. Development runs against this project's own dynamic CDU
  simulator and DMTF's public mockups. Vendor Redfish stacks vary in
  ways mockups do not, so treat every vendor-behaviour claim as
  provisional until a real device says otherwise.
- The Ignition module **has been installed and live-gated in Ignition
  8.3.10** against the simulator (Dec 2026): TOFU TLS and pin-mismatch
  refusal, browse, coalesced polling counted at the simulator (one GET
  per resource per period, idle = zero requests), scan-floor clamping,
  fault quality (blind leak detector bad, never false), setpoint writes
  refused and verified by read-back, raw paths, on-demand reads, 404
  re-discovery, a 20-minute soak with exact request counts, and
  permission-gated diagnostics/CSV routes (401 without a session).
- **Still unproven:** session/Basic auth with a gateway secret, the
  generated config form and Designer/internal tags, diagnostics page
  rendering and CSV apply in an admin session, OEM payloads, and any
  hardware. The module is **unsigned**. The ranked ledger is
  [docs/KNOWN-ISSUES.md](docs/KNOWN-ISSUES.md), including orphan polling
  after abrupt external OPC client death — a platform session-reaping
  behaviour this driver documents rather than watchdogging.
- **MIT licensed.** See [LICENSE](LICENSE).
- Version `0.1.0-SNAPSHOT`. No releases, no support commitment.

## Non-goals (for now, on purpose)

Servers/BMCs, UPSs and plant power (floor PDUs, switchgear, shelves —
named unclaimed, never walked), event subscriptions/SSE,
telemetry reports, firmware update, account/user management, reset and
power actions, BIOS, storage, networking. Some of these may come later
if the CDU core earns it; none of them will be smuggled in as a generic
JSON crawler. The full reasoning is in [docs/DESIGN.md](docs/DESIGN.md).

## Layout

| Path | What |
|---|---|
| `redfish-core/` | Client, discovery, poll engine, curated model. No Ignition dependencies. |
| `cdu-simulator/` | Standalone dynamic Redfish CDU simulator for tests and development. Shares no model code with the client. |
| `module/` | Ignition 8.3 gateway module: device config, OPC UA bridge, diagnostics tags. Simulator-proven in 8.3.10; see Status. |
| `docs/DESIGN.md` | The design: browse tree, polling, auth/TLS, quality mapping, testing. |
| `docs/DECISIONS.md` | Decision log with rationale. |
| `docs/KNOWN-ISSUES.md` | Ranked known issues and unproven behaviour. |
| `scripts/privacy-scan.sh` | Tree/commit scan run before anything is published. |

## Building

Requires JDK 17 and Maven 3.9+.

```sh
mvn verify
```

That builds and tests everything and packages the unsigned module
(`module/build/target/`). The SDK comes from Inductive Automation's
public Nexus; see `module/README.md` for signing and status.

## Standards references

- DMTF **DSP0266** — Redfish Specification (protocol)
- DMTF **DSP0268 / DSP8010** — Redfish data model and schemas
- DMTF **DSP2064** — Redfish for Liquid Cooling Equipment

Redfish is a trademark of the DMTF. This project is an independent
implementation and is not affiliated with or endorsed by the DMTF or
by Inductive Automation.
