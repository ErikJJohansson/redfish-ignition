package org.redfishignition.core.discovery;

import org.junit.jupiter.api.Test;
import org.redfishignition.core.model.BrowseTree;
import org.redfishignition.core.model.ModelConfig;
import org.redfishignition.core.model.OnDemandReader;
import org.redfishignition.core.model.PowerModelBuilder;
import org.redfishignition.core.model.TagNode;
import org.redfishignition.core.model.TagValue;
import org.redfishignition.core.testutil.Fixtures;
import org.redfishignition.core.testutil.StubRedfishServer;
import org.redfishignition.core.testutil.TestClients;
import org.redfishignition.core.transport.AuthMode;
import org.redfishignition.core.transport.RedfishClient;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Foreign-stack check against DMTF's public PDU mockup
 * (docs/SCHEMA-NOTES-POWER.md): 197 resources, 115 of them Sensors, a rack
 * PDU and a transfer switch in one service, a bare floor PDU, excerpts that
 * disagree with their own Sensor twins, a dangling {@code DataSourceUri},
 * telemetry-less outlets, and mains with polyphase objects only. Discovery
 * and the model must take it as published, with no special case for it —
 * if this test ever needs one, that is the finding, not the fix.
 *
 * <p>Not committed; fetch with
 * {@code scripts/fetch_dmtf_mockup.py --mockup public-pdu}. Absent data
 * skips with a reason, like the cooling mockup test.
 */
class DmtfPduMockupTest {

    @Test
    void discoversDmtfPublicPduWithoutSpecialCases() throws Exception {
        Optional<Path> dir = Fixtures.dmtfPduMockupDir();
        assumeTrue(dir.isPresent(),
                "DMTF public-pdu mockup not fetched; run scripts/fetch_dmtf_mockup.py --mockup public-pdu");
        try (StubRedfishServer server = new StubRedfishServer(Fixtures.loadTree(dir.get())).start()) {
            server.requireAuth(false);
            try (RedfishClient client = new RedfishClient(TestClients.config(server)
                    .authMode(AuthMode.NONE).build())) {
                DiscoveredPower service = new PowerDiscovery(client).discover();
                assertEquals(DiscoveredPower.Outcome.POWER_EQUIPMENT, service.outcome());
                assertEquals(2, service.units().size(),
                        "rack PDU and transfer switch in one service: " + service.units());
                DiscoveredPower.DiscoveredUnit pdu = service.units().stream()
                        .filter(u -> u.kind() == DiscoveredPower.Kind.RACK_PDU)
                        .findFirst().orElseThrow();
                DiscoveredPower.DiscoveredUnit ats = service.units().stream()
                        .filter(u -> u.kind() == DiscoveredPower.Kind.TRANSFER_SWITCH)
                        .findFirst().orElseThrow();
                assertEquals(11, pdu.outlets().size());
                assertEquals(3, pdu.branches().size());
                assertEquals(1, pdu.mains().size(), "one polyphase mains circuit");
                assertEquals(6, ats.outlets().size());
                assertEquals(2, ats.branches().size());
                assertEquals(2, ats.mains().size(), "two sources");
                assertTrue(service.unclaimedCollections().contains("FloorPDUs"),
                        "the bare floor PDU is named, not walked: "
                                + service.unclaimedCollections());

                BrowseTree tree = PowerModelBuilder.build(service, ModelConfig.defaults());
                long pduTags = tree.paths().stream().filter(p -> !p.startsWith("Diagnostics/")
                        && !p.startsWith("TransferSwitch")).count();
                System.out.println("DMTF PDU tags=" + tree.tags().size()
                        + " pduSide=" + pduTags
                        + " sources=" + tree.tags().stream().map(TagNode::sourceUri).distinct().count()
                        + " warnings=" + service.warnings()
                        + " roots=" + tree.paths().stream()
                                .map(p -> p.split("/")[0]).distinct().toList());
                // Exact for the mockup as crawled Dec 2026 (197 resources):
                // 566 curated tags over 36 source resources. The 115 Sensor
                // resources are not among the sources except where an
                // environmental sensor is itself the reading.
                assertEquals(566, tree.tags().size());
                assertEquals(36, tree.tags().stream().map(TagNode::sourceUri).distinct().count());
                assertTrue(tree.tags().stream().noneMatch(TagNode::writable));
                assertTrue(tree.setpoints().isEmpty());
                // 115 Sensor resources published; electrical tags read their
                // excerpts, so no outlet/branch/mains tag sources a Sensor.
                assertTrue(tree.tags().stream()
                        .filter(t -> t.path().contains("/Outlets/")
                                || t.path().contains("/Branches/")
                                || t.path().contains("/Mains/"))
                        .noneMatch(t -> t.sourceUri().contains("/Sensors/")),
                        "excerpt twins are not poll sources");
                // Polyphase-only mains still model: phase tags exist without
                // a flat mains Current to lean on.
                assertTrue(tree.paths().stream()
                        .anyMatch(p -> p.contains("/Mains/") && p.contains("/Phases/")),
                        tree.paths().toString());
                // ATS state as published.
                assertTrue(tree.paths().stream().anyMatch(p -> p.endsWith("/Transfer/ActiveMainsId")),
                        tree.paths().toString());

                // One real read through the model: a metered outlet answers
                // from its own resource, whatever its Sensor twin claims.
                String outletCurrent = tree.paths().stream()
                        .filter(p -> p.contains("/Outlets/") && p.endsWith("/Current"))
                        .findFirst().orElseThrow();
                List<TagValue> values = new OnDemandReader(client, Runnable::run,
                        Duration.ofSeconds(1)).read(tree, List.of(outletCurrent));
                System.out.println("DMTF PDU read " + outletCurrent + " = " + values.get(0));
                assertTrue(values.get(0).quality().isGood(), values.get(0).toString());
            }
        }
    }
}
