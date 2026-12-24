# Known issues and unproven behaviour

The skeptical-pass ledger (Dec 2026), ranked by field impact. Fixed findings
live in the code and tests; these are the ones that need hardware, a platform
answer, or a design call first. Nothing here is hidden in a comment.

## 1. No hardware, and the simulator can agree with itself

Everything is proven against this project's simulator, its stub fixtures, and
(only when fetched; the test skips otherwise) DMTF's public mockup. The
simulator shares no code with the client (D-04), but it shares an author and
a reading of the schemas, so a shared misreading passes every test. The
sharpest case is the setpoint write: the `Control` PATCH body shape and the
partial-excerpt connector PATCH are both unverified against a vendor stack.
Read-back keeps the result honest, but only a real CDU can say the write
lands. OEM payloads, real session limits, real `$expand` behaviour, and
firmware-update tree moves are all unobserved. Power carries the same
caveat with sharper edges: real PDU firmware disagrees about mains shape
(polyphase, per-phase, per-source), whether readings are inline excerpts
or Sensor resources, and what a tripped breaker's telemetry actually says.
The simulator publishes the shapes the schema notes found; it cannot
publish the one a given vendor chose.

## 2. Orphan polling after abrupt external OPC client death

Observed live in Ignition 8.3.10, twice: `kill -9` a subscribed external
OPC UA client and the device keeps polling its resources at full rate for at
least 240 s — twice the 120 s session timeout the server granted — with no
gateway log line. Clean disconnect and explicit unsubscribe stop polling
immediately, so deletion handling is right when the platform delivers it.

The SDK surface was checked before deciding not to fix this in the driver:

- The device API (`Device`, `DeviceContext`, `DeviceSubscriptionModel`)
  offers no session timeout, no session listener, and no item-liveness call.
- Milo's `MonitoredItem.getSession()` and `Session.addLifecycleListener`
  exist, but the listener fires on session *close* — the event that did not
  happen. Registering it would be dead code dressed as a fix.
- `Session.getLastContactTime()` would allow a last-contact watchdog, but
  whether Ignition's internal tag subscriptions carry a session whose
  last-contact time advances is unproven. A watchdog that can kill
  legitimate internal tags to save some GETs is a worse bug than the orphan.
- Reconciling against `DeviceSubscriptionModel.getDataItems()` is equally
  unproven: that model may hold only internal device subscriptions, in
  which case reconciliation would delete every legitimate external item.
- Server config exposes no session-timeout setting.

Field impact is bounded: external OPC clients that vanish without closing
keep their resources polling at their subscribed rate (floor-clamped,
coalesced, backed off on failure) until the platform eventually reaps the
session or the device/gateway restarts, which clears it. Internal Ignition
tags are durable subscriptions by design. The right fix is a platform
session-reaping answer, or a live test proving what internal items' sessions
look like — then a watchdog can be scoped to external sessions only.

## 3. Fleet scale beyond the soaked shape

One slow device occupying the shared I/O pool was measured and fixed
(Dec 2026 multi-device soak, harness in core test sources): 20 simulated
CDUs, whole curated tree each (114 tags, 12 resources, 10 subscriptions,
telemetry at 1 s), 20 ms fast controllers, the gateway's 16-thread pool.
Before the fix a single 2 s controller saturated the pool (mean queue 80)
and halved the worst fast neighbour's cadence, and a hanging controller
wore Good quality for 31 s past a 3 s grace. Submission is now limited
to the device cap in the poll engine (workers drain due resources
oldest-first; the client semaphore is only the backstop for writes and
on-demand reads) and quality goes stale on the tick. Re-run: every fast
device held full cadence in every arm (500 ms, 2 s, hanging plus
flapping), pool queue at most 5, hanging device stale within a tick of
grace, clean recovery, no retry storm.

What that does not prove: a fleet whose honest HTTP demand exceeds the
16-thread pool (roughly, hundreds of CDUs at 1 s) still queues — fairly
now, two workers per device, but the pool size is a guess no hardware
fleet has sized yet. The 1 s diagnostics ticker per device on the
2-thread scheduler was not in the core-engine soak and is unmeasured at
fleet scale. Neither is a gateway run: the soak wires core in the
gateway runtime's shape, it is not Ignition with 20 devices.

Rack power got the same spot soak (Dec 2026, same harness, sensor-twin
PDUs: 913 tags each, whole tree, telemetry 1 s, 20 ms fast controllers,
counts at the simulators). With `$expand` honoured, 20 PDUs are trivial:
7.0 GET/s per device against 567 GET/s a per-tag driver would ask for,
every fast device at full cadence beside a 500 ms, a 2 s and a hanging
neighbour (worst fast 7.00–7.03 GET/s in every fault arm, pool queue at
most 2, about 0.3 CPU cores for driver plus simulators). The hanging
device went stale within a tick of grace and cost 14 completed requests
in 90 s; recovery was clean.

The `$expand`-ignored ceiling that soak filed is fixed (D-25), measured
before and after on one whole-tree PDU (913 tags, 51 fetch units, 1 s
asked, 30 s windows, counts and peak concurrency at the simulator).
Before, a collection's members were read serially by one worker and the
phase grid charged the overrun again: at 50 ms outlets got 10 GETs in
30 s (a third of asked) beside an idle second worker, cap 4 no better
than cap 2; at 200 ms, 3–4. Members are work units now, shared across
the device cap, claimed stalest first, workers time-sliced so an
overloaded device cannot hold a shared thread forever. After: 5 ms
unchanged and full (30–31, the serial shape already fit); 50 ms cap 2
every resource 20–21 (about 1.45 s — the physics of 51 units at that
latency inside cap 2, small collections no longer privileged over
outlets); 50 ms cap 4 full cadence (30–31); 200 ms cap 2, 5–6
(about 5.3 s) with AGING then STALE quality between sweeps; 200 ms
cap 4, 11–12. Peak concurrency never exceeded the configured cap in
any arm, and the demand diagnostic predicted the floor it then
measured (5,333 ms sustainable at 200 ms cap 2 against about 5.3 s
served): `OverloadFactor` is asked GET/s times p95 latency over cap
now — the old p95-over-floor read 0.2 on a device needing five seconds
a sweep — with `FetchUnits`, asked vs capacity GET/s, the sustainable
period and the arithmetic in words beside it. Expand-verified counts
are byte-for-byte the old shape (144 requests in 20.2 s, one GET a
collection). Fleet: 20 expand-ignored PDUs at 20 ms still saturate the
16-thread pool — that is fleet arithmetic, about 1,000 GET/s asked
against about 640 served — but fairly and tightly now (30.8–31.9 GET/s
a device, outlets 18–19, where outlets were 14–15 and small
collections near full), and `SharedPoolQueued` names the pool as the
ceiling when a device's own factor is below 1. Eight PDUs with one
hanging: the other seven held full 1 s cadence (49.9–50.2 GET/s), the
hanging one stale with zero completed requests in the window, no storm.
Cooling 20 CDUs unchanged. The residual ceiling is real and stated:
a 200 ms controller with 51 fetch units cannot do 1 s whole-tree at
any cap this driver allows, and 15–60 s tag groups are what vendor
guidance asks for anyway; the driver says the number instead of
silently half-rating. Pool size (16) is still a guess no hardware fleet
has sized, demand uses recent p95 (discovery and timeouts ride the same
ring, so a hanging device's factor is an alarm, not a plan), and a
member missing from a partial expansion polls individually stickily —
a firmware fix needs a device restart, like a BROKEN verdict. Minutes
per arm, localhost, chosen latency, hardware zero; the expand-ignored
shape has not run in a gateway yet.

## 4. Collection members in a verified expansion share its fate

Fixed for every per-resource shape in D-25: a member polled individually
(expansion absent, broken, missing, or the collection endpoint sick) has
its own exponential backoff, and the expanded GET itself retries on
backoff while members read individually. What remains is the inlined
case: a member that arrives inside a verified expansion has no poll of
its own to back off, so a stack serving one rotten outlet inside a
healthy expansion is believed at collection cadence. Quality extraction
still judges the payload; there is no per-member transport to throttle.

## 5. Quality honesty edges

- A stack that answers `304 Not Modified` with a lying ETag keeps values
  Good with a fresh acquisition time. ETags are honoured because DSP0266
  says so; a device that lies about modification is indistinguishable from
  a stable reading.
- Aging and stale transitions are delivered on the tick, on schedule
  (D-25): AGING at one and a half periods, STALE past grace. OPC UA has
  no aging status code, so on the wire AGING is Good with its original
  acquisition timestamp; the marker is core quality and the overload
  diagnostics, not a platform code.
- Device `Status` stays "Connected" and `LastError` can stay empty while
  every poll is failing; `ResourcesInBackoff` and the diagnostics page tell
  the truth, the one-liner does not. Mid-poll TLS pin rotation lands here:
  resources back off with the mismatch in per-resource errors, unproven live.
- A setpoint PATCH that times out is reported as a transport refusal, but
  the controller may have applied it. The words say transport failure; the
  next poll shows what the device holds. An explicit "unknown, may have
  applied" outcome would be honester.

## 6. Trust boundary, stated

A device address is operator-configured, and gateway WRITE permission (the
config UI or the CSV route) can point this driver at any internal HTTPS
service. That is inherent to a device driver and is why the routes are
permission-gated and credentials are secret references — but it should be a
conscious deployment decision, not a discovery. Within a device: redirects
are never followed, cross-origin links are refused, raw paths and write
targets are confined to the service root, and responses are size-capped.
Discovery GETs still follow same-origin links outside the service root if a
stack publishes them (some do); writes no longer do. The sessions collection
URI is device-published and receives the credentials, same-origin only.
`sessionsAbsent` and a BROKEN `$expand` verdict stick for the device's life;
a firmware fix needs a device restart.

## 7. Platform behaviour still unproven

Designer rendering, partial relocation re-discovery, soak beyond 20 minutes,
and any leak clearance (whole-gateway RSS rose 43 MB in 20 minutes with no
connection or subscription growth: inconclusive, not cleared).

Proven in the Dec 22 2026 admin sitting (simulator, Ignition 8.3.10):
session and Basic auth from gateway secrets (embedded and referenced), the
generated config form, internal tags including nodeless `Raw/` with no prior
OPC read, internal setpoint writes, diagnostics page/JSON, CSV apply with a
referenced secret, and mid-poll certificate rotation (pin mismatch named,
backoff, recovery on restore).

`ScanFloorClamping` cannot fire as built, internal or external: nodes carry
`MinimumSamplingInterval` = scan floor, so the platform revises a 50 ms tag
group to 1000 ms before the driver sees what was asked (measured Dec 22:
20 GETs in 20 s, diagnostic empty). The wire floor holds exactly; the
diagnostic only names clamping the poll plan does itself. Dropping the
minimum sampling interval would let the driver name the clamp, at the cost
of telling OPC UA clients a 50 ms subscription was granted — a design call,
not yet taken.

## 8. Smaller filed items

- Concurrent on-demand reads of the same uncached resource may both fetch
  once (bounded by the device cap); the floor cache takes over after.
- The CSV size cap is applied after the platform has read the body.
- Discovery truncation at the resource cap keeps what it found and warns;
  which 5,000 resources those are depends on link order.
- UNECE `EngineeringUnits` properties, sampling-metrics page, and an idle
  health probe remain unbuilt (module README).

## 9. Power: discovery cost, expanded bytes

- **Power is simulator-gated, not hardware-gated.** Live gate in
  Ignition 8.3.10 on Dec 22, 2026: browse, whole-tree subscription at
  8.00 requests a second for a 913-tag PDU, ATS transfer, write refusal
  with nothing sent, restart persistence. Still unproven live: Designer
  rendering, vendor payloads, `$expand`-ignored shapes in a gateway,
  power certificate rotation. No real PDU or transfer switch has
  answered this code.
- **Sensor-per-reading discovery costs hundreds of GETs, once.** A PDU
  that publishes every reading as a Sensor resource is walked
  per-resource at discovery, bounded by the 5,000-resource cap. Polling
  coalesces and expands; discovery does not expand yet. On a slow
  controller that is a slow first browse, stated rather than hidden.
- **An expanded collection may carry members nobody subscribed.** The
  engine discards them, but the bytes crossed the wire — subscribing the
  environmental sensors of a sensor-twin PDU expands a Sensors collection
  holding every electrical twin. Request counts stay honest; bandwidth
  is not the same number.
- **Switching is deferred, and the refusal is the feature.** Outlet,
  breaker and transfer control, restore policy and metrics reset refuse
  by name with nothing sent (`docs/POWER-WRITES.md`). An operator who
  needs switching today needs the vendor UI; this driver will not grow a
  toggle before the semantics are decided.
- **Unclaimed plant power.** Floor PDUs, switchgear, power shelves and
  buses are named in `UnclaimedCollections` and never walked, though they
  share the schema. Claiming them untested is the overclaim D-12 exists
  to prevent; `Raw/` still reaches them explicitly.

## 10. Power skeptical pass: what is filed, not fixed

Fixed in the pass itself (code and tests): on-demand reads submitted one
task per resource to the shared pool and blocked on the client semaphore —
the fleet-starvation shape issue 3 fixed in the poll engine, back through
the read path, and a sensor-per-reading PDU read whole is hundreds of
resources; the same unit in both claimed collections, or one circuit in
two circuit collections, was metered twice under two names; an Absent
outlet read `PowerState "On"` with good quality (Status itself stays
readable, Tripped and Off stay good data, `Raw/` stays as published);
hostile `DataSourceUri` text that passed a plausibility check and then
threw at subscription time, taking the whole poll plan with it; unbounded
discovery warnings joined into one diagnostics tag; phase-key explosions
and kilobyte Ids. Switching was audited as a bypass hunt, not a feature
check: the only PATCH caller in the tree is the cooling setpoint writer
(fixed `SetPoint` body, allowlisted tree targets), no writer object exists
on a power device, `Raw/` and on-demand are GET-only, the routes are
diagnostics plus CSV import, and a power CSV row asking for writes is a
named error. No route to an outlet action was found.

Filed, because each needs a design call or hardware:

- **Quality does not cross resources.** A tripped breaker's own telemetry
  is Uncertain, but telemetry whose excerpt published no inline Reading
  reads its Sensor resource, which carries no `BreakerState`, and an
  outlet under a tripped branch carries none either: both can wear Good
  on an honest 0 A. The state tag alarms; the readings do not degrade.
  Fixing it means polling a quality-context resource for tags nobody
  subscribed it for, with cadence and staleness coupling to decide —
  a design entry, not a patch. The same limit applies to a unit going
  offline above its outlets, short of the polls themselves failing.
- **The hierarchy is the same power, several times.** Unit metrics,
  mains, branches, outlets, outlet groups, flat excerpts and
  `Phases/` keys overlap by design: every level is published data an
  operator may want, and summing levels (or flat energy with phase
  energy, or a group with its outlets) double-counts. Tag descriptions
  say so where it bites; the driver will not suppress a level to make
  arithmetic safe. Flat `Voltage` is only as specific as the stack's
  `Info/VoltageType`; line-to-line and line-to-neutral are distinct
  `Phases/` keys and are never converted into each other.
- **An environmental Sensor an inline excerpt also names** (a metrics
  temperature with a `DataSourceUri`) can appear both as the excerpt tag
  and under `Environment/`: two tags, two sources, one physical reading.
  Electrical twins are never polled; this one is curated twice because
  both claims are legitimate and hardware has not shown which stacks do it.
- **Energy is as published, resets included.** No synthetic monotonic
  lifetime counter, no reset detection, no negative-energy policing: a
  metrics reset, firmware change or swapped PDU shows cumulative energy
  going backwards with good quality, and historian deltas must handle it.
  A driver-invented lifetime total would be a billing number nobody can
  audit against the device.
- **ATS identity is published text.** A null `ActiveMainsId` is bad, but
  a blank one, or an Id no discovered Mains carries, reads as published.
  Resolving it to a path was already declined (re-discovery could rename
  the target); validating it against discovery would go bad exactly when
  a source is replaced, which is when the tag matters.
- **Partial `$expand` is sticky-verified.** One inlined member verifies
  expansion; the missed members are individual work units across the cap
  (D-25, no longer serial), stickily, so a stack that inlines one outlet
  of 48 costs the expanded GET plus 47, forever, with the count and the
  fetch units saying so. A threshold for "not really expanding" is a
  guess until hardware shows a partial shape. Duplicate declared
  `@odata.id`s inside an expansion key on the declaration, as they must;
  the member that loses is read individually.
- **Expanded bytes are capped, not small.** Responses refuse past the
  size cap (16 MB by default), but a fully subscribed environmental set
  expands a Sensors collection carrying every electrical twin, every scan
  (simulator shape measured: about 35 kB a second per PDU to read three
  environmental sensors, beside 44 kB for the outlets that are the point).
  Request counts stay honest; bandwidth and JSON parsing are the real
  cost, and no per-collection byte budget exists yet. Refusing to expand
  a collection whose subscribed members are a small minority is the
  obvious candidate, and it needs a threshold hardware can argue with.
- **Same-origin, outside the service root** (issue 6, power edition): a
  published `DataSourceUri` must now be a clean service-relative path,
  but it is not confined to the service root, because discovery links are
  not either and some stacks publish outside it. It is a GET with the
  device's own credentials to the operator-configured host; writes remain
  confined, and there are no power writes.

## 11. Vendor shapes are guide-shaped, and guides are not firmware

The Vertiv and CPI scorecard (SCHEMA-NOTES-POWER.md) is built from public
guides, and one of those guides contradicts its own schemas — which is why
its tree exists in a clean and a defect-carrying variant, and why string
readings stay Bad instead of being parsed on a guide's authority. Residual
risks, filed plainly: the context-keyed-current rule covers the one
documented property, so a stack keying voltage the same way shows a Bad
flat tag until a field report widens it; the residual-current and OEM
spellings in the fixture are placeholders, Raw-only by design; CPI schema
versions are unrecorded and current ones are used unclaimed; session
ceilings, real `$expand` absence, and controller latency are stub numbers
(25–50 ms configured delays, p95 72–94 ms on a 2-core test box), not a
management card's; and no vendor tree has run in a gateway. Raritan remains
unclaimed whole. What would settle each is the same thing issue 1 asks for:
one real unit, browsed.
