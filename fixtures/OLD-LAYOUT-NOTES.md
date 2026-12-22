# Pre-2024.4 leak-detector layout (variant spec)

Firmware built before Redfish 2024.4 (Chassis < v1_26_0, LeakDetection
v1_0/v1_1) has no `Chassis.LeakDetectors`. Instead:

- `.../ThermalEquipment/CDUs/1/LeakDetection` carries
  `"LeakDetectors": {"@odata.id": ".../LeakDetection/LeakDetectors"}`
  (deprecated in current schemas) and the LeakDetector resources live under
  that collection; LeakDetectorGroups/Detectors excerpts may be absent on the
  oldest services, so the collection is the only enumeration.
- DetectorState/LeakDetectorType values are the same; `Enabled` arrived in
  LeakDetector v1_3_0, reaction types later — all optional, probe by presence.

Driver rule: look for detectors in (1) LeakDetection.LeakDetectorGroups
excerpts, (2) Chassis.LeakDetectors, (3) LeakDetection.LeakDetectors.
To build the variant fixture: copy cdu-synthetic, move
`Chassis/CDU1/LeakDetectors` under `ThermalEquipment/CDUs/1/LeakDetection/`,
drop the Chassis link and the groups array, add the LeakDetectors link, and
re-run validate_fixture.py. Kept as notes, not a second committed tree, to
avoid two trees drifting; generate it in test setup if needed.
