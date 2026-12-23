package org.redfishignition.core.poll;

import com.fasterxml.jackson.databind.JsonNode;
import org.redfishignition.core.discovery.ProtocolFeatures;
import org.redfishignition.core.transport.RedfishClient;
import org.redfishignition.core.transport.RedfishException;
import org.redfishignition.core.transport.RedfishHttpException;
import org.redfishignition.core.transport.RedfishJson;
import org.redfishignition.core.transport.RedfishResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Resource-coalescing poll engine for one device (DESIGN section 6).
 * Tag-agnostic: interest is (resource URI, scan period, listener), and
 * the invariant is <b>at most one GET per resource per due period</b>,
 * however many subscribers read from it.
 *
 * <p>The scheduler is supplied from outside — a module-wide pool shared
 * across devices, never a thread per device or per tag. Submission is
 * limited here, to the device's concurrency cap: a tick starts at most
 * that many poll workers, each draining due resources oldest-first, and
 * the rest stay due in the engine. The first version submitted every due
 * resource and let the excess block in the shared pool on the client's
 * semaphore; the multi-device soak measured what that costs the fleet
 * (one 2 s controller halved a fast neighbour's cadence, pool saturated,
 * queue in the hundreds). The client semaphore remains the backstop for
 * non-poll traffic (writes, on-demand reads, discovery) sharing the cap.
 *
 * <p>{@code $expand} is used only when advertised, verified against the
 * first response (some stacks silently ignore query parameters), and
 * abandoned stickily for the session if the stack lies or refuses with
 * 501/507. Per-resource GETs are the reference path. The {@code excerpt}
 * query is deliberately not used: curated CDU resources are already
 * excerpt-bearing, and excerpt filtering risks dropping {@code Status}
 * from the same payload. It stays recorded in {@link ProtocolFeatures}
 * for a future use case that proves it helps.
 *
 * <p>A collection is one work unit only while {@code $expand} actually
 * inlines it. When expansion is absent, disabled, proven broken, or a
 * member was missing from a verified expansion, the members are work
 * units of their own, claimed by the device's cap of workers like any
 * other resource — the first shape read a collection's members serially
 * in one worker, so an expand-ignored PDU's outlets ran at half rate
 * beside an idle pool and an idle second worker (multi-device soak,
 * Dec 2026). Members keep their own cadence, backoff and quality in
 * that shape; the cap is still the politeness bound, and
 * {@link #load()} says in numbers when the asked-for rate cannot fit
 * inside it at the latency the controller is actually answering with.
 * Workers claim the stalest due resource first (oldest last success),
 * not the oldest phase slot: under overload the phase grid otherwise
 * hands the head of the map full cadence and the tail half.
 *
 * <p>Time is injectable: pass a {@link Clock} and drive {@link #tick()}
 * directly for deterministic tests, or {@link #start} for the real thing.
 * Idle device = zero requests: unsubscribed resources are dropped.
 */
public final class PollEngine implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(PollEngine.class);

    public enum ExpandState {
        /** Not advertised (or nothing advertised can inline collection members). */
        NOT_ADVERTISED,
        /** Advertised, not yet proven against a real response. */
        UNVERIFIED,
        /** A response actually inlined members. */
        VERIFIED,
        /** Silently ignored or refused; per-resource GETs for the rest of the session. */
        BROKEN,
        /** Turned off in config. */
        DISABLED
    }

    public interface Subscription extends AutoCloseable {
        String uri();

        /** Requested period after scan-floor clamping. Honest rates, reported. */
        Duration effectivePeriod();

        @Override
        void close();
    }

    public record ResourceDiagnostics(String uri, Duration period, Instant lastSuccess,
                                      int consecutiveFailures, String lastError, Instant nextDue,
                                      int subscriberCount, boolean collection, String coveredBy) {
    }

    /**
     * What the current plan asks of the controller, against what the
     * controller has been answering. A fetch unit is one GET: an
     * expanded collection counts once, a per-resource member counts
     * once, so an expand-ignored stack's real demand is visible rather
     * than averaged away. Latency is the recent p95 from the client
     * (discovery and writes ride the same ring), so this is an estimate
     * stated as one — but {@code demandFactor} above 1 is arithmetic,
     * not opinion: asked GETs a second times seconds a GET, divided by
     * the concurrency cap, does not fit. No scheduling fixes that;
     * a slower tag group, fewer subscribed resources, or a higher cap
     * (1-4, the controller's call) does. -1 / 0 mean no samples yet.
     */
    public record PollLoad(int fetchUnits, double askedRequestsPerSecond,
                           int concurrencyCap, double p95LatencyMs,
                           double capacityRequestsPerSecond, double demandFactor,
                           long fastestPeriodMs, long sustainableFastestPeriodMs,
                           String overload) {
        public boolean overloaded() {
            return demandFactor > 1.0;
        }
    }

    private static final class Sub {
        final ResourceListener listener; // null for a collection's own entry
        final Duration period;
        final String collectionUri;      // non-null when placed by a collection subscription

        Sub(ResourceListener listener, Duration period, String collectionUri) {
            this.listener = listener;
            this.period = period;
            this.collectionUri = collectionUri;
        }
    }

    private static final class State {
        final String uri;
        final boolean collection;
        final List<Sub> subs = new ArrayList<>();
        final List<String> memberUris = new ArrayList<>();
        Duration period;
        JsonNode lastBody;
        Instant lastSuccess;
        String etag;
        int consecutiveFailures;
        String lastError;
        Instant nextDue;
        boolean inFlight;
        String coveredBy;
        /** Member a verified expansion did not inline: polled individually, stickily. */
        boolean expandMissed;
        /** Collection whose expanded GET failed transiently: members individually until then. */
        Instant perResourceUntil;
        PollStatus lastStatus; // last status delivered to listeners

        State(String uri, boolean collection) {
            this.uri = uri;
            this.collection = collection;
        }
    }

    private final RedfishClient client;
    private final Executor executor;
    private final Clock clock;
    private final PollConfig config;
    private final Object lock = new Object();
    private final Map<String, State> states = new LinkedHashMap<>();

    /** Poll workers submitted and not yet finished. Caller holds the lock. */
    private int activeWorkers;

    /** Worker futures by tick generation, so a tick waits for its own slices, not the scheduler's next ones. Caller holds the lock. */
    private final Map<CompletableFuture<Void>, Long> workerFutures = new HashMap<>();
    private long tickGeneration;

    private volatile ProtocolFeatures features;
    private volatile ExpandState expandState;
    private ScheduledFuture<?> scheduled;

    public PollEngine(RedfishClient client, Executor executor, ProtocolFeatures features,
                      PollConfig config) {
        this(client, executor, features, config, client.clock());
    }

    public PollEngine(RedfishClient client, Executor executor, ProtocolFeatures features,
                      PollConfig config, Clock clock) {
        this.client = Objects.requireNonNull(client, "client");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.features = features == null ? ProtocolFeatures.NONE : features;
        this.config = Objects.requireNonNull(config, "config");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.expandState = initialExpandState(this.features, config);
    }

    private static ExpandState initialExpandState(ProtocolFeatures features, PollConfig config) {
        if (!config.useExpand()) {
            return ExpandState.DISABLED;
        }
        return features.collectionExpandQuery() != null
                ? ExpandState.UNVERIFIED : ExpandState.NOT_ADVERTISED;
    }

    /** Update advertised features (e.g. after re-discovery). A BROKEN verdict sticks. */
    public void setProtocolFeatures(ProtocolFeatures features) {
        this.features = features == null ? ProtocolFeatures.NONE : features;
        if (expandState != ExpandState.BROKEN) {
            expandState = initialExpandState(this.features, config);
        }
    }

    public ExpandState expandState() {
        return expandState;
    }

    public PollConfig config() {
        return config;
    }

    // ---- subscriptions ----------------------------------------------------

    public Subscription subscribe(String uri, Duration period, ResourceListener listener) {
        Objects.requireNonNull(listener, "listener");
        String normalized = client.normalizePath(uri);
        Duration effective = clamp(period);
        Sub sub = new Sub(listener, effective, null);
        synchronized (lock) {
            State state = stateFor(normalized, false);
            state.subs.add(sub);
            recomputePeriod(state);
            // A faster individual interest in a covered member speeds up
            // the collection that actually fetches it.
            if (state.coveredBy != null) {
                State collection = states.get(state.coveredBy);
                if (collection != null && effective.compareTo(collection.period) < 0) {
                    collection.period = effective;
                }
            }
        }
        return subscription(normalized, effective, () -> removeSub(normalized, sub));
    }

    /**
     * Subscribe to a collection's members as a group. The listener
     * receives one update per member URI. When {@code $expand} is
     * advertised and verified this is one GET; otherwise (or after the
     * stack proves expansion broken) it is one GET per member. Members
     * also subscribed individually are coalesced into the same fetch.
     */
    public Subscription subscribeCollection(String collectionUri, Collection<String> memberUris,
                                            Duration period, ResourceListener listener) {
        Objects.requireNonNull(listener, "listener");
        String normalized = client.normalizePath(collectionUri);
        Duration effective = clamp(period);
        List<String> members = new ArrayList<>();
        for (String member : memberUris) {
            String uri = client.normalizePath(member);
            if (!members.contains(uri)) {
                members.add(uri);
            }
        }
        Sub collectionSub = new Sub(null, effective, null);
        List<Sub> memberSubs = new ArrayList<>();
        synchronized (lock) {
            State collection = stateFor(normalized, true);
            collection.subs.add(collectionSub);
            for (String member : members) {
                if (!collection.memberUris.contains(member)) {
                    collection.memberUris.add(member);
                }
                State state = stateFor(member, false);
                Sub sub = new Sub(listener, effective, normalized);
                memberSubs.add(sub);
                state.subs.add(sub);
                state.coveredBy = normalized;
                recomputePeriod(state);
                if (state.period.compareTo(effective) < 0) {
                    effective = state.period;
                }
            }
            collection.period = collection.period == null ? effective
                    : (effective.compareTo(collection.period) < 0 ? effective : collection.period);
        }
        Duration reported = clamp(period);
        return subscription(normalized, reported, () -> {
            synchronized (lock) {
                for (int i = 0; i < members.size(); i++) {
                    State state = states.get(members.get(i));
                    if (state != null) {
                        state.subs.remove(memberSubs.get(i));
                        if (normalized.equals(state.coveredBy)) {
                            state.coveredBy = null;
                            state.nextDue = clock.instant();
                        }
                        prune(state);
                    }
                }
                State collection = states.get(normalized);
                if (collection != null) {
                    collection.subs.remove(collectionSub);
                    if (collection.subs.isEmpty()) {
                        states.remove(normalized);
                    }
                }
            }
        });
    }

    private Subscription subscription(String uri, Duration effective, Runnable onClose) {
        return new Subscription() {
            private boolean closed;

            @Override
            public String uri() {
                return uri;
            }

            @Override
            public Duration effectivePeriod() {
                return effective;
            }

            @Override
            public synchronized void close() {
                if (!closed) {
                    closed = true;
                    onClose.run();
                }
            }
        };
    }

    private void removeSub(String uri, Sub sub) {
        synchronized (lock) {
            State state = states.get(uri);
            if (state != null) {
                state.subs.remove(sub);
                prune(state);
            }
        }
    }

    /** Caller holds the lock. No subscribers, no polling, no state. */
    private void prune(State state) {
        if (state.subs.isEmpty()) {
            states.remove(state.uri);
        } else {
            recomputePeriod(state);
        }
    }

    private State stateFor(String uri, boolean collection) {
        State state = states.get(uri);
        if (state == null) {
            state = new State(uri, collection);
            state.nextDue = clock.instant();
            states.put(uri, state);
        }
        return state;
    }

    private void recomputePeriod(State state) {
        Duration min = null;
        for (Sub sub : state.subs) {
            if (min == null || sub.period.compareTo(min) < 0) {
                min = sub.period;
            }
        }
        if (min != null) {
            state.period = min;
        }
    }

    private Duration clamp(Duration period) {
        Objects.requireNonNull(period, "period");
        if (period.isNegative() || period.isZero()) {
            throw new IllegalArgumentException("scan period must be positive: " + period);
        }
        return period.compareTo(config.scanFloor()) < 0 ? config.scanFloor() : period;
    }

    public Optional<Duration> effectivePeriod(String uri) {
        synchronized (lock) {
            State state = states.get(client.normalizePath(uri));
            return state == null ? Optional.empty() : Optional.ofNullable(state.period);
        }
    }

    // ---- running ------------------------------------------------------------

    /** Schedule {@link #tick()} on a shared, module-wide scheduler. */
    public synchronized void start(ScheduledExecutorService scheduler) {
        if (scheduled != null) {
            return;
        }
        long intervalMs = config.tickInterval().toMillis();
        scheduled = scheduler.scheduleAtFixedRate(() -> {
            try {
                tick();
            } catch (RuntimeException e) {
                LOG.warn("poll tick failed for {}: {}", client.config().deviceKey(), e.getMessage());
            }
        }, 0, intervalMs, TimeUnit.MILLISECONDS);
    }

    public synchronized void stop() {
        if (scheduled != null) {
            scheduled.cancel(false);
            scheduled = null;
        }
    }

    @Override
    public void close() {
        stop();
    }

    /**
     * Poll everything due now. Returns a future completing when the
     * workers running for this tick finish their time slice — including
     * workers released mid-tick when a collection stops being one work
     * unit (expansion proven broken, a member missing from it). Work
     * still due after a slice is the next tick's, so the future is
     * finite even on a device that is overloaded forever; resources
     * already in flight are skipped, so a slow controller never queues
     * up behind itself.
     *
     * <p>At most the device concurrency cap of workers is ever submitted,
     * however much is due — a device holds shared-pool threads only for
     * requests it is actually making. Each worker drains due resources
     * stalest first (oldest last success, never-polled before that, phase
     * slot only as the tiebreak), so a device that cannot hold its
     * asked-for rate degrades every resource alike instead of handing
     * the head of its map full cadence and the tail half of it.
     *
     * <p>The tick also degrades quality on schedule: a resource whose
     * poll is still waiting (queue, backoff, a hanging controller ahead
     * of it) is delivered AGING at one and a half periods and STALE past
     * grace, once each, instead of wearing unmarked Good with an old
     * timestamp until a poll finally returns. Transitions only, so the
     * shared scheduler never carries poll load.
     */
    public CompletableFuture<Void> tick() {
        Instant now = clock.instant();
        List<Dispatch> degraded = new ArrayList<>();
        synchronized (lock) {
            for (State state : states.values()) {
                if (state.collection || state.subs.isEmpty() || state.lastSuccess == null
                        || state.period == null
                        || (state.lastStatus != PollStatus.GOOD
                                && state.lastStatus != PollStatus.AGING)) {
                    continue;
                }
                PollStatus status;
                String reason;
                if (now.isAfter(state.lastSuccess.plus(grace(state)))) {
                    status = PollStatus.STALE;
                    reason = "poll overdue past grace";
                } else if (state.lastStatus == PollStatus.GOOD
                        && now.isAfter(state.lastSuccess.plus(agingAfter(state)))) {
                    status = PollStatus.AGING;
                    reason = "poll overdue: asked every " + state.period.toMillis()
                            + " ms, last success "
                            + Duration.between(state.lastSuccess, now).toMillis()
                            + " ms ago (see poll load diagnostics)";
                } else {
                    continue;
                }
                state.lastStatus = status;
                degraded.add(new Dispatch(listenersOf(state), new ResourceUpdate(
                        state.uri, state.lastBody, state.lastSuccess, status,
                        state.consecutiveFailures,
                        state.lastError != null ? state.lastError : reason,
                        now)));
            }
        }
        degraded.forEach(d -> dispatch(d.listeners(), d.update()));
        long generation;
        synchronized (lock) {
            generation = ++tickGeneration;
        }
        spawnWorkers(generation);
        return quiescent(generation);
    }

    /**
     * Submit workers up to the device cap while work is due. Called by
     * the tick and again after a collection poll, because that poll can
     * release work the tick could not see: the expanded GET that proves
     * {@code $expand} broken turns one due collection into dozens of due
     * members, and they should meet the whole cap now, not one worker
     * until the next tick. A worker that yields its slice respawns
     * under the background generation (-1): it rejoins the pool queue
     * at the tail immediately — waiting for the next tick measured
     * about 40% idle in every cycle, the slice expiring just after a
     * tick — while no tick future ever chases it.
     */
    private void spawnWorkers(long generation) {
        int workers;
        synchronized (lock) {
            Instant now = clock.instant();
            long due = states.values().stream().filter(state -> isDue(state, now)).count();
            int slots = client.config().maxConcurrentRequests() - activeWorkers;
            workers = (int) Math.max(0, Math.min(slots, due));
            activeWorkers += workers;
        }
        for (int i = 0; i < workers; i++) {
            CompletableFuture<Void> future;
            try {
                future = CompletableFuture.runAsync(() -> drainDue(generation), executor);
            } catch (RuntimeException e) {
                // Pool refused (shutdown): give the slot back, or the cap
                // accounting leaks a worker that never ran.
                synchronized (lock) {
                    activeWorkers--;
                }
                LOG.warn("poll worker refused for {}: {}", client.config().deviceKey(),
                        e.getMessage());
                continue;
            }
            synchronized (lock) {
                if (!future.isDone()) {
                    workerFutures.put(future, generation);
                }
            }
            future.whenComplete((v, e) -> {
                synchronized (lock) {
                    workerFutures.remove(future);
                }
            });
        }
    }

    /**
     * Completes when this tick's workers — including any a collection
     * poll released under the same generation — finish their slices.
     * Later ticks' workers are not chased, or a scheduler ticking an
     * overloaded device would make every tick future immortal.
     */
    private CompletableFuture<Void> quiescent(long generation) {
        List<CompletableFuture<Void>> current;
        synchronized (lock) {
            // Done futures may not have run their removal callback yet;
            // counting them again would recurse on a completed future.
            workerFutures.keySet().removeIf(CompletableFuture::isDone);
            current = workerFutures.entrySet().stream()
                    .filter(e -> e.getValue() == generation)
                    .map(Map.Entry::getKey).toList();
        }
        if (current.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.allOf(current.toArray(new CompletableFuture[0]))
                .thenCompose(v -> quiescent(generation));
    }

    private record Dispatch(List<ResourceListener> listeners, ResourceUpdate update) {
    }

    /** Expansion can inline collections right now: advertised, enabled, not proven broken. */
    private boolean expandUsable() {
        return config.useExpand() && features.collectionExpandQuery() != null
                && expandState != ExpandState.BROKEN;
    }

    /**
     * Caller holds the lock. A member is its own work unit unless a
     * usable expansion is actually covering it: no collection, expansion
     * absent/disabled/broken, the member missing from a verified
     * expansion, or the collection's expanded GET in transient failure.
     */
    private boolean individuallyPolled(State state, Instant now) {
        if (state.coveredBy == null || state.expandMissed) {
            return true;
        }
        State collection = states.get(state.coveredBy);
        return collection == null || !expandUsable()
                || (collection.perResourceUntil != null
                        && now.isBefore(collection.perResourceUntil));
    }

    /** Caller holds the lock. */
    private boolean isDue(State state, Instant now) {
        if (state.subs.isEmpty() || state.inFlight || state.period == null
                || (state.nextDue != null && state.nextDue.isAfter(now))) {
            return false;
        }
        if (state.collection) {
            return expandUsable() && (state.perResourceUntil == null
                    || !now.isBefore(state.perResourceUntil))
                    && state.memberUris.stream().anyMatch(uri -> {
                        State member = states.get(uri);
                        return member != null && !member.expandMissed;
                    });
        }
        return individuallyPolled(state, now);
    }

    /** Caller holds the lock. Stalest first; never-polled is stalest of all. */
    private static boolean staler(State a, State b) {
        Instant aLast = a.lastSuccess == null ? Instant.MIN : a.lastSuccess;
        Instant bLast = b.lastSuccess == null ? Instant.MIN : b.lastSuccess;
        if (!aLast.equals(bLast)) {
            return aLast.isBefore(bLast);
        }
        return dueAt(a).isBefore(dueAt(b));
    }

    /**
     * One poll worker: claim the stalest due resource, poll it, repeat
     * until nothing is due or its time slice (see {@link #workerSlice}) is
     * spent, whichever comes first. Exiting and giving the slot back happen under
     * the same lock as the claim, so a tick can never see a full cap of
     * workers that have all just left.
     */
    private void drainDue(long generation) {
        Instant sliceStarted = clock.instant();
        while (true) {
            State state;
            synchronized (lock) {
                Instant now = clock.instant();
                state = null;
                for (State candidate : states.values()) {
                    if (!isDue(candidate, now)) {
                        continue;
                    }
                    if (state == null || staler(candidate, state)) {
                        state = candidate;
                    }
                }
                if (state == null) {
                    activeWorkers--;
                    return;
                }
                state.inFlight = true;
            }
            try {
                if (state.collection) {
                    pollCollection(state);
                } else {
                    pollSingle(state, true);
                }
            } catch (RuntimeException e) {
                // Back off rather than reclaim the same resource in a tight
                // loop: its next due time was never advanced.
                LOG.warn("poll of {} failed unexpectedly: {}", state.uri, e.getMessage());
                synchronized (lock) {
                    state.consecutiveFailures++;
                    state.lastError = e.getMessage();
                    state.nextDue = clock.instant().plus(backoff(state.consecutiveFailures));
                }
            } finally {
                synchronized (lock) {
                    state.inFlight = false;
                }
            }
            if (state.collection) {
                spawnWorkers(generation); // a mode change may have released members
            }
            if (!clock.instant().isBefore(sliceStarted.plus(workerSlice()))) {
                // Time slice spent. An overloaded device always has work
                // due, so a worker that drained until idle would hold a
                // shared-pool thread forever and starve every device
                // queued behind it. Yield the thread and rejoin the
                // pool queue at the tail, in the background.
                synchronized (lock) {
                    activeWorkers--;
                }
                spawnWorkers(-1);
                return;
            }
        }
    }

    /** One worker's turn on a shared thread: a tick interval, at least a quarter second. */
    private Duration workerSlice() {
        Duration tick = config.tickInterval();
        return tick.compareTo(Duration.ofMillis(250)) > 0 ? tick : Duration.ofMillis(250);
    }

    private static Instant dueAt(State state) {
        return state.nextDue == null ? Instant.MIN : state.nextDue;
    }

    // ---- polling ------------------------------------------------------------

    /** @return true when the resource answered successfully */
    private boolean pollSingle(State state, boolean schedule) {
        String etag;
        synchronized (lock) {
            etag = config.useEtags() ? state.etag : null;
        }
        try {
            RedfishResponse response = client.getResponse(state.uri, etag);
            JsonNode body = response.body();
            if (response.notModified()) {
                synchronized (lock) {
                    body = state.lastBody;
                }
            }
            if (body == null) {
                throw new RedfishException(
                        org.redfishignition.core.transport.ErrorClass.PROTOCOL,
                        "empty body for " + state.uri);
            }
            applySuccess(state, body, response.etag(), response.receivedAt(), schedule);
            return true;
        } catch (RedfishException e) {
            applyFailure(state, e, schedule);
            return false;
        }
    }

    /**
     * One expanded GET, and only that. Every other shape — expansion
     * ignored or refused, the collection endpoint sick while members
     * may be healthy, a member missing from a verified expansion —
     * releases the members as work units for the device's cap of
     * workers (see {@link #individuallyPolled}); no worker ever reads a
     * collection's members serially again.
     */
    private void pollCollection(State collection) {
        String query = features.collectionExpandQuery();
        if (!expandUsable() || query == null) {
            return; // members are the work units; this state is not due
        }
        List<String> wanted;
        synchronized (lock) {
            wanted = collection.memberUris.stream()
                    .filter(uri -> {
                        State state = states.get(uri);
                        return state != null && !state.expandMissed;
                    })
                    .toList();
        }
        if (wanted.isEmpty()) {
            finishCollection(collection, true);
            return;
        }
        JsonNode body;
        try {
            body = client.get(collection.uri + "?" + query);
        } catch (RedfishHttpException e) {
            if (e.status() == 501 || e.status() == 507) {
                expandState = ExpandState.BROKEN;
                LOG.warn("$expand refused with {} by {}; per-resource GETs for the rest of the session",
                        e.status(), client.config().deviceKey());
            } else {
                // The collection endpoint is sick; the members may not be.
                // Read them individually for one backoff, then try the
                // expanded GET again — bounded, never a retry storm.
                synchronized (lock) {
                    collection.consecutiveFailures++;
                    collection.lastError = e.getMessage();
                    collection.perResourceUntil = clock.instant()
                            .plus(backoff(collection.consecutiveFailures));
                    collection.nextDue = collection.perResourceUntil;
                }
                LOG.info("expanded GET of {} failed ({}); members individually until {}",
                        collection.uri, e.getMessage(), collection.perResourceUntil);
            }
            return;
        } catch (RedfishException e) {
            // Transport/auth/TLS: the device itself is the problem.
            // Do not follow a timeout with N more timeouts.
            failCollection(collection, e);
            return;
        }
        Map<String, JsonNode> inlined = inlinedMembers(body);
        if (wanted.stream().noneMatch(inlined::containsKey)) {
            expandState = ExpandState.BROKEN;
            LOG.warn("$expand advertised by {} but silently ignored (members still bare); "
                    + "per-resource GETs for the rest of the session", client.config().deviceKey());
            return; // members are due now, across the whole cap
        }
        if (expandState != ExpandState.VERIFIED) {
            expandState = ExpandState.VERIFIED;
            LOG.info("$expand verified for {}", client.config().deviceKey());
        }
        int missed = 0;
        for (String member : wanted) {
            State state = lookup(member);
            if (state == null) {
                continue;
            }
            JsonNode memberBody = inlined.get(member);
            boolean inFlight;
            synchronized (lock) {
                inFlight = state.inFlight;
            }
            if (inFlight) {
                // An individual GET started before a transient suspension
                // expired is still out; its answer is the one that lands,
                // not two answers racing to overwrite each other.
                continue;
            }
            if (memberBody != null) {
                applySuccess(state, memberBody, null, clock.instant(), false);
            } else {
                // Partial expansion: this member is an individual work
                // unit from here, stickily — a stack that inlines one
                // outlet of 48 must not pin the other 47 to one worker,
                // and re-asking the expansion for it every period only
                // re-learns the same answer. A firmware fix needs a
                // device restart, exactly like a BROKEN verdict.
                synchronized (lock) {
                    state.expandMissed = true;
                    state.nextDue = clock.instant();
                }
                missed++;
            }
        }
        if (missed > 0) {
            LOG.info("$expand on {} did not inline {} of {} members of {}; "
                            + "those members poll individually",
                    client.config().deviceKey(), missed, wanted.size(), collection.uri);
        }
        finishCollection(collection, true);
    }

    /**
     * Members a response actually inlined: an entry with more than the
     * bare {@code @odata.id}. Keyed by declared ID — inside an expanded
     * collection that is the only identity available.
     */
    private Map<String, JsonNode> inlinedMembers(JsonNode collectionBody) {
        Map<String, JsonNode> inlined = new LinkedHashMap<>();
        JsonNode members = collectionBody == null ? null : collectionBody.get("Members");
        if (members != null && members.isArray()) {
            for (JsonNode member : members) {
                String uri = RedfishJson.odataId(member);
                if (uri != null && member.isObject() && member.size() > 1) {
                    try {
                        inlined.put(client.normalizePath(uri), member);
                    } catch (IllegalArgumentException ignored) {
                        // Cross-origin or escaping member URI: not ours to follow.
                    }
                }
            }
        }
        return inlined;
    }

    private State lookup(String uri) {
        synchronized (lock) {
            return states.get(uri);
        }
    }

    private void finishCollection(State collection, boolean ok) {
        synchronized (lock) {
            if (ok) {
                collection.consecutiveFailures = 0;
                collection.lastError = null;
                collection.perResourceUntil = null;
                collection.lastSuccess = clock.instant();
                collection.nextDue = nextCadence(collection);
            } else {
                collection.consecutiveFailures++;
                collection.lastError = "all member polls failed";
                collection.nextDue = clock.instant().plus(backoff(collection.consecutiveFailures));
            }
        }
    }

    private void failCollection(State collection, RedfishException e) {
        List<String> wanted;
        synchronized (lock) {
            wanted = new ArrayList<>(collection.memberUris);
            collection.consecutiveFailures++;
            collection.lastError = e.getMessage();
            collection.nextDue = clock.instant().plus(backoff(collection.consecutiveFailures));
        }
        for (String member : wanted) {
            State state = lookup(member);
            if (state != null) {
                applyFailure(state, e, false);
            }
        }
    }

    private void applySuccess(State state, JsonNode body, String etag, Instant acquiredAt,
                              boolean schedule) {
        ResourceUpdate update;
        List<ResourceListener> listeners;
        synchronized (lock) {
            state.lastBody = body;
            state.lastSuccess = acquiredAt;
            if (etag != null) {
                state.etag = etag;
            }
            state.consecutiveFailures = 0;
            state.lastError = null;
            if (schedule) {
                state.nextDue = nextCadence(state);
            }
            state.lastStatus = PollStatus.GOOD;
            update = new ResourceUpdate(state.uri, body, acquiredAt, PollStatus.GOOD,
                    0, null, clock.instant());
            listeners = listenersOf(state);
        }
        dispatch(listeners, update);
    }

    private void applyFailure(State state, RedfishException e, boolean schedule) {
        ResourceUpdate update;
        List<ResourceListener> listeners;
        Instant now = clock.instant();
        synchronized (lock) {
            state.consecutiveFailures++;
            state.lastError = e.getMessage();
            if (schedule) {
                state.nextDue = now.plus(backoff(state.consecutiveFailures));
            }
            PollStatus status;
            if (e instanceof RedfishHttpException http && http.isNotFound()) {
                status = PollStatus.GONE;
            } else if (state.lastSuccess == null) {
                status = PollStatus.FAILED;
            } else if (now.isAfter(state.lastSuccess.plus(grace(state)))) {
                status = PollStatus.STALE;
            } else {
                status = PollStatus.AGING;
            }
            state.lastStatus = status;
            update = new ResourceUpdate(state.uri, state.lastBody, state.lastSuccess, status,
                    state.consecutiveFailures, state.lastError, now);
            listeners = listenersOf(state);
        }
        dispatch(listeners, update);
    }

    private List<ResourceListener> listenersOf(State state) {
        List<ResourceListener> listeners = new ArrayList<>();
        for (Sub sub : state.subs) {
            if (sub.listener != null && !listeners.contains(sub.listener)) {
                listeners.add(sub.listener);
            }
        }
        return listeners;
    }

    private void dispatch(List<ResourceListener> listeners, ResourceUpdate update) {
        for (ResourceListener listener : listeners) {
            try {
                listener.onUpdate(update);
            } catch (RuntimeException e) {
                LOG.warn("poll listener for {} threw: {}", update.uri(), e.getMessage());
            }
        }
    }

    /**
     * Keep cadence from the scheduled time; never burst to catch up.
     *
     * <p>Phase is kept even when a poll finishes late. The first version
     * scheduled {@code now + period} whenever the next slot was already
     * past, so a resource queued behind the per-device concurrency cap on
     * a 500 ms controller paid the queueing delay <em>and</em> a whole
     * extra period: a 1 s resource effectively polled at about half rate
     * (live gate, Dec 2026). Skipping the missed slots and landing on the
     * next slot in the original phase recovers the asked-for rate as soon
     * as the controller can hold it, without ever firing twice to catch
     * up — the next due time is always strictly in the future.
     */
    private Instant nextCadence(State state) {
        Instant now = clock.instant();
        Instant base = state.nextDue == null ? now : state.nextDue;
        Instant next = base.plus(state.period);
        if (next.isAfter(now)) {
            return next;
        }
        long periodMs = Math.max(1, state.period.toMillis());
        long missed = Duration.between(next, now).toMillis() / periodMs + 1;
        return next.plus(Duration.ofMillis(missed * periodMs));
    }

    /** Overdue enough to mark, well before stale: half a period of slack for queue and tick. */
    private Duration agingAfter(State state) {
        long periodMs = state.period.toMillis();
        return Duration.ofMillis(Math.min(grace(state).toMillis(), periodMs + periodMs / 2));
    }

    private Duration grace(State state) {
        return Duration.ofMillis(Math.round(state.period.toMillis() * config.staleGraceMultiplier()));
    }

    /** Capped exponential backoff with jitter: base, 2x, 4x, ... cap. */
    Duration backoff(int consecutiveFailures) {
        int exponent = Math.min(Math.max(consecutiveFailures - 1, 0), 30);
        double millis = config.backoffBase().toMillis() * Math.pow(2, exponent);
        millis += millis * config.jitterFraction() * config.jitterSupplier().getAsDouble();
        return Duration.ofMillis((long) Math.min(millis, config.backoffCap().toMillis()));
    }

    // ---- diagnostics ----------------------------------------------------------

    /**
     * The plan's demand against the controller's measured answers (see
     * {@link PollLoad}). Computed on demand from live state, so the
     * moment expansion proves broken the fetch units — and the verdict
     * — change with it. Idle is zero units and no overload, whatever
     * latency history says.
     */
    public PollLoad load() {
        int cap = client.config().maxConcurrentRequests();
        double p95 = client.metrics().snapshot().p95LatencyMs();
        int units = 0;
        double asked = 0.0;
        long fastestMs = -1;
        synchronized (lock) {
            Instant now = clock.instant();
            for (State state : states.values()) {
                if (state.subs.isEmpty() || state.period == null) {
                    continue;
                }
                boolean unit = state.collection
                        ? expandUsable() && (state.perResourceUntil == null
                                || !now.isBefore(state.perResourceUntil))
                                && state.memberUris.stream().anyMatch(uri -> {
                                    State member = states.get(uri);
                                    return member != null && !member.expandMissed;
                                })
                        : individuallyPolled(state, now);
                if (!unit) {
                    continue;
                }
                units++;
                asked += 1000.0 / Math.max(1, state.period.toMillis());
                fastestMs = fastestMs < 0 ? state.period.toMillis()
                        : Math.min(fastestMs, state.period.toMillis());
            }
        }
        if (units == 0 || p95 <= 0) {
            return new PollLoad(units, asked, cap, p95, 0.0, 0.0, fastestMs, -1, "");
        }
        double capacity = cap * 1000.0 / p95;
        double demand = asked / capacity;
        long sustainable = Math.round(fastestMs * demand);
        String overload = demand <= 1.0 ? "" : String.format(Locale.ROOT,
                "asked %.1f GET/s (%d fetch units, fastest %d ms) but at p95 %.0f ms "
                        + "and concurrency cap %d this controller serves about %.1f GET/s: "
                        + "periods need x%.1f (fastest %d ms -> about %d ms), fewer "
                        + "subscribed resources, or a higher cap if the controller allows it. "
                        + "Values degrade alike and say so in quality; nothing is dropped "
                        + "silently and the cap is never exceeded to chase the rate",
                asked, units, fastestMs, p95, cap, capacity, demand, fastestMs, sustainable);
        return new PollLoad(units, asked, cap, p95, capacity, demand, fastestMs,
                sustainable, overload);
    }

    public List<ResourceDiagnostics> diagnostics() {
        synchronized (lock) {
            List<ResourceDiagnostics> result = new ArrayList<>();
            for (State state : states.values()) {
                int subscribers = 0;
                for (Sub sub : state.subs) {
                    if (sub.listener != null) {
                        subscribers++;
                    }
                }
                result.add(new ResourceDiagnostics(state.uri, state.period, state.lastSuccess,
                        state.consecutiveFailures, state.lastError, state.nextDue,
                        subscribers, state.collection, state.coveredBy));
            }
            return List.copyOf(result);
        }
    }
}
