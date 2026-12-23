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
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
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
     * workers this tick started finish; resources already in flight are
     * skipped, so a slow controller never queues up behind itself.
     *
     * <p>At most the device concurrency cap of workers is ever submitted,
     * however much is due — a device holds shared-pool threads only for
     * requests it is actually making. Each worker drains due resources
     * oldest-due first, so a device that cannot hold its asked-for rate
     * still serves every resource in turn rather than starving the tail
     * of its own map.
     *
     * <p>The tick also degrades quality on schedule: a resource past its
     * grace whose poll is still waiting (queue, backoff, a hanging
     * controller ahead of it) is delivered STALE here, once, instead of
     * wearing Good with an old timestamp until a poll finally returns.
     * Transitions only, so the shared scheduler never carries poll load.
     */
    public CompletableFuture<Void> tick() {
        Instant now = clock.instant();
        List<Dispatch> stale = new ArrayList<>();
        int workers;
        synchronized (lock) {
            for (State state : states.values()) {
                if (state.collection || state.subs.isEmpty() || state.lastSuccess == null
                        || state.period == null
                        || (state.lastStatus != PollStatus.GOOD
                                && state.lastStatus != PollStatus.AGING)
                        || !now.isAfter(state.lastSuccess.plus(grace(state)))) {
                    continue;
                }
                state.lastStatus = PollStatus.STALE;
                stale.add(new Dispatch(listenersOf(state), new ResourceUpdate(
                        state.uri, state.lastBody, state.lastSuccess, PollStatus.STALE,
                        state.consecutiveFailures,
                        state.lastError != null ? state.lastError : "poll overdue past grace",
                        now)));
            }
            long due = states.values().stream().filter(state -> isDue(state, now)).count();
            int slots = client.config().maxConcurrentRequests() - activeWorkers;
            workers = (int) Math.max(0, Math.min(slots, due));
            activeWorkers += workers;
        }
        stale.forEach(d -> dispatch(d.listeners(), d.update()));
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            futures.add(CompletableFuture.runAsync(this::drainDue, executor));
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }

    private record Dispatch(List<ResourceListener> listeners, ResourceUpdate update) {
    }

    /** Caller holds the lock. */
    private boolean isDue(State state, Instant now) {
        return state.coveredBy == null && !state.subs.isEmpty() && !state.inFlight
                && (state.nextDue == null || !state.nextDue.isAfter(now));
    }

    /**
     * One poll worker: claim the oldest due resource, poll it, repeat
     * until nothing is due. Exiting and giving the slot back happen under
     * the same lock as the claim, so a tick can never see a full cap of
     * workers that have all just left.
     */
    private void drainDue() {
        while (true) {
            State state;
            synchronized (lock) {
                Instant now = clock.instant();
                state = null;
                for (State candidate : states.values()) {
                    if (!isDue(candidate, now)) {
                        continue;
                    }
                    if (state == null || dueAt(candidate).isBefore(dueAt(state))) {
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
        }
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

    private void pollCollection(State collection) {
        String query = features.collectionExpandQuery();
        if (config.useExpand() && query != null && expandState != ExpandState.BROKEN) {
            try {
                JsonNode body = client.get(collection.uri + "?" + query);
                Map<String, JsonNode> inlined = inlinedMembers(body);
                List<String> wanted;
                synchronized (lock) {
                    wanted = new ArrayList<>(collection.memberUris);
                }
                boolean anyInlined = wanted.stream().anyMatch(inlined::containsKey);
                if (anyInlined) {
                    if (expandState != ExpandState.VERIFIED) {
                        expandState = ExpandState.VERIFIED;
                        LOG.info("$expand verified for {}", client.config().deviceKey());
                    }
                    boolean allOk = true;
                    for (String member : wanted) {
                        State state = lookup(member);
                        if (state == null) {
                            continue;
                        }
                        JsonNode memberBody = inlined.get(member);
                        if (memberBody != null) {
                            applySuccess(state, memberBody, null, clock.instant(), false);
                        } else {
                            // Published members the expansion did not carry
                            // still get read, individually.
                            allOk &= pollSingle(state, false);
                        }
                    }
                    finishCollection(collection, allOk);
                    return;
                }
                expandState = ExpandState.BROKEN;
                LOG.warn("$expand advertised by {} but silently ignored (members still bare); "
                        + "per-resource GETs for the rest of the session", client.config().deviceKey());
            } catch (RedfishHttpException e) {
                if (e.status() == 501 || e.status() == 507) {
                    expandState = ExpandState.BROKEN;
                    LOG.warn("$expand refused with {} by {}; per-resource GETs for the rest of the session",
                            e.status(), client.config().deviceKey());
                } else {
                    LOG.info("expanded GET of {} failed ({}); trying members", collection.uri, e.getMessage());
                }
            } catch (RedfishException e) {
                // Transport/auth/TLS: the device itself is the problem.
                // Do not follow a timeout with N more timeouts.
                failCollection(collection, e);
                return;
            }
        }
        boolean anyOk = false;
        List<String> wanted;
        synchronized (lock) {
            wanted = new ArrayList<>(collection.memberUris);
        }
        for (String member : wanted) {
            State state = lookup(member);
            if (state != null) {
                anyOk |= pollSingle(state, false);
            }
        }
        finishCollection(collection, anyOk || wanted.isEmpty());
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
