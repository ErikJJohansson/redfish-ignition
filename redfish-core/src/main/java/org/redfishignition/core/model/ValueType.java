package org.redfishignition.core.model;

/**
 * Scalar type of a curated or raw tag. The module phase binds these to
 * platform data types; core keeps its own vocabulary (DESIGN section 2).
 */
public enum ValueType {
    DOUBLE,
    LONG,
    BOOLEAN,
    STRING,
    /** Raw tag whose type has not been inferred from a first good value yet. */
    UNKNOWN
}
