package org.redfishignition.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Proves the toolchain and JSON stack work; replaced by real tests in Phase 1. */
class ScaffoldSmokeTest {

    @Test
    void jacksonParsesARedfishShapedDocument() throws Exception {
        var node = new ObjectMapper().readTree(
                "{\"@odata.type\":\"#CoolingUnit.v1_0_0.CoolingUnit\",\"Id\":\"1\"}");
        assertEquals("1", node.get("Id").asText());
    }
}
