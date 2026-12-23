package org.redfishignition.core.soak;

import org.redfishignition.core.discovery.DiscoveredPower;
import org.redfishignition.core.discovery.DiscoveredService;
import org.redfishignition.core.discovery.PowerDiscovery;
import org.redfishignition.core.discovery.ServiceDiscovery;
import org.redfishignition.core.model.BrowseTree;
import org.redfishignition.core.model.CduModelBuilder;
import org.redfishignition.core.model.ModelConfig;
import org.redfishignition.core.model.PowerModelBuilder;
import org.redfishignition.core.model.Quality;
import org.redfishignition.core.model.TagNode;
import org.redfishignition.core.model.TagPoller;
import org.redfishignition.core.model.TagValue;
import org.redfishignition.core.poll.PollConfig;
import org.redfishignition.core.poll.PollEngine;
import org.redfishignition.core.transport.ClientConfig;
import org.redfishignition.core.transport.Credentials;
import org.redfishignition.core.transport.RedfishClient;
import org.redfishignition.simulator.CduSimulator;
import org.redfishignition.simulator.ExpandMode;
import org.redfishignition.simulator.PowerSimulator;
import org.redfishignition.simulator.PowerSimulatorConfig;
import org.redfishignition.simulator.RequestLog;
import org.redfishignition.simulator.SimulatorConfig;
import org.redfishignition.simulator.Uris;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Multi-device soak for the shared-pool question (docs/KNOWN-ISSUES.md
 * issue 3): does one slow or hanging controller starve the fleet? Both
 * equipment classes ride it: CDUs, and rack PDUs in the sensor-twin shape
 * (every electrical reading also a Sensor resource, inline excerpts), so
 * the power arms carry the tag count a sensor explosion actually makes.
 *
 * <p>Not a JUnit test and never run by the suite — a manual harness, run
 * by hand against test-scope classes. It wires the real stack (discovery,
 * curated model, tag poller, poll engine) in the gateway runtime's shape:
 * one 16-thread I/O pool and one 2-thread scheduler shared by every
 * device, per-device concurrency 2, 1 s scan floor, 250 ms tick, 10 s
 * request timeout. Every device subscribes its whole curated tree,
 * telemetry at 1 s and inventory at 30 s. Cadence is counted at the
 * simulators, never inferred from client internals; tag age and quality
 * are sampled from what a value listener actually last received, so a
 * value that stays Good while going old shows up as exactly that.
 *
 * <p>Usage: {@code MultiDeviceSoak kind=cdu|power
 * arm=baseline|slow500|slow2000|hang|hangflap [expand=supported|ignored]
 * [devices=20] [seconds=120] [fastMs=20] [warmup=10] [recovery=45]}
 * {@code expand=ignored} is the stack that advertises {@code $expand} and
 * quietly ignores it: per-resource GETs, stickily, at fleet scale.
 */
public final class MultiDeviceSoak {

    /** The simulator surface the soak drives, whichever equipment it is. */
    private interface Sim extends AutoCloseable {
        RequestLog requests();

        void setLatency(Duration latency);

        void setError(String uri, int status);

        void clearError(String uri);

        void resetFaults();

        @Override
        void close();
    }

    private static final class Device {
        final int index;
        final Sim sim;
        final RedfishClient client;
        final PollEngine engine;
        final TagPoller.Handle handle;
        final Map<String, TagValue> latest;
        final String sampledPath;
        final String canonicalUri;
        final int telemetryTags;
        final int slowTags;

        Device(int index, Sim sim, RedfishClient client, PollEngine engine,
               TagPoller.Handle handle, String sampledPath, String canonicalUri,
               int telemetryTags, int slowTags, Map<String, TagValue> latest) {
            this.index = index;
            this.sim = sim;
            this.client = client;
            this.engine = engine;
            this.handle = handle;
            this.sampledPath = sampledPath;
            this.canonicalUri = canonicalUri;
            this.telemetryTags = telemetryTags;
            this.slowTags = slowTags;
            this.latest = latest;
        }
    }

    /** Sampled observations for one measurement window. */
    private static final class Window {
        final Map<Integer, Long> requests = new LinkedHashMap<>();
        final Map<Integer, Long> canonical = new LinkedHashMap<>();
        final Map<Integer, Map<String, Long>> deltaByUri = new LinkedHashMap<>();
        final Map<Integer, Double> maxGoodAgeSec = new LinkedHashMap<>();
        final Map<Integer, Double> maxAgeSec = new LinkedHashMap<>();
        final Map<Integer, Double> badFraction = new LinkedHashMap<>();
        final Map<Integer, String> qualities = new LinkedHashMap<>();
        final Map<Integer, Double> firstBadAfterSec = new LinkedHashMap<>();
        double poolActiveMean;
        int poolActiveMax;
        double queueMean;
        int queueMax;
        double cpuSeconds;
        long heapUsedMb;
        long rssMaxMb;
        double seconds;
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> a = new LinkedHashMap<>();
        for (String arg : args) {
            int eq = arg.indexOf('=');
            a.put(arg.substring(0, eq), arg.substring(eq + 1));
        }
        String arm = a.getOrDefault("arm", "baseline");
        String kind = a.getOrDefault("kind", "cdu");
        ExpandMode expand = a.getOrDefault("expand", "supported").equals("ignored")
                ? ExpandMode.SILENTLY_IGNORED : ExpandMode.SUPPORTED;
        int deviceCount = Integer.parseInt(a.getOrDefault("devices", "20"));
        int seconds = Integer.parseInt(a.getOrDefault("seconds", "120"));
        long fastMs = Long.parseLong(a.getOrDefault("fastMs", "20"));
        int warmup = Integer.parseInt(a.getOrDefault("warmup", "10"));
        int recovery = Integer.parseInt(a.getOrDefault("recovery", "45"));
        int cap = Integer.parseInt(a.getOrDefault("cap", "2"));

        ThreadPoolExecutor io = (ThreadPoolExecutor) Executors.newFixedThreadPool(16, r -> {
            Thread t = new Thread(r, "redfish-io");
            t.setDaemon(true);
            return t;
        });
        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "redfish-scheduler");
            t.setDaemon(true);
            return t;
        });

        List<Device> devices = new ArrayList<>();
        try {
            for (int i = 0; i < deviceCount; i++) {
                devices.add(buildDevice(i, io, kind, expand, cap));
            }
            Device first = devices.get(0);
            System.out.printf("PLAN kind=%s arm=%s expand=%s devices=%d tags/device=%d "
                            + "telemetryTags=%d slowTags=%d naiveReqPerSecPerDevice=%.2f "
                            + "resources/device=%d subscriptions/device=%d "
                            + "collections/device=%d fastMs=%d pool=16 scheduler=2 cap=%d "
                            + "sampled=%s canonical=%s%n",
                    kind, arm, expand, deviceCount, first.handle.tagCount(),
                    first.telemetryTags, first.slowTags,
                    first.telemetryTags + first.slowTags / 30.0,
                    first.handle.resourceCount(),
                    first.handle.subscriptionCount(), first.handle.collectionCount(),
                    fastMs, cap, first.sampledPath, first.canonicalUri);
            System.out.println("PLAN effectivePeriods=" + first.handle.effectivePeriods());
            for (Device d : devices) {
                d.sim.setLatency(Duration.ofMillis(fastMs));
                d.engine.start(scheduler);
                Thread.sleep(50); // devices do not all start on the same tick in a gateway
            }
            Thread.sleep(warmup * 1000L);

            AtomicBoolean flapping = new AtomicBoolean(false);
            Thread flapThread = null;
            switch (arm) {
                case "baseline" -> { }
                case "slow500" -> devices.get(0).sim.setLatency(Duration.ofMillis(500));
                case "slow2000" -> devices.get(0).sim.setLatency(Duration.ofSeconds(2));
                case "hang" -> devices.get(0).sim.setLatency(Duration.ofSeconds(30));
                case "hangflap" -> {
                    // Accepts and does not answer inside the 10 s request timeout.
                    devices.get(0).sim.setLatency(Duration.ofSeconds(30));
                    flapping.set(true);
                    List<String> uris = new ArrayList<>(
                            devices.get(1).sim.requests().countsByUri().keySet());
                    flapThread = new Thread(() -> {
                        boolean down = false;
                        while (flapping.get()) {
                            down = !down;
                            for (String uri : uris) {
                                if (down) {
                                    devices.get(1).sim.setError(uri, 503);
                                } else {
                                    devices.get(1).sim.clearError(uri);
                                }
                            }
                            try {
                                Thread.sleep(6000);
                            } catch (InterruptedException e) {
                                return;
                            }
                        }
                    }, "flap");
                    flapThread.setDaemon(true);
                    flapThread.start();
                }
                default -> throw new IllegalArgumentException("unknown arm " + arm);
            }

            report(arm, "fault", devices, measure(devices, io, seconds), arm);
            if (recovery > 0 && !arm.equals("baseline")) {
                flapping.set(false);
                if (flapThread != null) {
                    flapThread.interrupt();
                }
                for (Device d : devices) {
                    d.sim.resetFaults();
                    d.sim.setLatency(Duration.ofMillis(fastMs));
                }
                report(arm, "recovery", devices, measure(devices, io, recovery), arm);
            }
        } finally {
            for (Device d : devices) {
                d.engine.close();
                d.handle.close();
                d.client.close();
                d.sim.close();
            }
            scheduler.shutdownNow();
            io.shutdownNow();
        }
        System.out.println("DONE sims stopped");
    }

    private static Device buildDevice(int index, ThreadPoolExecutor io, String kind,
                                      ExpandMode expand, int cap) throws Exception {
        Sim sim;
        java.net.URI baseUri;
        CduSimulator cdu = null;
        PowerSimulator power = null;
        if (kind.equals("power")) {
            power = PowerSimulator.start(PowerSimulatorConfig.builder()
                    .sensorResources(true).expandMode(expand).build());
            baseUri = power.baseUri();
            PowerSimulator p = power;
            sim = new Sim() {
                public RequestLog requests() { return p.requests(); }
                public void setLatency(Duration d) { p.setLatency(d); }
                public void setError(String u, int st) { p.setError(u, st); }
                public void clearError(String u) { p.clearError(u); }
                public void resetFaults() { p.resetFaults(); }
                public void close() { p.close(); }
            };
        } else {
            cdu = CduSimulator.start(SimulatorConfig.builder()
                    .seed(1000L + index).noisePercent(0.2).expandMode(expand).build());
            baseUri = cdu.baseUri();
            CduSimulator c = cdu;
            sim = new Sim() {
                public RequestLog requests() { return c.requests(); }
                public void setLatency(Duration d) { c.setLatency(d); }
                public void setError(String u, int st) { c.setError(u, st); }
                public void clearError(String u) { c.clearError(u); }
                public void resetFaults() { c.resetFaults(); }
                public void close() { c.close(); }
            };
        }
        RedfishClient client = new RedfishClient(ClientConfig.builder(baseUri)
                .deviceKey("soak-" + kind + "-" + index)
                .credentials(Credentials.of(SimulatorConfig.DEFAULT_USERNAME,
                        SimulatorConfig.DEFAULT_PASSWORD))
                .allowPlainHttp(true)
                .connectTimeout(Duration.ofSeconds(5))
                .requestTimeout(Duration.ofSeconds(10))
                .maxConcurrentRequests(cap)
                .build());
        BrowseTree tree;
        PollEngine engine;
        String canonical;
        String sampledSuffix;
        if (power != null) {
            DiscoveredPower service = new PowerDiscovery(client).discover();
            tree = PowerModelBuilder.build(service, ModelConfig.defaults());
            engine = new PollEngine(client, io, service.protocolFeatures(),
                    PollConfig.defaults());
            canonical = power.unitUri();
            sampledSuffix = "/Outlets/Outlet_1/Current";
        } else {
            DiscoveredService service = new ServiceDiscovery(client).discover();
            tree = CduModelBuilder.build(service, ModelConfig.defaults());
            engine = new PollEngine(client, io, service.protocolFeatures(),
                    PollConfig.defaults());
            canonical = Uris.SECONDARY;
            sampledSuffix = "/Secondary/Flow";
        }
        Map<String, Duration> interests = new LinkedHashMap<>();
        String sampledPath = null;
        int telemetry = 0;
        for (TagNode tag : tree.tags()) {
            boolean fast = tag.rateClass() == TagNode.RateClass.TELEMETRY;
            telemetry += fast ? 1 : 0;
            interests.put(tag.path(), fast ? Duration.ofSeconds(1) : Duration.ofSeconds(30));
            if (tag.path().endsWith(sampledSuffix)) {
                sampledPath = tag.path();
            }
        }
        Map<String, TagValue> latest = new ConcurrentHashMap<>();
        TagPoller.Handle handle = TagPoller.subscribe(engine, tree, interests,
                values -> values.forEach(v -> latest.put(v.path(), v)));
        return new Device(index, sim, client, engine, handle, sampledPath, canonical,
                telemetry, tree.tags().size() - telemetry, latest);
    }

    private static Window measure(List<Device> devices, ThreadPoolExecutor io, int seconds)
            throws Exception {
        Window w = new Window();
        Map<Integer, Map<String, Long>> before = new LinkedHashMap<>();
        Map<Integer, Long> canonicalBefore = new LinkedHashMap<>();
        for (Device d : devices) {
            d.sim.requests().reset();
            before.put(d.index, d.sim.requests().countsByUri());
            canonicalBefore.put(d.index, d.sim.requests().count("GET", d.canonicalUri));
            w.maxGoodAgeSec.put(d.index, 0.0);
            w.maxAgeSec.put(d.index, 0.0);
            w.firstBadAfterSec.put(d.index, -1.0);
        }
        Map<Integer, long[]> samples = new LinkedHashMap<>(); // [total, bad]
        Map<Integer, Map<String, Long>> qualityCounts = new LinkedHashMap<>();
        devices.forEach(d -> {
            samples.put(d.index, new long[2]);
            qualityCounts.put(d.index, new LinkedHashMap<>());
        });
        var os = (com.sun.management.OperatingSystemMXBean)
                ManagementFactory.getOperatingSystemMXBean();
        long cpuBefore = os.getProcessCpuTime();
        Instant start = Instant.now();
        long activeSum = 0;
        long queueSum = 0;
        long sampleCount = 0;
        Instant end = start.plusSeconds(seconds);
        while (Instant.now().isBefore(end)) {
            Thread.sleep(250);
            sampleCount++;
            int active = io.getActiveCount();
            int queued = io.getQueue().size();
            activeSum += active;
            queueSum += queued;
            w.poolActiveMax = Math.max(w.poolActiveMax, active);
            w.queueMax = Math.max(w.queueMax, queued);
            if (sampleCount % 20 == 0) {
                w.rssMaxMb = Math.max(w.rssMaxMb, rssMb());
            }
            if (sampleCount % 2 == 0) {
                Instant now = Instant.now();
                double elapsed = Duration.between(start, now).toMillis() / 1000.0;
                for (Device d : devices) {
                    TagValue v = d.latest.get(d.sampledPath);
                    if (v == null) {
                        continue;
                    }
                    double age = Duration.between(v.timestamp(), now).toMillis() / 1000.0;
                    w.maxAgeSec.merge(d.index, age, Math::max);
                    String q = v.quality().level() + "/" + v.quality().reason();
                    qualityCounts.get(d.index).merge(q, 1L, Long::sum);
                    long[] counts = samples.get(d.index);
                    counts[0]++;
                    if (v.quality().level() == Quality.Level.GOOD) {
                        w.maxGoodAgeSec.merge(d.index, age, Math::max);
                    }
                    if (v.quality().isBad()) {
                        counts[1]++;
                        if (w.firstBadAfterSec.get(d.index) < 0) {
                            w.firstBadAfterSec.put(d.index, elapsed);
                        }
                    }
                }
            }
        }
        w.seconds = Duration.between(start, Instant.now()).toMillis() / 1000.0;
        w.poolActiveMean = (double) activeSum / sampleCount;
        w.queueMean = (double) queueSum / sampleCount;
        w.cpuSeconds = (os.getProcessCpuTime() - cpuBefore) / 1e9;
        Runtime rt = Runtime.getRuntime();
        w.heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
        for (Device d : devices) {
            long total = 0;
            for (Map.Entry<String, Long> e : d.sim.requests().countsByUri().entrySet()) {
                if (e.getKey().contains("/Sessions")) {
                    continue;
                }
                total += e.getValue() - before.get(d.index).getOrDefault(e.getKey(), 0L);
            }
            w.requests.put(d.index, total);
            Map<String, Long> delta = new LinkedHashMap<>();
            d.sim.requests().countsByUri().forEach((uri, n) -> {
                long d0 = n - before.get(d.index).getOrDefault(uri, 0L);
                if (d0 > 0) {
                    delta.put(uri, d0);
                }
            });
            w.deltaByUri.put(d.index, delta);
            w.canonical.put(d.index,
                    d.sim.requests().count("GET", d.canonicalUri) - canonicalBefore.get(d.index));
            long[] counts = samples.get(d.index);
            w.badFraction.put(d.index, counts[0] == 0 ? 0.0 : (double) counts[1] / counts[0]);
            w.qualities.put(d.index, qualityCounts.get(d.index).toString());
        }
        return w;
    }

    private static void report(String arm, String phase, List<Device> devices, Window w,
                               String ignored) {
        int faultDevices = arm.equals("hangflap") ? 2 : arm.equals("baseline") ? 0 : 1;
        List<Integer> fast = devices.stream().map(d -> d.index)
                .filter(i -> phase.equals("recovery") || i >= faultDevices).toList();
        System.out.printf("WINDOW arm=%s phase=%s seconds=%.1f poolActiveMean=%.2f "
                        + "poolActiveMax=%d queueMean=%.2f queueMax=%d cpuSec=%.2f "
                        + "cpuCores=%.3f heapUsedMb=%d rssMaxMb=%d%n",
                arm, phase, w.seconds, w.poolActiveMean, w.poolActiveMax, w.queueMean,
                w.queueMax, w.cpuSeconds, w.cpuSeconds / w.seconds, w.heapUsedMb, w.rssMaxMb);
        for (Device d : devices) {
            System.out.printf("DEVICE %d requests=%d reqPerSec=%.2f canonicalGets=%d "
                            + "canonicalPerSec=%.3f maxGoodAgeSec=%.2f maxAgeSec=%.2f "
                            + "badFraction=%.3f firstBadAfterSec=%.1f qualities=%s%n",
                    d.index, w.requests.get(d.index), w.requests.get(d.index) / w.seconds,
                    w.canonical.get(d.index), w.canonical.get(d.index) / w.seconds,
                    w.maxGoodAgeSec.get(d.index), w.maxAgeSec.get(d.index),
                    w.badFraction.get(d.index), w.firstBadAfterSec.get(d.index),
                    w.qualities.get(d.index));
        }
        List<Double> req = fast.stream().map(i -> w.requests.get(i) / w.seconds).sorted().toList();
        List<Double> sec = fast.stream().map(i -> w.canonical.get(i) / w.seconds).sorted().toList();
        double worstGoodAge = fast.stream().mapToDouble(w.maxGoodAgeSec::get).max().orElse(0);
        System.out.printf("FAST n=%d reqPerSec min=%.2f median=%.2f max=%.2f "
                        + "canonicalPerSec min=%.3f median=%.3f max=%.3f "
                        + "worstMaxGoodAgeSec=%.2f%n",
                fast.size(), req.get(0), req.get(req.size() / 2), req.get(req.size() - 1),
                sec.get(0), sec.get(sec.size() / 2), sec.get(sec.size() - 1), worstGoodAge);
        for (Device d : devices) {
            List<Long> outlets = w.deltaByUri.get(d.index).entrySet().stream()
                    .filter(e -> e.getKey().matches(".*/Outlets/[0-9]+$"))
                    .map(Map.Entry::getValue).sorted().toList();
            if (!outlets.isEmpty()) {
                System.out.printf("OUTLETS device=%d n=%d getsMin=%d getsMedian=%d getsMax=%d "
                                + "peakConcurrency=%d expand=%s%n",
                        d.index, outlets.size(), outlets.get(0),
                        outlets.get(outlets.size() / 2), outlets.get(outlets.size() - 1),
                        d.sim.requests().peakConcurrency(), d.engine.expandState());
            }
        }
        devices.forEach(d -> System.out.println("LOAD device=" + d.index + " " + d.engine.load()));
        Device last = devices.get(devices.size() - 1);
        System.out.println("URIS device=" + last.index + " " + w.deltaByUri.get(last.index));
        System.out.println("URIS device=0 " + w.deltaByUri.get(0));
    }

    /** Whole-JVM RSS (driver plus every simulator), or -1 where ps says nothing. */
    private static long rssMb() {
        try {
            Process ps = new ProcessBuilder("ps", "-o", "rss=", "-p",
                    String.valueOf(ProcessHandle.current().pid())).start();
            String out = new String(ps.getInputStream().readAllBytes()).trim();
            ps.waitFor();
            return Long.parseLong(out) / 1024;
        } catch (Exception e) {
            return -1;
        }
    }

    private MultiDeviceSoak() {
    }
}
