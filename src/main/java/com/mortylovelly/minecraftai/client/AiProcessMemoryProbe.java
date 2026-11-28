package com.mortylovelly.minecraftai.client;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads process and OS memory counters independently from Java heap telemetry.
 * On Windows GlobalMemoryStatusEx supplies real available physical memory
 * (including reclaimable standby/cache pages); Win32_Process supplies a
 * fallback when the optional performance-counter WMI classes are unavailable.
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
        String nativeMemoryType = "using System;using System.Runtime.InteropServices;"
                + "public class AiAgentMemoryStatus{"
                + "[StructLayout(LayoutKind.Sequential)]public class MEMORYSTATUSEX{"
                + "public uint dwLength=(uint)Marshal.SizeOf(typeof(MEMORYSTATUSEX));"
                + "public uint dwMemoryLoad;public ulong ullTotalPhys;public ulong ullAvailPhys;"
                + "public ulong ullTotalPageFile;public ulong ullAvailPageFile;public ulong ullTotalVirtual;"
                + "public ulong ullAvailVirtual;public ulong ullAvailExtendedVirtual;}"
                + "[DllImport(\"kernel32.dll\",SetLastError=true)]"
                + "public static extern bool GlobalMemoryStatusEx([In,Out] MEMORYSTATUSEX lpBuffer);}";
        String script = "$targetPid = " + pid + "; "
                + "$p = Get-CimInstance -ClassName Win32_Process -Filter \"ProcessId = $targetPid\" -ErrorAction Stop | Select-Object -First 1; "
                + "if ($null -eq $p) { exit 3 }; "
                + "$perf = $null; $m = $null; "
                + "try { $perf = Get-CimInstance -ClassName Win32_PerfFormattedData_PerfProc_Process "
                + "-Filter \"IDProcess = $targetPid\" -ErrorAction Stop | Select-Object -First 1 } catch { }; "
                + "try { $m = Get-CimInstance -ClassName Win32_PerfFormattedData_PerfOS_Memory -ErrorAction Stop } catch { }; "
                + "$nativeType = '" + nativeMemoryType + "'; "
                + "Add-Type -TypeDefinition $nativeType -ErrorAction Stop; "
                + "$mem = New-Object -TypeName 'AiAgentMemoryStatus+MEMORYSTATUSEX'; "
                + "if (-not [AiAgentMemoryStatus]::GlobalMemoryStatusEx($mem)) { exit 4 }; "
                + "$working = if ($null -ne $perf) { [long]$perf.WorkingSet } else { [long]$p.WorkingSetSize }; "
                + "$privateWorking = if ($null -ne $perf) { [long]$perf.WorkingSetPrivate } else { -1L }; "
                + "$privateBytes = if ($null -ne $perf) { [long]$perf.PrivateBytes } else { [long]$p.PrivatePageCount }; "
                + "$virtual = if ($null -ne $perf) { [long]$perf.VirtualBytes } else { [long]$p.VirtualSize }; "
                + "$committed = if ($null -ne $m) { [long]$m.CommittedBytes } else { -1L }; "
                + "$limit = if ($null -ne $m) { [long]$m.CommitLimit } else { -1L }; "
                + "$cache = if ($null -ne $m) { [long]$m.CacheBytes } else { -1L }; "
                + "$paged = if ($null -ne $m) { [long]$m.PoolPagedBytes } else { -1L }; "
                + "$nonpaged = if ($null -ne $m) { [long]$m.PoolNonpagedBytes } else { -1L }; "
                + "$processSource = if ($null -ne $perf) { 'perf-process' } else { 'win32-process-fallback' }; "
                + "$systemSource = if ($null -ne $m) { 'perf-system' } else { 'globalmemory-only' }; "
                + "[Console]::WriteLine(('{0}|{1}|{2}|{3}|{4}|{5}|{6}|{7}|{8}|{9}|{10}' -f "
                + "$working,$privateWorking,$privateBytes,$virtual,$committed,$limit,$cache,"
                + "$mem.ullAvailPhys,$paged,$nonpaged,($processSource + ';' + $systemSource)))";

        Process process = null;
        try {
            process = new ProcessBuilder("powershell.exe", "-NoLogo", "-NoProfile",
                    "-NonInteractive", "-Command", script)
                    .redirectErrorStream(true).start();
            if (!process.waitFor(6000L, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return readWindowsTaskListFallback("powershell-timeout");
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (process.exitValue() != 0) {
                return readWindowsTaskListFallback("powershell-exit-" + process.exitValue() + ":" + compact(output));
            }

            String line = lastNonEmptyLine(output);
            String[] fields = line.split("\\|", -1);
            if (fields.length != 11) return readWindowsTaskListFallback("unexpected-powershell-output:" + compact(output));
            long[] values = new long[10];
            for (int i = 0; i < values.length; i++) values[i] = parseLong(fields[i]);
            return new Snapshot(values[0], values[1], values[2], values[3],
                    values[4], values[5], values[6], values[7], values[8], values[9],
                    "windows-globalmemorystatusex;" + fields[10]);
        } catch (Exception error) {
            if (process != null) process.destroyForcibly();
            return readWindowsTaskListFallback(error.getClass().getSimpleName() + ":" + compact(error.getMessage()));
        }
    }

    private static Snapshot readWindowsTaskListFallback(String reason) {
        long workingSet = -1L;
        Process process = null;
        try {
            process = new ProcessBuilder("tasklist.exe", "/FI",
                    "PID eq " + ProcessHandle.current().pid(), "/FO", "CSV", "/NH")
                    .redirectErrorStream(true).start();
            if (!process.waitFor(1500L, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return Snapshot.unavailable("tasklist-timeout;windows-query=" + compact(reason));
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
                -1L, -1L, -1L, -1L, -1L, -1L,
                "tasklist-working-set-only;windows-query=" + compact(reason));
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
            if (!process.waitFor(1000L, TimeUnit.MILLISECONDS)) {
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

    private static String compact(String value) {
        if (value == null || value.isBlank()) return "no-details";
        String safe = value.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ')
                .replace('|', '/').replaceAll("\\s+", " ").trim();
        return safe.length() > 200 ? safe.substring(0, 200) + "…" : safe;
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