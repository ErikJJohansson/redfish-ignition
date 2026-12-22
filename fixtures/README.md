# Redfish CDU fixtures + schema ground truth (staging)

Chunk B output for redfish-ignition. Coordinator merges; nothing here assumes
a repo layout beyond relative paths.

## Licensing call

DMTF's Redfish-Publications repo — which contains both the schemas and
`mockups/public-cooling-unit` — carries a **BSD 3-Clause LICENSE.md**
("Copyright (c) 2014-2025, Contributing Member(s) of Distributed Management
Task Force, Inc.", redistribution permitted with copyright/conditions/
disclaimer retained, no endorsement). Each mockup file also carries
`@Redfish.Copyright` pointing at DMTF's copyright policy, and DMTF documents
state members and non-members may reproduce DMTF specifications/documents
with correct attribution and version noted. So vendoring with attribution
would be allowed.

Route taken anyway: **fetch-at-test-setup + original synthetic fixture.**
Reasons: (1) the mockup has known defects and rack-scale placeholder values
(MOCKUP-INVENTORY.md) — committed tests should assert against data we control;
(2) no third-party tree to keep in sync or re-license-audit on every release;
(3) the fetch script is one command when a conformance check against DMTF's
own example is wanted. If the coordinator prefers vendoring, it is legally
clear: run the fetch script, commit the result with DMTF's LICENSE.md text
and a NOTICE naming DSP2043 / Redfish-Publications and the crawl date.

## Contents

- `SCHEMA-NOTES.md` — exact property names/types/units, excerpt shapes,
  2024.4 controls, leak-detector version trap, protocol features.
- `MOCKUP-INVENTORY.md` — DMTF mockup: 66 resources, what's present, 7 quirks.
- `fixtures/cdu-synthetic/` — original, schema-faithful 1.5 MW row CDU
  (48 resources): ServiceRoot, ThermalEquipment/CDUs/1, primary+secondary
  Pair connectors with controls, 2 pumps (duty + StandbySpare), filter,
  reservoir, LeakDetection + Chassis leak detectors, Chassis + 20 Sensors,
  EnvironmentMetrics x2, Manager, SessionService. PG25 secondary
  (32/44 C, 1472 L/min, 620/380 kPa, 1180 kW — energy balance closes:
  1472 L/min x 1042 kg/m3 x 3.85 kJ/kgK x 12 K = 1180 kW), facility primary
  (21/29 C, 2118 L/min, 1184 kW). Layout: `<root>/redfish/v1/.../index.json`,
  one file per URI, servable by any static mockup server.
- `fixtures/OLD-LAYOUT-NOTES.md` — pre-2024.4 detector layout variant spec.
- `scripts/validate_fixture.py` — JSON/@odata.id/dangling-link check
  (synthetic: 48 resources, 0 errors; run it on the DMTF tree to see quirk #1/#4).
- `scripts/fetch_dmtf_mockup.py` — downloads DMTF public-cooling-unit to a
  build dir at test-setup time.

## How tests should consume

Serve `fixtures/cdu-synthetic/` over loopback HTTP (or read files directly in
unit tests); assert excerpt parsing (`.Reading`), disabled-control handling,
StandbySpare pump != fault, DetectorState mapping, sensor dedupe by
DataSourceUri, and discovery when collections have telemetry-less members
(that last case exists only in the DMTF mockup — use the fetch script in an
optional/integration test, skipped offline). Mutate copies in temp dirs for
fault cases (leak Critical, Reading null, missing Reservoirs); never edit the
committed tree in a test.
