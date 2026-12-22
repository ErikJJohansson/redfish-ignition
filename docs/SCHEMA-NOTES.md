# Redfish CDU schema notes (v1 model ground truth)

Verified 2026-12-21 against the JSON schemas in DMTF/Redfish-Publications
(`json-schema/`, main) — same files served at
`https://redfish.dmtf.org/schemas/v1/<Name>.json`. Versions checked:
CoolingUnit v1_6_0, CoolantConnector v1_5_0, Pump v1_2_0, Filter v1_1_1,
Reservoir v1_0_2, LeakDetection v1_2_0, LeakDetector v1_6_1, Sensor v1_14_0,
Control v1_8_1, EnvironmentMetrics v1_7_0, ThermalEquipment v1_2_0,
Chassis v1_29_0, ServiceRoot v1_22_0, CoolingLoop v1_1_0, Resource (unversioned).
Release mapping from DSP8010 changelog: https://redfish.dmtf.org/schemas/v1/DSP8010_2025.3.html
Property names/types below are facts from those schemas; no spec prose is reproduced.

## The one shape that matters: excerpts, not flat numbers

Almost every telemetry property on a CDU is a **SensorExcerpt object**, never a
bare number:

```json
"SupplyTemperatureCelsius": { "Reading": 32.0, "DataSourceUri": "/redfish/v1/Chassis/CDU1/Sensors/SecondarySupplyTemp" }
```

- `SensorExcerpt` = `{Reading: number|null, DataSourceUri?: string, Oem?}` only.
  No units, no thresholds, no timestamp in the excerpt — units are baked into the
  property name; thresholds/ranges live on the Sensor at `DataSourceUri`.
- `SensorPumpExcerpt` adds `SpeedRPM`. `SensorPowerExcerpt` adds
  `ApparentVA/PowerFactor/ReactiveVAR/PhaseAngleDegrees`.
- Controls are `ControlSingleLoopExcerpt` =
  `{SetPoint (writable), Reading?, AllowableMin?, AllowableMax?, ControlMode, ControlLoop?{Proportional,Integral,Differential}, DataSourceUri?}`.
  `ControlMode`: `Automatic|Override|Manual|Disabled`. A disabled control excerpt
  can still be present with a stale SetPoint — do not treat presence as "active loop".
- Driver consequence: poll the connector/equipment resources and read
  `.Reading`; fetch Chassis Sensors only for thresholds/units/metadata or when
  excerpts are absent. Dedupe excerpt vs Sensor by `DataSourceUri`. Tolerate
  `Reading: null` and whole-property absence. (Defensively accepting a flat
  number costs little, but no conformant service sends one.)

## Discovery tree

`ServiceRoot.ThermalEquipment` → `ThermalEquipment {CDUs, HeatExchangers,
ImmersionUnits, RPUs, CoolingLoops}` (all CoolingUnitCollections except loops) →
`CoolingUnit` → `PrimaryCoolantConnectors`, `SecondaryCoolantConnectors`,
`Pumps`, `Filters`, `Reservoirs`, `LeakDetection`, `EnvironmentMetrics`,
`Links.Chassis[]`, `Links.ManagedBy[]`. Sensors, Controls and (current)
LeakDetectors hang off the **Chassis**, not the CoolingUnit.

## CoolingUnit v1_6_0

Flat: `EquipmentType` (`CDU|HeatExchanger|ImmersionUnit|RPU`), `Manufacturer`,
`Model`, `SerialNumber`, `PartNumber`, `SparePartNumber`, `FirmwareVersion`,
`Version` (hardware), `ProductionDate`, `AssetTag` (RW), `UserLabel` (RW),
`CoolingCapacityWatts` (**integer**, W), `RatedThermalLossToAirWatts` (integer),
`Status`, `Location`, redundancy arrays (`PumpRedundancy`, `FilterRedundancy`,
`CoolantConnectorRedundancy`, `CoolingUnitRedundancy`).
`Coolant` object (from CoolingLoop): `CoolantType`
(`Water|Hydrocarbon|Fluorocarbon|Dielectric` — note: glycol is **not** a type;
PG25 is `Water` + `AdditiveName` + `AdditivePercent: 25`),
`SpecificHeatkJoulesPerKgK`, `DensityKgPerCubicMeter`, `ServiceHours`,
`RatedServiceHours`, `ServicedDate`.
Actions: `#CoolingUnit.SetMode` (v1_2_0; `Enabled|Disabled`), ExportConfiguration.
No telemetry on CoolingUnit itself — it is identity + links + status.

## CoolantConnector v1_5_0

`CoolantConnectorType`: `Pair|Supply|Return|Inline|Closed|PairGroupMember|SupplyGroupMember|ReturnGroupMember`.
A CDU primary/secondary is normally one `Pair` per side; group members
(v1_4_0 `ConnectorGroup`) may appear as extra, telemetry-less members — do not
assume collection size 1, and prefer `Pair` for tags.

SensorExcerpts (unit in name): `FlowLitersPerMinute`, `SupplyTemperatureCelsius`,
`ReturnTemperatureCelsius`, `DeltaTemperatureCelsius`, `SupplyPressurekPa`,
`ReturnPressurekPa`, `DeltaPressurekPa`, `HeatRemovedkW`,
`ValvePositionPercent` (v1_2_0), `DewPointProximityCelsius` (v1_4_0),
`ConductivityMSPerCm`, `TurbidityNTU`, `pH` (v1_5_0 — exact casing `pH`).
Flat rated: `RatedFlowLitersPerMinute`, `RatedFlowPressurekPa`, `RatedPressurekPa` (numbers).
`Coolant`, `CoolingLoopName`, `Status`, identity fields (v1_3_0).

Controls — **2024.4, CoolantConnector v1_1_0, exact names**:
`FlowControlLitersPerMinute`, `SupplyTemperatureControlCelsius`,
`ReturnTemperatureControlCelsius`, `DeltaPressureControlkPa`,
`DeltaTemperatureControlCelsius`; plus `ValvePositionControlPercent` (v1_2_0).
All `ControlSingleLoopExcerpt`. Action `#CoolantConnector.ValveControl`
(v1_3_0; `Open|Closed`). Writing a setpoint = PATCH the connector with
`{"SupplyTemperatureControlCelsius":{"SetPoint":32}}` — partial excerpt.
v1 driver should be read-only by default; if writes ship, gate on ControlMode
and AllowableMin/Max.

Sign conventions are not pinned tightly: expect DeltaTemperature =
return − supply on the secondary, DeltaPressure = supply − return; verify
against the two absolute readings rather than trusting the delta excerpt.

## Pump v1_2_0 / Filter v1_1_1 / Reservoir v1_0_2

- Pump: `PumpSpeedPercent` (Sensor**Pump**Excerpt: `Reading` % + `SpeedRPM`),
  `SpeedControlPercent` (ControlSingleLoopExcerpt, v1_1_0),
  `InletPressurekPa` (excerpt, v1_2_0), `ServiceHours` (flat number, RW),
  `PumpType` (`Liquid|Compressor`), `FirmwareVersion`, `Status`,
  `#Pump.SetMode` (`Enabled|Disabled`). No flow/power/current on Pump.
- Filter: `DeltaLiquidPressurekPa` (excerpt — note "Liquid", unlike connector
  `DeltaPressurekPa`), `ServiceHours`, `RatedServiceHours`, `ServicedDate`,
  `Replaceable`, `HotPluggable`, `Status`. No percent-life; derive it.
- Reservoir: `FluidLevelPercent` (excerpt), `FluidLevelStatus` (Health enum),
  `CapacityLiters` (flat), `InternalPressurekPa` (excerpt), `ReservoirType`
  (`Reserve|Overflow|Inline|Immersion`), `Coolant`, `Status`.

## Leak detection — version trap (brief corrected)

Detectors moved in **2024.4**, not 2025.4: Chassis v1_26_0 added
`Chassis.LeakDetectors`; `LeakDetection.LeakDetectors` was deprecated in its
favour (DSP8010 changelog lists it under LeakDetection 1.1.0 in 2024.4; the
v1_2_0 JSON schema stamps `versionDeprecated: v1_2_0` — either way, pre-2024.4
firmware puts the collection under `.../CDUs/1/LeakDetection/LeakDetectors`,
current firmware under `.../Chassis/<id>/LeakDetectors`). **Probe both.**
`LeakDetection` itself survives as the summary: `Status` +
`LeakDetectorGroups[] {GroupName, Status, HumidityPercent (excerpt),
Detectors[] {DataSourceUri, DeviceName, DetectorState, PhysicalContext}}` —
the group array is the cheapest single-GET leak rollup.

LeakDetector v1_6_1: `DetectorState` = `OK|Warning|Critical|Unavailable|Absent`
(richer than Health — map Unavailable/Absent to bad quality, not "no leak"),
`LeakDetectorType` = `Moisture|FloatSwitch` only, `Enabled` (RW),
`WarningReactionType`/`CriticalReactionType` (`None|ForceOff|GracefulShutdown`, RW),
`ReactionDelaySeconds`, `PhysicalContext`, `Status`.

## Sensor v1_14_0 / Status / EnvironmentMetrics

- Sensor: flat `Reading` (number), `ReadingType`, `ReadingUnits` (UCUM string,
  e.g. `Cel`, `kPa`, `L/min`, `kW`, `%`), `Thresholds`
  (`UpperCaution/UpperCritical/UpperFatal/Lower*`, each `{Reading, Activation}`),
  `ReadingRangeMin/Max`, `SensingInterval` (ISO8601 duration), `PhysicalContext`
  (e.g. `LiquidInlet|LiquidOutlet|Chassis`), `Status`, `Enabled`.
  Relevant ReadingTypes: `Temperature, PressurekPa, LiquidFlowLPM, Heat,
  Humidity, LiquidLevel, Valve, Percent, Power, Turbidity, LiquidConductivity, pH`.
  Note legacy twins (`Pressure` vs `PressurekPa`, `LiquidFlow` vs `LiquidFlowLPM`):
  trust `ReadingUnits`, not the type, for scaling.
- `Status {State, Health, HealthRollup, Conditions[]}`.
  Health: `OK|Warning|Critical`. State: `Enabled, Disabled, StandbyOffline,
  StandbySpare, InTest, Starting, Absent, UnavailableOffline, Deferring,
  Quiesced, Updating, Qualified (deprecated), Degraded`. Standby pump =
  `StandbySpare` with Reading 0 — not a fault. Conditions carry
  `MessageId/Message/Severity/OriginOfCondition{@odata.id}`; useful for an
  alarm-text tag, but arrays reorder — never index tags by position.
- EnvironmentMetrics v1_7_0 (exists on both CoolingUnit and Chassis, often
  duplicated): excerpts `TemperatureCelsius`, `AmbientTemperatureCelsius`,
  `HumidityPercent`, `DewPointCelsius`, `DewPointProximityCelsius`,
  `PowerWatts` (SensorPowerExcerpt), `EnergykWh`, `EnergyJoules`, `Voltage`,
  `CurrentAmps`, `PowerLoadPercent`; `PowerLimitWatts` is a ControlSingleExcerpt.
  For a CDU, PowerWatts = controller+pumps draw, not heat removed.

## Protocol / sessions

`ServiceRoot.ProtocolFeaturesSupported`: `SelectQuery`, `FilterQuery`,
`ExcerptQuery`, `OnlyMemberQuery`, `ExpandQuery {Links, NoLinks, ExpandAll,
Levels, MaxLevels}`, etc. — read it, don't assume `$expand` (CDU controllers
are small; coalesce by resource, expand only if advertised).
`SessionService {ServiceEnabled, SessionTimeout (s), Sessions}`; session
creation is POST to `Links.Sessions` on the root. Basic auth is the common
CDU reality; support both, prefer sessions only if offered.

## v1 tag model implication

One GET per connector + one per pump/filter/reservoir + LeakDetection +
EnvironmentMetrics covers essentially all operator tags; Sensors collection is
a browse/threshold source, not a per-scan poll list. That is the
resource-coalescing win — and excerpt `DataSourceUri` is the dedupe key when a
user also subscribes the raw Sensor.
