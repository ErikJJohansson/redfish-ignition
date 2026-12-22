package org.redfishignition.core.discovery;

import org.junit.jupiter.api.Test;
import org.redfishignition.core.testutil.Fixtures;
import org.redfishignition.core.testutil.StubRedfishServer;
import org.redfishignition.core.testutil.TestClients;
import org.redfishignition.core.transport.AuthMode;
import org.redfishignition.core.transport.RedfishClient;

import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Foreign-stack check against DMTF's public cooling-unit mockup
 * (DESIGN section 13). The mockup is not committed; fetch it with
 * {@code scripts/fetch_dmtf_mockup.py} and this test picks it up from
 * {@code build/dmtf-public-cooling-unit} or {@code -Dredfish.dmtfMockup=}.
 * Default test runs never require the network: absent data skips with a
 * reason. Known mockup defects are expected, not fixed
 * (docs/MOCKUP-INVENTORY.md) — notably a sensor declaring a sibling's
 * {@code @odata.id}, which is why discovery keys by requested URI.
 */
class DmtfMockupTest {

    @Test
    void discoversDmtfPublicCoolingUnit() throws Exception {
        Optional<Path> dir = Fixtures.dmtfMockupDir();
        assumeTrue(dir.isPresent(),
                "DMTF mockup not fetched; run scripts/fetch_dmtf_mockup.py to enable");
        try (StubRedfishServer server = new StubRedfishServer(Fixtures.loadTree(dir.get())).start()) {
            server.requireAuth(false);
            try (RedfishClient client = new RedfishClient(TestClients.config(server)
                    .authMode(AuthMode.NONE).build())) {
                DiscoveredService service = new ServiceDiscovery(client).discover();
                assertEquals(DiscoveredService.Outcome.COOLING_EQUIPMENT, service.outcome());
                assertEquals(1, service.units().size());
                DiscoveredService.DiscoveredUnit unit = service.units().get(0);
                // Primary Pair plus two telemetry-less PairGroupMembers.
                assertEquals(3, unit.primaryConnectors().size());
                assertEquals(1, unit.secondaryConnectors().size());
                assertEquals(2, unit.pumps().size());
                assertEquals(1, unit.filters().size());
                assertTrue(unit.reservoirs().isEmpty(), "mockup has no reservoir");
                assertEquals(2, unit.leakDetectors().size());
                assertEquals(1, service.chassis().size());
                // 18 sensors despite the copy-paste @odata.id defect.
                assertEquals(18, service.chassis().get(0).sensors().size());
                assertTrue(service.protocolFeatures().expandNoLinks());
            }
        }
    }
}
