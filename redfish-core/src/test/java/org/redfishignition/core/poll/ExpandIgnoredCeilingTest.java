package org.redfishignition.core.poll;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code $expand}-ignored ceiling (docs/KNOWN-ISSUES.md issue 3),
 * measured before it was fixed: one simulated PDU, whole tree at 1 s,
 * 50 ms controller, pool idle — outlets at a third of the asked rate,
 * cap 4 no better than cap 2, because a collection's members were read
 * serially by one worker and the phase grid then charged the overrun
 * again. A stack that never advertises expansion — the shape the first
 * real PDU most likely is — had the same ceiling.
 *
 * <p>Members are work units now, shared across the device cap, claimed
 * stalest first, with their own backoff; the cap is never exceeded to
 * chase a rate, and a rate that cannot fit is named in
 * {@link PollEngine#load()} and degraded in quality instead of wearing
 * unmarked Good. Counts and peak concurrency are asserted at the
 * server. Wall-clock arms are short and their bounds carry slack for a
 * busy build box; the pre-fix shape misses them by multiples, not by
 * milliseconds.
 */
class ExpandIgnoredCeilingTest {

    private static final String COLLECTION = "/redfish/v1/PowerEquipment/RackPDUs/1/Outlets";
    private static final ProtocolFeatures EXPAND_ADVERTISED =
            new ProtocolFeatures(true, true, true, true, 4, true, true, false, true);

    private final List<AutoCloseable> closeables = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (int i = closeables.size() - 1; i >= 0; i--) {
            closeables.get(i).close();
        }
    }

    private static String member(int i) {
        return COLLECTION + "/" + (i + 1);
    }

    private StubRedfishServer serverWith(int members, long delayMs) {
        StubRedfishServer server = new StubRedfishServer(Fixtures.syntheticCdu()).start();
        closeables.add(server);
        ObjectNode collection = Fixtures.mapper().createObjectNode();
        collection.put("@odata.id", COLLECTION);
        ArrayNode list = collection.putArray("Members");
        for (int i = 0; i < members; i++) {
            list.addObject().put("@odata.id", member(i));
            ObjectNode node = Fixtures.mapper().createObjectNode();
            node.put("@odata.id", member(i));
            node.put("Id", String.valueOf(i + 1));
            node.put("Reading", i);
            server.put(member(i), node);
            if (delayMs > 0) {
                server.delay(member(i), delayMs);
            }
        }
        server.put(COLLECTION, collection);
        if (delayMs > 0) {
            server.delay(COLLECTION, delayMs);
        }
        return server;
    }

    private RedfishClient client(StubRedfishServer server, int cap) {
        RedfishClient client = new RedfishClient(TestClients.config(server)
                .maxConcurrentRequests(cap).build());
        closeables.add(client);
        return client;
    }

    private ExecutorService pool(int threads) {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        closeables.add(pool::shutdownNow);
        return pool;
    }

    private static PollConfig config() {
        return PollConfig.builder().scanFloor(Duration.ofMillis(50))
                .tickInterval(Duration.ofMillis(250)) // the gateway tick: a faster one hides slice/tick idle
                .jitterSupplier(() -> 0.0).build();
    }

    /** Run an engine on a real scheduler for a while, the gateway's shape. */
    private void runFor(PollEngine engine, long millis) throws Exception {
        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);
        closeables.add(scheduler::shutdownNow);
        engine.start(scheduler);
        Thread.sleep(millis);
        engine.stop();
        Thread.sleep(150); // in-flight GETs land; counts are at the server
    }

    /** Ticks are slices; a sweep longer than one slice takes several ticks. */
    private static void tickUntil(PollEngine engine, java.util.function.BooleanSupplier done) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            engine.tick().join();
        }
    }

    private static List<Integer> memberGets(StubRedfishServer server, int members) {
        List<Integer> gets = new ArrayList<>();
        for (int i = 0; i < members; i++) {
            gets.add(server.gets(member(i)));
        }
        return gets;
    }

    @Test
    void expandIgnoredMembersShareTheWholeCap() {
        StubRedfishServer server = serverWith(12, 100);
        server.expandMode(StubRedfishServer.ExpandMode.IGNORE);
        PollEngine engine = new PollEngine(client(server, 2), pool(4),
                EXPAND_ADVERTISED, config());
        engine.subscribeCollection(COLLECTION,
                java.util.stream.IntStream.range(0, 12)
                        .mapToObj(ExpandIgnoredCeilingTest::member).toList(),
                Duration.ofSeconds(5), u -> { });

        long started = System.nanoTime();
        tickUntil(engine, () -> memberGets(server, 12).stream().allMatch(n -> n >= 1));
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertEquals(PollEngine.ExpandState.BROKEN, engine.expandState());
        assertTrue(memberGets(server, 12).stream().allMatch(n -> n == 1),
                "every member read exactly once: " + memberGets(server, 12));
        assertEquals(2, server.peakConcurrency(),
                "both cap workers on the collection, and never a third request");
        assertTrue(elapsedMs < 1050,
                "12 members at 100 ms across cap 2 took " + elapsedMs
                        + " ms; the serial shape needed about 1.3 s plus the probe");
    }

    @Test
    void notAdvertisedRespectsAConfiguredCapOfFour() {
        StubRedfishServer server = serverWith(12, 100);
        PollEngine engine = new PollEngine(client(server, 4), pool(8),
                ProtocolFeatures.NONE, config());
        engine.subscribeCollection(COLLECTION,
                java.util.stream.IntStream.range(0, 12)
                        .mapToObj(ExpandIgnoredCeilingTest::member).toList(),
                Duration.ofSeconds(5), u -> { });

        tickUntil(engine, () -> memberGets(server, 12).stream().allMatch(n -> n >= 1));

        assertTrue(memberGets(server, 12).stream().allMatch(n -> n == 1));
        assertTrue(server.peakConcurrency() <= 4,
                "configured cap is the politeness bound: " + server.peakConcurrency());
        assertTrue(server.peakConcurrency() >= 3,
                "and the cap is actually used: " + server.peakConcurrency());
        assertEquals(0, server.gets(COLLECTION), "no collection GET was ever needed");
    }

    @Test
    void overloadDegradesEveryMemberAlike() throws Exception {
        // 12 members, 50 ms each, cap 2, asked every 200 ms: demand is
        // 1.5x capacity. Stalest-first claiming is what keeps the tail
        // of the map from paying for the head's full cadence. The window is
        // long enough for a small build box, where test-stack overhead can
        // add tens of ms to every configured 50 ms delay (measured: 4-5
        // GETs each in 2.4 s, fairness intact, capacity simply lower).
        StubRedfishServer server = serverWith(12, 50);
        PollEngine engine = new PollEngine(client(server, 2), pool(4),
                ProtocolFeatures.NONE, config());
        engine.subscribeCollection(COLLECTION,
                java.util.stream.IntStream.range(0, 12)
                        .mapToObj(ExpandIgnoredCeilingTest::member).toList(),
                Duration.ofMillis(200), u -> { });

        runFor(engine, 3600);

        List<Integer> gets = memberGets(server, 12);
        int min = gets.stream().mapToInt(Integer::intValue).min().orElse(0);
        int max = gets.stream().mapToInt(Integer::intValue).max().orElse(0);
        assertTrue(min >= 5, "stalest member still served at near capacity: " + gets);
        assertTrue(min >= max - 3, "no starved tail, no favoured head: " + gets);
        assertTrue(server.peakConcurrency() <= 2);
    }

    @Test
    void impossibleRateIsNamedAndQualitySaysSo() throws Exception {
        // 12 members, 100 ms, cap 2, asked every 200 ms: a sweep is
        // 600 ms of physics against a 200 ms ask. No scheduler fixes
        // that, so the driver must say it — in numbers and in quality.
        StubRedfishServer server = serverWith(12, 100);
        PollEngine engine = new PollEngine(client(server, 2), pool(4),
                ProtocolFeatures.NONE, config());
        List<ResourceUpdate> updates = new CopyOnWriteArrayList<>();
        engine.subscribeCollection(COLLECTION,
                java.util.stream.IntStream.range(0, 12)
                        .mapToObj(ExpandIgnoredCeilingTest::member).toList(),
                Duration.ofMillis(200), updates::add);

        runFor(engine, 1800);

        PollEngine.PollLoad load = engine.load();
        assertEquals(12, load.fetchUnits());
        assertTrue(load.overloaded(), "demand named: " + load);
        assertTrue(load.demandFactor() > 2.0, "about 3x, stated: " + load);
        assertTrue(load.overload().contains("asked") && load.overload().contains("cap"),
                load.overload());
        assertTrue(load.sustainableFastestPeriodMs() > 400,
                "the honest floor, not the asked 200 ms: " + load);
        assertTrue(updates.stream().anyMatch(u -> u.status() == PollStatus.AGING
                        || u.status() == PollStatus.STALE),
                "values past their period do not wear unmarked Good");
        assertTrue(server.peakConcurrency() <= 2,
                "and the cap was never exceeded to chase the rate");
        assertTrue(memberGets(server, 12).stream().allMatch(n -> n <= 12),
                "no retry storm: " + memberGets(server, 12));
    }

    @Test
    void expandVerifiedCountsAreUnchanged() {
        StubRedfishServer server = serverWith(12, 0);
        server.expandMode(StubRedfishServer.ExpandMode.HONOR);
        MutableClock clock = MutableClock.startingNow();
        RedfishClient client = new RedfishClient(TestClients.config(server).build(), clock);
        closeables.add(client);
        PollEngine engine = new PollEngine(client, Runnable::run,
                EXPAND_ADVERTISED, config(), clock);
        engine.subscribeCollection(COLLECTION,
                java.util.stream.IntStream.range(0, 12)
                        .mapToObj(ExpandIgnoredCeilingTest::member).toList(),
                Duration.ofSeconds(5), u -> { });

        for (int i = 0; i < 3; i++) {
            engine.tick().join();
            clock.advance(Duration.ofSeconds(5));
        }

        assertEquals(PollEngine.ExpandState.VERIFIED, engine.expandState());
        assertEquals(3, server.gets(COLLECTION), "one expanded GET a period, exactly");
        assertTrue(memberGets(server, 12).stream().allMatch(n -> n == 0));
        assertEquals(1, engine.load().fetchUnits(),
                "an expanded collection is one fetch unit in the demand arithmetic");
    }

    @Test
    void partialExpandMissedMembersPollIndividuallyInParallel() {
        StubRedfishServer server = serverWith(8, 100);
        server.expandMode(StubRedfishServer.ExpandMode.HONOR);
        server.expandOmits(member(2), member(3), member(4), member(5), member(6), member(7));
        PollEngine engine = new PollEngine(client(server, 2), pool(4),
                EXPAND_ADVERTISED, config());
        engine.subscribeCollection(COLLECTION,
                java.util.stream.IntStream.range(0, 8)
                        .mapToObj(ExpandIgnoredCeilingTest::member).toList(),
                Duration.ofSeconds(5), u -> { });

        tickUntil(engine, () -> memberGets(server, 8).subList(2, 8).stream()
                .allMatch(n -> n >= 1));

        assertEquals(PollEngine.ExpandState.VERIFIED, engine.expandState());
        assertEquals(0, server.gets(member(0)), "inlined members ride the expansion");
        assertTrue(memberGets(server, 8).subList(2, 8).stream().allMatch(n -> n == 1),
                "missed members read individually: " + memberGets(server, 8));
        assertEquals(2, server.peakConcurrency(),
                "six missed members across the cap, not serial behind the expansion");
        assertEquals(7, engine.load().fetchUnits(), "one expansion plus six members");
    }

    @Test
    void aSickMemberBacksOffAlone() {
        StubRedfishServer server = serverWith(3, 0);
        server.failWith(member(1), 500);
        MutableClock clock = MutableClock.startingNow();
        RedfishClient client = new RedfishClient(TestClients.config(server).build(), clock);
        closeables.add(client);
        PollEngine engine = new PollEngine(client, Runnable::run, ProtocolFeatures.NONE,
                PollConfig.builder().scanFloor(Duration.ofMillis(50))
                        .backoffBase(Duration.ofSeconds(10))
                        .backoffCap(Duration.ofSeconds(60))
                        .jitterSupplier(() -> 0.0).build(), clock);
        engine.subscribeCollection(COLLECTION, List.of(member(0), member(1), member(2)),
                Duration.ofSeconds(1), u -> { });

        engine.tick().join();
        clock.advance(Duration.ofSeconds(1));
        engine.tick().join();

        assertEquals(2, server.gets(member(0)), "healthy members keep cadence");
        assertEquals(1, server.gets(member(1)),
                "the sick member is in its own backoff, not retried every period");
    }

    @Test
    void sickCollectionEndpointReadsMembersAndRetriesBoundedly() {
        StubRedfishServer server = serverWith(3, 0);
        server.expandMode(StubRedfishServer.ExpandMode.HONOR);
        server.failWith(COLLECTION, 500);
        MutableClock clock = MutableClock.startingNow();
        RedfishClient client = new RedfishClient(TestClients.config(server).build(), clock);
        closeables.add(client);
        PollEngine engine = new PollEngine(client, Runnable::run, EXPAND_ADVERTISED,
                PollConfig.builder().scanFloor(Duration.ofMillis(50))
                        .backoffBase(Duration.ofSeconds(10))
                        .backoffCap(Duration.ofSeconds(60))
                        .jitterSupplier(() -> 0.0).build(), clock);
        List<ResourceUpdate> updates = new ArrayList<>();
        engine.subscribeCollection(COLLECTION, List.of(member(0), member(1), member(2)),
                Duration.ofSeconds(1), updates::add);

        engine.tick().join();
        clock.advance(Duration.ofSeconds(1));
        engine.tick().join();

        assertTrue(updates.stream().anyMatch(u -> u.status() == PollStatus.GOOD),
                "members are healthy even when the collection endpoint is not");
        assertEquals(2, server.gets(member(0)));
        assertEquals(1, server.gets(COLLECTION),
                "the expanded GET retries on backoff, not every period");
    }

    @Test
    void agingThenStaleOnTheTickWhileThePollWaits() {
        StubRedfishServer server = serverWith(1, 0);
        MutableClock clock = MutableClock.startingNow();
        RedfishClient client = new RedfishClient(TestClients.config(server).build(), clock);
        closeables.add(client);
        List<Runnable> submitted = new CopyOnWriteArrayList<>();
        PollEngine engine = new PollEngine(client, submitted::add,
                ProtocolFeatures.NONE, config(), clock);
        List<ResourceUpdate> updates = new ArrayList<>();
        engine.subscribe(member(0), Duration.ofSeconds(1), updates::add);

        engine.tick();
        submitted.forEach(Runnable::run);
        submitted.clear();
        assertEquals(PollStatus.GOOD, updates.get(updates.size() - 1).status());

        clock.advance(Duration.ofMillis(1600));
        engine.tick(); // poll submitted, never run: the queue is the point
        assertEquals(PollStatus.AGING, updates.get(updates.size() - 1).status(),
                "overdue inside grace is marked, with its original timestamp");

        clock.advance(Duration.ofMillis(1500));
        engine.tick();
        assertEquals(PollStatus.STALE, updates.get(updates.size() - 1).status());
    }

    @Test
    void oneReauthenticationUnderParallelMembers() {
        StubRedfishServer server = serverWith(8, 50);
        PollEngine engine = new PollEngine(client(server, 2), pool(4),
                ProtocolFeatures.NONE, config());
        List<ResourceUpdate> updates = new CopyOnWriteArrayList<>();
        engine.subscribeCollection(COLLECTION,
                java.util.stream.IntStream.range(0, 8)
                        .mapToObj(ExpandIgnoredCeilingTest::member).toList(),
                Duration.ofMillis(100), updates::add);
        tickUntil(engine, () -> memberGets(server, 8).stream().allMatch(n -> n >= 1));

        server.expireAllSessions();
        // Everything is due again only after its period; tick until the
        // sweep has actually run rather than sleeping a guessed amount.
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (memberGets(server, 8).stream().anyMatch(n -> n < 2)
                && System.nanoTime() < deadline) {
            engine.tick().join();
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        assertTrue(memberGets(server, 8).stream().allMatch(n -> n >= 2),
                "the sweep recovered: " + memberGets(server, 8));
        assertEquals(2, server.count("POST", "/redfish/v1/SessionService/Sessions"),
                "cap workers 401ing on one dead session make one login, not one each");
    }

    @Test
    void hangingNeighbourDoesNotStarveAnExpandIgnoredPdu() throws Exception {
        ExecutorService shared = pool(4);
        StubRedfishServer hanging = serverWith(8, 2000);
        RedfishClient hangingClient = new RedfishClient(TestClients.config(hanging)
                .maxConcurrentRequests(2).requestTimeout(Duration.ofMillis(700)).build());
        closeables.add(hangingClient);
        PollEngine slow = new PollEngine(hangingClient, shared,
                ProtocolFeatures.NONE, config());
        slow.subscribeCollection(COLLECTION,
                java.util.stream.IntStream.range(0, 8)
                        .mapToObj(ExpandIgnoredCeilingTest::member).toList(),
                Duration.ofMillis(300), u -> { });

        StubRedfishServer fast = serverWith(10, 40);
        PollEngine quick = new PollEngine(client(fast, 2), shared,
                ProtocolFeatures.NONE, config());
        quick.subscribeCollection(COLLECTION,
                java.util.stream.IntStream.range(0, 10)
                        .mapToObj(ExpandIgnoredCeilingTest::member).toList(),
                Duration.ofMillis(300), u -> { });

        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
        closeables.add(scheduler::shutdownNow);
        slow.start(scheduler);
        quick.start(scheduler);
        Thread.sleep(2100);
        slow.stop();
        quick.stop();
        Thread.sleep(200);

        List<Integer> gets = memberGets(fast, 10);
        int min = gets.stream().mapToInt(Integer::intValue).min().orElse(0);
        assertTrue(min >= 5,
                "fast PDU holds near its 300 ms cadence beside a hanging one: " + gets);
        assertTrue(fast.peakConcurrency() <= 2,
                "fast device inside its cap; the hanging server still holds "
                        + "requests the client already timed out, so its server-side "
                        + "peak is not the client's cap");
    }

    @Test
    void manyOverloadedDevicesShareThePool() throws Exception {
        // Four devices, each asking more than one worker can serve, on a
        // two-thread pool. A worker that drained until idle would never
        // idle: the first two devices would hold the pool forever.
        ExecutorService shared = pool(2);
        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
        closeables.add(scheduler::shutdownNow);
        List<StubRedfishServer> servers = new ArrayList<>();
        List<PollEngine> engines = new ArrayList<>();
        for (int d = 0; d < 4; d++) {
            StubRedfishServer server = serverWith(10, 50);
            servers.add(server);
            PollEngine engine = new PollEngine(client(server, 2), shared,
                    ProtocolFeatures.NONE, config());
            engine.subscribeCollection(COLLECTION,
                    java.util.stream.IntStream.range(0, 10)
                            .mapToObj(ExpandIgnoredCeilingTest::member).toList(),
                    Duration.ofMillis(200), u -> { });
            engines.add(engine);
            engine.start(scheduler);
        }
        Thread.sleep(2000);
        engines.forEach(PollEngine::stop);
        Thread.sleep(200);

        for (int d = 0; d < 4; d++) {
            int total = memberGets(servers.get(d), 10).stream()
                    .mapToInt(Integer::intValue).sum();
            assertTrue(total >= 8,
                    "device " + d + " served despite the saturated pool, got " + total);
            assertTrue(servers.get(d).peakConcurrency() <= 2);
        }
    }

    @Test
    void idleCollectionIsZeroRequestsAndZeroDemand() {
        StubRedfishServer server = serverWith(4, 0);
        MutableClock clock = MutableClock.startingNow();
        RedfishClient client = new RedfishClient(TestClients.config(server).build(), clock);
        closeables.add(client);
        PollEngine engine = new PollEngine(client, Runnable::run,
                ProtocolFeatures.NONE, config(), clock);
        PollEngine.Subscription sub = engine.subscribeCollection(COLLECTION,
                List.of(member(0), member(1)), Duration.ofSeconds(1), u -> { });
        sub.close();
        clock.advance(Duration.ofMinutes(5));
        engine.tick().join();

        assertEquals(0, server.totalRequests(), "idle device = zero requests");
        assertEquals(0, engine.load().fetchUnits());
        assertEquals("", engine.load().overload());
    }
}
