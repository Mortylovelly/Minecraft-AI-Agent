package com.mortylovelly.minecraftai.client;

import com.sun.management.OperatingSystemMXBean;

import java.lang.management.BufferPoolMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadMXBean;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class AiMemoryTelemetry {
    private static final long SAMPLE_INTERVAL_SECONDS = 3L;
    private static final long PROCESS_MEMORY_REFRESH_NANOS = TimeUnit.SECONDS.toNanos(10L);
    private static final long NATIVE_MEMORY_REFRESH_NANOS = TimeUnit.SECONDS.toNanos(60L);

    private static final ScheduledExecutorService MONITOR = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "Minecraft AI Agent memory telemetry");
        thread.setDaemon(true);
        return thread;
    });

    private static boolean initialized;
    private static long lastProcessMemoryRefreshNanos;
    private static long lastNativeMemoryRefreshNanos;
    private static AiProcessMemoryProbe.Snapshot processMemory = AiProcessMemoryProbe.Snapshot.unavailable("not-sampled");
    private static AiNativeMemoryProbe.Snapshot nativeMemory = AiNativeMemoryProbe.Snapshot.notChecked();
    private static boolean nmtStatusLogged;
    private static boolean heapPressureWarning;
    private static boolean systemPressureWarning;
    private static long lastFailureLogNanos;
    private static long previousHeapUsed = -1L;
    private static long previousOldGenUsed = -1L;
    private static long previousGcCount = -1L;
    private static long previousGcMillis = -1L;
    private static volatile MemorySnapshot latestSnapshot = MemorySnapshot.empty();

    private AiMemoryTelemetry() {}

    public static synchronized void initialize() {
        if (initialized) return;
        initialized = true;
        AiLogClient.addCustomLocal("INFO", "MEMORY-MONITOR",
                "Started; interval=3s; records heap/GC, process Working Set + Private Working Set + Private Bytes, "
                        + "Windows system Available/Committed/cache/pools, buffers and optional NMT.");
        AiLogClient.addCustomLocal("INFO", "JVM-MEMORY-ARGS", safeMemoryArguments());
        AiAllocationProfiler.initialize();
        MONITOR.scheduleWithFixedDelay(AiMemoryTelemetry::sampleSafely, 2L,
                SAMPLE_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    public static MemorySnapshot snapshot() {
        return latestSnapshot;
    }

    private static void sampleSafely() {
        try {
            AiLogClient.addCustomLocal("INFO", "JVM-MEMORY", buildSnapshot());
        } catch (Throwable throwable) {
            long now = System.nanoTime();
            if (now - lastFailureLogNanos > TimeUnit.SECONDS.toNanos(30L)) {
                lastFailureLogNanos = now;
                AiLogClient.addCustomLocal("WARN", "MEMORY-MONITOR",
                        "Snapshot failed: " + throwable.getClass().getSimpleName() + ": " + throwable.getMessage());
            }
        }
    }

    private static String buildSnapshot() {
        Runtime runtime = Runtime.getRuntime();
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();

        long heapUsed = heap.getUsed();
        long heapCommitted = heap.getCommitted();
        long heapMax = heap.getMax();
        long nonHeapUsed = nonHeap.getUsed();
        long nonHeapCommitted = nonHeap.getCommitted();

        long directUsed = 0L, directCapacity = 0L, directCount = 0L;
        long mappedUsed = 0L, mappedCapacity = 0L, mappedCount = 0L;
        for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            String name = pool.getName().toLowerCase(Locale.ROOT);
            if (name.contains("direct")) {
                directUsed = Math.max(0L, pool.getMemoryUsed());
                directCapacity = Math.max(0L, pool.getTotalCapacity());
                directCount = pool.getCount();
            } else if (name.contains("mapped")) {
                mappedUsed += Math.max(0L, pool.getMemoryUsed());
                mappedCapacity += Math.max(0L, pool.getTotalCapacity());
                mappedCount += Math.max(0L, pool.getCount());
            }
        }

        long systemTotal = -1L, systemFreePages = -1L, processVirtualCommitted = -1L;
        double systemCpu = -1.0, processCpu = -1.0;
        java.lang.management.OperatingSystemMXBean base = ManagementFactory.getOperatingSystemMXBean();
        if (base instanceof OperatingSystemMXBean os) {
            systemTotal = os.getTotalMemorySize();
            systemFreePages = os.getFreeMemorySize();
            processVirtualCommitted = os.getCommittedVirtualMemorySize();
            systemCpu = os.getCpuLoad();
            processCpu = os.getProcessCpuLoad();
        }

        long now = System.nanoTime();
        if (lastProcessMemoryRefreshNanos == 0L
                || now - lastProcessMemoryRefreshNanos >= PROCESS_MEMORY_REFRESH_NANOS) {
            lastProcessMemoryRefreshNanos = now;
            processMemory = AiProcessMemoryProbe.read();
        }
        if (lastNativeMemoryRefreshNanos == 0L
                || now - lastNativeMemoryRefreshNanos >= NATIVE_MEMORY_REFRESH_NANOS) {
            lastNativeMemoryRefreshNanos = now;
            nativeMemory = AiNativeMemoryProbe.read();
            reportNativeMemoryStatus();
        }

        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        long systemAvailable = processMemory.systemAvailableBytes() >= 0L
                ? processMemory.systemAvailableBytes() : (windows ? -1L : systemFreePages);
        long systemUsed = systemTotal >= 0L && systemAvailable >= 0L
                ? Math.max(0L, systemTotal - systemAvailable) : -1L;
        String systemMemorySource = processMemory.systemAvailableBytes() >= 0L
                ? processMemory.source() + "-AvailableBytes"
                : (windows ? "unavailable-windows-AvailableBytes-counter" : "os-mxbean-free-pages-fallback");
        double heapPercent = heapMax > 0L ? heapUsed * 100.0 / heapMax : -1.0;
        double systemPercent = systemTotal > 0L && systemUsed >= 0L
                ? systemUsed * 100.0 / systemTotal : -1.0;
        checkPressure(heapPercent, systemPercent);

        long gcCount = 0L, gcMillis = 0L;
        StringBuilder gc = new StringBuilder();
        for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
            long count = Math.max(0L, collector.getCollectionCount());
            long time = Math.max(0L, collector.getCollectionTime());
            gcCount += count;
            gcMillis += time;
            if (!gc.isEmpty()) gc.append('|');
            gc.append(safeName(collector.getName())).append(':').append(count).append('/').append(time).append("ms");
        }

        long oldGenUsed = -1L, oldGenCommitted = -1L, oldGenMax = -1L;
        StringBuilder pools = new StringBuilder();
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            MemoryUsage usage = pool.getUsage();
            if (usage == null) continue;
            if (pool.getName() != null && pool.getName().toLowerCase(Locale.ROOT).contains("old")) {
                oldGenUsed = usage.getUsed();
                oldGenCommitted = usage.getCommitted();
                oldGenMax = usage.getMax();
            }
            if (!pools.isEmpty()) pools.append(';');
            pools.append(safeName(pool.getName())).append('=')
                    .append(formatBytes(usage.getUsed())).append('/')
                    .append(formatBytes(usage.getCommitted())).append('/')
                    .append(formatLimit(usage.getMax()));
        }

        String heapUsedDelta = formatDelta(heapUsed, previousHeapUsed);
        String oldGenUsedDelta = formatDelta(oldGenUsed, previousOldGenUsed);
        String gcCountDelta = previousGcCount < 0L ? "n/a" : Long.toString(gcCount - previousGcCount);
        String gcMillisDelta = previousGcMillis < 0L ? "n/a" : Long.toString(gcMillis - previousGcMillis);
        previousHeapUsed = heapUsed;
        previousOldGenUsed = oldGenUsed;
        previousGcCount = gcCount;
        previousGcMillis = gcMillis;

        latestSnapshot = new MemorySnapshot(
                heapUsed, heapCommitted, heapMax, nonHeapUsed, nonHeapCommitted,
                directUsed, directCapacity, directCount, mappedUsed, mappedCapacity, mappedCount,
                processMemory.workingSetBytes(), processMemory.privateWorkingSetBytes(),
                processMemory.privateBytes(), processMemory.virtualBytes(), processVirtualCommitted,
                systemUsed, systemTotal, systemAvailable, processMemory.systemCommittedBytes(),
                processMemory.systemCommitLimitBytes(), processMemory.systemCacheBytes(),
                processMemory.systemPagedPoolBytes(), processMemory.systemNonPagedPoolBytes(),
                processMemory.source(), systemMemorySource, nativeMemory.status(),
                nativeMemory.reserved(), nativeMemory.committed(), nativeMemory.topCategories(), nativeMemory.note());

        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        return "heapUsed=" + formatBytes(heapUsed)
                + " heapUsedDelta=" + heapUsedDelta
                + " oldGenUsed=" + formatBytes(oldGenUsed)
                + " oldGenUsedDelta=" + oldGenUsedDelta
                + " oldGenCommitted=" + formatBytes(oldGenCommitted)
                + " oldGenMax=" + formatLimit(oldGenMax)
                + " heapCommitted=" + formatBytes(heapCommitted)
                + " heapMax=" + formatLimit(heapMax)
                + " heapPct=" + formatPercent(heapPercent)
                + " runtimeUsed=" + formatBytes(runtime.totalMemory() - runtime.freeMemory())
                + " runtimeCommitted=" + formatBytes(runtime.totalMemory())
                + " runtimeMax=" + formatBytes(runtime.maxMemory())
                + " nonHeapUsed=" + formatBytes(nonHeapUsed)
                + " nonHeapCommitted=" + formatBytes(nonHeapCommitted)
                + " directUsed=" + formatBytes(directUsed)
                + " directCapacity=" + formatBytes(directCapacity)
                + " directBuffers=" + directCount
                + " mappedUsed=" + formatBytes(mappedUsed)
                + " mappedCapacity=" + formatBytes(mappedCapacity)
                + " mappedBuffers=" + mappedCount
                + " javaWorkingSet=" + formatBytes(processMemory.workingSetBytes())
                + " javaPrivateWorkingSet=" + formatBytes(processMemory.privateWorkingSetBytes())
                + " javaPrivateBytes=" + formatBytes(processMemory.privateBytes())
                + " javaVirtualBytes=" + formatBytes(processMemory.virtualBytes())
                + " processVirtualCommitted=" + formatBytes(processVirtualCommitted)
                + " processMemorySource=" + processMemory.source()
                + " systemUsed=" + formatBytes(systemUsed)
                + " systemAvailable=" + formatBytes(systemAvailable)
                + " systemFreePages=" + formatBytes(systemFreePages)
                + " systemTotal=" + formatBytes(systemTotal)
                + " systemCommitted=" + formatBytes(processMemory.systemCommittedBytes())
                + " systemCommitLimit=" + formatBytes(processMemory.systemCommitLimitBytes())
                + " systemCache=" + formatBytes(processMemory.systemCacheBytes())
                + " systemPagedPool=" + formatBytes(processMemory.systemPagedPoolBytes())
                + " systemNonPagedPool=" + formatBytes(processMemory.systemNonPagedPoolBytes())
                + " systemMemorySource=" + systemMemorySource
                + " systemPct=" + formatPercent(systemPercent)
                + " processCpuPct=" + formatPercent(processCpu < 0.0 ? -1.0 : processCpu * 100.0)
                + " systemCpuPct=" + formatPercent(systemCpu < 0.0 ? -1.0 : systemCpu * 100.0)
                + " threads=" + threads.getThreadCount()
                + " daemonThreads=" + threads.getDaemonThreadCount()
                + " peakThreads=" + threads.getPeakThreadCount()
                + " gcTotalCount=" + gcCount
                + " gcTotalTimeMs=" + gcMillis
                + " gcSinceSample=" + gcCountDelta + "/" + gcMillisDelta + "ms"
                + " gcPools={" + gc + "}"
                + " nmtStatus=" + nativeMemory.status()
                + " nmtMode=" + nativeMemory.note()
                + " nmtReserved=" + nativeMemory.reserved()
                + " nmtCommitted=" + nativeMemory.committed()
                + " nmtTop={" + nativeMemory.topCategories() + "}"
                + " memoryPools={" + pools + "}";
    }

    private static void reportNativeMemoryStatus() {
        if (nmtStatusLogged || "not-checked".equals(nativeMemory.status())) return;
        nmtStatusLogged = true;
        if ("disabled".equals(nativeMemory.status())) {
            AiLogClient.addCustomLocal("INFO", "NMT-STATUS",
                    "Native Memory Tracking is disabled. It cannot be enabled after JVM startup. "
                            + "For a diagnostic run, add -XX:NativeMemoryTracking=summary to TLauncher JVM arguments and restart. "
                            + "Oracle documents approximately 5-10% overhead; NMT does not cover third-party native/JNI allocations.");
        } else if ("jcmd-unavailable".equals(nativeMemory.status())) {
            AiLogClient.addCustomLocal("INFO", "NMT-STATUS",
                    "jcmd was not found in the active runtime. Native Memory Tracking data is unavailable; "
                            + "use a full JDK 17 runtime containing jcmd and restart with -XX:NativeMemoryTracking=summary.");
        } else if (!"enabled".equals(nativeMemory.status())) {
            AiLogClient.addCustomLocal("WARN", "NMT-STATUS",
                    "Native Memory Tracking query status=" + nativeMemory.status() + "; " + nativeMemory.note());
        } else {
            AiLogClient.addCustomLocal("INFO", "NMT-STATUS",
                    "Native Memory Tracking enabled; total committed=" + nativeMemory.committed()
                            + "; categories={" + nativeMemory.topCategories() + "}.");
        }
    }

    private static void checkPressure(double heapPercent, double systemPercent) {
        if (heapPercent >= 90.0 && !heapPressureWarning) {
            heapPressureWarning = true;
            AiLogClient.addCustomLocal("WARN", "MEMORY-PRESSURE",
                    "JVM heap reached " + formatPercent(heapPercent) + " of its maximum.");
        } else if (heapPercent >= 0.0 && heapPercent < 85.0) {
            heapPressureWarning = false;
        }
        if (systemPercent >= 90.0 && !systemPressureWarning) {
            systemPressureWarning = true;
            AiLogClient.addCustomLocal("WARN", "MEMORY-PRESSURE",
                    "System in-use RAM reached " + formatPercent(systemPercent) + ".");
        } else if (systemPercent >= 0.0 && systemPercent < 85.0) {
            systemPressureWarning = false;
        }
    }

    private static String safeMemoryArguments() {
        List<String> safe = new java.util.ArrayList<>();
        for (String argument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (argument.startsWith("-Xms") || argument.startsWith("-Xmx")
                    || argument.startsWith("-XX:MaxDirectMemorySize=")
                    || argument.startsWith("-XX:NativeMemoryTracking=")
                    || argument.equals("-XX:+DisableExplicitGC")
                    || argument.equals("-XX:-DisableExplicitGC")) {
                safe.add(argument);
            }
        }
        return safe.isEmpty() ? "No explicit heap/native-memory flags found in RuntimeMXBean input arguments."
                : String.join(" ", safe);
    }

    private static String formatBytes(long bytes) {
        return bytes < 0L ? "n/a" : String.format(Locale.ROOT, "%.1fMiB", bytes / 1048576.0);
    }

    private static String formatLimit(long bytes) {
        return bytes < 0L ? "unbounded" : formatBytes(bytes);
    }

    private static String formatDelta(long current, long previous) {
        if (current < 0L || previous < 0L) return "n/a";
        long delta = current - previous;
        if (delta == 0L) return "0.0MiB";
        String sign = delta > 0L ? "+" : "-";
        double absoluteMiB = Math.abs((double) delta) / 1048576.0;
        if (absoluteMiB >= 1024.0) {
            return sign + String.format(Locale.ROOT, "%.2fGiB", absoluteMiB / 1024.0);
        }
        return sign + String.format(Locale.ROOT, "%.1fMiB", absoluteMiB);
    }

    private static String formatPercent(double percent) {
        return !Double.isFinite(percent) || percent < 0.0
                ? "n/a" : String.format(Locale.ROOT, "%.1f%%", percent);
    }

    private static String safeName(String value) {
        return value == null ? "unknown" : value.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    public record MemorySnapshot(
            long heapUsedBytes, long heapCommittedBytes, long heapMaxBytes,
            long nonHeapUsedBytes, long nonHeapCommittedBytes,
            long directBufferBytes, long directBufferCapacityBytes, long directBufferCount,
            long mappedBufferBytes, long mappedBufferCapacityBytes, long mappedBufferCount,
            long processWorkingSetBytes, long processPrivateWorkingSetBytes,
            long processPrivateBytes, long processVirtualBytes, long processVirtualCommittedBytes,
            long systemUsedBytes, long systemTotalBytes, long systemAvailableBytes,
            long systemCommittedBytes, long systemCommitLimitBytes, long systemCacheBytes,
            long systemPagedPoolBytes, long systemNonPagedPoolBytes,
            String processMemorySource, String systemMemorySource,
            String nativeMemoryStatus, String nativeMemoryReserved, String nativeMemoryCommitted,
            String nativeMemoryTopCategories, String nativeMemoryNote) {
        public static MemorySnapshot empty() {
            return new MemorySnapshot(-1L,-1L,-1L,-1L,-1L,-1L,-1L,-1L,-1L,-1L,-1L,
                    -1L,-1L,-1L,-1L,-1L,-1L,-1L,-1L,-1L,-1L,-1L,-1L,-1L,
                    "not-sampled","not-sampled","not-checked","n/a","n/a","n/a","not queried");
        }
    }
}
