# DMTF public-cooling-unit mockup — inventory

Source: `mockups/public-cooling-unit` in DMTF/Redfish-Publications (main,
crawled 2026-12-21 by following `@odata.id` from the root; the DSP2043 bundle
on dmtf.org is the same mockup family — that host was bot-walled to curl, the
GitHub copy is DMTF's official publications repo). Fetch it with
`scripts/fetch_dmtf_mockup.py`; it is not committed here (see README).

## Numbers

66 link-reachable resources, 0 dangling `@odata.id` links:
18 Sensors, 4 CoolantConnectors (primary Pair + 2 PairGroupMembers +
secondary Pair), 2 Pumps, 1 Filter, 2 LeakDetectors, 2 EnvironmentMetrics
(CDU + Chassis, identical), 1 CoolingUnit, 1 Chassis, 1 Manager, plus
Account/Event/Session services, roles, accounts, ethernet/serial, log service,
and collections. **No Reservoir, no Controls collection, no CoolingLoops.**

URI spine:
`/redfish/v1` → `ThermalEquipment/CDUs/1` → `PrimaryCoolantConnectors/{1,Pair1of2,Pair2of2}`,
`SecondaryCoolantConnectors/1`, `Pumps/{1,2}`, `Filters/1`, `LeakDetection`,
`EnvironmentMetrics`; `Chassis/CDU` → `Sensors/*` (18), `LeakDetectors/{Moisture,Overflow}`,
`EnvironmentMetrics`; `Managers/CDU`, `SessionService/Sessions/1234567890ABCDEF`.

Schema versions in payloads are current (CoolingUnit v1_6_0, CoolantConnector
v1_5_0, Sensor v1_14_0, Chassis v1_29_0) but `RedfishVersion: 1.13.0`.

## What's actually present

- ServiceRoot ProtocolFeaturesSupported: ExcerptQuery + OnlyMemberQuery true,
  Filter/Select false, ExpandQuery {NoLinks, ExpandAll, Levels, MaxLevels 3,
  Links false}.
- CoolingUnit: identity, Coolant (Water + 20% Glycol, cp 3.974, rho 1030),
  Status Warning/HealthRollup Critical with Conditions (pump 2 failed), all
  sub-links except Reservoirs. No CoolingCapacityWatts.
- Primary connector: full excerpt set (flow 42 L/min, 30/40 C, dT 10,
  827/965 kPa, dP 138, HeatRemovedkW 25.48), RatedFlow 50, ConnectorGroup.
  Group members carry identity + rated flow only, zero telemetry.
- Secondary: same excerpts (42 L/min, 30/48 C, dT 18, 103/137 kPa, dP 34,
  25.31 kW) **plus controls**: FlowControlLitersPerMinute and
  SupplyTemperatureControlCelsius (Override), DeltaTemperature/DeltaPressure
  controls (Disabled) — good setpoint-shape fixture, incl. disabled loops.
- Pumps: PumpSpeedPercent excerpt, SpeedControlPercent with ControlLoop PID,
  ServiceHours, SetMode. Pump 2 UnavailableOffline/Critical, Reading 0.
- Filter: hours/dates only — **no DeltaLiquidPressurekPa**.
- LeakDetection: one group, humidity excerpt, 2 detector excerpts pointing at
  `Chassis/CDU/LeakDetectors/*` (current layout). Detectors: Moisture +
  FloatSwitch(Overflow), DetectorState OK, reaction types, delay.
- Sensors: 7 temperature, 6 pressure, 2 flow, 2 heat, 1 humidity; only 7 of 18
  have Thresholds; ReadingUnits Cel/kPa/L/min/kW/%.

## Quirks tests must expect (do not "fix" silently)

1. `Chassis/CDU/Sensors/SecondaryHeatLoad` declares Id/Name/`@odata.id` of
   **PrimaryHeatLoad** (copy-paste). Keying sensors by declared @odata.id loses
   one sensor. Our validator flags exactly this class of defect.
2. Secondary flow excerpt says 42 L/min; its DataSourceUri Sensor says 79.6.
   HeatRemovedkW does not close an energy balance on either side (~25 kW vs
   29-98 kW computed depending on which flow you believe). Placeholder data.
3. Pressures are backwards vs a real CDU: return > supply on both sides.
4. Pump SpeedControlPercent DataSourceUris point at
   `Chassis/CDU/Controls/Pump{1,2}Speed`, which do not exist in the tree.
5. Chassis Status is Enabled/OK while the CDU rollup is Critical (failed pump);
   ThermalEquipment above it is also OK. Rollup is not consistent.
6. Contoso placeholder identity, 2020 production dates, rack-scale values
   (~25 kW, 50 L/min) — useless for row-CDU scaling tests; that is what the
   synthetic fixture is for.
7. Session example present with a fake session id; SessionTimeout 30 s.
