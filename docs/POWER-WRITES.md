# Power writes — deferred, disabled, and the gate

**Nothing in this document is approved.** It records the candidate design so
the decision can be taken deliberately later, and so no chunk implements
switching casually because the action URI was right there. Until a decision
entry supersedes this file, rack power is read-only metering and every write
refuses by name (`PowerWrites` in core; no config flag reaches it, and
`writesEnabled` borrowed from cooling setpoints cannot switch an outlet).

## Why this is not cooling setpoints

A wrong coolant setpoint is a bad afternoon with alarms and time to react.
A wrong outlet action drops a rack, possibly the rack the operator is
standing in front of, possibly both cords if the fleet spreadsheet had a
copy-paste error. Shunt trip and transfer control are worse: they act on
circuits, not outlets. The schema puts metering and all of this behind the
same credentials and the same API, which is exactly why the driver must not.

## What the schema offers (all declined today)

`#Outlet.PowerControl`, `#OutletGroup.PowerControl`,
`#Circuit.PowerControl`, `#Circuit.BreakerControl` (reset / shunt trip),
`#PowerDistribution.TransferControl`, `#PowerDistribution.PowerControl`,
power restore policy and delays, metrics reset, and configuration writes
(labels, transfer criteria). Resetting energy metrics is included on
purpose: it destroys billing data and belongs behind the same gate.

## Candidate design, for a future decision

1. **Opt-in per device, off by default, separate from any cooling flag** —
   and probably a separate credential expectation: a monitoring account
   that cannot switch is the deployment this driver should recommend.
2. **Per-outlet allowlist, not per-device permission.** The device flag
   alone would make every outlet on a 48-outlet PDU switchable from any
   screen that can write a tag. Candidate: an explicit list of outlet Ids
   (or a naming rule the operator states), empty by default; critical
   circuits and their outlets excluded unless named individually.
3. **Confirmation that names the load.** Outlet Id, published name/label,
   branch, present current — "switch off Outlet 23 (0.0 A)" and "switch off
   Outlet 23 (7.8 A)" are different decisions, and the UI should say which
   one is being taken. No bulk or group switching in a first version.
4. **Audit.** Who, what, when, before/after state, read-back result,
   refused attempts included, in a place that survives a gateway restart.
   A write with no read-back verification is reported unverified, never
   rounded up (the cooling writer's rule, kept).
5. **Refusals by name**, as now: locked power control
   (`PowerControlLocked`), critical circuit, unknown power state, a device
   whose state changed since confirmation, and any target not on the
   allowlist.
6. **Breaker, shunt-trip and transfer control are a later, separate
   decision** from outlet switching, if they ever ship at all. Transfer
   criteria and restore policy are configuration with rack-wide blast
   radius and belong to the device's own UI until argued otherwise.

## Open questions a decision must answer

- Is there a real operator need inside Ignition at all, or is switching
  better left in the PDU vendor's UI with its own interlocks? (Metering in
  the BMS, switching in the vendor tool is a respectable permanent answer.)
- Does the allowlist live in device config, a tag, or a file — and who can
  edit it?
- What does the platform's tag-write security model actually guarantee, and
  is a driver-level confirmation even expressible, or does confirmation
  have to be a two-tag arm/fire pattern?
- Hardware behaviour nobody has observed yet: action response shapes,
  delays, `PowerStateInTransition`, what a PDU does with a PowerControl it
  dislikes. None of this gets designed against a simulator alone.

## Current behaviour, tested

No power tag is writable at any config. `PowerWrites.refuse` and
`refuseTagWrite` name the action, the deferral, and that nothing was sent.
A CSV power row asking for `writes_enabled=true` is a named row error.
