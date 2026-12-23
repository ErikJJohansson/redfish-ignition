package org.redfishignition.gateway;

import com.inductiveautomation.ignition.gateway.opcua.server.api.Device;
import com.inductiveautomation.ignition.gateway.opcua.server.api.DeviceContext;
import com.inductiveautomation.ignition.gateway.secrets.Plaintext;
import com.inductiveautomation.ignition.gateway.secrets.Secret;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.core.Reference;
import org.eclipse.milo.opcua.sdk.server.AddressSpace;
import org.eclipse.milo.opcua.sdk.server.ManagedAddressSpaceWithLifecycle;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.nodes.UaFolderNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UInteger;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.WriteValue;
import org.redfishignition.core.discovery.DiscoveredPower;
import org.redfishignition.core.discovery.DiscoveredService;
import org.redfishignition.core.discovery.PowerDiscovery;
import org.redfishignition.core.discovery.ProtocolFeatures;
import org.redfishignition.core.discovery.ServiceDiscovery;
import org.redfishignition.core.model.BrowseTree;
import org.redfishignition.core.model.CduModelBuilder;
import org.redfishignition.core.model.ModelConfig;
import org.redfishignition.core.model.OnDemandReader;
import org.redfishignition.core.model.PowerModelBuilder;
import org.redfishignition.core.model.PowerWrites;
import org.redfishignition.core.model.Quality;
import org.redfishignition.core.model.RawPath;
import org.redfishignition.core.model.SetpointWriter;
import org.redfishignition.core.model.TagNode;
import org.redfishignition.core.model.TagPoller;
import org.redfishignition.core.model.TagValue;
import org.redfishignition.core.poll.PollConfig;
import org.redfishignition.core.poll.PollEngine;
import org.redfishignition.core.poll.EmptyTreeRetry;
import org.redfishignition.core.poll.RediscoveryGate;
import org.redfishignition.core.transport.AuthMode;
import org.redfishignition.core.transport.ClientConfig;
import org.redfishignition.core.transport.Credentials;
import org.redfishignition.core.transport.ErrorClass;
import org.redfishignition.core.transport.RedfishAuthException;
import org.redfishignition.core.transport.RedfishClient;
import org.redfishignition.core.transport.RedfishException;
import org.redfishignition.core.transport.RedfishJson;
import org.redfishignition.core.transport.RequestMetrics;
import org.redfishignition.core.transport.TlsMode;
import org.redfishignition.core.transport.TlsPinMismatchException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One Redfish service as an Ignition device: a Milo address space whose
 * nodes are core's curated tree, whose subscriptions compile into core's
 * coalescing poll plan, and whose writes are core's allowlisted setpoints.
 * Thin on purpose (docs/DESIGN.md section 2) — every protocol opinion
 * lives in redfish-core; this class owns lifecycle, nodes, and translation
 * at the boundary.
 *
 * <p>Shape of a device's life:
 * <ol>
 *   <li>Startup creates the root and {@code Diagnostics/Driver/} nodes
 *       immediately, then discovers on the shared I/O pool. A gateway
 *       starting fifty devices must not serialize fifty embedded
 *       controllers' discovery walks, and a faulted device must still be
 *       browsable enough to say why.</li>
 *   <li>Discovery by links, once. The curated tree becomes nodes;
 *       subscriptions the platform already holds (tags from before a
 *       restart) compile into one poll plan. A transport fault retries on
 *       the configured interval; an auth failure or a TLS pin mismatch
 *       does <b>not</b> retry — credential loops trip lockouts, and a
 *       changed certificate needs an operator, not persistence.</li>
 *   <li>Subscription changes are debounced and recompiled whole: core's
 *       plan is the unit of coalescing, so the bridge never patches it tag
 *       by tag. Sampling intervals map to poll periods clamped at the scan
 *       floor; the engine reports the effective rates.</li>
 *   <li>Values push to nodes and monitored items with core's quality and
 *       acquisition timestamp. A subscribed node reads its last polled
 *       value; an unsubscribed curated or Raw/ node reads the device once,
 *       coalesced by resource and held to the scan floor in core, so a
 *       read loop cannot hammer the controller. {@code maxAge} 0 asks for
 *       a fresh fetch even when subscribed (the floor still holds).</li>
 *   <li>A 404 on a known resource triggers auto re-discovery, debounced
 *       and rate-limited by core's gate: the tree is reconciled (moved
 *       equipment re-browses, vanished tags leave browse and read unknown
 *       by name), subscriptions recompile whole, and a failed attempt
 *       keeps the old tree rather than faulting a working device.</li>
 * </ol>
 *
 * <p>{@code Raw/} tags are subscription-only: browse never enumerates them
 * (DESIGN section 5). A node is materialised unbrowsed on first
 * subscription, because the live gateway refused a nodeless monitored
 * item Bad_NodeIdUnknown; the manually addressed subscription then joins
 * the same coalescing plan and pushes like any other tag.
 */
public final class RedfishDevice extends ManagedAddressSpaceWithLifecycle implements Device {

    private static final Logger LOG = LoggerFactory.getLogger(RedfishDevice.class);

    private enum State {STARTING, DISCOVERING, CONNECTED, FAULTED, STOPPED}

    private final DeviceContext context;
    private final RedfishDeviceConfig config;
    private final RedfishDeviceKind kind;
    private final String name;
    private final RedfishRuntime runtime = RedfishRuntime.shared();
    private final Object lock = new Object();

    private DeviceSettings settings;
    private String configError;
    private FileFingerprintStore pinStore;
    private Secret<?> gatewaySecret;

    private volatile State state = State.STARTING;
    private volatile String lastError = "";
    private volatile String lastWriteResult = "";
    private volatile boolean rediscoveryNeeded;
    private volatile String lastRediscovery = "";
    private final RediscoveryGate rediscoveryGate = new RediscoveryGate();
    private EmptyTreeRetry emptyTreeRetry; // built with settings, in ensureClientAndEngine
    private volatile String emptyTreeRetryState = "";
    private final AtomicBoolean discoveryInFlight = new AtomicBoolean();
    private volatile boolean stopped;

    private RedfishClient client;
    private PollEngine engine;
    private volatile DiscoveryState discovered;

    /**
     * What the last discovery found, in the shape the runtime and the
     * diagnostics actually need — one record for both device types, so the
     * status line, the empty-tree retry and the diagnostics tags cannot
     * drift apart per type. The typed core results stay in core.
     */
    private record DiscoveryState(int units, boolean hasEquipment, String outcomeDetail,
                                  List<String> warnings, Instant discoveredAt,
                                  String firmware, String unclaimed) {
    }
    private volatile BrowseTree tree;
    private SetpointWriter writer;
    private OnDemandReader onDemand;
    private TagPoller.Handle plan;
    private final Set<String> installedTagPaths = new HashSet<>();
    private final Set<String> installedFolderPaths = new HashSet<>();

    private UaFolderNode rootNode;
    private final Map<String, UaFolderNode> folders = new LinkedHashMap<>();
    private final Map<String, UaVariableNode> variables = new ConcurrentHashMap<>();
    private final Map<DataItem, String> itemPaths = new IdentityHashMap<>();
    private volatile Map<String, Set<DataItem>> itemsByPath = Map.of();
    private ScheduledFuture<?> diagnosticsTicker;
    private ScheduledFuture<?> pendingRecompile;
    private ScheduledFuture<?> pendingRetry;
    private ScheduledFuture<?> pendingRediscovery;
    private ScheduledFuture<?> pendingEmptyTreeRetry;

    public RedfishDevice(DeviceContext context, RedfishDeviceConfig config) {
        this(context, config, RedfishDeviceKind.COOLING);
    }

    RedfishDevice(DeviceContext context, RedfishDeviceConfig config, RedfishDeviceKind kind) {
        super(context.getServer());
        this.context = context;
        this.config = config;
        this.kind = kind;
        this.name = context.getName();
        try {
            this.settings = DeviceSettings.of(config);
        } catch (IllegalArgumentException e) {
            // A hand-written config the form would have refused. The device
            // still starts far enough to browse its diagnostics and say why.
            this.configError = e.getMessage();
            this.state = State.FAULTED;
            this.lastError = "configuration: " + e.getMessage();
        }
        getLifecycleManager().addStartupTask(this::onStartup);
        getLifecycleManager().addShutdownTask(this::onShutdown);
    }

    // ---- lifecycle --------------------------------------------------------

    private void onStartup() {
        rootNode = new UaFolderNode(getNodeContext(), context.getDeviceNodeId(),
                context.qualifiedName("[" + name + "]"),
                new LocalizedText("[" + name + "]"));
        rootNode.setDescription(new LocalizedText(kind == RedfishDeviceKind.POWER
                ? "Redfish rack-power device (PDU / transfer switch). Curated metering tags, "
                        + "coalesced polling, read-only: switching is deferred."
                : "Redfish liquid-cooling device. Curated tags, coalesced polling, read-only by default."));
        getNodeManager().addNode(rootNode);
        rootNode.addReference(new Reference(rootNode.getNodeId(), NodeIds.Organizes,
                context.getRootNodeId().expanded(), Reference.Direction.INVERSE));

        for (DriverDiagnostics.DiagTag tag : DriverDiagnostics.TAGS) {
            addVariable(tag.path(), UaTranslation.dataType(tag.type()), tag.description(), false);
        }

        // Tags the platform already holds for this device (a restart, a
        // reconfigure). They wait, pending, until discovery gives them a tree.
        synchronized (lock) {
            for (DataItem item : context.getSubscriptionModel().getDataItems(name)) {
                remember(item);
            }
        }

        RedfishDeviceRegistry.register(name, this);
        diagnosticsTicker = runtime.scheduler().scheduleAtFixedRate(
                this::updateDiagnosticsQuietly, 0, 1, TimeUnit.SECONDS);

        if (settings == null) {
            LOG.error("Redfish device {} not started: {}", name, lastError);
            updateDiagnosticsQuietly();
            return;
        }
        runtime.io().execute(this::discoverOnce);
    }

    private void onShutdown() {
        stopped = true;
        state = State.STOPPED;
        if (diagnosticsTicker != null) {
            diagnosticsTicker.cancel(false);
        }
        synchronized (lock) {
            if (pendingRecompile != null) {
                pendingRecompile.cancel(false);
            }
            if (pendingRetry != null) {
                pendingRetry.cancel(false);
            }
            if (pendingRediscovery != null) {
                pendingRediscovery.cancel(false);
            }
            if (pendingEmptyTreeRetry != null) {
                pendingEmptyTreeRetry.cancel(false);
            }
            rediscoveryGate.cancelScheduled();
            RedfishDeviceRegistry.unregister(name, this);
            if (plan != null) {
                plan.close();
                plan = null;
            }
            DataValue shutdown = UaTranslation.bad(StatusCodes.Bad_Shutdown, Instant.now());
            itemPaths.keySet().forEach(item -> item.setValue(shutdown));
            itemPaths.clear();
            itemsByPath = Map.of();
        }
        if (engine != null) {
            engine.close();
        }
        if (client != null) {
            // DELETEs the session, best effort. Sessions are finite on
            // embedded controllers; leaking one per restart locks the
            // driver out of its own device.
            client.close();
        }
    }

    @Override
    public String getStatus() {
        return switch (state) {
            case STARTING -> "Starting";
            case DISCOVERING -> "Discovering " + settings.baseUri();
            case CONNECTED -> {
                DiscoveryState service = discovered;
                if (service != null && !service.hasEquipment()) {
                    yield "Connected - no " + kind.equipmentNoun() + " equipment published";
                }
                String degraded = allResourcesFailing(
                        engine == null ? List.of() : engine.diagnostics());
                if (degraded != null) {
                    yield degraded;
                }
                yield "Connected - " + (service == null ? 0 : service.units())
                        + " unit(s), " + (tree == null ? 0 : tree.tags().size()) + " tags";
            }
            case FAULTED -> "Faulted - " + lastError;
            case STOPPED -> "Stopped";
        };
    }

    /**
     * Discovery state is not liveness. Live gate Dec 22: a mid-poll
     * certificate rotation put all 5 polled resources into TLS backoff,
     * tags Bad, yet Status still said "Connected" with an empty LastError
     * (the mismatch was named only per-resource). When every polled
     * resource is failing, the device status says so and names the first
     * error; partial failures stay Connected (ResourcesInBackoff and the
     * per-resource table carry those).
     */
    static String allResourcesFailing(List<PollEngine.ResourceDiagnostics> resources) {
        if (resources.isEmpty()
                || resources.stream().anyMatch(d -> d.consecutiveFailures() == 0)) {
            return null;
        }
        String error = resources.stream()
                .map(PollEngine.ResourceDiagnostics::lastError)
                .filter(e -> e != null && !e.isBlank())
                .findFirst().orElse("unknown error");
        return "Degraded - all " + resources.size() + " polled resources failing: " + error;
    }

    boolean healthy() {
        return state == State.CONNECTED
                && allResourcesFailing(engine == null ? List.of() : engine.diagnostics()) == null;
    }

    // ---- discovery --------------------------------------------------------

    private void discoverOnce() {
        if (stopped || settings == null || !discoveryInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            state = State.DISCOVERING;
            ensureClientAndEngine();
            DiscoveryState service = fetchAndInstall();
            BrowseTree built = tree;
            state = State.CONNECTED;
            lastError = "";
            if (!service.hasEquipment()) {
                LOG.warn("Redfish device {}: {} ({})", name,
                        service.outcomeDetail(), settings.baseUri());
            } else {
                LOG.info("Redfish device {} connected to {}: {} unit(s), {} tags, $expand {}",
                        name, settings.baseUri(), service.units(), built.tags().size(),
                        engine.expandState());
            }
            recompileNow();
            noteTreeShape(service);
            updateDiagnosticsQuietly();
        } catch (TlsPinMismatchException e) {
            // No retry: the certificate changed, and only an operator can
            // say whether that was a rotation or something else.
            fault("TLS pin mismatch: pinned " + e.expectedFingerprint() + ", service presented "
                    + e.observedFingerprint() + ". If the certificate legitimately rotated, re-pin "
                    + "explicitly (Pinned mode with the new fingerprint, or remove "
                    + (pinStore == null ? "the pin file" : pinStore.file()) + " and restart)", false);
        } catch (RedfishAuthException e) {
            // No retry: one re-authentication already happened in core, and
            // credential loops are how monitoring accounts get locked out.
            fault("authentication failed: " + e.getMessage()
                    + ". Fix the account or secret, then restart the device", false);
        } catch (RedfishException e) {
            fault(e.getMessage(), true);
        } catch (LinkageError e) {
            // A missing/conflicting library will not fix itself in 30 s,
            // and an uncaught Error left the device silently DISCOVERING
            // on the first live gate. Fault by name, no retry loop.
            fault("discovery failed, library linkage: " + e, false);
            LOG.warn("Redfish device {} discovery linkage failure", name, e);
        } catch (RuntimeException e) {
            fault("discovery failed: " + e.getMessage(), true);
            LOG.warn("Redfish device {} discovery failed", name, e);
        } finally {
            discoveryInFlight.set(false);
        }
    }

    /**
     * Discover by links and install the result whole. Shared by first
     * discovery and auto re-discovery so the two can never drift; the
     * callers differ only in what a failure means.
     */
    private DiscoveryState fetchAndInstall() throws RedfishException {
        ModelConfig model = ModelConfig.defaults()
                // Power never sees the cooling writes flag: its config has no
                // such field, and this line would refuse it anyway (D-24).
                .withWritesEnabled(kind == RedfishDeviceKind.COOLING
                        && settings.writesEnabled())
                .withServiceRootPath(settings.serviceRoot());
        DiscoveryState state;
        BrowseTree built;
        ProtocolFeatures features;
        if (kind == RedfishDeviceKind.POWER) {
            DiscoveredPower service = new PowerDiscovery(client).discover();
            built = PowerModelBuilder.build(service, model);
            features = service.protocolFeatures();
            state = new DiscoveryState(service.units().size(), service.hasPowerEquipment(),
                    service.outcomeDetail(), service.warnings(), service.discoveredAt(),
                    firmwareSummary(service.units().stream().map(u -> u.unit()).toList()),
                    String.join(", ", service.unclaimedCollections()));
        } else {
            DiscoveredService service = new ServiceDiscovery(client).discover();
            built = CduModelBuilder.build(service, model);
            features = service.protocolFeatures();
            state = new DiscoveryState(service.units().size(), service.hasCoolingEquipment(),
                    service.outcomeDetail(), service.warnings(), service.discoveredAt(),
                    firmwareSummary(service.units().stream().map(u -> u.unit()).toList()),
                    "");
        }
        synchronized (lock) {
            discovered = state;
            tree = built;
            // No writer exists on a power device, not a writer that says no:
            // the refusal lives in writeOne, by name, before any of this.
            writer = kind == RedfishDeviceKind.COOLING
                    ? new SetpointWriter(client, built) : null;
            installTree(built);
        }
        if (onDemand != null) {
            onDemand.invalidate();
        }
        engine.setProtocolFeatures(features);
        engine.start(runtime.scheduler());
        return state;
    }

    /**
     * A known resource 404ed. The gate decides whether and when; this
     * only schedules. Absorbed 404s (burst, already running, cooldown)
     * schedule nothing.
     */
    private void noteResourceGone() {
        rediscoveryNeeded = true;
        rediscoveryGate.noteGone(Instant.now()).ifPresent(delay -> {
            synchronized (lock) {
                if (stopped) {
                    rediscoveryGate.cancelScheduled();
                    return;
                }
                pendingRediscovery = runtime.scheduler().schedule(
                        () -> runtime.io().execute(this::rediscover),
                        delay.toMillis(), TimeUnit.MILLISECONDS);
            }
            LOG.info("Redfish device {}: a discovered resource answered 404; "
                    + "auto re-discovery in {} ms", name, delay.toMillis());
        });
    }

    /**
     * Auto re-discovery. Success reconciles the tree and recompiles
     * subscriptions whole; failure keeps the old tree and the connected
     * state — a controller that 404ed one pump and then timed out a
     * discovery walk is still serving every other tag, and faulting the
     * device would take those down for nothing. The next 404 after the
     * gate's cooldown tries again. Auth and TLS-pin failures are named
     * and not retried inside the attempt (core already re-authenticated
     * once); the cooldown still bounds how often a 404 can re-trigger.
     */
    private void rediscover() {
        if (stopped || settings == null || !rediscoveryGate.beginAttempt(Instant.now())) {
            return;
        }
        if (!discoveryInFlight.compareAndSet(false, true)) {
            rediscoveryGate.attemptFinished();
            return;
        }
        try {
            BrowseTree before = tree;
            DiscoveryState service = fetchAndInstall();
            BrowseTree after = tree;
            rediscoveryNeeded = false;
            lastError = "";
            lastRediscovery = Instant.now() + " ok: " + service.units()
                    + " unit(s), " + (before == null ? 0 : before.tags().size()) + " -> "
                    + after.tags().size() + " tags";
            LOG.info("Redfish device {} auto re-discovery: {}", name, lastRediscovery);
            recompileNow();
            noteTreeShape(service);
        } catch (RedfishException | RuntimeException e) {
            lastRediscovery = Instant.now() + " failed, old tree kept: " + e.getMessage();
            lastError = "auto re-discovery failed (old tree kept): " + e.getMessage();
            LOG.warn("Redfish device {} {}", name, lastRediscovery);
        } finally {
            discoveryInFlight.set(false);
            rediscoveryGate.attemptFinished();
            updateDiagnosticsQuietly();
        }
    }

    /**
     * Empty is a state with a timer, not a verdict. A tree with no units
     * polls nothing, so the 404 gate can never fire and the equipment's
     * return would go unnoticed until a restart (live gate, Dec 2026).
     * A populated tree cancels any pending retry and forgets the backoff.
     */
    private void noteTreeShape(DiscoveryState service) {
        if (service.units() == 0) {
            rediscoveryNeeded = true;
            scheduleEmptyTreeRetry();
        } else {
            emptyTreeRetry.notePopulated();
            emptyTreeRetryState = "";
            synchronized (lock) {
                if (pendingEmptyTreeRetry != null) {
                    pendingEmptyTreeRetry.cancel(false);
                    pendingEmptyTreeRetry = null;
                }
            }
        }
    }

    private void scheduleEmptyTreeRetry() {
        Duration delay;
        synchronized (lock) {
            if (stopped || pendingEmptyTreeRetry != null) {
                return;
            }
            delay = emptyTreeRetry.noteEmptyOrFailed();
            emptyTreeRetryState = "no " + kind.noun() + " units; re-discovery attempt "
                    + (emptyTreeRetry.attempts() + 1) + " in " + delay.toSeconds()
                    + " s (bounded backoff, cap 15 min)";
            pendingEmptyTreeRetry = runtime.scheduler().schedule(() -> {
                synchronized (lock) {
                    pendingEmptyTreeRetry = null;
                }
                runtime.io().execute(this::retryEmptyTree);
            }, delay.toMillis(), TimeUnit.MILLISECONDS);
        }
        LOG.info("Redfish device {}: {}", name, emptyTreeRetryState);
    }

    private void retryEmptyTree() {
        if (stopped || settings == null
                || !discoveryInFlight.compareAndSet(false, true)) {
            // A 404 discovery got there first; its result re-notes the shape.
            return;
        }
        emptyTreeRetry.attemptStarted();
        try {
            BrowseTree before = tree;
            DiscoveryState service = fetchAndInstall();
            lastRediscovery = Instant.now() + " empty-tree retry: " + service.units()
                    + " unit(s), " + (before == null ? 0 : before.tags().size()) + " -> "
                    + tree.tags().size() + " tags";
            LOG.info("Redfish device {} {}", name, lastRediscovery);
            if (service.units() != 0) {
                rediscoveryNeeded = false;
                lastError = "";
            }
            recompileNow();
            noteTreeShape(service);
        } catch (TlsPinMismatchException | RedfishAuthException e) {
            // D-17, same as first discovery: no credential or certificate loop.
            emptyTreeRetryState = "stopped: " + e.getMessage()
                    + " - fix the cause, then restart the device";
            lastError = "empty-tree re-discovery stopped: " + e.getMessage();
            LOG.warn("Redfish device {} {}", name, lastError);
        } catch (RedfishException | RuntimeException e) {
            lastRediscovery = Instant.now() + " empty-tree retry failed, old tree kept: "
                    + e.getMessage();
            lastError = "empty-tree re-discovery failed (will retry): " + e.getMessage();
            LOG.warn("Redfish device {} {}", name, lastRediscovery);
            scheduleEmptyTreeRetry();
        } finally {
            discoveryInFlight.set(false);
            updateDiagnosticsQuietly();
        }
    }

    private void fault(String message, boolean retry) {
        state = State.FAULTED;
        lastError = message == null ? "unknown fault" : message;
        LOG.warn("Redfish device {} faulted: {}", name, lastError);
        DataValue bad = UaTranslation.bad(StatusCodes.Bad_NoCommunication, Instant.now());
        synchronized (lock) {
            itemPaths.forEach((item, path) -> {
                if (!DriverDiagnostics.isDriverDiagnostic(path)) {
                    item.setValue(bad);
                }
            });
            if (retry && !stopped && settings != null) {
                pendingRetry = runtime.scheduler().schedule(
                        () -> runtime.io().execute(this::discoverOnce),
                        settings.discoveryRetry().toSeconds(), TimeUnit.SECONDS);
            }
        }
        updateDiagnosticsQuietly();
    }

    private void ensureClientAndEngine() {
        if (client != null) {
            return;
        }
        Path folder = context.getDeviceFolderPath();
        pinStore = new FileFingerprintStore(folder == null ? Path.of(".") : folder);
        ClientConfig.Builder builder = ClientConfig.builder(settings.baseUri())
                .serviceRootPath(settings.serviceRoot())
                .deviceKey(name)
                .authMode(settings.authMode())
                .tlsMode(settings.tlsMode())
                .fingerprintStore(pinStore)
                .pinnedFingerprint(settings.pinnedFingerprint())
                .firstUseCallback(fingerprint -> LOG.info(
                        "Redfish device {}: first connection, pinned TLS fingerprint {} "
                                + "- confirm it out of band", name, fingerprint))
                .allowPlainHttp(settings.allowPlainHttp())
                .connectTimeout(settings.connectTimeout())
                .requestTimeout(settings.requestTimeout())
                .maxConcurrentRequests(settings.concurrency());
        if (settings.authMode() != AuthMode.NONE) {
            builder.credentials(new Credentials(settings.username(), this::readSecret));
        }
        client = new RedfishClient(builder.build());
        engine = new PollEngine(client, runtime.io(), ProtocolFeatures.NONE,
                PollConfig.builder()
                        .scanFloor(settings.scanFloor())
                        .useExpand(settings.useExpand())
                        .build());
        onDemand = new OnDemandReader(client, runtime.io(), settings.scanFloor());
        emptyTreeRetry = new EmptyTreeRetry(settings.discoveryRetry());
    }

    /**
     * The password, fetched from the gateway secret each time core asks —
     * referenced secrets rotate, and a cached copy is a stale copy. Never
     * logged, never held longer than the request that needs it.
     */
    private String readSecret() {
        var secretConfig = config == null || config.security() == null
                ? null : config.security().password();
        if (secretConfig == null) {
            return "";
        }
        if (gatewaySecret == null) {
            gatewaySecret = Secret.create(context.getGatewayContext(), secretConfig);
        }
        try (Plaintext plaintext = gatewaySecret.getPlaintext()) {
            String value = plaintext.getAsString();
            return value == null ? "" : value;
        } catch (Exception e) {
            throw new IllegalStateException("gateway secret for device " + name
                    + " could not be read: " + e.getMessage(), e);
        }
    }

    // ---- browse tree ------------------------------------------------------

    /**
     * Install a discovered tree, reconciling against the last one.
     * Caller holds the lock. New tags appear, surviving tags keep their
     * nodes (and last values) with refreshed description/access, vanished
     * curated tags and empty curated folders leave browse — a firmware
     * update that moved a pump must not leave a ghost pump browsable.
     * Diagnostics and manually addressed Raw/ nodes are never touched;
     * subscribed tags that vanished are answered Bad_NodeIdUnknown by the
     * recompile that follows, by name.
     */
    private void installTree(BrowseTree built) {
        Set<String> newTags = new HashSet<>();
        Set<String> newFolders = new HashSet<>();
        for (BrowseTree.Folder folder : built.folders()) {
            newFolders.add(folder.path());
            UaFolderNode node = folder(folder.path());
            if (folder.description() != null) {
                node.setDescription(new LocalizedText(folder.description()));
            }
        }
        for (TagNode tag : built.tags()) {
            newTags.add(tag.path());
            UaVariableNode existing = variables.get(tag.path());
            if (existing == null) {
                addVariable(tag.path(), UaTranslation.dataType(tag.type()),
                        UaTranslation.describe(tag), tag.writable());
            } else if (installedTagPaths.contains(tag.path())) {
                existing.setDescription(new LocalizedText(UaTranslation.describe(tag)));
                existing.setDataType(UaTranslation.dataType(tag.type()));
                Set<AccessLevel> access = UaTranslation.accessLevel(tag.writable());
                existing.setAccessLevel(AccessLevel.toValue(access));
                existing.setUserAccessLevel(AccessLevel.toValue(access));
            }
            // else: a diagnostics node was here first; core never collides
        }
        for (String gone : installedTagPaths) {
            if (!newTags.contains(gone)) {
                UaVariableNode node = variables.remove(gone);
                if (node != null) {
                    node.delete();
                }
            }
        }
        // Deepest first, so a parent is never deleted under a child.
        installedFolderPaths.stream()
                .filter(path -> !newFolders.contains(path)
                        && !path.equals("Diagnostics") && !path.startsWith("Diagnostics/Driver"))
                .sorted((a, b) -> Integer.compare(b.length(), a.length()))
                .forEach(path -> {
                    UaFolderNode node = folders.remove(path);
                    if (node != null) {
                        node.delete();
                    }
                });
        installedTagPaths.clear();
        installedTagPaths.addAll(newTags);
        installedFolderPaths.clear();
        installedFolderPaths.addAll(newFolders);
    }

    private UaFolderNode folder(String path) {
        if (path == null || path.isEmpty()) {
            return rootNode;
        }
        UaFolderNode existing = folders.get(path);
        if (existing != null) {
            return existing;
        }
        UaFolderNode node = new UaFolderNode(getNodeContext(), context.nodeId(path),
                context.qualifiedName(NodePaths.name(path)),
                new LocalizedText(NodePaths.name(path)));
        getNodeManager().addNode(node);
        folders.put(path, node);
        folder(NodePaths.parent(path)).addOrganizes(node);
        return node;
    }

    private UaVariableNode addVariable(String path, org.eclipse.milo.opcua.stack.core.types.builtin.NodeId type,
                                       String description, boolean writable) {
        Set<AccessLevel> access = UaTranslation.accessLevel(writable);
        double floorMs = settings == null ? DeviceSettings.DEFAULT_SCAN_FLOOR_MS
                : settings.scanFloor().toMillis();
        UaVariableNode node = UaVariableNode.build(getNodeContext(), b -> b
                .setNodeId(context.nodeId(path))
                .setBrowseName(context.qualifiedName(NodePaths.name(path)))
                .setDisplayName(new LocalizedText(NodePaths.name(path)))
                .setDescription(new LocalizedText(description == null ? "" : description))
                .setDataType(type)
                .setTypeDefinition(NodeIds.BaseDataVariableType)
                .setAccessLevel(access)
                .setUserAccessLevel(access)
                .setMinimumSamplingInterval(floorMs)
                .setValue(UaTranslation.bad(StatusCodes.Bad_WaitingForInitialData, Instant.now()))
                .build());
        getNodeManager().addNode(node);
        variables.put(path, node);
        folder(NodePaths.parent(path)).addOrganizes(node);
        return node;
    }

    // ---- subscriptions ----------------------------------------------------

    /**
     * Raw/ nodes are materialised on first subscription, unorganized so
     * browse still never enumerates them. The first live gate proved a
     * nodeless monitored item is refused Bad_NodeIdUnknown before
     * onDataItemsCreated ever runs, so "no node behind it" does not
     * survive contact with the platform; an unbrowsed node does.
     */
    @Override
    public AddressSpace.RevisedDataItemParameters onCreateDataItem(
            ReadValueId readValueId, Double samplingInterval, UInteger queueSize) {
        NodePaths.pathOf(name, readValueId.getNodeId().getIdentifier())
                .filter(RawPath::isRaw)
                .ifPresent(this::ensureRawNode);
        return new AddressSpace.RevisedDataItemParameters(samplingInterval, queueSize);
    }

    /** Materialised Raw/ nodes per device; an OPC client must not mint nodes forever. */
    private static final int MAX_RAW_NODES = 1024;

    private void ensureRawNode(String path) {
        if (variables.containsKey(path)) {
            return;
        }
        // Validate before minting anything: a refused path gets no node.
        // Before discovery there is no tree to validate against, and no
        // Raw/ read can be answered either, so nothing is materialised.
        BrowseTree current = tree;
        if (current == null) {
            return;
        }
        try {
            RawPath.parse(path, current.config().serviceRootPath());
        } catch (IllegalArgumentException e) {
            return;
        }
        synchronized (lock) {
            if (variables.containsKey(path)) {
                return;
            }
            long rawNodes = variables.keySet().stream().filter(RawPath::isRaw).count();
            if (rawNodes >= MAX_RAW_NODES) {
                LOG.warn("Redfish device {}: Raw/ node cap {} reached; refusing {}",
                        name, MAX_RAW_NODES, path);
                return;
            }
            Set<AccessLevel> access = UaTranslation.accessLevel(false);
            UaVariableNode node = UaVariableNode.build(getNodeContext(), b -> b
                    .setNodeId(context.nodeId(path))
                    .setBrowseName(context.qualifiedName(NodePaths.name(path)))
                    .setDisplayName(new LocalizedText(NodePaths.name(path)))
                    .setDescription(new LocalizedText("Manually addressed Raw/ tag, read-only."))
                    .setDataType(NodeIds.BaseDataType)
                    .setTypeDefinition(NodeIds.BaseDataVariableType)
                    .setAccessLevel(access)
                    .setUserAccessLevel(access)
                    .setMinimumSamplingInterval(settings == null ? 1000.0
                            : (double) settings.scanFloor().toMillis())
                    .setValue(UaTranslation.bad(StatusCodes.Bad_WaitingForInitialData, Instant.now()))
                    .build());
            getNodeManager().addNode(node);
            variables.put(path, node);
        }
    }

    @Override
    public void onDataItemsCreated(List<DataItem> dataItems) {
        synchronized (lock) {
            dataItems.forEach(this::remember);
        }
        scheduleRecompile();
    }

    @Override
    public void onDataItemsModified(List<DataItem> dataItems) {
        synchronized (lock) {
            dataItems.forEach(this::remember);
        }
        scheduleRecompile();
    }

    @Override
    public void onDataItemsDeleted(List<DataItem> dataItems) {
        synchronized (lock) {
            dataItems.forEach(itemPaths::remove);
        }
        scheduleRecompile();
    }

    @Override
    public void onMonitoringModeChanged(List<MonitoredItem> monitoredItems) {
        scheduleRecompile();
    }

    private void remember(DataItem item) {
        if (!AttributeId.Value.isEqual(item.getReadValueId().getAttributeId())) {
            return; // value subscriptions are the driver's job; the rest is the node model's
        }
        NodePaths.pathOf(name, item.getReadValueId().getNodeId().getIdentifier())
                .ifPresent(path -> itemPaths.put(item, path));
    }

    private void scheduleRecompile() {
        synchronized (lock) {
            if (stopped || pendingRecompile != null) {
                return;
            }
            // Tag creation arrives in bursts. One plan per burst, not one
            // per tag, and no refetch storm against the controller.
            pendingRecompile = runtime.scheduler().schedule(() -> {
                synchronized (lock) {
                    pendingRecompile = null;
                }
                recompileNow();
            }, 250, TimeUnit.MILLISECONDS);
        }
    }

    private void recompileNow() {
        BrowseTree current = tree;
        synchronized (lock) {
            Map<String, Set<DataItem>> byPath = new LinkedHashMap<>();
            itemPaths.forEach((item, path) ->
                    byPath.computeIfAbsent(path, k -> new LinkedHashSet<>()).add(item));
            itemsByPath = byPath;
            if (current == null || engine == null) {
                return; // pending: discovery will compile what is waiting
            }
            Map<String, Duration> interests = new LinkedHashMap<>();
            Instant now = Instant.now();
            itemPaths.forEach((item, path) -> {
                if (!item.isSamplingEnabled() || DriverDiagnostics.isDriverDiagnostic(path)) {
                    return;
                }
                if (RawPath.isRaw(path)) {
                    try {
                        RawPath.parse(path, current.config().serviceRootPath());
                    } catch (IllegalArgumentException e) {
                        item.setValue(UaTranslation.bad(StatusCodes.Bad_NodeIdInvalid, now));
                        lastError = "refused raw path: " + e.getMessage();
                        return;
                    }
                } else if (current.tag(path).isEmpty()) {
                    // A tag for equipment this service does not publish.
                    // Bad by name, not silently dropped from the plan.
                    item.setValue(UaTranslation.bad(StatusCodes.Bad_NodeIdUnknown, now));
                    return;
                }
                Duration period = UaTranslation.requestedPeriod(item.getSamplingInterval(), settings.scanFloor());
                interests.merge(path, period, (a, b) -> a.compareTo(b) <= 0 ? a : b);
            });
            if (plan != null) {
                plan.close();
                plan = null;
            }
            if (!interests.isEmpty()) {
                try {
                    plan = TagPoller.subscribe(engine, current, interests, this::onCoreValues);
                } catch (RuntimeException e) {
                    lastError = "poll plan refused: " + e.getMessage();
                    LOG.warn("Redfish device {}: {}", name, lastError);
                }
            }
        }
        updateDiagnosticsQuietly();
    }

    private void onCoreValues(List<TagValue> values) {
        Map<String, Set<DataItem>> items = itemsByPath;
        for (TagValue value : values) {
            if (value.quality().reason() == Quality.Reason.GONE) {
                noteResourceGone();
            }
            DataValue data = UaTranslation.dataValue(value);
            UaVariableNode node = variables.get(value.path());
            if (node != null) {
                node.setValue(data);
            }
            Set<DataItem> subscribed = items.get(value.path());
            if (subscribed != null) {
                subscribed.forEach(item -> item.setValue(data));
            }
        }
    }


    /**
     * A Raw/ read materialises the unbrowsed node, so a subscription
     * created after it has a node to attach to. Live gate, Dec 2026:
     * the platform refuses a monitored item for a NodeId with no node
     * (Bad_NodeIdUnknown) and does not consult onCreateDataItem first,
     * so read-then-subscribe is the external-client path that exists.
     * Whether Ignition internal tags deliver nodeless items remains
     * open until a Designer tag is tried.
     */
    @Override
    public List<DataValue> read(AddressSpace.ReadContext context, Double maxAge,
                                TimestampsToReturn timestamps, List<ReadValueId> readValueIds) {
        for (ReadValueId id : readValueIds) {
            NodePaths.pathOf(name, id.getNodeId().getIdentifier())
                    .filter(RawPath::isRaw)
                    .ifPresent(this::ensureRawNode);
        }
        updateDiagnosticsQuietly();
        List<DataValue> values = new ArrayList<>(
                super.read(context, maxAge, timestamps, readValueIds));
        BrowseTree current = tree;
        OnDemandReader reader = onDemand;
        if (current == null || reader == null) {
            return values; // not connected: the nodes already say so
        }
        // Which value reads the device itself should answer: unsubscribed
        // curated/Raw/ tags (nothing polls them), plus anything when the
        // client asked maxAge 0. A cached good value younger than a
        // positive maxAge is exactly what maxAge promises, so it stands.
        boolean forceFresh = maxAge != null && maxAge == 0;
        Map<String, List<Integer>> wanted = new LinkedHashMap<>();
        Instant now = Instant.now();
        for (int i = 0; i < readValueIds.size(); i++) {
            ReadValueId id = readValueIds.get(i);
            if (!AttributeId.Value.isEqual(id.getAttributeId())) {
                continue;
            }
            var maybePath = NodePaths.pathOf(name, id.getNodeId().getIdentifier());
            if (maybePath.isEmpty()) {
                continue;
            }
            String path = maybePath.get();
            if (DriverDiagnostics.isDriverDiagnostic(path)) {
                continue;
            }
            if (RawPath.isRaw(path)) {
                try {
                    RawPath.parse(path, current.config().serviceRootPath());
                } catch (IllegalArgumentException e) {
                    values.set(i, UaTranslation.bad(StatusCodes.Bad_NodeIdInvalid, now));
                    continue;
                }
            } else if (current.tag(path).isEmpty()) {
                continue; // unknown: the platform's answer stands
            }
            if (!forceFresh && subscribed(path)) {
                continue;
            }
            DataValue cached = values.get(i);
            if (!forceFresh && maxAge != null && maxAge > 0 && cached != null
                    && cached.getStatusCode() != null && cached.getStatusCode().isGood()
                    && cached.getSourceTime() != null
                    && !cached.getSourceTime().getJavaInstant()
                            .plusMillis(Math.round(maxAge)).isBefore(now)) {
                continue;
            }
            wanted.computeIfAbsent(path, k -> new ArrayList<>()).add(i);
        }
        if (wanted.isEmpty()) {
            return values;
        }
        try {
            List<TagValue> fresh = reader.read(current, wanted.keySet());
            for (TagValue value : fresh) {
                if (value.quality().reason() == Quality.Reason.GONE) {
                    noteResourceGone();
                }
                DataValue data = UaTranslation.dataValue(value);
                UaVariableNode node = variables.get(value.path());
                if (node != null) {
                    node.setValue(data);
                }
                wanted.getOrDefault(value.path(), List.of())
                        .forEach(i -> values.set(i, data));
            }
        } catch (RuntimeException e) {
            // The device did not answer the read; bad by name in the log
            // and diagnostics, Bad_NoCommunication on the wire, never the
            // stale node value dressed as a fresh read.
            lastError = "on-demand read failed: " + e.getMessage();
            LOG.warn("Redfish device {}: {}", name, lastError);
            DataValue bad = UaTranslation.bad(StatusCodes.Bad_NoCommunication, Instant.now());
            wanted.values().forEach(indices -> indices.forEach(i -> values.set(i, bad)));
        }
        return values;
    }

    private boolean subscribed(String path) {
        Set<DataItem> items = itemsByPath.get(path);
        return items != null && items.stream().anyMatch(DataItem::isSamplingEnabled);
    }

    /** Everything the diagnostics page shows, computed once, no HTTP. */
    record Snapshot(String name, String status, Map<String, Object> diagnostics,
                    List<PollEngine.ResourceDiagnostics> resources,
                    Map<String, String> clampedTags) {
    }

    Snapshot snapshot() {
        TagPoller.Handle currentPlan;
        synchronized (lock) {
            currentPlan = plan;
        }
        return new Snapshot(name, getStatus(), diagnosticValues(),
                engine == null ? List.of() : engine.diagnostics(),
                currentPlan == null ? Map.of() : currentPlan.clampedTags());
    }

    // ---- writes -----------------------------------------------------------

    /**
     * Setpoint writes only, through core's allowlisted writer, which
     * re-reads the device and is the authority — including for a node that
     * browsed read-only because its loop was Disabled at discovery and is
     * not now. Everything else refuses by name in core and lands here as a
     * distinct status code plus words in {@code LastWriteResult}.
     *
     * <p>Blocking on the caller's thread, deliberately: a write is a
     * read, a PATCH and a read-back against one controller, bounded by the
     * request timeout, and the operator who wrote it is owed the answer
     * the device gave, not a promise.
     */
    @Override
    public List<StatusCode> write(AddressSpace.WriteContext writeContext, List<WriteValue> writeValues) {
        List<StatusCode> results = new ArrayList<>(writeValues.size());
        for (WriteValue write : writeValues) {
            results.add(writeOne(write));
        }
        return results;
    }

    private StatusCode writeOne(WriteValue write) {
        if (!AttributeId.Value.isEqual(write.getAttributeId())) {
            return new StatusCode(StatusCodes.Bad_NotWritable);
        }
        var path = NodePaths.pathOf(name, write.getNodeId().getIdentifier());
        if (path.isEmpty()) {
            return new StatusCode(StatusCodes.Bad_NodeIdUnknown);
        }
        if (kind == RedfishDeviceKind.POWER) {
            // Every power write, whatever the tag, whatever the value type,
            // connected or not: refused by name, nothing sent (D-24,
            // docs/POWER-WRITES.md). NotWritable on the wire, the reason in
            // LastWriteResult where an operator can read it.
            lastWriteResult = PowerWrites.refuseTagWrite(path.get()).detail();
            updateDiagnosticsQuietly();
            return new StatusCode(StatusCodes.Bad_NotWritable);
        }
        if (tree == null || writer == null) {
            lastWriteResult = path.get() + ": refused, device not connected (" + getStatus() + ")";
            return new StatusCode(StatusCodes.Bad_NotConnected);
        }
        Object raw = write.getValue() == null || write.getValue().getValue() == null
                ? null : write.getValue().getValue().getValue();
        if (!(raw instanceof Number number)) {
            lastWriteResult = path.get() + ": refused, setpoints take a number, not "
                    + (raw == null ? "null" : raw.getClass().getSimpleName());
            return new StatusCode(StatusCodes.Bad_TypeMismatch);
        }
        SetpointWriter.WriteResult result = writer.write(path.get(), number.doubleValue());
        lastWriteResult = path.get() + ": " + result.outcome()
                + (result.refusal() == SetpointWriter.Refusal.NONE ? "" : " (" + result.refusal() + ")")
                + (result.detail() == null ? "" : " - " + result.detail())
                + (result.deviceValue() == null ? "" : " [device holds " + result.deviceValue() + "]");
        if (result.accepted() && result.deviceValue() != null) {
            // Show what the device holds, from the read-back, until the
            // next poll says it again.
            onCoreValues(List.of(new TagValue(path.get(), result.deviceValue(),
                    Quality.good(), Instant.now())));
        }
        updateDiagnosticsQuietly();
        return UaTranslation.writeStatus(result);
    }

    // ---- diagnostics ------------------------------------------------------

    private void updateDiagnosticsQuietly() {
        try {
            updateDiagnostics();
        } catch (RuntimeException e) {
            LOG.debug("Redfish device {} diagnostics update failed: {}", name, e.getMessage());
        }
    }

    private void updateDiagnostics() {
        Map<String, Object> values = diagnosticValues();
        Instant now = Instant.now();
        Map<String, Set<DataItem>> items = itemsByPath;
        for (DriverDiagnostics.DiagTag tag : DriverDiagnostics.TAGS) {
            Object value = values.get(tag.name());
            if (value == null) {
                continue;
            }
            DataValue data = new DataValue(new Variant(value),
                    new StatusCode(StatusCodes.Good), new DateTime(now), new DateTime(now));
            UaVariableNode node = variables.get(tag.path());
            if (node != null) {
                node.setValue(data);
            }
            Set<DataItem> subscribed = items.get(tag.path());
            if (subscribed != null) {
                subscribed.forEach(item -> item.setValue(data));
            }
        }
    }

    private Map<String, Object> diagnosticValues() {
        Map<String, Object> values = new LinkedHashMap<>();
        DiscoveryState service = discovered;
        BrowseTree current = tree;
        RequestMetrics.Snapshot metrics = client == null ? null : client.metrics().snapshot();
        TagPoller.Handle currentPlan;
        synchronized (lock) {
            currentPlan = plan;
        }
        values.put("Status", getStatus());
        values.put("LastError", lastError);
        values.put("BaseUri", settings == null ? "" : settings.baseUri().toString());
        values.put("DiscoveredAt", service == null ? "" : service.discoveredAt().toString());
        values.put("Units", service == null ? 0L : (long) service.units());
        values.put("BrowsedTags", current == null ? 0L : (long) current.tags().size());
        values.put("FirmwareVersions", service == null ? "" : service.firmware());
        values.put("DeviceType", kind.name().toLowerCase(java.util.Locale.ROOT));
        values.put("UnclaimedCollections", service == null ? "" : service.unclaimed());
        values.put("Warnings", service == null ? "" : String.join("; ", service.warnings()));
        values.put("RediscoveryNeeded", rediscoveryNeeded);
        values.put("Rediscoveries", rediscoveryGate.attempts());
        values.put("LastRediscovery", lastRediscovery);
        Map<String, String> clamped = currentPlan == null ? Map.of() : currentPlan.clampedTags();
        values.put("ScanFloorClampedTags", (long) clamped.size());
        values.put("ScanFloorClamping", clamped.entrySet().stream()
                .limit(10)
                .map(e -> e.getKey() + ": " + e.getValue())
                .reduce((a, b) -> a + "; " + b)
                .map(text -> clamped.size() > 10
                        ? text + "; and " + (clamped.size() - 10) + " more" : text)
                .orElse(""));
        values.put("EmptyTreeRetry", emptyTreeRetryState);
        // Plain HTTP has no TLS mode, whatever the form held; saying TOFU
        // on a cleartext device is a diagnostic that lies (live gate).
        values.put("TlsMode", settings == null ? ""
                : "http".equalsIgnoreCase(settings.baseUri().getScheme())
                        ? "NONE (plain HTTP, lab opt-in)" : settings.tlsMode().name());
        values.put("PinnedFingerprint", pinnedFingerprint());
        values.put("ObservedFingerprint", client == null ? ""
                : client.observedFingerprint().orElse(""));
        values.put("AuthState", client == null ? "" : client.authState());
        values.put("SessionActive", client != null && client.sessionActive());
        values.put("SessionAgeSeconds", client == null ? -1.0
                : client.sessionAge().map(d -> d.toMillis() / 1000.0).orElse(-1.0));
        values.put("ExpandState", engine == null ? "" : engine.expandState().name());
        values.put("Requests", metrics == null ? 0L : metrics.requests());
        values.put("SuccessfulRequests", metrics == null ? 0L : metrics.successes());
        values.put("ErrorsByClass", errorsByClass(metrics));
        values.put("LastLatencyMs", metrics == null ? -1.0 : metrics.lastLatencyMs());
        values.put("P50LatencyMs", metrics == null ? -1.0 : metrics.p50LatencyMs());
        values.put("P95LatencyMs", metrics == null ? -1.0 : metrics.p95LatencyMs());
        values.put("MaxLatencyMs", metrics == null ? -1.0 : metrics.maxLatencyMs());
        int tags = currentPlan == null ? 0 : currentPlan.tagCount();
        int resources = currentPlan == null ? 0 : currentPlan.resourceCount();
        values.put("SubscribedTags", (long) tags);
        values.put("PolledResources", (long) resources);
        values.put("CoalescingRatio", resources == 0 ? 0.0 : (double) tags / resources);
        values.put("ResourcesInBackoff", engine == null ? 0L
                : engine.diagnostics().stream().filter(d -> d.consecutiveFailures() > 0).count());
        // Demand, not latency over floor: 50 resources at 200 ms inside a
        // 1 s floor read 0.2 the old way while needing five seconds a sweep.
        var load = engine == null ? null : engine.load();
        values.put("OverloadFactor", load == null ? 0.0 : load.demandFactor());
        values.put("FetchUnits", load == null ? 0L : (long) load.fetchUnits());
        values.put("AskedRequestsPerSecond", load == null ? 0.0 : load.askedRequestsPerSecond());
        values.put("CapacityRequestsPerSecond",
                load == null ? 0.0 : load.capacityRequestsPerSecond());
        values.put("SustainableFastestPeriodMs",
                load == null ? -1L : load.sustainableFastestPeriodMs());
        values.put("PollOverload", load == null ? "" : load.overload());
        values.put("SharedPoolActive", (long) runtime.ioActive());
        values.put("SharedPoolQueued", (long) runtime.ioQueued());
        values.put("ScanFloorMs", settings == null ? 0L : settings.scanFloor().toMillis());
        values.put("WritesEnabled", kind == RedfishDeviceKind.COOLING
                && settings != null && settings.writesEnabled());
        values.put("LastWriteResult", lastWriteResult);
        return values;
    }

    private String pinnedFingerprint() {
        if (settings == null) {
            return "";
        }
        if (settings.tlsMode() == TlsMode.PINNED) {
            return settings.pinnedFingerprint() == null ? "" : settings.pinnedFingerprint();
        }
        if (settings.tlsMode() == TlsMode.TOFU && pinStore != null) {
            return pinStore.pinnedFingerprint(name).orElse("");
        }
        return "";
    }

    private static String firmwareSummary(
            List<org.redfishignition.core.discovery.ResourceRef> units) {
        List<String> parts = new ArrayList<>();
        for (org.redfishignition.core.discovery.ResourceRef unit : units) {
            String firmware = RedfishJson.text(unit.snapshot(), "FirmwareVersion");
            parts.add(unit.id() + "=" + (firmware == null ? "unpublished" : firmware));
        }
        return String.join(", ", parts);
    }

    private static String errorsByClass(RequestMetrics.Snapshot metrics) {
        if (metrics == null) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (ErrorClass errorClass : ErrorClass.values()) {
            long count = metrics.errors(errorClass);
            if (count > 0) {
                parts.add(errorClass.name() + "=" + count);
            }
        }
        return String.join(", ", parts);
    }
}
