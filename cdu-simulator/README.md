# CDU simulator

A dynamic Redfish CDU for tests and development: real HTTP on loopback,
physics that adds up, and a fault-injection API. It shares **no model code
with the client** (design D-04) — a simulator built from the client's
classes proves only self-agreement. Property names and excerpt shapes
follow `docs/SCHEMA-NOTES.md`; the operating point matches the synthetic
fixture in `fixtures/cdu-synthetic` (1.5 MW row CDU, PG25 secondary at
32/44 °C and 1472 L/min, facility primary at 21/29 °C), so the static
fixture and the live simulator describe the same imaginary CDU.

Mock-proven only, like everything else here: plausible, not calibrated,
and no real CDU has agreed with any of it yet.

## Embedding in a test

```java
ManualClock clock = new ManualClock();
try (CduSimulator sim = CduSimulator.start(
        SimulatorConfig.builder().clock(clock).build())) {
    URI base = sim.baseUri();          // http://127.0.0.1:<ephemeral>
    // log in as operator / sim-password, discover by links...
    sim.failPump(1);
    sim.advance(Duration.ofMinutes(2)); // spare pump has taken over
    assertEquals(1, sim.requests().count(Uris.SECONDARY));
}
```

Time only moves when the test moves it: inject a `ManualClock` (or call
`sim.advance(...)`) and physics, session expiry and failover are
deterministic with no wall-clock sleeps. Sensor noise comes from a seeded
`Random`; same seed, same ticks, same run. `noisePercent(0)` turns it off.

## Manual session

`org.redfishignition.simulator.Main` runs it on the real clock:
`--port`, `--no-auth`, `--basic-auth`, `--layout`, `--expand`,
`--latency-ms`, `--load-kw`, `--pumps`, `--tls-keystore/--tls-password-file`,
`--username/--credential-file`, `--control-port` (below).
Passwords come from files outside the repo, never argv (visible in the
process list) and never printed; `--credential-file` holds the password
only, one line. Loopback only, Ctrl-C to stop. It is a development
tool, not a service; don't leave it running.

## What it simulates

- **Tree**: ServiceRoot (configurable `ProtocolFeaturesSupported`),
  ThermalEquipment/CDUs/1, primary + secondary `Pair` connectors with
  `{Reading, DataSourceUri}` excerpts, 1–3 pumps (duty + standby spares),
  filter, reservoir, LeakDetection + detectors, Chassis + 20 Sensors +
  EnvironmentMetrics, Manager, SessionService.
- **Controls**: secondary supply-temperature and flow loops `Automatic`;
  delta-P, delta-T and return-temperature excerpts present but `Disabled`
  with stale setpoints. Setpoints are writable by PATCHing the connector
  (`{"SupplyTemperatureControlCelsius": {"SetPoint": 28}}`), range-checked
  against the published allowable limits; supply/flow setpoints move the
  physics.
- **Physics**: base load + optional slow sine (`setHeatLoadKw`,
  `setSineProfile`), supply temperature regulated with a first-order lag
  (and lost when overloaded or flow collapses), return = supply +
  load/(ṁ·cp) for PG25, primary side carrying the same heat plus pump
  energy, pressures following flow squared, filter delta-P fouling with
  run hours, reservoir drift, pump cube-law power. Heat removed is
  computed from the published flow and delta-T, so the energy balance a
  client checks closes within rounding — and a stalled loop honestly
  removes almost nothing.
- **Auth**: session POST (201, `X-Auth-Token` + `Location`), session
  GET/DELETE, TTL expiry on the simulated clock. ServiceRoot is public.
  HTTP Basic only when configured. Test defaults `operator` /
  `sim-password`.
- **Queries**: `$expand` (`.`, `~`, `*`, `($levels=n)`, default one level),
  `only`, `excerpt` (basic: identity + excerpt objects), `$select`.
  Unsupported `$` parameters get 501.
- **TLS**: optional, from a caller-provided PKCS12 keystore. The simulator
  generates no certificates; tests make a throwaway self-signed keystore
  with the JDK's `keytool`. Rotating a certificate in a test is starting a
  second simulator with a second keystore.
- **Request hooks**: counts per URI and per method+URI, total, recent
  entries, and the peak concurrency the server actually saw — coalescing
  and concurrency caps are asserted at the server, not inferred.

## Fault injection

All programmatic, all reversible where that makes sense:

| Call | Effect |
|---|---|
| `failPump(id)` / `restorePump(id)` | duty pump trips, flow dips, spare takes over after ~5 s; rollup Warning until restored |
| `triggerLeak(id)` / `setDetectorState(id, s)` / `clearLeak(id)` | detector state (incl. `Absent`/`Unavailable`), groups + unit rollup, reservoir drains |
| `setSensorNull(id, b)` / `setSensorAbsent(id, b)` | `Reading: null` on sensor and excerpt; Absent state |
| `setFilterDirty(b)` | filter delta-P ~3×, Warning |
| `setSecondaryOffline(b)` / `setPrimaryOffline(b)` | `UnavailableOffline`, all excerpts null |
| `setLatency(d)` / `setLatency(uri, d)` | fixed response delay, global or per-URI |
| `setError(uri, status)` / `failNext(uri, n, status)` | persistent or transient HTTP faults per URI |
| `setForce401(uri, b)`, `setRejectAllTokens(b)`, `expireAllSessions()`, `setSessionTtl(d)` | auth misbehaviour |
| `setExpandMode(...)` | `SUPPORTED`, `NOT_SUPPORTED_501`, or `SILENTLY_IGNORED` (advertised, then ignored with HTTP 200) |
| `setLayout(...)` | `CURRENT` (detectors under Chassis), `PRE_2024_4` (detectors under LeakDetection, no groups), `CHASSIS_ONLY` (no ThermalEquipment at all) |

`CHASSIS_ONLY` publishes the same sensor set under a bare chassis. That
shape is a guess — no chassis-only CDU has been seen — and exists so
discovery can be tested for reporting "no thermal equipment" cleanly.

## Live-gate fault controls (opt-in)

`--control-port 8481` (or `enableControl(port)` when embedding) opens fault
controls on their own plain-HTTP loopback port — never routes on the
Redfish server, so injected latency, a session wipe or TLS cannot lock the
operator out, and control traffic never pollutes the request log. Off
unless explicitly enabled; unauthenticated, loopback only. POST injects,
DELETE on the same path restores, mutations answer with the full state:

```
GET    /control/state
GET    /control/requests            Redfish counts; POST /control/requests/reset
POST   /control/leak/{detector}?state=Critical|Warning
POST   /control/blind-detector/{detector}?state=Absent|Unavailable
POST   /control/secondary-offline
POST   /control/pump-fail/{id}
POST   /control/latency?ms=500      DELETE restores the startup latency
POST   /control/sessions/wipe       one-shot; a fresh login works
POST   /control/reset               all faults restored; sessions/log kept,
                                    physics not rewound
```

Example: `curl -X POST localhost:8481/control/leak/DripTray`, then
`curl -X DELETE localhost:8481/control/leak/DripTray`.

## Not simulated

- Actions (`SetMode`, valve control, reset): 501. Use the fault API.
- `Control` resources and `Chassis.Controls`: control excerpts carry no
  `DataSourceUri`; setpoint writes PATCH the connector, per the schema
  notes.
- Accounts/roles, event subscriptions, telemetry reports, firmware update,
  `$filter`/`$top`/paging (collections are small and whole), OData
  metadata documents, ETags, OEM extensions.
- Multiple CDUs, connector groups (`PairGroupMember` etc.), cooling loops,
  immersion/RPU units. One CDU, one pair per side.
- Calibrated dynamics: time constants, pressures and wear rates are
  plausible numbers around the fixture's duty point, not a vendor's
  controller. Condensation/dew-point control, anti-short-cycle logic,
  pump alternation by run hours, and water-quality sensors
  (conductivity, pH, turbidity) are absent.
- Latency is a fixed delay, not jitter or dropped connections; there is no
  packet loss, half-open socket, or slow-loris behaviour.

## Power simulator (rack PDU / rack ATS)

The module keeps its `cdu-simulator` name — core's test dependency and
every gate script know it by that name, and a rename buys tidiness at the
price of churn in other people's worktrees. The power simulator lives
beside the CDU one, same rules: no client code, loopback, manual clock,
request log, opt-in control port, TLS from a caller-provided keystore.

`PowerSimulator` with `PowerSimulatorConfig`: `Kind.RACK_PDU` (400/230 V
three-phase 32 A, 6 breakers, 36 outlets, ~15.2 kW) or `Kind.RACK_ATS`
(230 V dual source, 2 breakers, 12 outlets, ~4.7 kW). Loads vary on slow
sines, energy integrates the published watts, branches are the sum of
their outlets and mains adds an 18 W controller — the accounting is in
`PowerPhysics` and the tests hold it to it. Operating point matches
`fixtures/pdu-synthetic`.

Shape switches, because firmware disagrees (docs/SCHEMA-NOTES-POWER.md):
`mainsLayout(POLYPHASE | PER_PHASE)` and `sensorResources(true)` (every
electrical reading also a chassis `Sensor`, excerpts carrying
`DataSourceUri` — 131 sensors on the PDU instead of 3).

Faults: `tripBreaker` / `openBreaker`, `setBranchLoadPercent` (85–130%
warns, above 130% trips — a threshold, not an I2t curve),
`setSourcePresent` (ATS transfer with a real dead interval, retransfer
after the configured delay), `setSourceVoltageFactor` (constant-power
loads draw more current into a sag), environmental sensor null/absent,
latency, injected errors, session wipe, `$expand` flavours.
`PowerMain --kind RACK_ATS --control-port 8482` for manual sessions;
control routes are in `PowerControlServer`.

**Switching is refused over Redfish.** The tree advertises
`#Outlet.PowerControl` and `#Circuit.BreakerControl` because firmware
does; every action POST answers 501 and PATCH 405. The driver ships
metering first, and the simulator will not leave a door open for a write
path to grow against unreviewed. Tests that need an outlet off use
`setOutletRelay` or `/control/outlet-off/{id}` — simulator-only doors,
named as such.

Not simulated: I2t breaker curves, inrush, harmonics/THD beyond absence,
neutral current, per-source energy counters on the ATS, transfer counters
(the schema has none), daisy-chained PDUs, OEM extensions, events.
