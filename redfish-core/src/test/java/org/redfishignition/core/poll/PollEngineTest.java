package org.redfishignition.core.poll;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redfishignition.core.discovery.ProtocolFeatures;
import org.redfishignition.core.testutil.Fixtures;
import org.redfishignition.core.testutil.MutableClock;
import org.redfishignition.core.testutil.StubRedfishServer;
import org.redfishignition.core.testutil.TestClients;
import org.redfishignition.core.transport.RedfishClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PollEngineTest {

    private static final String CDU = "/redfish/v1/ThermalEquipment/CDUs/1";
    private static final String CONNECTOR = CDU + "/SecondaryCoolantConnectors/1";
    private static final String PUMPS = CDU + "/Pumps";
    private static final ProtocolFeatures EXPAND_ADVERTISED =
            new ProtocolFeatures(true, true, true, true, 4, true, true, false, true);

    private StubRedfishServer server;
    private MutableClock clock;
    private RedfishClient client;

    @BeforeEach
    void setUp() {
        server = new StubRedfishServer(Fixtures.syntheticCdu()).start();
        clock = MutableClock.startingNow();
        client = TestClients.client(server, clock);
    }

    @AfterEach
    void tearDown() {
        client.close();
        server.close();
    }

    private PollEngine engine(ProtocolFeatures features) {
        return engine(features, PollConfig.builder().jitterSupplier(() -> 0.0).build());
    }

    private PollEngine engine(ProtocolFeatures features, PollConfig config) {
        // Direct executor + mutable clock: fully deterministic ticks.
        return new PollEngine(client, Runnable::run, features, config, clock);
    }

    @Test
    void nSubscribersOneGetPerPeriod() {
        PollEngine engine = engine(ProtocolFeatures.NONE);
        List<List<ResourceUpdate>> received = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            List<ResourceUpdate> updates = new ArrayList<>();
            received.add(updates);
            engine.subscribe(CONNECTOR, Duration.ofSeconds(5), updates::add);
        }
        engine.tick().join();
        assertEquals(1, server.gets(CONNECTOR), "5 subscribers, 1 GET");
        received.forEach(u -> {
            assertEquals(1, u.size());
            assertEquals(PollStatus.GOOD, u.get(0).status());
            assertEquals(1472, u.get(0).body().get("FlowLitersPerMinute").get("Reading").asInt());
        });

        engine.tick().join();
        assertEquals(1, server.gets(CONNECTOR), "not due yet");
        clock.advance(Duration.ofSeconds(5));
        engine.tick().join();
        assertEquals(2, server.gets(CONNECTOR));
    }

    @Test
    void scanFloorClampsAndReportsHonestly() {
        PollEngine engine = engine(ProtocolFeatures.NONE);
        PollEngine.Subscription fast = engine.subscribe(CONNECTOR, Duration.ofMillis(100), u -> { });
        assertEquals(Duration.ofSeconds(1), fast.effectivePeriod());
        assertEquals(Duration.ofSeconds(1), engine.effectivePeriod(CONNECTOR).orElseThrow());
    }

    @Test
    void fastestSubscriberGovernsTheResource() {
        PollEngine engine = engine(ProtocolFeatures.NONE);
        engine.subscribe(CONNECTOR, Duration.ofSeconds(10), u -> { });
        engine.subscribe(CONNECTOR, Duration.ofSeconds(2), u -> { });
        engine.tick().join();
        clock.advance(Duration.ofSeconds(2));
        engine.tick().join();
        assertEquals(2, server.gets(CONNECTOR));
    }

    @Test
    void expandHonouredIsOneGetForTheCollection() {
        server.expandMode(StubRedfishServer.ExpandMode.HONOR);
        PollEngine engine = engine(EXPAND_ADVERTISED);
        List<ResourceUpdate> updates = new ArrayList<>();
        engine.subscribeCollection(PUMPS, List.of(PUMPS + "/1", PUMPS + "/2"),
                Duration.ofSeconds(5), updates::add);
        engine.tick().join();

        assertEquals(1, server.gets(PUMPS));
        assertEquals(0, server.gets(PUMPS + "/1"));
        assertEquals(0, server.gets(PUMPS + "/2"));
        assertEquals(2, updates.size());
        assertTrue(updates.stream().allMatch(u -> u.status() == PollStatus.GOOD));
        assertEquals(PollEngine.ExpandState.VERIFIED, engine.expandState());
    }

    @Test
    void expandSilentlyIgnoredFallsBackStickily() {
        server.expandMode(StubRedfishServer.ExpandMode.IGNORE);
        PollEngine engine = engine(EXPAND_ADVERTISED);
        List<ResourceUpdate> updates = new ArrayList<>();
        engine.subscribeCollection(PUMPS, List.of(PUMPS + "/1", PUMPS + "/2"),
                Duration.ofSeconds(5), updates::add);
        engine.tick().join();

        assertEquals(PollEngine.ExpandState.BROKEN, engine.expandState());
        assertEquals(1, server.gets(PUMPS + "/1"), "members still read the reference way");
        assertEquals(2, updates.size());

        clock.advance(Duration.ofSeconds(5));
        engine.tick().join();
        assertEquals(1, server.queriesContaining("$expand"), "never tried again this session");
        assertEquals(2, server.gets(PUMPS + "/1"));
        assertEquals(2, server.gets(PUMPS + "/2"));
    }

    @Test
    void expandRefused501FallsBackStickily() {
        server.expandMode(StubRedfishServer.ExpandMode.REJECT_501);
        PollEngine engine = engine(EXPAND_ADVERTISED);
        List<ResourceUpdate> updates = new ArrayList<>();
        engine.subscribeCollection(PUMPS, List.of(PUMPS + "/1", PUMPS + "/2"),
                Duration.ofSeconds(5), updates::add);
        engine.tick().join();
        assertEquals(PollEngine.ExpandState.BROKEN, engine.expandState());
        assertEquals(2, updates.size());
        assertTrue(updates.stream().allMatch(u -> u.status() == PollStatus.GOOD));
    }

    @Test
    void expandNotAdvertisedMeansMemberGets() {
        PollEngine engine = engine(ProtocolFeatures.NONE);
        engine.subscribeCollection(PUMPS, List.of(PUMPS + "/1", PUMPS + "/2"),
                Duration.ofSeconds(5), u -> { });
        engine.tick().join();
        assertEquals(0, server.gets(PUMPS));
        assertEquals(1, server.gets(PUMPS + "/1"));
        assertEquals(PollEngine.ExpandState.NOT_ADVERTISED, engine.expandState());
    }

    @Test
    void individualAndCollectionInterestCoalesce() {
        server.expandMode(StubRedfishServer.ExpandMode.HONOR);
        PollEngine engine = engine(EXPAND_ADVERTISED);
        List<ResourceUpdate> individual = new ArrayList<>();
        engine.subscribe(PUMPS + "/1", Duration.ofSeconds(5), individual::add);
        engine.subscribeCollection(PUMPS, List.of(PUMPS + "/1", PUMPS + "/2"),
                Duration.ofSeconds(5), u -> { });
        engine.tick().join();
        assertEquals(1, server.gets(PUMPS));
        assertEquals(0, server.gets(PUMPS + "/1"), "covered by the expanded collection");
        assertEquals(1, individual.size(), "individual listener still served");
    }

    @Test
    void backoffAgingThenStaleThenRecovery() {
        PollConfig config = PollConfig.builder()
                .jitterSupplier(() -> 0.0)
                .backoffBase(Duration.ofSeconds(1))
                .backoffCap(Duration.ofSeconds(10))
                .build();
        PollEngine engine = engine(ProtocolFeatures.NONE, config);
        List<ResourceUpdate> updates = new ArrayList<>();
        engine.subscribe(CONNECTOR, Duration.ofSeconds(2), updates::add);

        engine.tick().join();                       // t=0 success
        assertEquals(PollStatus.GOOD, last(updates).status());
        server.failWith(CONNECTOR, 500);

        clock.advance(Duration.ofSeconds(2));
        engine.tick().join();                       // t=2 fail 1, within 6 s grace
        assertEquals(PollStatus.AGING, last(updates).status());
        assertEquals(1, last(updates).consecutiveFailures());
        assertTrue(last(updates).body() != null, "last body retained");
        assertEquals(updates.get(0).acquiredAt(), last(updates).acquiredAt(),
                "original timestamp, never refreshed without a reading");

        engine.tick().join();                       // backoff: not due, no hammering
        assertEquals(2, server.gets(CONNECTOR));

        clock.advance(Duration.ofSeconds(1));
        engine.tick().join();                       // t=3 fail 2 (backoff 2 s)
        assertEquals(2, last(updates).consecutiveFailures());
        clock.advance(Duration.ofSeconds(2));
        engine.tick().join();                       // t=5 fail 3 (backoff 4 s), still in grace
        assertEquals(PollStatus.AGING, last(updates).status());
        clock.advance(Duration.ofSeconds(4));
        engine.tick().join();                       // t=9 fail 4, past grace
        assertEquals(PollStatus.STALE, last(updates).status());
        assertEquals(5, server.gets(CONNECTOR));

        server.clearFault(CONNECTOR);
        clock.advance(Duration.ofSeconds(8));       // fail 4 backoff
        engine.tick().join();
        assertEquals(PollStatus.GOOD, last(updates).status());
        assertEquals(0, last(updates).consecutiveFailures());
    }

    @Test
    void backoffCaps() {
        PollEngine engine = engine(ProtocolFeatures.NONE, PollConfig.builder()
                .jitterSupplier(() -> 0.0)
                .backoffBase(Duration.ofSeconds(1))
                .backoffCap(Duration.ofSeconds(10))
                .build());
        assertEquals(Duration.ofSeconds(1), engine.backoff(1));
        assertEquals(Duration.ofSeconds(2), engine.backoff(2));
        assertEquals(Duration.ofSeconds(8), engine.backoff(4));
        assertEquals(Duration.ofSeconds(10), engine.backoff(5));
        assertEquals(Duration.ofSeconds(10), engine.backoff(50));
    }

    @Test
    void goneAndFailedAreDistinct() {
        PollEngine engine = engine(ProtocolFeatures.NONE);
        List<ResourceUpdate> gone = new ArrayList<>();
        List<ResourceUpdate> failed = new ArrayList<>();
        server.failWith(CONNECTOR, 503);
        engine.subscribe(CDU + "/Pumps/99", Duration.ofSeconds(5), gone::add);
        engine.subscribe(CONNECTOR, Duration.ofSeconds(5), failed::add);
        engine.tick().join();
        assertEquals(PollStatus.GONE, last(gone).status());
        assertEquals(PollStatus.FAILED, last(failed).status());
    }

    @Test
    void etag304ConfirmsCurrentValue() {
        server.etag(CONNECTOR, "\"rev-1\"");
        PollEngine engine = engine(ProtocolFeatures.NONE);
        List<ResourceUpdate> updates = new ArrayList<>();
        engine.subscribe(CONNECTOR, Duration.ofSeconds(5), updates::add);
        engine.tick().join();
        clock.advance(Duration.ofSeconds(5));
        engine.tick().join();
        assertEquals(2, server.gets(CONNECTOR));
        assertEquals(2, updates.size());
        assertEquals(PollStatus.GOOD, last(updates).status());
        assertEquals(updates.get(0).body(), last(updates).body());
        assertTrue(last(updates).acquiredAt().isAfter(updates.get(0).acquiredAt()),
                "304 confirms the value is current as of now");
    }

    @Test
    void unsubscribedResourcesAreNotPolled() {
        PollEngine engine = engine(ProtocolFeatures.NONE);
        PollEngine.Subscription sub = engine.subscribe(CONNECTOR, Duration.ofSeconds(5), u -> { });
        engine.tick().join();
        sub.close();
        clock.advance(Duration.ofMinutes(5));
        engine.tick().join();
        assertEquals(1, server.gets(CONNECTOR), "idle device = zero requests");
        assertTrue(engine.diagnostics().isEmpty());
    }

    private static ResourceUpdate last(List<ResourceUpdate> updates) {
        return updates.get(updates.size() - 1);
    }

    @Test
    void latePollKeepsPhaseInsteadOfPayingAnExtraPeriod() {
        // Live gate, Dec 2026: at 500 ms controller latency a 1 s resource
        // queued behind the concurrency cap finished after its next slot,
        // and now+period scheduling charged it the queueing delay AND a
        // whole extra period (~0.5 Hz effective). Missed slots are skipped,
        // phase is kept, and nothing bursts to catch up.
        PollEngine engine = engine(ProtocolFeatures.NONE);
        engine.subscribe(CONNECTOR, Duration.ofSeconds(1), u -> { });
        engine.tick().join();
        assertEquals(1, server.gets(CONNECTOR));
        clock.advance(Duration.ofMillis(2600)); // two slots missed while queued
        engine.tick().join();
        assertEquals(2, server.gets(CONNECTOR), "one late poll, not a catch-up burst");
        clock.advance(Duration.ofMillis(399));
        engine.tick().join();
        assertEquals(2, server.gets(CONNECTOR), "next slot is t0+3 s, not yet");
        clock.advance(Duration.ofMillis(2));
        engine.tick().join();
        assertEquals(3, server.gets(CONNECTOR),
                "due on the original phase, not completion + 1 s");
    }
}
