package com.nextgen.agent.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nextgen.controlplane.EnvConfig;
import com.nextgen.controlplane.task.TaskKindDomain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Executes arbitrary real-world user workloads (uploaded folders, scripts, compiled Java/JARs,
 * Node.js, shell scripts, and datasets) inside an isolated temporary directory on a worker node.
 *
 * <p>Implements {@link TaskExecutor} for remote execution over {@link TaskChannelClient} AND exposes
 * {@link #executeLocal(String, CustomWorkloadSpec, TaskEventSink, Map)} so REST / Desktop local
 * fallback paths share the exact same runtime, security checks, dataset partitioner, and output
 * verification logic without code duplication.
 */
public final class CustomWorkloadExecutor implements TaskExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(CustomWorkloadExecutor.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_OUTPUT_CHARS = 256 * 1024;
    private static final long DEFAULT_TIMEOUT_SECONDS = 120L;
    private static final long MAX_ALLOWED_TIMEOUT_SECONDS = 3600L;
    private static final Pattern JAVA_PACKAGE_PATTERN =
            Pattern.compile("(?m)^\\s*package\\s+([a-zA-Z0-9_.]+)\\s*;");

    private final ConcurrentHashMap<String, Process> runningProcesses = new ConcurrentHashMap<>();
    private final java.util.Set<String> cancelledTasks = ConcurrentHashMap.newKeySet();

    public record FileEntry(String name, String content, String encoding) {}

    public record CustomWorkloadSpec(
            String taskName,
            String jobId,
            String entrypoint,
            String arguments,
            List<FileEntry> files,
            int shardIndex,
            int shardTotal,
            double shardWeight,
            long lineStart,
            long lineEnd,
            List<String> targetNodeIds,
            long timeoutSeconds
    ) {}

    public record CustomExecutionOutcome(
            boolean ok,
            String status,
            int exitCode,
            long durationMs,
            String stdout,
            String stderr,
            String sha256,
            String workerHostname,
            int shardIndex,
            int shardTotal,
            double shardWeight,
            boolean timedOut,
            boolean cancelled,
            Map<String, Object> metrics
    ) {}

    @Override
    public TaskKindDomain kind() {
        return TaskKindDomain.CUSTOM_WORKLOAD;
    }

    @Override
    public String execute(String taskId, String payloadJson, TaskEventSink events) throws Exception {
        CustomWorkloadSpec spec = parseSpec(payloadJson);
        CustomExecutionOutcome outcome = executeLocal(taskId, spec, events, runningProcesses, cancelledTasks);
        if (!outcome.ok()) {
            String detail = !outcome.stderr().isBlank() ? outcome.stderr() : outcome.stdout();
            if (detail.length() > 800) {
                detail = detail.substring(0, 800) + "...";
            }
            String reason = outcome.cancelled()
                    ? "Workload cancelled"
                    : (outcome.timedOut()
                        ? "Workload timed out after " + resolveTimeoutSeconds(spec.timeoutSeconds()) + "s"
                        : "Workload exited with code " + outcome.exitCode());
            throw new IllegalStateException(detail.isBlank() ? reason : reason + ": " + detail);
        }
        return outcomeToJson(outcome);
    }

    @Override
    public void cancel(String taskId) {
        if (taskId != null) {
            cancelledTasks.add(taskId);
        }
        Process process = runningProcesses.get(taskId);
        if (process != null) {
            LOG.info("Cancelling running custom workload process for task {}", taskId);
            terminateProcessTree(process);
        }
    }

    public static CustomWorkloadSpec parseSpec(String payloadJson) throws IOException {
        if (payloadJson == null || payloadJson.isBlank()) {
            throw new IllegalArgumentException("CUSTOM_WORKLOAD payload must not be blank");
        }
        JsonNode root = MAPPER.readTree(payloadJson);
        String taskName = textOf(root, "task_name", "taskName", "");
        String jobId = textOf(root, "job_id", "jobId", "");
        String entrypoint = textOf(root, "entrypoint", "entrypoint", "");
        String arguments = textOf(root, "arguments", "arguments", "");
        int shardIndex = root.has("shard_index")
                ? root.path("shard_index").asInt(0) : root.path("shardIndex").asInt(0);
        int shardTotal = root.has("shard_total")
                ? root.path("shard_total").asInt(1) : root.path("shardTotal").asInt(1);
        double shardWeight = root.has("shard_weight")
                ? root.path("shard_weight").asDouble(1.0) : root.path("shardWeight").asDouble(1.0);
        long lineStart = root.has("line_start")
                ? root.path("line_start").asLong(-1L) : root.path("lineStart").asLong(-1L);
        long lineEnd = root.has("line_end")
                ? root.path("line_end").asLong(-1L) : root.path("lineEnd").asLong(-1L);
        long timeoutSeconds = root.has("timeout_seconds")
                ? root.path("timeout_seconds").asLong(0L) : root.path("timeoutSeconds").asLong(0L);

        List<FileEntry> files = new ArrayList<>();
        JsonNode filesNode = root.path("files");
        if (filesNode.isArray()) {
            for (JsonNode fn : filesNode) {
                String name = textOf(fn, "name", "name", "");
                String content = fn.path("content").asText("");
                String encoding = textOf(fn, "encoding", "encoding", "utf-8");
                if (!name.isBlank()) {
                    files.add(new FileEntry(name, content, encoding));
                }
            }
        }
        if (entrypoint.isBlank() && !files.isEmpty()) {
            entrypoint = files.get(0).name();
        }

        List<String> targetNodeIds = new ArrayList<>();
        JsonNode targets = root.has("target_node_ids")
                ? root.get("target_node_ids") : root.get("targetNodeIds");
        if (targets != null && targets.isArray()) {
            for (JsonNode n : targets) {
                String id = n.asText("").trim();
                if (!id.isBlank()) {
                    targetNodeIds.add(id);
                }
            }
        }
        String singleTarget = textOf(root, "target_node_id", "targetNodeId", "").trim();
        if (!singleTarget.isBlank() && !targetNodeIds.contains(singleTarget)) {
            targetNodeIds.add(singleTarget);
        }

        return new CustomWorkloadSpec(
                taskName, jobId, entrypoint, arguments, files,
                shardIndex, Math.max(1, shardTotal), shardWeight,
                lineStart, lineEnd, targetNodeIds, timeoutSeconds);
    }

    public static String outcomeToJson(CustomExecutionOutcome outcome) throws IOException {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("ok", outcome.ok());
        node.put("status", outcome.status());
        node.put("exit_code", outcome.exitCode());
        node.put("duration_ms", outcome.durationMs());
        node.put("stdout", outcome.stdout());
        node.put("stderr", outcome.stderr());
        node.put("sha256", outcome.sha256());
        node.put("worker_hostname", outcome.workerHostname());
        node.put("shard_index", outcome.shardIndex());
        node.put("shard_total", outcome.shardTotal());
        node.put("shard_weight", outcome.shardWeight());
        if (outcome.metrics() != null && !outcome.metrics().isEmpty()) {
            node.set("metrics", MAPPER.valueToTree(outcome.metrics()));
        }
        return node.toString();
    }

    public static CustomExecutionOutcome executeLocal(
            String taskId,
            CustomWorkloadSpec spec,
            TaskEventSink events,
            Map<String, Process> processTracker) {
        return executeLocal(taskId, spec, events, processTracker, null);
    }

    public static CustomExecutionOutcome executeLocal(
            String taskId,
            CustomWorkloadSpec spec,
            TaskEventSink events,
            Map<String, Process> processTracker,
            java.util.Set<String> cancelledSet) {
        long startMs = System.currentTimeMillis();
        String workerHost = resolveHostname();

        if (!isExecutionEnabled()) {
            String msg = "Custom workload execution is disabled on this node (CUSTOM_TASK_EXEC_ENABLED=false)";
            return new CustomExecutionOutcome(false, "FAILED", -1,
                    System.currentTimeMillis() - startMs, "", msg, sha256Hex(""),
                    workerHost, spec.shardIndex(), spec.shardTotal(), spec.shardWeight(),
                    false, false, Collections.emptyMap());
        }
        if (spec.entrypoint() == null || spec.entrypoint().isBlank()) {
            return new CustomExecutionOutcome(false, "FAILED", -1,
                    System.currentTimeMillis() - startMs, "", "No entrypoint specified",
                    sha256Hex(""), workerHost, spec.shardIndex(), spec.shardTotal(),
                    spec.shardWeight(), false, false, Collections.emptyMap());
        }

        Path tempDir = null;
        try {
            String safePrefix = (taskId == null ? "task" : taskId).replaceAll("[^a-zA-Z0-9_-]", "_");
            tempDir = Files.createTempDirectory("ng-workload-" + safePrefix + "-");

            for (FileEntry file : spec.files()) {
                Path target = resolveSafePath(tempDir, file.name());
                if (target.getParent() != null) {
                    Files.createDirectories(target.getParent());
                }
                byte[] bytes = "base64".equalsIgnoreCase(file.encoding())
                        ? Base64.getDecoder().decode(file.content() == null ? "" : file.content())
                        : (file.content() == null ? "" : file.content()).getBytes(StandardCharsets.UTF_8);
                Files.write(target, bytes);
            }

            Path entryPath = resolveEntrypointPath(tempDir, spec.entrypoint());
            if (!Files.exists(entryPath)) {
                String msg = "Entrypoint not found in uploaded workspace: " + spec.entrypoint();
                return new CustomExecutionOutcome(false, "FAILED", -1,
                        System.currentTimeMillis() - startMs, "", msg, sha256Hex(""),
                        workerHost, spec.shardIndex(), spec.shardTotal(), spec.shardWeight(),
                        false, false, Collections.emptyMap());
            }

            String lower = entryPath.getFileName().toString().toLowerCase(Locale.ROOT);
            List<String> args = tokenizeArguments(spec.arguments());
            long timeoutSec = resolveTimeoutSeconds(spec.timeoutSeconds());

            if (isStructuredDataset(lower)) {
                DatasetResult datasetResult = analyzeDatasetFile(
                        tempDir.relativize(entryPath).toString().replace('\\', '/'),
                        entryPath, spec, events);
                long dur = System.currentTimeMillis() - startMs;
                return new CustomExecutionOutcome(true, "COMPLETED", 0, dur,
                        datasetResult.stdout(), "", sha256Hex(datasetResult.stdout()),
                        workerHost, spec.shardIndex(), spec.shardTotal(), spec.shardWeight(),
                        false, false, datasetResult.metrics());
            }

            if (isExecutableExtension(lower)) {
                return executeProcessEntrypoint(
                        taskId, tempDir, entryPath, lower, args, spec,
                        workerHost, startMs, timeoutSec, events, processTracker, cancelledSet);
            }

            // Generic binary or unrecognized data file verification
            byte[] raw = Files.readAllBytes(entryPath);
            String fileHash = sha256Hex(raw);
            String relName = tempDir.relativize(entryPath).toString().replace('\\', '/');
            StringBuilder out = new StringBuilder();
            out.append("Processed file: ").append(relName).append('\n');
            out.append("Size: ").append(raw.length).append(" bytes\n");
            out.append("File SHA-256: ").append(fileHash).append('\n');
            if (events != null) {
                events.logLine("Processed file: " + relName + " (" + raw.length + " bytes)", false);
            }
            String stdout = out.toString();
            return new CustomExecutionOutcome(true, "COMPLETED", 0,
                    System.currentTimeMillis() - startMs, stdout, "",
                    sha256Hex(stdout), workerHost, spec.shardIndex(), spec.shardTotal(),
                    spec.shardWeight(), false, false,
                    Map.of("bytes", raw.length, "file_sha256", fileHash));
        } catch (Exception e) {
            LOG.warn("Custom workload {} failed: {}", taskId, e.getMessage());
            long dur = System.currentTimeMillis() - startMs;
            String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            if (events != null) {
                events.logLine(err, true);
            }
            return new CustomExecutionOutcome(false, "FAILED", -1, dur, "", err, sha256Hex(""),
                    workerHost, spec.shardIndex(), spec.shardTotal(), spec.shardWeight(),
                    false, false, Collections.emptyMap());
        } finally {
            if (taskId != null && processTracker != null) {
                processTracker.remove(taskId);
            }
            if (taskId != null && cancelledSet != null) {
                cancelledSet.remove(taskId);
            }
            deleteRecursivelyQuietly(tempDir);
        }
    }

    private static CustomExecutionOutcome executeProcessEntrypoint(
            String taskId,
            Path tempDir,
            Path entryPath,
            String lowerName,
            List<String> args,
            CustomWorkloadSpec spec,
            String workerHost,
            long startMs,
            long timeoutSeconds,
            TaskEventSink events,
            Map<String, Process> processTracker,
            java.util.Set<String> cancelledSet) throws IOException, InterruptedException {

        List<String> command;
        String compileStdout = "";
        String compileStderr = "";

        if (lowerName.endsWith(".py")) {
            command = new ArrayList<>(resolvePythonCommand());
            command.add("-u");
            command.add(entryPath.toString());
            command.addAll(args);
        } else if (lowerName.endsWith(".java")) {
            Path classesDir = Files.createDirectories(tempDir.resolve(".ng_classes"));
            List<String> javaFiles;
            try (Stream<Path> walk = Files.walk(tempDir)) {
                javaFiles = walk.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".java"))
                        .map(Path::toString)
                        .toList();
            }
            List<String> javacCmd = new ArrayList<>();
            javacCmd.add("javac");
            javacCmd.add("-d");
            javacCmd.add(classesDir.toString());
            javacCmd.addAll(javaFiles);
            ProcessResult compileRes = runSimpleProcess(tempDir, javacCmd, spec, workerHost, timeoutSeconds, null, null, null, null);
            compileStdout = compileRes.stdout();
            compileStderr = compileRes.stderr();
            if (compileRes.exitCode() != 0) {
                long dur = System.currentTimeMillis() - startMs;
                String out = compileStdout;
                String err = compileStderr.isBlank() ? "javac compilation failed" : compileStderr;
                if (events != null && !err.isBlank()) {
                    events.logLine(err, true);
                }
                return new CustomExecutionOutcome(false, "FAILED", compileRes.exitCode(), dur,
                        out, err, sha256Hex(out), workerHost, spec.shardIndex(), spec.shardTotal(),
                        spec.shardWeight(), compileRes.timedOut(), false, Collections.emptyMap());
            }
            String mainClass = resolveJavaMainClass(tempDir, entryPath);
            command = new ArrayList<>();
            command.add("java");
            command.add("-cp");
            command.add(classesDir.toString());
            command.add(mainClass);
            command.addAll(args);
        } else if (lowerName.endsWith(".jar")) {
            command = new ArrayList<>();
            command.add("java");
            command.add("-jar");
            command.add(entryPath.toString());
            command.addAll(args);
        } else if (lowerName.endsWith(".js") || lowerName.endsWith(".mjs")) {
            command = new ArrayList<>();
            command.add("node");
            command.add(entryPath.toString());
            command.addAll(args);
        } else if (lowerName.endsWith(".sh")) {
            try {
                entryPath.toFile().setExecutable(true);
            } catch (SecurityException ignored) {}
            command = new ArrayList<>();
            command.add("sh");
            command.add(entryPath.toString());
            command.addAll(args);
        } else if (lowerName.endsWith(".bat") || lowerName.endsWith(".cmd")) {
            if (!isWindows()) {
                return new CustomExecutionOutcome(false, "FAILED", -1,
                        System.currentTimeMillis() - startMs, "",
                        ".bat/.cmd scripts require a Windows worker node", sha256Hex(""),
                        workerHost, spec.shardIndex(), spec.shardTotal(), spec.shardWeight(),
                        false, false, Collections.emptyMap());
            }
            command = new ArrayList<>();
            command.add("cmd.exe");
            command.add("/c");
            command.add(entryPath.toString());
            command.addAll(args);
        } else if (lowerName.endsWith(".ps1")) {
            command = new ArrayList<>();
            command.add(isWindows() ? "powershell" : "pwsh");
            command.add("-NoProfile");
            command.add("-ExecutionPolicy");
            command.add("Bypass");
            command.add("-File");
            command.add(entryPath.toString());
            command.addAll(args);
        } else {
            return new CustomExecutionOutcome(false, "FAILED", -1,
                    System.currentTimeMillis() - startMs, "",
                    "Unsupported executable extension: " + lowerName, sha256Hex(""),
                    workerHost, spec.shardIndex(), spec.shardTotal(), spec.shardWeight(),
                    false, false, Collections.emptyMap());
        }

        ProcessResult runRes = runSimpleProcess(
                tempDir, command, spec, workerHost, timeoutSeconds, taskId, events, processTracker, cancelledSet);
        String fullStdout = compileStdout.isEmpty() ? runRes.stdout() : compileStdout + "\n" + runRes.stdout();
        String fullStderr = compileStderr.isEmpty() ? runRes.stderr() : compileStderr + "\n" + runRes.stderr();
        long dur = System.currentTimeMillis() - startMs;
        boolean ok = !runRes.timedOut() && !runRes.cancelled() && runRes.exitCode() == 0;
        String status = runRes.cancelled() ? "CANCELLED" : (ok ? "COMPLETED" : "FAILED");
        return new CustomExecutionOutcome(
                ok, status, runRes.exitCode(), dur, fullStdout, fullStderr, sha256Hex(fullStdout),
                workerHost, spec.shardIndex(), spec.shardTotal(), spec.shardWeight(),
                runRes.timedOut(), runRes.cancelled(), Collections.emptyMap());
    }

    private record ProcessResult(int exitCode, String stdout, String stderr, boolean timedOut, boolean cancelled) {}

    private static ProcessResult runSimpleProcess(
            Path workDir,
            List<String> command,
            CustomWorkloadSpec spec,
            String workerHost,
            long timeoutSeconds,
            String taskId,
            TaskEventSink events,
            Map<String, Process> processTracker,
            java.util.Set<String> cancelledSet) throws IOException, InterruptedException {

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workDir.toFile());
        Map<String, String> env = pb.environment();
        env.put("PYTHONUNBUFFERED", "1");
        env.put("NX_TASK_ID", taskId == null ? "" : taskId);
        env.put("NX_JOB_ID", spec.jobId() == null ? "" : spec.jobId());
        env.put("NX_SHARD_INDEX", String.valueOf(spec.shardIndex()));
        env.put("NX_SHARD_TOTAL", String.valueOf(spec.shardTotal()));
        env.put("NX_SHARD_WEIGHT", String.format(Locale.ROOT, "%.4f", spec.shardWeight()));
        env.put("NX_LINE_START", String.valueOf(spec.lineStart()));
        env.put("NX_LINE_END", String.valueOf(spec.lineEnd()));
        env.put("NX_WORKER_HOSTNAME", workerHost);

        Process process = startWithPythonFallback(pb, command);
        if (taskId != null && processTracker != null) {
            processTracker.put(taskId, process);
        }

        StringBuilder stdoutBuf = new StringBuilder();
        StringBuilder stderrBuf = new StringBuilder();
        Thread outThread = startStreamReader(process.getInputStream(), stdoutBuf, events, false);
        Thread errThread = startStreamReader(process.getErrorStream(), stderrBuf, events, true);

        boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        boolean timedOut = false;
        boolean cancelled = taskId != null && cancelledSet != null && cancelledSet.contains(taskId);
        int exitCode;
        if (!finished) {
            timedOut = !cancelled;
            terminateProcessTree(process);
            exitCode = -1;
        } else {
            exitCode = process.exitValue();
            if (Thread.currentThread().isInterrupted()) {
                cancelled = true;
            }
        }
        outThread.join(2000);
        errThread.join(2000);

        if (timedOut) {
            appendCapped(stderrBuf, "\n[TIMEOUT] Process exceeded " + timeoutSeconds + "s limit and was terminated.");
        }
        return new ProcessResult(exitCode, stdoutBuf.toString(), stderrBuf.toString(), timedOut, cancelled);
    }

    private static Process startWithPythonFallback(ProcessBuilder pb, List<String> command) throws IOException {
        try {
            return pb.start();
        } catch (IOException primaryError) {
            if (!command.isEmpty() && ("python".equals(command.get(0)) || "python3".equals(command.get(0)))) {
                List<List<String>> fallbacks = isWindows()
                        ? List.of(List.of("py", "-3"), List.of("python3"))
                        : List.of(List.of("python"));
                for (List<String> prefix : fallbacks) {
                    if (prefix.get(0).equals(command.get(0))) continue;
                    List<String> alt = new ArrayList<>(prefix);
                    alt.addAll(command.subList(1, command.size()));
                    try {
                        pb.command(alt);
                        return pb.start();
                    } catch (IOException ignored) {}
                }
            }
            throw primaryError;
        }
    }

    private static Thread startStreamReader(InputStream in, StringBuilder buf, TaskEventSink events, boolean isStderr) {
        Thread t = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    appendCapped(buf, line + "\n");
                    if (events != null) {
                        events.logLine(line, isStderr);
                    }
                }
            } catch (IOException ignored) {
                // stream closed when process exits or is killed
            }
        }, isStderr ? "workload-stderr" : "workload-stdout");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static void appendCapped(StringBuilder sb, String text) {
        synchronized (sb) {
            if (sb.length() >= MAX_OUTPUT_CHARS) {
                return;
            }
            int remaining = MAX_OUTPUT_CHARS - sb.length();
            if (text.length() <= remaining) {
                sb.append(text);
            } else {
                sb.append(text, 0, remaining).append("\n...[output truncated at 256 KB]\n");
            }
        }
    }

    private record DatasetResult(String stdout, Map<String, Object> metrics) {}

    private static DatasetResult analyzeDatasetFile(
            String displayName, Path filePath, CustomWorkloadSpec spec, TaskEventSink events) throws IOException {
        List<String> lines = Files.readAllLines(filePath, StandardCharsets.UTF_8);
        String lower = displayName.toLowerCase(Locale.ROOT);
        boolean isTabular = lower.endsWith(".csv") || lower.endsWith(".tsv");
        String delimiter = lower.endsWith(".tsv") ? "\t" : ",";

        StringBuilder out = new StringBuilder();
        out.append("=== Data Processing Summary ===\n");
        out.append("File: ").append(displayName).append('\n');
        out.append("Total Lines: ").append(lines.size()).append('\n');

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("total_lines", lines.size());

        int dataStart = isTabular && !lines.isEmpty() ? 1 : 0;
        int totalDataRows = Math.max(0, lines.size() - dataStart);

        int sliceFrom = 0;
        int sliceTo = totalDataRows;
        if (spec.lineStart() >= 0 && spec.lineEnd() >= spec.lineStart()) {
            sliceFrom = (int) Math.min(totalDataRows, Math.max(0L, spec.lineStart()));
            sliceTo = (int) Math.min(totalDataRows, Math.max(sliceFrom, spec.lineEnd()));
        }
        int processedRows = sliceTo - sliceFrom;
        metrics.put("processed_rows", processedRows);

        if (isTabular && !lines.isEmpty()) {
            String header = lines.get(0);
            out.append("Header / Columns: ").append(header).append('\n');
            String[] cols = header.split(Pattern.quote(delimiter), -1);
            out.append("Column Count: ").append(cols.length).append('\n');
            out.append("Shard Rows Processed: ").append(processedRows)
                    .append(" (range ").append(sliceFrom).append("..").append(sliceTo)
                    .append(" of ").append(totalDataRows).append(")\n");

            double[] sums = new double[cols.length];
            long[] counts = new long[cols.length];
            for (int r = sliceFrom; r < sliceTo; r++) {
                String row = lines.get(dataStart + r);
                if (row.isBlank()) continue;
                String[] parts = row.split(Pattern.quote(delimiter), -1);
                for (int c = 0; c < Math.min(cols.length, parts.length); c++) {
                    try {
                        double v = Double.parseDouble(parts[c].trim());
                        if (Double.isFinite(v)) {
                            sums[c] += v;
                            counts[c]++;
                        }
                    } catch (NumberFormatException ignored) {}
                }
            }
            Map<String, Double> colSums = new LinkedHashMap<>();
            Map<String, Long> colCounts = new LinkedHashMap<>();
            for (int c = 0; c < cols.length; c++) {
                if (counts[c] > 0) {
                    String colName = cols[c].trim().isEmpty() ? ("col_" + c) : cols[c].trim();
                    colSums.put(colName, sums[c]);
                    colCounts.put(colName, counts[c]);
                    out.append(String.format(Locale.ROOT, "  %s: sum=%.4f, avg=%.4f (n=%d)%n",
                            colName, sums[c], sums[c] / counts[c], counts[c]));
                }
            }
            metrics.put("numeric_sums", colSums);
            metrics.put("numeric_counts", colCounts);
        } else {
            long wordCount = 0;
            for (int r = sliceFrom; r < sliceTo; r++) {
                String line = lines.get(r).trim();
                if (!line.isEmpty()) {
                    wordCount += line.split("\\s+").length;
                }
            }
            metrics.put("word_count", wordCount);
            out.append("Shard Lines Processed: ").append(processedRows).append('\n');
            out.append("Word Count: ").append(wordCount).append('\n');
        }

        if (events != null) {
            events.logLine("Analyzed " + displayName + " (" + processedRows + " rows on shard "
                    + (spec.shardIndex() + 1) + "/" + spec.shardTotal() + ")", false);
        }
        return new DatasetResult(out.toString(), metrics);
    }

    private static List<String> resolvePythonCommand() {
        if (!isWindows()) {
            return List.of("python3");
        }
        // Try standard "python" on Windows; py launcher fallback if needed can be resolved by PATH
        return List.of("python");
    }

    private static String resolveJavaMainClass(Path tempDir, Path entryPath) throws IOException {
        String content = Files.readString(entryPath, StandardCharsets.UTF_8);
        String fileName = entryPath.getFileName().toString();
        String simpleName = fileName.substring(0, fileName.length() - ".java".length());
        Matcher m = JAVA_PACKAGE_PATTERN.matcher(content);
        if (m.find()) {
            return m.group(1) + "." + simpleName;
        }
        String rel = tempDir.relativize(entryPath).toString().replace('\\', '/');
        if (rel.endsWith(".java")) {
            String noExt = rel.substring(0, rel.length() - ".java".length());
            return noExt.replace('/', '.');
        }
        return simpleName;
    }

    private static Path resolveEntrypointPath(Path tempDir, String entrypoint) {
        Path direct = resolveSafePath(tempDir, entrypoint);
        if (Files.exists(direct)) {
            return direct;
        }
        String clean = entrypoint.replace('\\', '/');
        String base = clean.contains("/") ? clean.substring(clean.lastIndexOf('/') + 1) : clean;
        try (Stream<Path> walk = Files.walk(tempDir)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().equals(base))
                    .findFirst()
                    .orElse(direct);
        } catch (IOException ignored) {
            return direct;
        }
    }

    public static Path resolveSafePath(Path rootDir, String rawName) {
        String normalizedRaw = rawName == null ? "" : rawName.replace('\\', '/').trim();
        while (normalizedRaw.startsWith("/")) {
            normalizedRaw = normalizedRaw.substring(1);
        }
        if (normalizedRaw.isBlank()) {
            throw new IllegalArgumentException("Empty file path is not allowed");
        }
        Path resolved = rootDir.resolve(normalizedRaw).normalize();
        if (!resolved.startsWith(rootDir.normalize()) || resolved.equals(rootDir.normalize())) {
            throw new IllegalArgumentException("Unsafe path rejected: " + rawName);
        }
        return resolved;
    }

    static List<String> tokenizeArguments(String rawArgs) {
        if (rawArgs == null || rawArgs.isBlank()) {
            return Collections.emptyList();
        }
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inDouble = false;
        boolean inSingle = false;
        for (int i = 0; i < rawArgs.length(); i++) {
            char c = rawArgs.charAt(i);
            if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (Character.isWhitespace(c) && !inDouble && !inSingle) {
                if (!current.isEmpty()) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (!current.isEmpty()) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static boolean isStructuredDataset(String lowerName) {
        return lowerName.endsWith(".csv") || lowerName.endsWith(".tsv")
                || lowerName.endsWith(".txt") || lowerName.endsWith(".log")
                || lowerName.endsWith(".json") || lowerName.endsWith(".jsonl");
    }

    private static boolean isExecutableExtension(String lowerName) {
        return lowerName.endsWith(".py") || lowerName.endsWith(".java") || lowerName.endsWith(".jar")
                || lowerName.endsWith(".js") || lowerName.endsWith(".mjs")
                || lowerName.endsWith(".sh") || lowerName.endsWith(".bat")
                || lowerName.endsWith(".cmd") || lowerName.endsWith(".ps1");
    }

    private static boolean isExecutionEnabled() {
        return Boolean.parseBoolean(EnvConfig.stringValue("CUSTOM_TASK_EXEC_ENABLED", "true"));
    }

    private static long resolveTimeoutSeconds(long requested) {
        long envDefault = EnvConfig.longValue("CUSTOM_TASK_TIMEOUT_SECONDS", DEFAULT_TIMEOUT_SECONDS);
        long chosen = requested > 0 ? requested : envDefault;
        return Math.max(1L, Math.min(MAX_ALLOWED_TIMEOUT_SECONDS, chosen));
    }

    private static void terminateProcessTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {}
        try {
            process.destroyForcibly();
        } catch (Exception ignored) {}
    }

    private static void deleteRecursivelyQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    public static String sha256Hex(String input) {
        return sha256Hex((input == null ? "" : input).getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(bytes);
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            return "hash-unavailable";
        }
    }

    private static String resolveHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown-host";
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static String textOf(JsonNode node, String snakeKey, String camelKey, String fallback) {
        if (node.has(snakeKey) && !node.get(snakeKey).isNull()) {
            return node.get(snakeKey).asText(fallback);
        }
        if (node.has(camelKey) && !node.get(camelKey).isNull()) {
            return node.get(camelKey).asText(fallback);
        }
        return fallback;
    }
}
