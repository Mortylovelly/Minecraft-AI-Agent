package com.mortylovelly.minecraftai.client;

import jdk.jfr.EventType;
import jdk.jfr.FlightRecorder;
import jdk.jfr.ValueDescriptor;
import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordingStream;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModOrigin;

import java.net.URL;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class AiAllocationProfiler {
    private static final long REPORT_INTERVAL_SECONDS = 15L;
    private static final int MAX_RETAINED_CANDIDATES = 8;
    private static final String OWN_MOD_ID = "minecraft_ai_agent";

    private static final ConcurrentMap<String, String> SOURCE_TO_MOD = new ConcurrentHashMap<>();
    private static final ConcurrentMap<String, String> CLASS_TO_OWNER = new ConcurrentHashMap<>();
    private static final ConcurrentMap<String, ModStats> INTERVAL_STATS = new ConcurrentHashMap<>();
    private static final ConcurrentLinkedDeque<String> RETAINED_CANDIDATES = new ConcurrentLinkedDeque<>();

    private static final ScheduledExecutorService REPORTER = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "Minecraft AI Agent allocation report");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile RecordingStream recordingStream;
    private static volatile boolean initialized;
    private static final LongAdder TOTAL_SAMPLE_BYTES = new LongAdder();
    private static final LongAdder TOTAL_TLAB_CAPACITY_BYTES = new LongAdder();
    private static final LongAdder TOTAL_OUTSIDE_TLAB_BYTES = new LongAdder();
    private static final LongAdder SAMPLE_EVENTS = new LongAdder();
    private static final LongAdder TLAB_REFILL_EVENTS = new LongAdder();
    private static final LongAdder OUTSIDE_TLAB_EVENTS = new LongAdder();
    private static final LongAdder ALLOCATION_PARSE_FAILURES = new LongAdder();
    private static final LongAdder OLD_OBJECT_EVENTS = new LongAdder();
    private static final LongAdder OLD_OBJECT_PARSE_FAILURES = new LongAdder();
    private static volatile String lastAllocationParseFailure = "";
    private static volatile String lastOldObjectParseFailure = "";

    private AiAllocationProfiler() {}

    public static synchronized void initialize() {
        if (initialized) return;
        initialized = true;

        try {
            int mappedSources = mapModSources();
            EventType sampleType = findEventType("jdk.ObjectAllocationSample");
            EventType tlabType = findEventType("jdk.ObjectAllocationInNewTLAB");
            EventType outsideType = findEventType("jdk.ObjectAllocationOutsideTLAB");
            EventType oldObjectType = findEventType("jdk.OldObjectSample");
            AiLogClient.addCustomLocal("INFO", "MEMORY-PROFILER-CAPABILITIES",
                    "JFR events: ObjectAllocationSample=" + (sampleType != null)
                            + " fields={" + eventFields(sampleType) + "}; ObjectAllocationInNewTLAB="
                            + (tlabType != null) + " fields={" + eventFields(tlabType) + "}; "
                            + "ObjectAllocationOutsideTLAB=" + (outsideType != null)
                            + " fields={" + eventFields(outsideType) + "}; OldObjectSample="
                            + (oldObjectType != null) + " fields={" + eventFields(oldObjectType) + "}.");

            RecordingStream stream = new RecordingStream();
            stream.setMaxAge(Duration.ofSeconds(30));
            stream.setMaxSize(16L * 1024L * 1024L);

            if (sampleType != null) {
                stream.enable("jdk.ObjectAllocationSample")
                        .with("enabled", "true")
                        .with("throttle", "40/s")
                        .withStackTrace();
                stream.onEvent("jdk.ObjectAllocationSample", AiAllocationProfiler::acceptAllocationSample);
            }
            if (tlabType != null) {
                stream.enable("jdk.ObjectAllocationInNewTLAB")
                        .with("enabled", "true")
                        .withStackTrace();
                stream.onEvent("jdk.ObjectAllocationInNewTLAB", AiAllocationProfiler::acceptTlabRefill);
            }
            if (outsideType != null) {
                stream.enable("jdk.ObjectAllocationOutsideTLAB")
                        .with("enabled", "true")
                        .withStackTrace();
                stream.onEvent("jdk.ObjectAllocationOutsideTLAB", AiAllocationProfiler::acceptOutsideTlab);
            }
            if (oldObjectType != null) {
                stream.enable("jdk.OldObjectSample")
                        .with("enabled", "true")
                        .with("cutoff", "10 s")
                        .withStackTrace();
                stream.onEvent("jdk.OldObjectSample", AiAllocationProfiler::acceptRetainedObject);
            }

            stream.onError(error -> AiLogClient.addCustomLocal("WARN", "MEMORY-PROFILER",
                    "JFR stream error: " + error.getClass().getSimpleName() + ": " + safe(error.getMessage())));
            recordingStream = stream;
            stream.startAsync();

            AiLogClient.addCustomLocal("INFO", "MEMORY-PROFILER",
                    "JFR profiling started; ObjectAllocationSample throttle=40/s plus TLAB refill and outside-TLAB events; "
                            + "OldObjectSample cutoff=10s; mappedModSources=" + mappedSources
                            + "; reportInterval=" + REPORT_INTERVAL_SECONDS + "s. TLAB capacity is an allocation-pressure estimate, "
                            + "not retained heap size.");
            REPORTER.scheduleAtFixedRate(AiAllocationProfiler::reportSafely,
                    REPORT_INTERVAL_SECONDS, REPORT_INTERVAL_SECONDS, TimeUnit.SECONDS);
        } catch (Throwable error) {
            RecordingStream stream = recordingStream;
            recordingStream = null;
            if (stream != null) {
                try { stream.close(); } catch (Throwable ignored) {}
            }
            AiLogClient.addCustomLocal("WARN", "MEMORY-PROFILER",
                    "JFR profiling unavailable; heap/RAM telemetry remains active. "
                            + error.getClass().getSimpleName() + ": " + safe(error.getMessage()));
        }
    }

    private static EventType findEventType(String name) {
        try {
            for (EventType type : FlightRecorder.getFlightRecorder().getEventTypes()) {
                if (name.equals(type.getName())) return type;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String eventFields(EventType type) {
        if (type == null) return "unavailable";
        StringBuilder fields = new StringBuilder();
        for (ValueDescriptor field : type.getFields()) {
            if (!fields.isEmpty()) fields.append(',');
            fields.append(field.getName());
        }
        return fields.toString();
    }

    private static int mapModSources() {
        int mapped = 0;
        for (ModContainer container : FabricLoader.getInstance().getAllMods()) {
            String modId = container.getMetadata().getId();
            try {
                ModOrigin origin = container.getOrigin();
                if (!"PATH".equals(origin.getKind().name())) continue;
                for (Path path : origin.getPaths()) {
                    if (path == null) continue;
                    String key = normalizePath(path);
                    if (!key.isEmpty()) {
                        SOURCE_TO_MOD.putIfAbsent(key, modId);
                        mapped++;
                    }
                }
            } catch (Throwable ignored) {}
        }
        return mapped;
    }

    private static void acceptAllocationSample(RecordedEvent event) {
        SAMPLE_EVENTS.increment();
        try {
            long weight = Math.max(0L, event.getLong("weight"));
            if (weight <= 0L) return;
            String className = className(event);
            String owner = resolveOwner(event.getStackTrace());
            INTERVAL_STATS.computeIfAbsent(owner, ignored -> new ModStats()).addSample(weight, className);
            TOTAL_SAMPLE_BYTES.add(weight);
        } catch (Throwable error) {
            ALLOCATION_PARSE_FAILURES.increment();
            lastAllocationParseFailure = error.getClass().getSimpleName() + ": " + safe(error.getMessage());
        }
    }

    private static void acceptTlabRefill(RecordedEvent event) {
        TLAB_REFILL_EVENTS.increment();
        try {
            long allocationSize = Math.max(0L, event.getLong("allocationSize"));
            long tlabSize = Math.max(0L, event.getLong("tlabSize"));
            String className = className(event);
            String owner = resolveOwner(event.getStackTrace());
            INTERVAL_STATS.computeIfAbsent(owner, ignored -> new ModStats()).addTlab(allocationSize, tlabSize, className);
            TOTAL_TLAB_CAPACITY_BYTES.add(tlabSize);
        } catch (Throwable error) {
            ALLOCATION_PARSE_FAILURES.increment();
            lastAllocationParseFailure = error.getClass().getSimpleName() + ": " + safe(error.getMessage());
        }
    }

    private static void acceptOutsideTlab(RecordedEvent event) {
        OUTSIDE_TLAB_EVENTS.increment();
        try {
            long allocationSize = Math.max(0L, event.getLong("allocationSize"));
            String className = className(event);
            String owner = resolveOwner(event.getStackTrace());
            INTERVAL_STATS.computeIfAbsent(owner, ignored -> new ModStats()).addOutside(allocationSize, className);
            TOTAL_OUTSIDE_TLAB_BYTES.add(allocationSize);
        } catch (Throwable error) {
            ALLOCATION_PARSE_FAILURES.increment();
            lastAllocationParseFailure = error.getClass().getSimpleName() + ": " + safe(error.getMessage());
        }
    }

    private static String className(RecordedEvent event) {
        RecordedClass allocatedClass = event.getClass("objectClass");
        return allocatedClass == null ? "unknown" : allocatedClass.getName();
    }

    private static void acceptRetainedObject(RecordedEvent event) {
        OLD_OBJECT_EVENTS.increment();
        try {
            String owner = resolveOwner(event.getStackTrace());
            long ageSeconds = Math.max(0L, event.getDuration("objectAge").toSeconds());
            long lastHeap = event.getLong("lastKnownHeapUsage");
            String objectPath = oneLine(String.valueOf(event.getValue("object")), 380);
            String root = oneLine(String.valueOf(event.getValue("root")), 180);
            RETAINED_CANDIDATES.addLast("mod=" + owner
                    + " age=" + ageSeconds + "s"
                    + " lastHeap=" + formatBytes(lastHeap)
                    + " objectPath={" + objectPath + "}"
                    + " gcRoot={" + root + "}");
            while (RETAINED_CANDIDATES.size() > MAX_RETAINED_CANDIDATES) RETAINED_CANDIDATES.pollFirst();
        } catch (Throwable error) {
            OLD_OBJECT_PARSE_FAILURES.increment();
            lastOldObjectParseFailure = error.getClass().getSimpleName() + ": " + safe(error.getMessage());
        }
    }

    private static String resolveOwner(RecordedStackTrace stackTrace) {
        if (stackTrace == null) return "unmapped";
        String fallback = "unmapped";
        for (RecordedFrame frame : stackTrace.getFrames()) {
            if (frame == null || frame.getMethod() == null || frame.getMethod().getType() == null) continue;
            String className = frame.getMethod().getType().getName();
            if (className == null || className.isBlank()) continue;
            String owner = ownerForClass(className);
            if (OWN_MOD_ID.equals(owner)) continue;
            if (!"unmapped".equals(owner) && !"minecraft".equals(owner)
                    && !"JVM".equals(owner) && !"fabric-loader".equals(owner) && !"lwjgl".equals(owner)) {
                return owner;
            }
            if ("unmapped".equals(fallback) && !"unmapped".equals(owner)) fallback = owner;
        }
        return fallback;
    }

    private static String ownerForClass(String className) {
        String cached = CLASS_TO_OWNER.get(className);
        if (cached != null) return cached;
        String owner = "unmapped";
        try {
            Class<?> type = Class.forName(className, false, AiAllocationProfiler.class.getClassLoader());
            if (type.getProtectionDomain() != null && type.getProtectionDomain().getCodeSource() != null) {
                URL location = type.getProtectionDomain().getCodeSource().getLocation();
                if (location != null && "file".equalsIgnoreCase(location.getProtocol())) {
                    Path source = Path.of(location.toURI());
                    String matched = SOURCE_TO_MOD.get(normalizePath(source));
                    if (matched != null) owner = matched;
                }
            }
        } catch (Throwable ignored) {}
        if ("unmapped".equals(owner)) {
            if (className.startsWith("net.minecraft.") || className.startsWith("com.mojang.")) owner = "minecraft";
            else if (className.startsWith("java.") || className.startsWith("javax.")
                    || className.startsWith("jdk.") || className.startsWith("sun.")
                    || className.startsWith("com.sun.")) owner = "JVM";
            else if (className.startsWith("net.fabricmc.")) owner = "fabric-loader";
            else if (className.startsWith("org.lwjgl.")) owner = "lwjgl";
        }
        String previous = CLASS_TO_OWNER.putIfAbsent(className, owner);
        return previous == null ? owner : previous;
    }

    private static String normalizePath(Path path) {
        try {
            String value = path.toAbsolutePath().normalize().toString();
            return isWindows() ? value.toLowerCase(Locale.ROOT) : value;
        } catch (Throwable ignored) { return ""; }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static void reportSafely() {
        try { report(); }
        catch (Throwable error) {
            AiLogClient.addCustomLocal("WARN", "MEMORY-PROFILER",
                    "Could not build allocation report: " + error.getClass().getSimpleName()
                            + ": " + safe(error.getMessage()));
        }
    }

    private static void report() {
        List<ModSnapshot> snapshots = new ArrayList<>();
        for (Map.Entry<String, ModStats> entry : INTERVAL_STATS.entrySet()) {
            ModSnapshot snapshot = entry.getValue().drain(entry.getKey());
            if (snapshot.sampleCount() + snapshot.tlabCount() + snapshot.outsideCount() > 0L) snapshots.add(snapshot);
        }
        snapshots.sort(Comparator.comparingLong(ModSnapshot::rankingBytes).reversed());

        StringBuilder top = new StringBuilder();
        int visible = Math.min(7, snapshots.size());
        for (int index = 0; index < visible; index++) {
            ModSnapshot snapshot = snapshots.get(index);
            if (!top.isEmpty()) top.append(" | ");
            top.append(snapshot.modId()).append(" {sample≈").append(formatBytes(snapshot.sampleBytes()))
                    .append("; TLAB≈").append(formatBytes(snapshot.tlabCapacityBytes()))
                    .append('/').append(snapshot.tlabCount()).append(" refills; outside=")
                    .append(formatBytes(snapshot.outsideBytes())).append('/').append(snapshot.outsideCount()).append("}");
            if (!snapshot.topClasses().isEmpty()) top.append(" classes=[").append(String.join(", ", snapshot.topClasses())).append(']');
        }

        long sampleEventCount=SAMPLE_EVENTS.sumThenReset();
        long tlabEventCount=TLAB_REFILL_EVENTS.sumThenReset();
        long outsideEventCount=OUTSIDE_TLAB_EVENTS.sumThenReset();
        long parseFailureCount=ALLOCATION_PARSE_FAILURES.sumThenReset();
        long sampleBytes=TOTAL_SAMPLE_BYTES.sumThenReset();
        long tlabCapacityBytes=TOTAL_TLAB_CAPACITY_BYTES.sumThenReset();
        long outsideBytes=TOTAL_OUTSIDE_TLAB_BYTES.sumThenReset();
        long oldObjectEventCount=OLD_OBJECT_EVENTS.sumThenReset();
        long oldObjectParseFailureCount=OLD_OBJECT_PARSE_FAILURES.sumThenReset();
        String allocationFailure=lastAllocationParseFailure;
        String oldObjectFailure=lastOldObjectParseFailure;
        lastAllocationParseFailure="";
        lastOldObjectParseFailure="";

        AiLogClient.addCustomLocal("INFO", "JFR-ALLOC",
                "window=" + REPORT_INTERVAL_SECONDS + "s"
                        + " sampleEvents=" + sampleEventCount
                        + " tlabRefillEvents=" + tlabEventCount
                        + " outsideTLABEvents=" + outsideEventCount
                        + " parseFailures=" + parseFailureCount
                        + (allocationFailure.isEmpty() ? "" : " lastParseFailure={" + allocationFailure + "}")
                        + " sampleWeighted≈" + formatBytes(sampleBytes)
                        + " tlabCapacity≈" + formatBytes(tlabCapacityBytes)
                        + " outsideTLAB=" + formatBytes(outsideBytes)
                        + " topMods={" + (top.isEmpty() ? "no allocation events mapped" : top) + "}"
                        + " oldObjectEvents=" + oldObjectEventCount
                        + " oldObjectParseFailures=" + oldObjectParseFailureCount
                        + (oldObjectFailure.isEmpty() ? "" : " lastOldObjectFailure={" + oldObjectFailure + "}")
                        + ". Sample weights and TLAB capacity are pressure estimates, not retained heap size.");

        String candidate;
        while ((candidate = RETAINED_CANDIDATES.pollFirst()) != null) {
            AiLogClient.addCustomLocal("INFO", "JFR-RETAINED", candidate
                    + ". Old-object sample is a lead, not proof of a leak.");
        }
        if (sampleEventCount == 0L && tlabEventCount == 0L && outsideEventCount == 0L) {
            AiLogClient.addCustomLocal("WARN", "MEMORY-PROFILER",
                    "No JFR allocation events have arrived. Check the JFR event capability log and runtime support.");
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes < 0L) return "n/a";
        double mib = bytes / 1048576.0;
        if (mib >= 1024.0) return String.format(Locale.ROOT, "%.2fGiB", mib / 1024.0);
        return String.format(Locale.ROOT, "%.1fMiB", mib);
    }

    private static String oneLine(String value, int maxLength) {
        if (value == null) return "n/a";
        String safe = value.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ')
                .replaceAll("\\s+", " ").trim();
        return safe.length() > maxLength ? safe.substring(0, maxLength) + "…" : safe;
    }

    private static String safe(String value) { return value == null ? "no details" : oneLine(value, 240); }

    private static final class ModStats {
        private final LongAdder sampleBytes = new LongAdder();
        private final LongAdder sampleCount = new LongAdder();
        private final LongAdder tlabCapacityBytes = new LongAdder();
        private final LongAdder tlabCount = new LongAdder();
        private final LongAdder outsideBytes = new LongAdder();
        private final LongAdder outsideCount = new LongAdder();
        private final ConcurrentMap<String, LongAdder> classes = new ConcurrentHashMap<>();

        private void addSample(long bytes, String className) {
            sampleBytes.add(bytes);
            sampleCount.increment();
            classes.computeIfAbsent(className, ignored -> new LongAdder()).add(bytes);
        }
        private void addTlab(long allocationSize, long tlabSize, String className) {
            tlabCapacityBytes.add(tlabSize);
            tlabCount.increment();
            classes.computeIfAbsent(className, ignored -> new LongAdder()).add(Math.max(allocationSize, tlabSize));
        }
        private void addOutside(long bytes, String className) {
            outsideBytes.add(bytes);
            outsideCount.increment();
            classes.computeIfAbsent(className, ignored -> new LongAdder()).add(bytes);
        }
        private ModSnapshot drain(String modId) {
            long sampleB = sampleBytes.sumThenReset();
            long sampleN = sampleCount.sumThenReset();
            long tlabB = tlabCapacityBytes.sumThenReset();
            long tlabN = tlabCount.sumThenReset();
            long outsideB = outsideBytes.sumThenReset();
            long outsideN = outsideCount.sumThenReset();
            List<ClassAmount> amounts = new ArrayList<>();
            for (Map.Entry<String, LongAdder> entry : classes.entrySet()) {
                long bytes = entry.getValue().sumThenReset();
                if (bytes > 0L) amounts.add(new ClassAmount(entry.getKey(), bytes));
            }
            amounts.sort(Comparator.comparingLong(ClassAmount::bytes).reversed());
            List<String> topClasses = new ArrayList<>();
            for (int i = 0; i < Math.min(3, amounts.size()); i++) {
                ClassAmount amount = amounts.get(i);
                topClasses.add(amount.className() + ":" + formatBytes(amount.bytes()));
            }
            return new ModSnapshot(modId, sampleB, sampleN, tlabB, tlabN, outsideB, outsideN, topClasses);
        }
    }

    private record ClassAmount(String className, long bytes) {}
    private record ModSnapshot(String modId, long sampleBytes, long sampleCount,
                               long tlabCapacityBytes, long tlabCount,
                               long outsideBytes, long outsideCount, List<String> topClasses) {
        long rankingBytes() {
            return sampleBytes > 0L ? sampleBytes : tlabCapacityBytes + outsideBytes;
        }
    }
}
