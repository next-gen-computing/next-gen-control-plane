package com.nextgen.desktop.ui.server;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nextgen.agent.task.CustomWorkloadExecutor;
import com.nextgen.desktop.ui.client.ControlPlaneClient;
import com.nextgen.desktop.ui.client.ControlPlaneUnavailableException;
import com.nextgen.desktop.ui.client.GrpcConnectionManager;
import com.nextgen.proto.ControlPlaneProto;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Desktop UI handler for {@code POST /api/custom-tasks/execute} and {@code GET /api/custom-tasks/active-status}.
 *
 * <p>Dispatches custom folders, scripts, and datasets over gRPC {@code SubmitJob(TASK_KIND_CUSTOM_WORKLOAD)}
 * when connected to a cluster control plane, and delegates offline / explicit-local execution to the shared
 * {@link CustomWorkloadExecutor#executeLocal} engine without duplicating subprocess logic.
 */
public class CustomTasksRouteHandler implements HttpHandler {

    private static final AtomicInteger TASK_SEQ = new AtomicInteger(1000);
    private final GrpcConnectionManager connectionManager;
    private final ConcurrentHashMap<String, Map<String, Object>> activeLocalTasks = new ConcurrentHashMap<>();

    public CustomTasksRouteHandler() {
        this(null);
    }

    public CustomTasksRouteHandler(GrpcConnectionManager connectionManager) {
        this.connectionManager = connectionManager;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TaskFileItem {
        public String name;
        public String content;
        public String encoding;

        public TaskFileItem() {}
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CustomTaskRequestDto {
        public String targetNodeId;
        public List<String> targetNodeIds = new ArrayList<>();
        public String entrypoint;
        public String arguments;
        public List<TaskFileItem> files = new ArrayList<>();
        public String taskName;
        public int subTaskCount;
        public long timeoutSeconds;

        public CustomTaskRequestDto() {}
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path != null && path.endsWith("/active-status")) {
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                exchange.close();
                return;
            }
            handleActiveStatus(exchange);
            return;
        }

        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
            return;
        }

        CustomTaskRequestDto request;
        try {
            request = JsonSupport.MAPPER.readValue(exchange.getRequestBody(), CustomTaskRequestDto.class);
        } catch (Exception e) {
            JsonSupport.sendJson(exchange, 400, Map.of("ok", false, "error", "Invalid request body: " + e.getMessage()));
            return;
        }

        if (request == null) {
            JsonSupport.sendJson(exchange, 400, Map.of("ok", false, "error", "Request body must not be null"));
            return;
        }

        String jobId = "TASK-CUST-" + System.currentTimeMillis() + "-" + TASK_SEQ.incrementAndGet();
        long startTime = System.currentTimeMillis();

        List<TaskFileItem> files = request.files != null ? request.files : Collections.emptyList();
        String entrypoint = (request.entrypoint != null && !request.entrypoint.isBlank())
                ? request.entrypoint : (!files.isEmpty() ? files.get(0).name : "script.py");
        String taskName = (request.taskName != null && !request.taskName.isBlank()) ? request.taskName : entrypoint;
        String args = request.arguments != null ? request.arguments.trim() : "";
        List<String> requestedTargets = normalizeTargets(request);
        boolean explicitLocal = isExplicitLocal(requestedTargets);

        if (connectionManager != null && !explicitLocal) {
            try {
                Map<String, Object> clusterResponse = executeViaClusterGrpc(
                        jobId, taskName, entrypoint, args, files,
                        requestedTargets, request.subTaskCount, request.timeoutSeconds, startTime);
                if (clusterResponse != null) {
                    JsonSupport.sendJson(exchange, 200, clusterResponse);
                    return;
                }
            } catch (ControlPlaneUnavailableException unavailable) {
                if (!requestedTargets.isEmpty()) {
                    JsonSupport.sendJson(exchange, 503, Map.of(
                            "ok", false,
                            "taskId", jobId,
                            "executionMode", "CLUSTER_GRPC",
                            "status", "FAILED",
                            "exitCode", 1,
                            "durationMs", System.currentTimeMillis() - startTime,
                            "stdout", "",
                            "stderr", "Control plane unavailable — refusing to run remote-targeted task locally",
                            "sha256", CustomWorkloadExecutor.sha256Hex("")
                    ));
                    return;
                }
                // No explicit remote target requested; allow local fallback when offline
            } catch (Exception e) {
                JsonSupport.sendJson(exchange, 502, Map.of(
                        "ok", false,
                        "taskId", jobId,
                        "executionMode", "CLUSTER_GRPC",
                        "status", "FAILED",
                        "exitCode", 1,
                        "durationMs", System.currentTimeMillis() - startTime,
                        "stdout", "",
                        "stderr", e.getMessage() != null ? e.getMessage() : "Cluster dispatch error",
                        "sha256", CustomWorkloadExecutor.sha256Hex("")
                ));
                return;
            }
        }

        Map<String, Object> localResponse = executeLocally(
                jobId, taskName, entrypoint, args, files,
                requestedTargets.isEmpty() ? "Host Controller Node" : requestedTargets.get(0),
                request.timeoutSeconds);
        JsonSupport.sendJson(exchange, 200, localResponse);
    }

    private void handleActiveStatus(HttpExchange exchange) throws IOException {
        List<Map<String, Object>> active = new ArrayList<>(activeLocalTasks.values());
        long now = System.currentTimeMillis();
        if (connectionManager != null && connectionManager.isControlPlaneConnected(false)) {
            try {
                ControlPlaneClient client = connectionManager.getControlPlaneClient();
                if (client != null) {
                    for (var t : client.listAllTasks()) {
                        if (t.getState() == ControlPlaneProto.TaskState.TASK_STATE_RUNNING
                                || t.getState() == ControlPlaneProto.TaskState.TASK_STATE_DISPATCHED) {
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("taskId", t.getTaskId());
                            m.put("jobId", t.getJobId());
                            m.put("nodeId", t.getAssignedNode());
                            m.put("status", t.getState().name());
                            long startMs = t.getDispatchedAtEpochMillis() > 0
                                    ? t.getDispatchedAtEpochMillis() : t.getCreatedAtEpochMillis();
                            m.put("elapsedMs", startMs > 0 ? Math.max(0L, now - startMs) : 0L);
                            active.add(m);
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        JsonSupport.sendJson(exchange, 200, Map.of("activeTasks", active));
    }

    private Map<String, Object> executeViaClusterGrpc(
            String jobId,
            String taskName,
            String entrypoint,
            String args,
            List<TaskFileItem> files,
            List<String> requestedTargets,
            int requestedSubTaskCount,
            long timeoutSeconds,
            long startTime) throws InterruptedException {

        ControlPlaneClient client = connectionManager.getControlPlaneClient();
        if (client == null) {
            return null;
        }

        ObjectNode payload = JsonSupport.MAPPER.createObjectNode();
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

        ControlPlaneProto.JobSubmitResponse submitResp = client.submitJob(
                jobId, ControlPlaneProto.TaskKind.TASK_KIND_CUSTOM_WORKLOAD,
                payload.toString(), subTaskCount);

        if (submitResp.getResult().startsWith("FAILED")) {
            return Map.of(
                    "ok", false,
                    "taskId", jobId,
                    "jobId", jobId,
                    "executionMode", "CLUSTER_GRPC",
                    "status", "FAILED",
                    "exitCode", 1,
                    "durationMs", System.currentTimeMillis() - startTime,
                    "stdout", "",
                    "stderr", submitResp.getResult(),
                    "sha256", CustomWorkloadExecutor.sha256Hex("")
            );
        }

        long waitMs = (timeoutSeconds > 0 ? timeoutSeconds : 120L) * 1000L + 15_000L;
        long deadline = System.currentTimeMillis() + waitMs;
        ControlPlaneProto.JobStatusResponse status = client.getJobStatus(jobId);
        while (!isTerminalJobState(status.getState()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(40);
            status = client.getJobStatus(jobId);
        }

        long durationMs = System.currentTimeMillis() - startTime;
        boolean ok = status.getState() == ControlPlaneProto.JobState.JOB_STATE_COMPLETED;
        String stdout = "";
        String stderr = "";
        String sha256 = CustomWorkloadExecutor.sha256Hex("");
        List<Map<String, Object>> shards = new ArrayList<>();
        Set<String> assignedNodes = new LinkedHashSet<>();

        String combinedJson = status.getCombinedResultJson();
        if (combinedJson != null && !combinedJson.isBlank()) {
            try {
                JsonNode combined = JsonSupport.MAPPER.readTree(combinedJson);
                stdout = combined.path("combined_stdout").asText("");
                sha256 = combined.path("sha256").asText(sha256);
                if (combined.path("shards").isArray()) {
                    for (JsonNode s : combined.path("shards")) {
                        Map<String, Object> sm = JsonSupport.MAPPER.convertValue(s, Map.class);
                        shards.add(sm);
                        String nid = s.path("node_id").asText("");
                        if (!nid.isBlank()) assignedNodes.add(nid);
                        String sErr = s.path("stderr").asText("");
                        String taskErr = s.path("error").asText("");
                        if (!sErr.isBlank()) stderr += (stderr.isEmpty() ? "" : "\n") + sErr;
                        if (!taskErr.isBlank()) stderr += (stderr.isEmpty() ? "" : "\n") + "[" + nid + "] " + taskErr;
                    }
                }
            } catch (Exception ignored) {
                stdout = combinedJson;
            }
        } else if (!isTerminalJobState(status.getState())) {
            stderr = "Timed out waiting for cluster job " + jobId;
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ok", ok);
        response.put("taskId", jobId);
        response.put("jobId", jobId);
        response.put("executionMode", "CLUSTER_GRPC");
        response.put("targetNodeId", assignedNodes.isEmpty()
                ? (requestedTargets.isEmpty() ? "CLUSTER" : String.join(", ", requestedTargets))
                : String.join(", ", assignedNodes));
        response.put("assignedNodes", new ArrayList<>(assignedNodes));
        response.put("entrypoint", entrypoint);
        response.put("status", ok ? "COMPLETED" : "FAILED");
        response.put("exitCode", ok ? 0 : 1);
        response.put("durationMs", durationMs);
        response.put("stdout", stdout);
        response.put("stderr", stderr);
        response.put("sha256", sha256);
        response.put("shards", shards);
        return response;
    }

    private Map<String, Object> executeLocally(
            String taskId,
            String taskName,
            String entrypoint,
            String args,
            List<TaskFileItem> files,
            String targetNodeId,
            long timeoutSeconds) {

        long start = System.currentTimeMillis();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("taskId", taskId);
        entry.put("taskName", taskName);
        entry.put("nodeId", targetNodeId);
        entry.put("entrypoint", entrypoint);
        entry.put("startMs", start);
        entry.put("status", "RUNNING");
        activeLocalTasks.put(taskId, entry);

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

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("ok", outcome.ok());
            response.put("taskId", taskId);
            response.put("executionMode", "LOCAL_FALLBACK");
            response.put("targetNodeId", targetNodeId);
            response.put("workerHostname", outcome.workerHostname());
            response.put("entrypoint", entrypoint);
            response.put("status", outcome.status());
            response.put("exitCode", outcome.exitCode());
            response.put("durationMs", outcome.durationMs());
            response.put("stdout", outcome.stdout());
            response.put("stderr", outcome.stderr());
            response.put("sha256", outcome.sha256());
            return response;
        } finally {
            activeLocalTasks.remove(taskId);
        }
    }

    private static boolean isTerminalJobState(ControlPlaneProto.JobState state) {
        return state == ControlPlaneProto.JobState.JOB_STATE_COMPLETED
                || state == ControlPlaneProto.JobState.JOB_STATE_FAILED
                || state == ControlPlaneProto.JobState.JOB_STATE_PARTIAL_FAILURE;
    }

    private static List<String> normalizeTargets(CustomTaskRequestDto request) {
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

    private static boolean isExplicitLocal(List<String> targets) {
        if (targets.size() != 1) return false;
        String only = targets.get(0);
        return "local-controller".equalsIgnoreCase(only)
                || "Host Controller Node".equalsIgnoreCase(only)
                || "Central Control Plane (Local Host)".equalsIgnoreCase(only);
    }
}
