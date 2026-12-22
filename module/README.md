# Ignition module (Phase 3, not built yet)

This directory is a placeholder and is **not** in the Maven reactor.

The Ignition 8.3 gateway module lands here in Phase 3, after the core
client/model and the CDU simulator are proven against each other and
against a foreign Redfish stack. Keeping it out of the reactor until
then keeps the early build free of gateway SDK dependencies and keeps
the core honest: if the core needs Ignition types to compile, the
layering is wrong.

See `../docs/DESIGN.md`, section "Architecture".
