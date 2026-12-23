package org.redfishignition.gateway;

/**
 * Which curated model a device runs (D-23, D-24). The transport, poll
 * engine, browse reconciliation, Raw/ path, diagnostics and re-discovery
 * machinery are shared whole; the kind selects only discovery, the model
 * builder, the words in the status line, and the write path — allowlisted
 * cooling setpoints, or a named refusal for power.
 */
enum RedfishDeviceKind {
    COOLING("cooling", "thermal"),
    POWER("power", "power");

    private final String noun;
    private final String equipmentNoun;

    RedfishDeviceKind(String noun, String equipmentNoun) {
        this.noun = noun;
        this.equipmentNoun = equipmentNoun;
    }

    /** "no cooling units" / "no power units". */
    String noun() {
        return noun;
    }

    /** "no thermal equipment published" / "no power equipment published". */
    String equipmentNoun() {
        return equipmentNoun;
    }
}
