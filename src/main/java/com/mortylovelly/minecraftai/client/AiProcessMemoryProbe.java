package com.mortylovelly.minecraftai.client;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads process and OS memory counters independently from Java heap telemetry.
 * Windows uses the documented Win32_PerfFormattedData performance counter classes,
 * which expose Task Manager's private working set and system Available/Committed values.
 */
public final class AiProcessMemoryProbe {
    private static final Pattern TASKLIST_MEMORY = Pattern.compile(",\"([^\"]+)\"\\s*$");

    private AiProcessMemoryProbe() {}

    public static Snapshot read() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) return readWindows();
        if (Files.isRegularFile(Path.of("/proc/self/status"))) return readProcStatus();
        return readPortable();
    }

    private static Snapshot readWindows() {
        long pid = ProcessHandle.current().pid();
        String script = "$targetPid = " + pid + "; "
                + "$p = Get-CimInstance -ClassName Win32_PerfFormattedData_PerfProc_Process "
                + "-Filter \"IDProcess = $targetPid\" -ErrorAction Stop; "
                + "$m = Get-CimInstance -ClassName Win32_PerfFormattedData_PerfOS_Memory -ErrorAction Stop; "
                + "if ($null -eq $p -or $null -eq $m) { exit 3 }; "
                + "[Console]::WriteLine(('{0}|{1}|{2}|{3}|{4}|{5}|{6}|{7}|{8}|{9}' -f "
                + "$p.WorkingSet,$p.WorkingSetPrivate,$p.PrivateBytes,$p.VirtualBytes,"
                + "$m.CommittedBytes,$m.CommitLimit,$m.CacheBytes,$m.AvailableBytes,"
                + "$m.PoolPagedBytes,$m.PoolNonpagedBytes))";

        Process process = null;
        try {
            process = new ProcessBuilder("powershell.exe", "-NoLogo", "-NoProfile",
                    "-NonInteractive", "-Command", script)
                    .redirectErrorStream(true).start();
            if (!process.waitFor(3500L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return readWindowsTaskListFallback();
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (process.exitValue() != 0) return readWindowsTaskListFallback();

            String line = lastNonEmptyLine(output);
            String[] fields = line.split("\\|", -1);
            if (fields.length != 10) return readWindowsTaskListFallback();
            long[] values = new long[10];
            for (int i = 0; i < fields.length; i++) values[i] = parseLong(fields[i]);
            return new Snapshot(values[0], values[1], values[2], values[3],
                    values[4], values[5], values[6], values[7], values[8], values[9],
                    "windows-perf-wmi");
        } catch (Exception ignored) {
            if (process != null) process.destroyForcibly();
            return readWindowsTaskListFallback();
        }
    }

    private static Snapshot readWindowsTaskListFallback() {
        long workingSet = -1L;
        Process process = null;
        try {
            process = new ProcessBuilder("tasklist.exe", "/FI",
                    "PID eq " + ProcessHandle.current().pid(), "/FO", "CSV", "/NH")
                    .redirectErrorStream(true).start();
            if (!process.waitFor(1500L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return Snapshot.unavailable("tasklist-timeout");
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            for (String line : output.split("\\R")) {
                if (!line.contains("\"" + ProcessHandle.current().pid() + "\"")) continue;
                Matcher matcher = TASKLIST_MEMORY.matcher(line);
                if (matcher.find()) {
                    String digits = matcher.group(1).replaceAll("[^0-9]", "");
                    if (!digits.isEmpty()) workingSet = Long.parseLong(digits) * 1024L;
                }
            }
        } catch (Exception ignored) {
            if (process != null) process.destroyForcibly();
        }
        return new Snapshot(workingSet, -1L, -1L, -1L,
                -1L, -1L, -1L, -1L, -1L, -1L, "tasklist-working-set-only");
    }

    private static Snapshot readProcStatus() {
        long rss = -1L, anon = -1L, virtual = -1L, swap = -1L;
        try {
            for (String line : Files.readAllLines(Path.of("/proc/self/status"), StandardCharsets.US_ASCII)) {
                if (line.startsWith("VmRSS:")) rss = parseKilobytes(line);
                else if (line.startsWith("RssAnon:")) anon = parseKilobytes(line);
                else if (line.startsWith("VmSize:")) virtual = parseKilobytes(line);
                else if (line.startsWith("VmSwap:")) swap = parseKilobytes(line);
            }
        } catch (Exception ignored) {
            return Snapshot.unavailable("proc-status-unavailable");
        }
        long memAvailable = readMemInfoKilobytes("MemAvailable:");
        long cached = readMemInfoKilobytes("Cached:");
        return new Snapshot(rss, anon, -1L, virtual,
                -1L, -1L, cached, memAvailable, -1L, -1L, "proc-self-status;swap=" + swap);
    }

    private static Snapshot readPortable() {
        Process process = null;
        try {
            process = new ProcessBuilder("ps", "-o", "rss=", "-p",
                    Long.toString(ProcessHandle.current().pid()))
                    .redirectErrorStream(true).start();
            if (!process.waitFor(1000L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return Snapshot.unavailable("ps-timeout");
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            String digits = output.replaceAll("[^0-9]", "");
            long rss = digits.isEmpty() ? -1L : Long.parseLong(digits) * 1024L;
            return new Snapshot(rss, -1L, -1L, -1L,
                    -1L, -1L, -1L, -1L, -1L, -1L, "ps-rss-only");
        } catch (Exception ignored) {
            if (process != null) process.destroyForcibly();
            return Snapshot.unavailable("process-query-unavailable");
        }
    }

    private static long parseKilobytes(String line) {
        String digits = line.replaceAll("[^0-9]", "");
        return digits.isEmpty() ? -1L : Long.parseLong(digits) * 1024L;
    }

    private static long readMemInfoKilobytes(String key) {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/meminfo"), StandardCharsets.US_ASCII)) {
                if (line.startsWith(key)) return parseKilobytes(line);
            }
        } catch (Exception ignored) {
            // Keep the system counter unavailable rather than substituting a misleading value.
        }
        return -1L;
    }

    private static long parseLong(String value) {
        try {
            String trimmed = value.trim();
            return trimmed.isEmpty() ? -1L : Long.parseLong(trimmed);
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private static String lastNonEmptyLine(String text) {
        String[] lines = text.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            if (!lines[i].isBlank()) return lines[i].trim();
        }
        return "";
    }

    public record Snapshot(
            long workingSetBytes,
            long privateWorkingSetBytes,
            long privateBytes,
            long virtualBytes,
            long systemCommittedBytes,
            long systemCommitLimitBytes,
            long systemCacheBytes,
            long systemAvailableBytes,
            long systemPagedPoolBytes,
            long systemNonPagedPoolBytes,
            String source) {
        public static Snapshot unavailable(String source) {
            return new Snapshot(-1L, -1L, -1L, -1L, -1L, -1L, -1L, -1L, -1L, -1L, source);
        }
    }
}
