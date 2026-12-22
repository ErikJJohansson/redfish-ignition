# Redfish Ignition

A [Redfish](https://www.dmtf.org/standards/redfish) driver for
Ignition 8.3, focused first on **coolant distribution units (CDUs) and
liquid-cooling equipment**.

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

- **Mock-proven only. No hardware validation yet.** Development runs
  against this project's own dynamic CDU simulator and DMTF's public
  mockups. No real CDU has answered this code. Vendor Redfish stacks
  vary in ways mockups do not, so treat every behaviour claim as
  provisional until a real device says otherwise.
- The Ignition gateway module does not exist yet (Phase 3). What exists
  first is the transport core, the curated model, and the simulator.
- **MIT licensed.** See [LICENSE](LICENSE).
- Version `0.1.0-SNAPSHOT`. No releases, no support commitment.

## Non-goals (for now, on purpose)

Servers/BMCs, PDUs and power equipment, event subscriptions/SSE,
telemetry reports, firmware update, account/user management, reset and
power actions, BIOS, storage, networking. Some of these may come later
if the CDU core earns it; none of them will be smuggled in as a generic
JSON crawler. The full reasoning is in [docs/DESIGN.md](docs/DESIGN.md).

## Layout

| Path | What |
|---|---|
| `redfish-core/` | Client, discovery, poll engine, curated model. No Ignition dependencies. |
| `cdu-simulator/` | Standalone dynamic Redfish CDU simulator for tests and development. Shares no model code with the client. |
| `module/` | Ignition 8.3 gateway module. Placeholder; Phase 3, not in the reactor yet. |
| `docs/DESIGN.md` | The design: browse tree, polling, auth/TLS, quality mapping, testing. |
| `docs/DECISIONS.md` | Decision log with rationale. |
| `scripts/privacy-scan.sh` | Tree/commit scan run before anything is published. |

## Building

Requires JDK 17 and Maven 3.9+.

```sh
mvn verify
```

That builds and tests `redfish-core` and `cdu-simulator`. There is no
gateway module to install yet.

## Standards references

- DMTF **DSP0266** — Redfish Specification (protocol)
- DMTF **DSP0268 / DSP8010** — Redfish data model and schemas
- DMTF **DSP2064** — Redfish for Liquid Cooling Equipment

Redfish is a trademark of the DMTF. This project is an independent
implementation and is not affiliated with or endorsed by the DMTF or
by Inductive Automation.
