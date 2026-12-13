package com.nextgen.controlplane.api;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nextgen.agent.task.CustomWorkloadExecutor;
import com.nextgen.controlplane.NodeRecord;
import com.nextgen.controlplane.NodeRegistry;
import com.nextgen.controlplane.db.AuditRepository;
import com.nextgen.controlplane.db.TaskRepository;
import com.nextgen.controlplane.job.JobCoordinator;
import com.nextgen.controlplane.job.JobRecord;
import com.nextgen.controlplane.job.JobRegistry;
import com.nextgen.controlplane.job.JobStateDomain;
import com.nextgen.controlplane.spring.RegistryBeans;
import com.nextgen.controlplane.task.TaskKindDomain;
import com.nextgen.controlplane.task.TaskRecord;
import com.nextgen.controlplane.task.TaskRegistry;
import com.nextgen.controlplane.task.TaskStateDomain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * REST gateway for submitting and executing arbitrary real-world user workloads (uploaded folders,
 * Python/Java/JAR/Node/Shell scripts, and datasets).
 *
 * <p>When a live gRPC cluster ({@link JobCoordinator}) is wired and remote cluster nodes (or
 * {@code "AUTO"}) are targeted, workloads are dispatched as {@code TASK_KIND_CUSTOM_WORKLOAD} jobs
 * across the selected {@code ALIVE} worker nodes using capacity weighting and predictive failover.
 * Explicit local execution (or isolated Spring unit tests without gRPC) delegates cleanly to
 * {@link CustomWorkloadExecutor#executeLocal}.
 */
@RestController
@RequestMapping("/api/v1/tasks/custom")
public class CustomTaskExecutionController {

    private static final Logger LOG = LoggerFactory.getLogger(CustomTaskExecutionController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AtomicInteger TASK_SEQ = new AtomicInteger(1000);

    static final ConcurrentHashMap<String, Map<String, Object>> NODE_ACTIVE_TASKS =
            new ConcurrentHashMap<>();

    public static Map<String, Object> getActiveTaskForNode(String key) {
        return getActiveTaskForNode(key, null);
    }

    public static Map<String, Object> getActiveTaskForNode(String key, TaskRegistry taskRegistry) {
        if (key == null || key.isBlank()) return null;
        for (Map<String, Object> task : NODE_ACTIVE_TASKS.values()) {
            if (key.equals(task.get("nodeId")) || key.equals(task.get("hostname"))) {
                Long startMs = (Long) task.get("startMs");
                if (startMs != null) {
                    task.put("elapsedMs", System.currentTimeMillis() - startMs);
                }
                return Collections.unmodifiableMap(task);
            }
        }
        if (taskRegistry != null) {
            List<TaskRecord> onNode = taskRegistry.tasksOnNode(key);
            if (!onNode.isEmpty()) {
                TaskRecord latest = onNode.stream()
                        .max(Comparator.comparingLong(TaskRecord::getDispatchedAtMillis))
                        .orElse(onNode.get(0));
                long startMs = latest.getDispatchedAtMillis() > 0
                        ? latest.getDispatchedAtMillis() : latest.getCreatedAtMillis();
                long elapsedMs = startMs > 0 ? Math.max(0L, System.currentTimeMillis() - startMs) : 0L;
                Map<String, Object> active = new LinkedHashMap<>();
                active.put("taskId", latest.getTaskId());
                active.put("jobId", latest.getJobId());
                active.put("kind", latest.getKind().name());
                active.put("taskName", extractTaskDisplayName(latest));
                active.put("entrypoint", extractEntrypoint(latest));
                active.put("nodeId", latest.getAssignedNodeId());
                active.put("status", latest.getState().name());
                active.put("startMs", startMs);
                active.put("elapsedMs", elapsedMs);
                active.put("attempt", latest.getAttempt());
                return Collections.unmodifiableMap(active);
            }
        }
        return null;
    }

    private final TaskRepository taskRepository;
    private final AuditRepository auditRepository;
    private final NodeRegistry nodeRegistry;
    private final TaskRegistry taskRegistry;
    private final JobRegistry jobRegistry;
    private final JobCoordinator jobCoordinator;

    public CustomTaskExecutionController(TaskRepository taskRepository,
                                         AuditRepository auditRepository,
                                         NodeRegistry nodeRegistry) {
        this(taskRepository, auditRepository, nodeRegistry, null, null, null);
    }

    @Autowired
    public CustomTaskExecutionController(TaskRepository taskRepository,
                                         AuditRepository auditRepository,
                                         NodeRegistry nodeRegistry,
                                         @Autowired(required = false) TaskRegistry taskRegistry,
                                         @Autowired(required = false) JobRegistry jobRegistry,
                                         @Autowired(required = false) RegistryBeans.JobCoordinatorHolder coordinatorHolder) {
        this.taskRepository = taskRepository;
        this.auditRepository = auditRepository;
        this.nodeRegistry = nodeRegistry;
        this.taskRegistry = taskRegistry;
        this.jobRegistry = jobRegistry;
        this.jobCoordinator = coordinatorHolder != null ? coordinatorHolder.coordinator() : null;
    }

    public static class TaskFileItem {
        public String name;
        public String content;
        public String encoding;

        public TaskFileItem() {}

        public TaskFileItem(String name, String content) {
            this(name, content, "utf-8");
        }

        public TaskFileItem(String name, String content, String encoding) {
            this.name = name;
            this.content = content;
            this.encoding = encoding;
        }
    }

    public static class CustomTaskRequest {
        public String targetNodeId;
        public List<String> targetNodeIds = new ArrayList<>();
        public String entrypoint;
        public String arguments;
        public List<TaskFileItem> files = new ArrayList<>();
        public String taskName;
        public int subTaskCount;
        public boolean async;
        public long timeoutSeconds;

        public CustomTaskRequest() {}
    }

    @GetMapping("/active")
    public ResponseEntity<List<Map<String, Object>>> listActiveCustomTasks() {
        List<Map<String, Object>> active = new ArrayList<>(NODE_ACTIVE_TASKS.values());
        long now = System.currentTimeMillis();
        if (taskRegistry != null) {
            for (TaskRecord t : taskRegistry.snapshot()) {
                if (!t.getState().isTerminal()) {
                    long startMs = t.getDispatchedAtMillis() > 0
                            ? t.getDispatchedAtMillis() : t.getCreatedAtMillis();
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("taskId", t.getTaskId());
                    m.put("jobId", t.getJobId());
                    m.put("kind", t.getKind().name());
                    m.put("taskName", extractTaskDisplayName(t));
                    m.put("entrypoint", extractEntrypoint(t));
                    m.put("nodeId", t.getAssignedNodeId());
                    m.put("status", t.getState().name());
                    m.put("startMs", startMs);
                    m.put("elapsedMs", startMs > 0 ? Math.max(0L, now - startMs) : 0L);
                    m.put("attempt", t.getAttempt());
                    active.add(m);
                }
            }
        }
        return ResponseEntity.ok(active);
    }

    @PostMapping("/execute")
    public ResponseEntity<Map<String, Object>> executeCustomTask(@RequestBody CustomTaskRequest request) {
        int seq = TASK_SEQ.incrementAndGet();
        String taskId = "TASK-CUST-" + System.currentTimeMillis() + "-" + seq;
        long startTime = System.currentTimeMillis();

        List<TaskFileItem> files = request.files != null ? request.files : Collections.emptyList();
        String entrypoint = (request.entrypoint != null && !request.entrypoint.isBlank())
                ? request.entrypoint
                : (!files.isEmpty() ? files.get(0).name : "script.py");
        String taskName = (request.taskName != null && !request.taskName.isBlank())
                ? request.taskName : entrypoint;
        String args = request.arguments != null ? request.arguments.trim() : "";

        List<String> requestedTargets = normalizeTargets(request);
        boolean explicitLocal = isExplicitLocalTarget(requestedTargets);

        if (jobCoordinator != null && jobRegistry != null && taskRegistry != null && !explicitLocal) {
            return executeOnCluster(
                    taskId, taskName, entrypoint, args, files,
                    requestedTargets, request.subTaskCount, request.async,
                    request.timeoutSeconds, startTime);
        }

        return executeOnLocalHost(
                taskId, taskName, entrypoint, args, files,
                requestedTargets.isEmpty() ? "Central Control Plane (Local Host)" : requestedTargets.get(0),
                request.timeoutSeconds, startTime);
    }

    private ResponseEntity<Map<String, Object>> executeOnCluster(
            String jobId,
            String taskName,
            String entrypoint,
            String args,
            List<TaskFileItem> files,
            List<String> requestedTargets,
            int requestedSubTaskCount,
            boolean async,
            long timeoutSeconds,
            long startTime) {
        try {
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("task_name", taskName);
            payload.put("entrypoint", entrypoint);
            payload.put("arguments", args);
            if (timeoutSeconds > 0) {
                payload.put("timeout_seconds", timeoutSeconds);
            }
            ArrayNode targetsArr = payload.putArray("target_node_ids");
            for (String target : requestedTargets) {
                targetsArr.add(target);
            }
            ArrayNode filesArr = payload.putArray("files");
            for (TaskFileItem f : files) {
                if (f.name == null || f.name.isBlank()) continue;
                ObjectNode fn = filesArr.addObject();
                fn.put("name", f.name);
                fn.put("content", f.content != null ? f.content : "");
                if (f.encoding != null && !f.encoding.isBlank()) {
                    fn.put("encoding", f.encoding);
                }
            }

            int subTaskCount = requestedSubTaskCount > 0
                    ? requestedSubTaskCount
                    : (requestedTargets.size() == 1 ? 1 : requestedTargets.size());

            LOG.info("🚀 [CLUSTER-WORKLOAD] Submitting job {} (entrypoint='{}', targets={}, subTaskCount={}, async={})",
                    jobId, entrypoint, requestedTargets.isEmpty() ? "AUTO" : requestedTargets, subTaskCount, async);

            JobRecord submitted = jobCoordinator.submitJob(
                    jobId, TaskKindDomain.CUSTOM_WORKLOAD, payload.toString(), subTaskCount);

            List<String> assignedNodes = collectAssignedNodes(submitted.getTaskIds());

            if (async) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("ok", true);
                body.put("taskId", jobId);
                body.put("jobId", jobId);
                body.put("executionMode", "CLUSTER_GRPC");
                body.put("status", submitted.getState().name());
                body.put("subTaskCount", submitted.getTaskIds().size());
                body.put("taskIds", submitted.getTaskIds());
                body.put("assignedNodes", assignedNodes);
                body.put("targetNodeId", assignedNodes.isEmpty()
                        ? (requestedTargets.isEmpty() ? "AUTO" : String.join(", ", requestedTargets))
                        : String.join(", ", assignedNodes));
                body.put("entrypoint", entrypoint);
                return ResponseEntity.accepted().body(body);
            }

            long waitMs = (timeoutSeconds > 0 ? timeoutSeconds : 120L) * 1000L + 15_000L;
            long deadline = System.currentTimeMillis() + waitMs;
            JobRecord current = submitted;
            while (!current.getState().isTerminal() && System.currentTimeMillis() < deadline) {
                Thread.sleep(40);
                current = jobRegistry.get(jobId).orElse(current);
            }

            long durationMs = System.currentTimeMillis() - startTime;
            boolean ok = current.getState() == JobStateDomain.COMPLETED;
            String stdout = "";
            String stderr = "";
            String sha256 = CustomWorkloadExecutor.sha256Hex("");
            List<Map<String, Object>> shards = new ArrayList<>();
            Map<String, Object> aggregatedMetrics = Collections.emptyMap();

            if (!current.getCombinedResultJson().isBlank()) {
                try {
                    JsonNode combined = MAPPER.readTree(current.getCombinedResultJson());
                    stdout = combined.path("combined_stdout").asText("");
                    sha256 = combined.path("sha256").asText(sha256);
                    if (combined.path("shards").isArray()) {
                        for (JsonNode s : combined.path("shards")) {
                            Map<String, Object> sm = MAPPER.convertValue(s, new TypeReference<Map<String, Object>>() {});
                            shards.add(sm);
                            String sErr = s.path("stderr").asText("");
                            String taskErr = s.path("error").asText("");
                            if (!sErr.isBlank()) {
                                stderr += (stderr.isEmpty() ? "" : "\n") + sErr;
                            }
                            if (!taskErr.isBlank()) {
                                stderr += (stderr.isEmpty() ? "" : "\n")
                                        + "[" + s.path("node_id").asText("cluster") + "] " + taskErr;
                            }
                        }
                    }
                    if (combined.path("aggregated_metrics").isObject()) {
                        aggregatedMetrics = MAPPER.convertValue(
                                combined.path("aggregated_metrics"), new TypeReference<Map<String, Object>>() {});
                    }
                } catch (Exception ignored) {
                    stdout = current.getCombinedResultJson();
                }
            } else if (!current.getState().isTerminal()) {
                stderr = "Timed out waiting for cluster job " + jobId + " completion (job continues running asynchronously).";
            }

            assignedNodes = collectAssignedNodes(current.getTaskIds());
            persistTaskRecordBestEffort(jobId, assignedNodes.isEmpty() ? "CLUSTER" : assignedNodes.get(0),
                    payload.toString(), current.getState(), durationMs, sha256);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("ok", ok);
            body.put("taskId", jobId);
            body.put("jobId", jobId);
            body.put("executionMode", "CLUSTER_GRPC");
            body.put("targetNodeId", assignedNodes.isEmpty()
                    ? (requestedTargets.isEmpty() ? "CLUSTER" : String.join(", ", requestedTargets))
                    : String.join(", ", assignedNodes));
            body.put("assignedNodes", assignedNodes);
            body.put("entrypoint", entrypoint);
            body.put("status", current.getState().name());
            body.put("exitCode", ok ? 0 : 1);
            body.put("durationMs", durationMs);
            body.put("stdout", stdout);
            body.put("stderr", stderr);
            body.put("sha256", sha256);
            body.put("shards", shards);
            if (!aggregatedMetrics.isEmpty()) {
                body.put("aggregatedMetrics", aggregatedMetrics);
            }
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            LOG.error("Cluster execution failed for job {}", jobId, e);
            return ResponseEntity.ok(Map.of(
                    "ok", false,
                    "taskId", jobId,
                    "jobId", jobId,
                    "executionMode", "CLUSTER_GRPC",
                    "status", "FAILED",
                    "exitCode", 1,
                    "durationMs", System.currentTimeMillis() - startTime,
                    "stdout", "",
                    "stderr", e.getMessage() != null ? e.getMessage() : "Cluster submission failed",
                    "sha256", CustomWorkloadExecutor.sha256Hex("")
            ));
        }
    }

    private ResponseEntity<Map<String, Object>> executeOnLocalHost(
            String taskId,
            String taskName,
            String entrypoint,
            String args,
            List<TaskFileItem> files,
            String targetNodeId,
            long timeoutSeconds,
            long startTime) {

        Map<String, Object> activeEntry = new ConcurrentHashMap<>();
        activeEntry.put("taskId", taskId);
        activeEntry.put("taskName", taskName);
        activeEntry.put("nodeId", targetNodeId);
        activeEntry.put("hostname", targetNodeId);
        activeEntry.put("entrypoint", entrypoint);
        activeEntry.put("startMs", startTime);
        activeEntry.put("elapsedMs", 0L);
        activeEntry.put("status", "RUNNING");
        NODE_ACTIVE_TASKS.put(taskId, activeEntry);

        try {
            List<CustomWorkloadExecutor.FileEntry> fileEntries = new ArrayList<>();
            for (TaskFileItem f : files) {
                if (f.name != null && !f.name.isBlank()) {
                    fileEntries.add(new CustomWorkloadExecutor.FileEntry(
                            f.name, f.content != null ? f.content : "",
                            f.encoding != null ? f.encoding : "utf-8"));
                }
            }
            CustomWorkloadExecutor.CustomWorkloadSpec spec = new CustomWorkloadExecutor.CustomWorkloadSpec(
                    taskName, "", entrypoint, args, fileEntries, 0, 1, 1.0, -1L, -1L,
                    List.of(targetNodeId), timeoutSeconds);

            CustomWorkloadExecutor.CustomExecutionOutcome outcome =
                    CustomWorkloadExecutor.executeLocal(taskId, spec, null, null, null);

            persistTaskRecordBestEffort(taskId, targetNodeId,
                    String.format("{\"entrypoint\":\"%s\",\"files\":%d}", entrypoint, files.size()),
                    outcome.ok() ? JobStateDomain.COMPLETED : JobStateDomain.FAILED,
                    outcome.durationMs(), outcome.sha256());

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("ok", outcome.ok());
            response.put("taskId", taskId);
            response.put("executionMode", "LOCAL_CONTROLLER");
            response.put("targetNodeId", targetNodeId);
            response.put("workerHostname", outcome.workerHostname());
            response.put("entrypoint", entrypoint);
            response.put("status", outcome.status());
            response.put("exitCode", outcome.exitCode());
            response.put("durationMs", outcome.durationMs());
            response.put("stdout", outcome.stdout());
            response.put("stderr", outcome.stderr());
            response.put("sha256", outcome.sha256());
            return ResponseEntity.ok(response);
        } finally {
            NODE_ACTIVE_TASKS.remove(taskId);
        }
    }

    private List<String> collectAssignedNodes(List<String> taskIds) {
        if (taskRegistry == null || taskIds == null) return Collections.emptyList();
        Set<String> nodes = new LinkedHashSet<>();
        for (String tid : taskIds) {
            taskRegistry.get(tid).ifPresent(tr -> {
                if (!tr.getAssignedNodeId().isBlank()) {
                    nodes.add(tr.getAssignedNodeId());
                }
            });
        }
        return new ArrayList<>(nodes);
    }

    private void persistTaskRecordBestEffort(String taskId, String nodeId, String payloadDesc,
                                             JobStateDomain state, long durationMs, String sha256) {
        try {
            if (taskRepository != null) {
                TaskRecord tr = TaskRecord.queued(taskId, "", TaskKindDomain.CUSTOM_WORKLOAD,
                        payloadDesc, System.currentTimeMillis());
                if (state == JobStateDomain.COMPLETED) {
                    tr = tr.withDispatched(nodeId, System.currentTimeMillis())
                           .withCompleted("{\"sha256\":\"" + sha256 + "\",\"durationMs\":" + durationMs + "}",
                                   System.currentTimeMillis());
                } else {
                    tr = tr.withDispatched(nodeId, System.currentTimeMillis())
                           .withFailed("Task finished in state " + state.name(), System.currentTimeMillis());
                }
                taskRepository.insert(tr);
            }
            if (auditRepository != null) {
                auditRepository.log(nodeId, "CUSTOM_WORKLOAD_" + state.name(), "TASK", taskId,
                        "{\"durationMs\":" + durationMs + ",\"sha256\":\"" + sha256 + "\"}");
            }
        } catch (Exception ignored) {
            // Standalone tests or disabled DB mode must not fail HTTP completion
        }
    }

    private static List<String> normalizeTargets(CustomTaskRequest request) {
        List<String> targets = new ArrayList<>();
        if (request.targetNodeIds != null) {
            for (String t : request.targetNodeIds) {
                if (t != null && !t.isBlank() && !"AUTO".equalsIgnoreCase(t.trim())) {
                    targets.add(t.trim());
                }
            }
        }
        if (request.targetNodeId != null && !request.targetNodeId.isBlank()
                && !"AUTO".equalsIgnoreCase(request.targetNodeId.trim())) {
            String single = request.targetNodeId.trim();
            if (!targets.contains(single)) {
                targets.add(single);
            }
        }
        return targets;
    }

    private static boolean isExplicitLocalTarget(List<String> requestedTargets) {
        if (requestedTargets.size() != 1) {
            return false;
        }
        String only = requestedTargets.get(0);
        return "local".equalsIgnoreCase(only)
                || "Central Control Plane (Local Host)".equalsIgnoreCase(only);
    }

    private static String extractTaskDisplayName(TaskRecord task) {
        if (task.getKind() == TaskKindDomain.CUSTOM_WORKLOAD && !task.getPayloadJson().isBlank()) {
            try {
                JsonNode n = MAPPER.readTree(task.getPayloadJson());
                String tn = n.path("task_name").asText("");
                String ep = n.path("entrypoint").asText("");
                int idx = n.path("shard_index").asInt(0);
                int tot = n.path("shard_total").asInt(1);
                String base = !tn.isBlank() ? tn : (!ep.isBlank() ? ep : task.getTaskId());
                return tot > 1 ? base + " [" + (idx + 1) + "/" + tot + "]" : base;
            } catch (Exception ignored) {}
        }
        if (task.getKind() == TaskKindDomain.PRIME_COUNT_RANGE && !task.getPayloadJson().isBlank()) {
            try {
                JsonNode n = MAPPER.readTree(task.getPayloadJson());
                return "Primes [" + n.path("range_start").asText("?")
                        + ".." + n.path("range_end").asText("?") + ")";
            } catch (Exception ignored) {}
        }
        return task.getKind().name();
    }

    private static String extractEntrypoint(TaskRecord task) {
        if (task.getKind() == TaskKindDomain.CUSTOM_WORKLOAD && !task.getPayloadJson().isBlank()) {
            try {
                return MAPPER.readTree(task.getPayloadJson()).path("entrypoint").asText("");
            } catch (Exception ignored) {}
        }
        return task.getKind().name();
    }
}
