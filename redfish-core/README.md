# redfish-core

Redfish client, discovery and poll engine. Java 17, JDK `HttpClient`,
Jackson 2 tree model, slf4j. **No Ignition dependencies** — this module
tests with nothing but a JDK and a stub server. Design: `../docs/DESIGN.md`.

Status: mock-proven only. No real CDU has validated any of this yet.

## Packages

### `transport`

- `RedfishClient` — one client per service: one session, one concurrency
  cap (default 2, 1–4), one TLS pin, one metrics set. Session auth
  discovered from the service root (`Links.Sessions`, else
  `SessionService`), token reused, one re-authentication on 401, session
  DELETEd on `close()`. Basic only when configured or when the service
  publishes no sessions collection. `get(path)`,
  `getResponse(path, etag)` (conditional requests, 304), `serviceRoot()`,
  `metrics()`, `sessionAge()`, `authState()`. Paths are service-relative;
  cross-origin URLs and `..` escapes are refused. Thread-safe.
- `ClientConfig` — builder. Plain HTTP refused unless `allowPlainHttp(true)`.
  Timeouts, concurrency, auth/TLS modes, device key.
- `TlsMode` / `TofuTrustManager` / `FingerprintStore` — TOFU SHA-256 leaf
  pinning with first-use callback, hard failure on change
  (`TlsPinMismatchException`), pre-pinned, system PKI, and a labelled
  bench mode. The store is a seam: the embedding application owns
  persistence.
- Exceptions — `RedfishException` (checked, carries `ErrorClass`),
  `RedfishHttpException` (status, Redfish `error.code`/`message`,
  `@Message.ExtendedInfo`), `RedfishAuthException`,
  `TlsPinMismatchException`. Credentials and tokens are never logged.
- `RequestMetrics` — counts, errors by class, recent-latency p50/p95/max.
- `RedfishJson` — defensive tree accessors; absence returns null, never throws.

### `discovery`

- `ServiceDiscovery.discover()` → `DiscoveredService`: service root facts,
  `ProtocolFeatures`, units (CDUs / heat exchangers / immersion / RPUs)
  with connectors, pumps, filters, reservoirs, leak detection,
  environment metrics and chassis links; chassis with sensors, controls,
  leak detectors; managers; cooling loops; warnings; timestamp.
  Link-following only, collection paging honoured, resources keyed by
  requested URI (not declared `@odata.id`). Leak detectors are the
  deduplicated union of group excerpts, the current Chassis collection
  and the deprecated LeakDetection collection. No `ThermalEquipment` is
  a typed `Outcome.NO_COOLING_EQUIPMENT` with the chassis that were
  found — never an invented CDU. Per-resource HTTP failures become
  warnings; auth/TLS/transport failures propagate.

### `poll`

- `PollEngine` — resource-coalescing, tag-agnostic. Interest is
  (URI, period, listener); at most one GET per resource per due period
  regardless of subscriber count. Shared scheduler supplied from outside
  (`start(ScheduledExecutorService)`), per-device cap enforced by the
  client. Scan floor (default 1 s) clamps honestly and the effective
  period is reported on the `Subscription`. `subscribeCollection(...)`
  uses `$expand` only when advertised, verifies the first response
  actually inlined members, and falls back stickily to member GETs when
  expansion is silently ignored or refused (501/507). ETag conditional
  polls, capped exponential backoff with jitter, AGING → STALE grace
  (default 3 periods), `GONE` on 404. Updates carry the body, its real
  acquisition timestamp and a `PollStatus`; timestamps are never
  refreshed without a reading. Clock injectable; `tick()` drives
  deterministic tests. Idle = zero requests.
- `excerpt` query: deliberately unused. Curated CDU resources are already
  excerpt-bearing and filtering risks dropping `Status` from the same
  payload. Recorded in `ProtocolFeatures` for a proven use case.

### `raw`

- `RawAccess` — arbitrary resource under the service root plus RFC 6901
  JSON Pointer, read-only always. `validatePath()` for poll
  subscriptions, `get`/`getPointer` for direct reads, static `extract()`
  for polled bodies. Missing pointer is empty, never zero.

### `model`

- `CduModelBuilder` → `BrowseTree` — the curated tree (DESIGN section 4)
  from a discovery snapshot: stable Id-derived segments with deterministic
  collision suffixes, sole-connector clean names, units and extraction spec
  per tag, present-but-null browsed, absent never invented (no computed
  deltas; `LeakDetected` the one stated derivation). Sensors are an
  explained placeholder; inventory is `Info/`, diagnostics are real tags.
- `ValueExtractor` — poll status, then `Status.State`, then the extraction.
  Good/uncertain/bad with named reasons: health is data, a standby spare is
  good, a blind detector is bad and never `false`, aging keeps its original
  timestamp, stale carries no number. Raw types inferred once and held.
- `TagPoller` — tag interest compiled to poll subscriptions with the
  coalescing invariant intact: one subscription per resource at its fastest
  tag's period, a collection subscription only when every member is
  subscribed, raw tags riding the same fetches. Unknown interest refuses the
  whole plan before anything is subscribed.
- `RawPath` — `Raw/<percent-encoded-uri>#<json-pointer>`, read-only always,
  same-origin under the service root, refusals named.
- `SetpointWriter` — the only writes: five secondary-loop setpoints, opt-in
  per device (`ModelConfig`, read-only default), live re-read, Disabled and
  out-of-range refused by name (never clamped), `DataSourceUri` Control when
  published else partial-excerpt connector PATCH, read back and reported
  honestly (`RedfishClient.patchJson` is the narrow transport seam).
- `CsvProvisioning` — bulk fleet CSV, `secret_ref` only (a password column
  refuses the file), per-row named errors, export round-trips.

## The Phase 3 seam

The Ignition module adapts this: device config to `ClientConfig` +
`ModelConfig`, `BrowseTree` to OPC browse, tag groups to `TagPoller`
interest, `TagValue` quality to platform codes, writes to `SetpointWriter`,
CSV import to `CsvProvisioning`. It reimplements none of it.

## Tests

In-test stub HTTP server (JDK `HttpServer`) serving the committed
synthetic CDU fixture plus scripted faults — sessions, 401 expiry,
broken `$expand` in both flavours, delays, ETags, backoff. The DMTF
public cooling-unit test runs only when the mockup has been fetched
(`scripts/fetch_dmtf_mockup.py`); default runs never need the network.
