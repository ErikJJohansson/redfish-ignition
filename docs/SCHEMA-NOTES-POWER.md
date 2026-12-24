# Redfish power schema notes (rack PDU + rack ATS ground truth)

Verified 2026-12-22 against the published DMTF JSON schemas at
`https://redfish.dmtf.org/schemas/v1/<Name>.json` (and the CSDL for action
parameters): PowerEquipment v1_2_3, PowerDistribution v1_7_0, Circuit
v1_10_0, Outlet v1_5_0, OutletGroup v1_2_0, PowerDistributionMetrics
v1_5_0, Sensor v1_14_0, EnvironmentMetrics v1_7_0. Vendor shapes from
public guides, cited per claim below; no guide or spec prose is reproduced.
Companion to SCHEMA-NOTES.md — excerpt/status/session rules there apply
unchanged. Nothing here has met real firmware yet.

## Discovery tree

`ServiceRoot.PowerEquipment` → `PowerEquipment {RackPDUs, FloorPDUs,
TransferSwitches, Switchgear, PowerShelves, ElectricalBuses}` (all
PowerDistributionCollections) → `PowerDistribution` → `Mains`, `Branches`,
`Subfeeds`, `Feeders` (CircuitCollections), `Outlets`, `OutletGroups`,
`Metrics`, `Sensors`, `PowerSupplies`, `Links.Chassis[]`,
`Links.ManagedBy[]`, `Links.Facility`.

One service is not one device. DMTF's own mockup puts a rack PDU, a transfer
switch and a bare floor PDU in one tree; daisy-chained PDUs behind one
management IP are a shipping shape too (CPI selectors, below). Discovery
enumerates collections, never assumes `RackPDUs/1`, and a member with no
sub-links at all (the mockup floor PDU) is inventory, not an error.

## The one shape that matters: excerpts inline, sensors optional

Electrical readings are sensor excerpts on the resource that owns them,
exactly as cooling:

```json
"CurrentAmps": { "Reading": 4.31, "DataSourceUri": "/redfish/v1/Chassis/PDU1/Sensors/Outlet1Current" }
"PowerWatts":  { "Reading": 962.0, "ApparentVA": 991.8, "PowerFactor": 0.97 }
```

- `SensorCurrentExcerpt` / `SensorVoltageExcerpt`: `Reading`,
  `CrestFactor`, `THDPercent`, `DataSourceUri`.
- `SensorPowerExcerpt`: `Reading`, `ApparentVA`, `ReactiveVAR`,
  `PowerFactor`, `PhaseAngleDegrees`, `DataSourceUri`.
- `SensorEnergykWhExcerpt`: `Reading`, `LifetimeReading`,
  `SensorResetTime`, `ApparentkVAh`, `ReactivekVARh`, `DataSourceUri`.
  `Reading` may be resettable (`ResetMetrics` actions exist everywhere);
  `LifetimeReading`, when present, is the one that must not go backwards.
  A driver that trends `Reading` as cumulative energy will meet a reset.
- Plain `SensorExcerpt` (`Reading` + `DataSourceUri`): `FrequencyHz`,
  `PowerLoadPercent`, `UnbalancedCurrentPercent`, temperatures, humidity.

**Sensor-resource explosion vs inline metrics** is the headline variant.
The same reading can exist three ways at once: inline excerpt, a `Sensor`
resource (under `Chassis.Sensors` in DMTF's mockup, `PowerDistribution.
Sensors` is also schema-legal) named by `DataSourceUri`, and a `PolyPhase*`
twin of the flat excerpt. DMTF's PDU mockup does all three (below). The
curated model polls the excerpt and never the sensor; sensors are a
threshold/metadata source and a Raw hatch, deduplicated by
`DataSourceUri`. Vendors in the guides publish excerpts without electrical
sensor resources (Vertiv, CPI) — explosion is so far a mockup shape and a
possibility, not an observed firmware shape. Either way, per-outlet
resources are the floor: a 36-outlet PDU is ~45 resources of telemetry
before anyone expands anything, which is why `$expand` honesty and
coalescing decide the poll economics.

## PowerDistribution v1_7_0

`EquipmentType`: `RackPDU|FloorPDU|ManualTransferSwitch|
AutomaticTransferSwitch|Switchgear|PowerShelf|Bus|BatteryShelf`. Identity
as cooling (`Manufacturer/Model/SerialNumber/PartNumber/SparePartNumber/
FirmwareVersion/Version/ProductionDate/AssetTag/UserLabel/UUID`),
`PowerCapacityVA` (**integer**, VA), `Status`, `Location`,
`MainsRedundancy` (one RedundantGroup), `PowerSupplyRedundancy[]`,
`PowerDistributionRedundancy[]`. Newer than any guide checked:
`PowerRestorePolicy`, `PowerOnDelaySeconds`, `PowerCycleDelaySeconds`,
`PowerRestoreDelaySeconds`, `#PowerDistribution.PowerControl` (all
v1_7_0). Actions: `ExportConfiguration`, `TransferControl` (no parameters
— "transfer to the alternative input", which is a career-event button with
no target argument), `PowerControl`.

Transfer switch objects, both optional and both partly writable in schema:

- `TransferConfiguration`: `ActiveMainsId`, `PreferredMainsId` (Id strings,
  not URIs — resolve against the Mains collection, and tolerate an Id that
  matches nothing), `AutoTransferEnabled`, `RetransferEnabled`,
  `RetransferDelaySeconds`, `TransferDelaySeconds`, `TransferInhibit`,
  `ClosedTransitionAllowed`, `ClosedTransitionTimeoutSeconds`.
- `TransferCriteria`: `TransferSensitivity` (`High|Medium|Low`),
  `OverVoltageRMSPercentage`, `UnderVoltageRMSPercentage`,
  `OverNominalFrequencyHz`, `UnderNominalFrequencyHz`. Signed percentages
  in the mockup (under-voltage is negative); do not assume magnitude.

No transfer counter, no last-transfer timestamp, no source-qualified flag
in the schema. "How many times did it transfer" is not answerable from the
standard model — `ActiveMainsId` changes observed by polling are all a
driver honestly has, and a sub-second double transfer is invisible.

## Circuit v1_10_0 (mains, branches, subfeeds, feeders)

`CircuitType`: `Mains|Branch|Subfeed|Feeder|Bus`. `BreakerState`:
`Normal|Tripped|Off` — three values, and firmware may use fewer (Vertiv
below). `ElectricalContext`: `Line1|Line2|Line3|Neutral|LineToLine|
Line1ToLine2|Line2ToLine3|Line3ToLine1|LineToNeutral|Line1ToNeutral|
Line2ToNeutral|Line3ToNeutral|Line1ToNeutralAndL1L2|...|Total`.
`PhaseWiringType`: `OnePhase3Wire|TwoPhase3Wire|OneOrTwoPhase3Wire|
TwoPhase4Wire|ThreePhase4Wire|ThreePhase5Wire`. `NominalVoltage` is an
enum, not volts (`AC120V|AC208V|AC230V|AC400V|AC480V|AC200To240V|...` plus
DC values); `VoltageType` `AC|DC`; `PlugType` a long NEMA/IEC enum.
`RatedCurrentAmps`, `NominalFrequencyHz` flat numbers.

Telemetry: `CurrentAmps`, `Voltage`, `PowerWatts`, `EnergykWh`,
`FrequencyHz`, `PowerLoadPercent`, `UnbalancedCurrentPercent`,
`UnbalancedVoltagePercent`, and the polyphase objects
`PolyPhaseCurrentAmps {Line1,Line2,Line3,Neutral}`,
`PolyPhaseVoltage` / `PolyPhasePowerWatts` / `PolyPhaseEnergykWh`
`{Line1ToLine2,Line2ToLine3,Line3ToLine1,Line1ToNeutral,Line2ToNeutral,
Line3ToNeutral}` — each member an excerpt of the matching kind. Which keys
exist is wiring-dependent; a delta PDU has no `*ToNeutral`, and L-L power
keys do not sum the way L-N keys do. **Do not sum polyphase power blindly**:
L-N keys sum to total, L-L keys are a different decomposition, and a tree
publishing both (DMTF's does) will double-count if you add everything.

State: `PowerState` (`On|Off|PoweringOn|PoweringOff|Paused|Sleeping|
Hibernating` — the Resource enum; actions take the narrower
`On|Off|PowerCycle`), `PowerEnabled` (can be powered — not "is on"),
`PowerStateInTransition`, `PowerRestorePolicy` (`AlwaysOn|AlwaysOff|
LastState`), on/off/cycle/restore delays, `CriticalCircuit`,
`ConfigurationLocked`, `PowerControlLocked`, `UserLabel`,
`ElectricalConsumerNames[]`, `ElectricalSourceName`. Links: `Outlets[]`,
`BranchCircuit`, `SourceCircuit`, `DistributionCircuits[]`, `PowerOutlet`.
Actions: `#Circuit.PowerControl`, `#Circuit.BreakerControl` (both take
`PowerState`), `#Circuit.ResetMetrics`.

Branch-to-outlet membership: `Circuit.Links.Outlets[]` and/or
`Outlet.Links.BranchCircuit`. Either may be the only one present; ID
conventions (`CB1`, `A`, outlet `A1`) are vendor choices and must never be
parsed for topology when links exist — and when links do not exist,
topology is unknown, not guessable.

## Outlet v1_5_0 / OutletGroup v1_2_0

Outlet: `OutletType` (receptacle enum: `IEC_60320_C13|IEC_60320_C19|
NEMA_5_20R|NEMA_L6_30R|...|Combination`), `OutletCombinationTypes[]`,
`RatedCurrentAmps`, `NominalVoltage`, `ElectricalContext`,
`PhaseWiringType`, `CurrentAmps`, `Voltage`, `PowerWatts`, `EnergykWh`,
`FrequencyHz`, `PowerLoadPercent`, `PolyPhaseCurrentAmps`,
`PolyPhaseVoltage` (no polyphase power/energy on Outlet), `PowerState`,
`PowerEnabled`, delays, `PowerRestorePolicy`, `UserLabel`,
`ElectricalConsumerNames[]`, locks. Links: `BranchCircuit`, `Chassis[]`,
`PowerSupplies[]`, `DistributionCircuits[]`. Actions:
`#Outlet.PowerControl` (`PowerState`: `On|Off|PowerCycle`),
`#Outlet.ResetMetrics`.

A metered-but-not-switched outlet, a switched-but-not-metered outlet and a
dumb outlet may share one collection. Absent `PowerWatts` is a hardware
fact, not zero watts; DMTF's mockup has outlets with no power excerpt and
one with no `PowerState`. `PowerState: Off` conflates relay off, breaker
open, source gone and error (schema has one field; Vertiv says so
explicitly). Cause lives in `BreakerState` and the mains, if anywhere.

OutletGroup: `PowerWatts`, `EnergykWh`, `PowerState`, `PowerEnabled`,
delays, `PowerRestorePolicy`, `OutletGroupType`
(`HardwareDefined|UserDefined`), `CreatedBy`, `Links.Outlets[]`,
`Links.OutletGroups[]`. Group power is the vendor's sum; groups overlap
freely, so group watts never sum to unit watts.

## PowerDistributionMetrics v1_5_0 / Sensor / EnvironmentMetrics

Metrics is a summary, not a shortcut around the tree: `PowerWatts`,
`EnergykWh`, `PowerLoadPercent`, `TemperatureCelsius`,
`AmbientTemperatureCelsius`, `HumidityPercent`, `AbsoluteHumidity`,
`ChargePercent`. No currents, no voltages, no per-phase anything. A
driver that only polls Metrics knows the rack total and nothing an
electrician asks about.

Sensor electrical `ReadingType`s: `Power`, `EnergykWh`, `EnergyWh`,
`Voltage`, `Current`, `Frequency`, `Percent`, `Temperature`, `Humidity`;
`ReadingUnits` is UCUM (`W`, `A`, `V`, `kW.h`, `Hz`, `%`, `Cel`) — trust
units over type, as cooling. Sensor also carries `ApparentVA`,
`PowerFactor`, `ReactiveVAR`, `CrestFactor`, `THDPercent`, `Thresholds`,
`PeakReading`, `LifetimeReading`, `ElectricalContext`. Environmental
sensors (inlet temp/humidity, dew point, airflow, leak, door) are chassis
accessories in every guide checked, with vendor-chosen Ids — curation by
`ReadingType` is safer than by Id, and door/leak may not be `Sensor`s at
all. `EnvironmentMetrics` on the chassis may duplicate them as excerpts.

## Vendor reality (public guides, Dec 2026)

### Vertiv PowerIT (rack PDU + rack transfer switch) — grade A

Public API guide, 2025 firmware (IMD-5M 7.x line):
<https://www.vertiv.com/4adeeb/contentassets/14a56c28f8b7488991460b07cd6279e8/redfish-api-guide.pdf>

- OpenBMC-based stack, old schema versions (PowerDistribution 1.2.1,
  Circuit 1.5.0, Outlet 1.4.0, Metrics 1.3.0, Sensor 1.5.0), OEM OpenBMC
  objects, HTTP or HTTPS, sessions with a documented concurrent-session
  ceiling (15), generally read-only properties with actions as the write
  path. No `$expand` in the guide — assume unproven, verify live.
- **Mains are many circuits, not one.** Phases, lines and (on the ATS)
  sources are separate `Circuit` members of one Mains collection, with
  Ids in the `Phase_A` / `Line_A` / `Source_A` style and different property
  sets per kind. Phase circuits carry `PolyPhasePowerWatts` /
  `PolyPhaseVoltage` keyed by electrical context; source circuits carry
  voltage/frequency/current and a `Status.State` of Enabled (carrying),
  StandbySpare (qualified) or Disabled.
- **Non-standard line current**: a line circuit's `CurrentAmps` is an
  object keyed by context name whose values hold `Reading` — not a
  SensorCurrentExcerpt. A parser reading `CurrentAmps.Reading` gets null
  there, honestly or not at all.
- **BreakerState is Normal or Off** (loss of load detected); no distinct
  `Tripped` in the guide. A tripped breaker and a switched-off branch may
  be indistinguishable, and an unloaded branch may read as loss of load.
- **Branch `ResetMetrics` is overloaded**: it attempts to reset the
  breaker loss-of-load condition rather than resetting metrics, and some
  models need physical intervention. Metrics reset on the unit resets unit
  + phase energy. One more reason writes stay deferred.
- Outlet `PowerEnabled` means "has measurements" in this implementation,
  not the schema's "can be powered". `PowerState: Off` covers relay off,
  parent breaker open, or error. Health is documented as OK on most
  circuits — rollup honesty is the driver's problem, not the firmware's.
- Outlet `PowerControl` takes `PowerState` (`On|Off|PowerCycle|Cancel` —
  `Cancel` is not in the schema enum) plus a required `Delay` integer whose
  meaning is "follow configured delays or not", not a duration.
- ATS: `TransferConfiguration` (active/preferred Ids, auto-transfer and
  retransfer fields), `MainsRedundancy` with health from source
  qualification (both OK / one Warning / none Critical), a non-standard
  residual-current property on the unit, environmental sensors under the
  chassis (temperature, humidity, dew point, airflow and friends, Ids
  built from sensor serials).

### Chatsworth eConnect — grade A guide, low guide fidelity

Redfish API user guide v1.0, Aug 2025:
<https://www.chatsworth.com/assets-proxy/public/asset/raw/663b2857ae13c25e14022b2b/51958a2a/69aef649c5d51e768a000014/ECONNECT_PDU_REDFISH_USER_MANUAL.pdf>

- Multiple PDUs behind one management address, selected by
  MAC-derived numeric Ids in `RackPDUs/{selector}` — enumeration is
  mandatory, Ids are opaque.
- Documented tree is Mains (single `AC1`-style circuit with
  `PolyPhaseCurrentAmps`), Branches (`CB{n}`), Outlets; no Metrics,
  OutletGroups, chassis sensors or `$expand` documented. Basic auth and
  sessions both described; the guide suggests 15–60 s polling and one GET
  per outlet, which says something about expected controller headroom.
- The guide's examples contradict its prose and the schemas (malformed
  JSON, a non-schema `Sensors` object inside circuits/outlets, string
  readings, non-enum power states, implausible currents). Treat it as
  evidence of URIs and existence, never of payload shape; the schema and
  a live unit outrank it. This is the general rule for 2025-young firmware
  guides, stated once here.

### Raritan / Server Technology Xerus — Redfish exists, doc not public

A PDU Redfish document ships with Xerus firmware releases
(<https://www.raritan.com/support/product/pdu-g4>), but no public copy was
reachable in Dec 2026, so **no Raritan Redfish shape is claimed here**.
The public JSON-RPC model (inlets, overcurrent protectors, outlets, phase
"poles", transfer-switch models whose outlet-to-inlet reference is not
updated on transfer — <https://help.raritan.com/json-rpc/4.4.1/md_pdumodel.html>)
hints at what the firmware knows, not at what its Redfish publishes.
JSON-RPC is plainly the historic primary API; expect Redfish to be a
subset. A real unit or the firmware-bundled document settles it.

Not claimed: APC/Schneider (reseller-grade only), Eaton G4 (REST, no
Redfish found). See the research notes behind this file's device choice.

## DMTF public-pdu mockup — foreign stack inventory

`scripts/fetch_dmtf_mockup.py --mockup public-pdu` (not vendored).
Crawled 2026-12-22: **197 resources, 115 of them Sensors**, 1 dangling
link. One service holding rack PDU (11 outlets, 3 branches, 1 polyphase
mains), transfer switch (6 outlets, 2 branches, 2 mains, full
`TransferConfiguration`/`TransferCriteria`), bare floor PDU (identity
only), facilities, accounts, events. Current schema versions, expand
advertised (MaxLevels 6), select/filter not.

Traps a client must survive, all present in DMTF's own example:

1. **Explosion with twins.** Electrical sensors live under
   `Chassis/{PDU,TransferSwitch1}/Sensors` (65 + 50); excerpts carry
   `DataSourceUri`, and flat excerpts are duplicated as `PolyPhase*` keys
   pointing at the same sensor. Polling everything published is ~3× the
   necessary requests.
2. **Excerpt and sensor disagree.** Of 149 excerpts with a resolvable
   `DataSourceUri`, 134 publish a different `Reading` than the sensor
   they name. Placeholder data — but it proves "the excerpt is a copy of
   the sensor" is an assumption, and the driver must pick one source
   (the excerpt) and say so.
3. **Numbers do not close.** PDU outlet watts sum to ~2.7 kW, branches
   ~2.7 kW, Metrics says 6,438 W; outlet energy sums to ~454 MWh against
   a 56 MWh unit counter; mains publishes L-L and L-N power keys that
   describe different totals. Never assert conservation against vendor
   data; publish what each resource says.
4. **Telemetry-less and mixed members.** Two PDU outlets have no
   `PowerWatts`, one has no `PowerState`; 120 V and 200–240 V outlets
   share a branch; the floor PDU has no sub-resources at all.
5. **Dangling `DataSourceUri`** on the transfer switch Metrics
   (`Chassis/TransferSwitch1/Sensors/PDUPower` does not exist). Our
   fixture validator flags exactly this.
6. Mains circuits have no total `PowerWatts`/`CurrentAmps`/`Voltage` —
   polyphase objects and frequency only. A model that requires flat
   mains readings finds nothing on DMTF's own tree.

## Driver implications (metering first)

- Poll unit + mains + branches + outlets (+ groups/metrics when
  subscribed) as excerpts; chassis sensors only for environment and
  thresholds. Coalesce by resource, expand collections only when verified
  and fully subscribed, same rules as cooling.
- Mains shape is a discovery result: one polyphase circuit, per-phase
  circuits, per-source circuits, or Vertiv's phases+lines+sources in one
  collection. Classify by `CircuitType`, `ElectricalContext` and which
  properties exist — never by Id spelling, and keep unclassifiable
  circuits reachable via Raw rather than dropping them.
- Energy: prefer `LifetimeReading` when present, label resettable
  counters as such, and never integrate watts driver-side to "fix" a
  counter (no fabricated readings).
- Health: firmware health is optimistic (Vertiv OK, mockup OK). Surface
  published health as published; breaker state, source presence and load
  percent are separate tags an engineer can alarm on honestly.
- Writes deferred, designed: outlet switching, breaker control, transfer
  control, metrics reset and restore policy are all career-event or
  evidence-destroying writes on shared rack power. The simulator refuses
  every action with 501 so no client path grows against an open door;
  when writes ship they are opt-in, default off, and read-back verified.

## Vendor scorecard (guide-shaped fixtures, measured Dec 2026)

The shapes above are now fixtures (`VendorFixture` in core test sources,
original numbers, accounting closed where the shape allows) run through
discovery, the model, quality and the poll engine (`VendorQuirkTest`).
Guide-shaped is not hardware: a real unit can still disagree, and two
spellings the notes do not record (the residual-current property name, the
OEM object's contents) are labelled placeholders that only prove those
shapes stay Raw-only. Measured before any fix, then after:

| Tree | Before | After |
|---|---|---|
| Vertiv-shaped PDU + ATS (24 + 12 outlets, 6 + 8 mains circuits, no `$expand`) | 634 tags, 628 Good, 6 Bad; 44 published facts absent | **678 tags, all Good, no warnings** |
| CPI-shaped, 3 PDUs behind one address | 576 tags, all Good | 576 tags, all Good (enumeration already worked) |
| CPI-shaped with the guide's defects | 571 Good, 5 Bad, 0 Uncertain | 568 Good, 3 Uncertain, 5 Bad, 2 named warnings |

What was wrong, exactly:

- **Vertiv line currents were Bad forever.** All six `Line_*` circuits'
  context-keyed `CurrentAmps` built a flat `Current` tag reporting
  `NO_VALUE`. They now read as `Current/<context>` tags, one per published
  key, no flat tag beside them — narrowly: only `CurrentAmps`, only when a
  key really holds a `Reading`, keys capped and sanitized like phase keys,
  anything else in the object named in a warning. A stack doing this to
  voltage too will show a Bad flat tag, which is the evidence that would
  widen it.
- **`ElectricalContext` was dropped everywhere** (42 tags on this tree; the
  project's own simulator published it too). On a mains collection holding
  phases, lines and sources side by side, context plus `CircuitType` and
  the published properties are the classification; Id spelling is still
  never parsed. `MainsRedundancy` health/state were likewise absent (2
  tags) and are now published as published, beside the source states that
  are their evidence.
- **`PowerEnabled` was described as "can be powered"**, which documented
  firmware contradicts ("has measurements": the fixture's unmetered outlets
  are On with `PowerEnabled` false). The description now refuses both
  readings; the value is as published.
- **Non-enum state words wore Good.** `PowerState: "ON"` / `"Powered"` and
  `BreakerState: "Closed"` read Good, invisible to any alarm on the schema
  words. Curated `PowerState`/`BreakerState` outside their schema enums are
  now kept, Uncertain (`UNKNOWN_STATE`), never normalised — the same rule
  an unknown `Status.State` already had. Raw/ stays as published.
- **A non-schema `Sensors` object inside a circuit was silent.** It is now
  a named model warning; its readings are not attributed by guessing which
  excerpt they twin, and the object stays reachable via Raw/.

What already held, measured rather than assumed: many-circuit mains and
per-kind property sets browse whole; `BreakerState: Off` with optimistic
`Health: OK` is good data beside good data, and no `Tripped` tag or boolean
is invented from it; a `StandbySpare` source at full voltage is Good;
serial-built environmental sensor Ids curate by `ReadingType`; one session
covers a whole discovery against a documented ceiling of 15; MAC-derived
numeric selectors enumerate by links with the same outlet Ids kept apart
by unit; string readings (`"2.50"`, `"2.5 A"`) are Bad `TYPE_MISMATCH` with
no value, unambiguous or not; a null reading is Bad; a dangling collection
member is a 404 warning with the other twelve outlets standing; duplicate
outlet and unit Ids get deterministic distinct paths; a 200-digit Id is
truncated into a segment; a 40-key context object caps at 24 tags with a
warning; Basic auth configured works with no session spent.

Poll economics on the expand-absent shapes (stub server, counts at the
server, concurrency cap 2; latency is the stub's configured delay plus
test-stack overhead on a 2-core box, so p95 is the number to quote):

- **Vertiv-shaped whole tree:** 678 tags over 69 source resources, one sweep
  is 69 GETs — one a resource, no collection GET, no `$expand` ever asked
  for — peak concurrency 2, p95 about 72 ms, sustainable period about
  2.5 s. Asked at 500 ms the driver names it: 138 GET/s asked against about
  29 served, demand factor 4.7, honest floor about 2.4 s, every resource
  still served stalest-first, cap never exceeded. That is the
  expand-ignored ceiling fix (D-25) on the shape it was filed for.
- **CPI-shaped at documented cadence:** 576 tags, 55 resources, three PDUs
  whole-tree at 15 s with a 50 ms controller (p95 about 94 ms): one sweep
  about 2.5 s, demand factor 0.17, sustainable period about 2.6 s. The
  guide's 15–60 s guidance fits with room even whole-tree; one GET per
  outlet is what coalescing already does, and the driver never needs the
  per-tag version of that sentence.

Deliberately not chased, each for a stated reason:

- **Raritan**: no public document, no claimed shape, nothing built.
- **Residual current and OEM objects, curated**: the notes record existence,
  not spelling or semantics. Raw/ reaches them; curation waits for hardware.
- **Parsing string readings**, even unambiguous ones: types are contracts,
  and a guide whose examples contradict its schemas is not evidence a stack
  sends strings. Bad-and-visible is the field report that would change this.
- **Plausibility policing**: a 9999 A outlet reads Good. Thresholds need a
  rating, a de-rating and a policy; that is the engineer's alarm, not a
  driver-invented limit.
- **Inferring `Tripped`, a transfer counter, or a health rollup** the
  firmware did not publish (D-05). Off conflates causes and the tag says so
  by saying only Off.
- **The write quirks** — overloaded branch `ResetMetrics`, outlet
  `PowerControl` `Cancel` and its required `Delay` — because writes are
  deferred whole (docs/POWER-WRITES.md); they are recorded here so the write
  design meets them on paper first.
- **Session-ceiling special cases**: one client holds one session and
  re-authenticates once; a ceiling of 15 is other clients' problem until
  hardware shows otherwise.
- **Probing `$expand` a stack never advertised**, and context-keyed shapes
  beyond the one documented property.
