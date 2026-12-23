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
firmware-update tree moves are all unobserved.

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

## 4. Collection members fail without per-member backoff

A single resource backs off exponentially. A member of a collection does
not: if any member succeeded, the collection keeps cadence and the failing
member is retried every period. A 404 member triggers rate-limited
re-discovery; a 500 member is asked again every scan period, forever.
Politeness, not correctness — quality is honest throughout — but a sick pump
endpoint deserves the same backoff as a sick connector.

## 5. Quality honesty edges

- A stack that answers `304 Not Modified` with a lying ETag keeps values
  Good with a fresh acquisition time. ETags are honoured because DSP0266
  says so; a device that lies about modification is indistinguishable from
  a stable reading.
- Aging is still delivered when a poll returns; the stale transition is
  now delivered on the tick, on schedule (issue 3), but a value inside
  grace whose poll is waiting keeps Good with no aging marker until the
  poll lands.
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
