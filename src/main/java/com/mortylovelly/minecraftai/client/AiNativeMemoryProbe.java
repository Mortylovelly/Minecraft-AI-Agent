package com.mortylovelly.minecraftai.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Optional HotSpot Native Memory Tracking reader.
 * NMT must be enabled before the JVM starts; this class only reads it through jcmd.
 */
public final class AiNativeMemoryProbe {
    private static final Pattern TOTAL = Pattern.compile("(?m)^Total:\\s*reserved=([^,]+),\\s*committed=([^\\r\\n]+)");
    private static final Pattern CATEGORY = Pattern.compile("(?m)^\\s*-\\s*(.+?)\\s+\\(reserved=([^,]+),\\s*committed=([^\\)]+)\\)");
    private static boolean baselineCreated;

    private AiNativeMemoryProbe() {}

    public static synchronized Snapshot read() {
        String executable = findJcmd();
        if (executable == null) {
            return new Snapshot("jcmd-unavailable", "n/a", "n/a", "n/a",
                    "jcmd was not found beside the active Java runtime or on PATH.");
        }

        String mode = baselineCreated ? "summary.diff" : "summary";
        Result result = run(executable, mode);
        if (result == null) {
            return new Snapshot("attach-failed", "n/a", "n/a", "n/a",
                    "jcmd could not attach to this Minecraft JVM.");
        }

        String lower = result.output().toLowerCase(Locale.ROOT);
        if (lower.contains("native memory tracking is not enabled")
                || lower.contains("native memory tracking is disabled")) {
            return new Snapshot("disabled", "n/a", "n/a", "n/a",
                    "Restart the game with -XX:NativeMemoryTracking=summary to collect JVM native memory.");
        }
        if (result.exitCode() != 0) {
            return new Snapshot("attach-failed", "n/a", "n/a", "n/a",
                    compact(result.output(), 260));
        }

        Matcher total = TOTAL.matcher(result.output());
        if (!total.find()) {
            return new Snapshot("unparsed", "n/a", "n/a", "n/a",
                    compact(result.output(), 260));
        }

        String reserved = total.group(1).trim();
        String committed = total.group(2).trim();
        String categories = summarizeCategories(result.output());

        if (!baselineCreated) {
            Result baseline = run(executable, "baseline");
            baselineCreated = baseline != null && baseline.exitCode() == 0;
            mode = baselineCreated ? "summary; baseline-established" : "summary; baseline-failed";
        }

        return new Snapshot("enabled", reserved, committed, categories, mode);
    }

    private static Result run(String executable, String operation) {
        Process process = null;
        try {
            List<String> command = new ArrayList<>();
            command.add(executable);
            command.add(Long.toString(ProcessHandle.current().pid()));
            command.add("VM.native_memory");
            command.add(operation);
            if (!"baseline".equals(operation)) command.add("scale=MB");

            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!process.waitFor(6000L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return null;
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return new Result(process.exitValue(), output);
        } catch (IOException | InterruptedException ignored) {
            if (ignored instanceof InterruptedException) Thread.currentThread().interrupt();
            if (process != null) process.destroyForcibly();
            return null;
        }
    }

    private static String findJcmd() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String executable = os.contains("win") ? "jcmd.exe" : "jcmd";
        List<Path> candidates = new ArrayList<>();
        String javaHome = System.getProperty("java.home", "");
        if (!javaHome.isBlank()) {
            Path home = Path.of(javaHome);
            candidates.add(home.resolve("bin").resolve(executable));
            if (home.getParent() != null) candidates.add(home.getParent().resolve("bin").resolve(executable));
            if (home.getParent() != null && home.getParent().getParent() != null) {
                candidates.add(home.getParent().getParent().resolve("bin").resolve(executable));
            }
        }
        String envHome = System.getenv("JAVA_HOME");
        if (envHome != null && !envHome.isBlank()) candidates.add(Path.of(envHome).resolve("bin").resolve(executable));
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) return candidate.toAbsolutePath().toString();
        }
        return executable;
    }

    private static String summarizeCategories(String output) {
        Matcher matcher = CATEGORY.matcher(output);
        List<String> categories = new ArrayList<>();
        while (matcher.find() && categories.size() < 8) {
            categories.add(matcher.group(1).trim() + "=" + matcher.group(3).trim());
        }
        return categories.isEmpty() ? "n/a" : String.join(" | ", categories);
    }

    private static String compact(String value, int maxLength) {
        if (value == null || value.isBlank()) return "no details";
        String oneLine = value.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").trim();
        return oneLine.length() > maxLength ? oneLine.substring(0, maxLength) + "…" : oneLine;
    }

    private record Result(int exitCode, String output) {}

    public record Snapshot(String status, String reserved, String committed,
                           String topCategories, String note) {
        public static Snapshot notChecked() {
            return new Snapshot("not-checked", "n/a", "n/a", "n/a", "not queried");
        }
    }
}
