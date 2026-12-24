# Redfish Power — rack PDU + rack transfer switch, core model

Status: core model and discovery, wired into the gateway module as the
**Redfish Power (PDU)** device type (D-24) — one type for rack PDUs and
transfer switches, classified by the service; no writes field on the
form; CSV `device_type=power` encodes the power config shape. Proven
against schema-shaped fixtures, the dynamic power simulator (956 tags in
8 GETs a fully subscribed scan, counted at the simulator; breaker trip,
ATS transfer, session wipe, sensor twins never double-polled, idle zero)
and DMTF's public-pdu mockup (197 resources into 566 tags over 36 source
resources, no special cases). **Live-gated in Ignition 8.3.10 on
Dec 22, 2026** against the simulator (913-tag PDU at 8.00 requests a
second whole-tree, 373-tag ATS transfer, writes refused with nothing
sent, restart persistence); **no real PDU or transfer switch has
validated any of this** (D-12 stands).
Guide-shaped vendor trees (Vertiv many-circuit mains and
context-keyed line current, CPI multi-PDU-per-address, and a CPI
guide-defect variant) are measured in a scorecard in
`docs/SCHEMA-NOTES-POWER.md`; historical gate counts below predate the
`ElectricalContext` tags that scorecard added (D-26).
Metering first; every write is deferred and refuses by name
(`docs/POWER-WRITES.md`). A 20-PDU core spot soak (sensor-twin shape,
whole tree at 1 s telemetry, counts at the simulators) held every fast
device at full cadence beside slow and hanging neighbours at 7.0 GET/s
per PDU where per-tag polling would ask 567; the expand-ignored shape
saturates the shared pool fairly and halves the large collection, filed
with numbers in `docs/KNOWN-ISSUES.md` issue 3. The skeptical pass and
its filed residuals are issue 10 there.

## Schema ground truth (checked, not guessed)

Checked December 2026 against the published DMTF JSON schemas at
redfish.dmtf.org: Circuit v1_10_0, Outlet v1_5_0, OutletGroup v1_2_0,
PowerDistribution v1_7_0, PowerDistributionMetrics v1_5_0, PowerEquipment
v1_2_0, plus Sensor ReadingType and Circuit BreakerStates enums. Facts the
model leans on:

- One schema, `PowerDistribution`, is the PDU, the transfer switch, the
  floor PDU, switchgear, shelf and bus. `PowerEquipment` links
  `RackPDUs`, `TransferSwitches`, `FloorPDUs`, `Switchgear`,
  `PowerShelves`, `ElectricalBuses`. This device type claims the first two
  and names the rest as unclaimed; it does not walk them.
- Electrical telemetry is sensor excerpts, as in cooling: `Voltage`,
  `CurrentAmps`, `PowerWatts` (a SensorPowerExcerpt, so `ApparentVA`,
  `PowerFactor`, `ReactiveVAR` may ride it), `EnergykWh`, `FrequencyHz`,
  `PowerLoadPercent`, imbalance percents on Circuit, and
  `PolyPhaseVoltage/CurrentAmps/PowerWatts/EnergykWh` objects keyed
  `Line1`, `Line1ToNeutral`, `Neutral`, and so on. Outlet has polyphase
  current/voltage only, and no imbalance excerpts.
- `BreakerState` is `Normal | Tripped | Off`. `PowerLoadPercent` is
  published by the schema, so load percent needs no derivation — and where a
  stack does not publish it, there is no load tag (D-05; current over a
  de-rated rating is the engineer's arithmetic, with the assumption visible).
- ATS state is `TransferConfiguration` (`ActiveMainsId`, `PreferredMainsId`,
  `AutoTransferEnabled`, `RetransferEnabled`, `TransferInhibit`, delays)
  plus `TransferCriteria` (over/under voltage RMS percent — under is
  negative in the schema — frequency criteria, sensitivity). Sources are
  just the Mains circuits.
- The Sensor schema has **no door or leak ReadingType**. Leak is a
  `LeakDetector` under Chassis; door is
  `Chassis.PhysicalSecurity.IntrusionSensor`. Environmental accessories
  curated from Chassis sensors are Temperature, Humidity,
  AbsoluteHumidity and AirFlow. A vendor encoding a door contact as a
  Percent sensor stays in `Raw/` until hardware shows that shape.

## Tree

`<unit>/` with the unit segment always present (D-07), `PDU_<id>` /
`TransferSwitch_<id>` for numeric Ids, sanitized Ids otherwise:

- `Status/`, `Info/` (manufacturer, model, serial, firmware, capacity VA,
  restore policy read-only), `Diagnostics/`
- `Metrics/` — unit power/energy/load and published environment excerpts
- `Mains/`, `Branches/`, `Subfeeds/`, `Feeders/` — per circuit: voltage,
  current, real/apparent/reactive power, PF, energy, frequency, published
  load percent, imbalance, `Phases/<quantity>/<key>`, context-keyed
  `Current/<context>` where a stack publishes that shape, breaker and power
  state, electrical context, ratings
- `Outlets/` — metering only where published, state read-only, name/label,
  branch URI. An unmetered outlet has no current tag, not a 0 A tag.
- `OutletGroups/`, `Environment/` (accessory sensors), `LeakDetection/`,
  `Chassis/` (intrusion, when published), `Transfer/` + `Transfer/Criteria/`
  on transfer switches
- `Sensors/` placeholder, explained, when sensors exist that no excerpt
  references and no environmental type claims

Units are the schema's: W and VA, not rescaled kW/kVA. `Raw/` works
unchanged, on the same poll plan.

## Sensor explosion: the engine proof point

DMTF's PDU mockup is 199 resources, 117 of them Sensors. Polling a sensor
per reading is the failure mode. The model handles both published shapes
per excerpt:

1. **Inline Reading** (with or without `DataSourceUri`): the tag reads the
   circuit/outlet. One GET per outlet however many tags; a fully subscribed
   collection is one verified `$expand` GET, and a stack that ignores or
   refuses `$expand` falls back stickily to per-resource GETs inside the
   engine, with the count saying so.
2. **DataSourceUri, no Reading**: the tag's source is the Sensor resource.
   Coalescing is then per sensor — one reading, one resource, honestly —
   and the Sensors collection is registered for the same verified
   `$expand`. Fully subscribed and honoured: one GET. Not honoured: one GET
   per sensor, reported, not hidden.

Honesty notes: `$expand` of a collection may carry members nobody
subscribed (the engine discards them; the bytes still crossed the wire);
discovery is per-resource GETs and a sensor-per-reading PDU costs hundreds
of them once, bounded by the 5,000-resource cap; an excerpt with a null
Reading reports no value rather than chasing its Sensor for a better
answer; unlinked electrical sensors are never attributed to an outlet by
guessing at Ids.

## Quality

The existing table, plus one power rule. `BreakerState: Tripped` makes the
circuit's telemetry **Uncertain** (`BREAKER_TRIPPED`, value kept — 0 A is
the truth), while the `BreakerState` tag itself reads "Tripped" with good
quality, which is what alarms on. `Off`, breaker or outlet, is an operator
state and stays good data. Offline/absent are bad, stale is bad with no
value, a blind leak detector is bad and never "dry", health never degrades
a reading.

## Decisions arbitrated in this chunk

- Published load percent only; no derived load tag.
- Schema units, no rescaling.
- Tripped is Uncertain-with-value, not Bad: the reading is known.
- Collection classification wins over a disagreeing `EquipmentType`, with a
  discovery warning.
- Only chassis a unit links are walked; the root Chassis collection of a
  service that also manages servers is not crawled.
- `ActiveMainsId` is carried as the published Id, not resolved to a tag
  path that re-discovery could rename.
- CSV gains optional `device_type` (`cooling` default, so old sheets import
  unchanged; `power` for this type). `writes_enabled=true` on a power row is
  a named row error, never silently coerced. `secret_ref` only, as always.

## Not claimed

Floor PDUs, switchgear, power shelves (including the Chassis/
PowerSubsystem shape), electrical buses, UPS (no shipped DMTF type),
environmental sensors beyond the four types above, thresholds, events,
policies. Hardware: zero.
