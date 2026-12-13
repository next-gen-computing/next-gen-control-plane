package com.nextgen.controlplane.api;

import com.nextgen.controlplane.db.TaskRepository;
import com.nextgen.controlplane.db.AuditRepository;
import com.nextgen.controlplane.spring.RegistryBeans;
import com.nextgen.controlplane.task.TaskDispatcher;
import com.nextgen.controlplane.task.TaskRecord;
import com.nextgen.controlplane.task.TaskRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * REST controller for task history, live execution status, and task cancellation.
 *
 * <p>Reads merge live in-memory {@link TaskRegistry} state with DB history so tasks running
 * across gRPC worker nodes reflect immediately with zero DB replication lag.
 */
@RestController
@RequestMapping("/api/v1/tasks")
public class TaskController {

    private final TaskRepository taskRepository;
    private final AuditRepository auditRepository;
    private final TaskRegistry taskRegistry;
    private final TaskDispatcher taskDispatcher;

    public TaskController(TaskRepository taskRepository, AuditRepository auditRepository) {
        this(taskRepository, auditRepository, null, null);
    }

    @Autowired
    public TaskController(TaskRepository taskRepository,
                          AuditRepository auditRepository,
                          @Autowired(required = false) TaskRegistry taskRegistry,
                          @Autowired(required = false) RegistryBeans.TaskDispatcherHolder dispatcherHolder) {
        this.taskRepository = taskRepository;
        this.auditRepository = auditRepository;
        this.taskRegistry = taskRegistry;
        this.taskDispatcher = dispatcherHolder != null ? dispatcherHolder.dispatcher() : null;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> listTasks(
            @RequestParam(name = "page", defaultValue = "0")  int page,
            @RequestParam(name = "size", defaultValue = "50") int size,
            @RequestParam(name = "state", required = false)   String state) {

        List<TaskRecord> all = mergedTasks();
        List<TaskRecord> filtered = all.stream()
                .filter(t -> state == null || state.isBlank()
                        || t.getState().name().equalsIgnoreCase(state.trim()))
                .toList();

        long total = filtered.size();
        int from = Math.min(filtered.size(), Math.max(0, page * size));
        int to = Math.min(filtered.size(), from + size);

        return ResponseEntity.ok(Map.of(
                "tasks",      filtered.subList(from, to).stream().map(TaskController::toMap).toList(),
                "total",      total,
                "page",       page,
                "size",       size,
                "totalPages", Math.max(1, (int) Math.ceil((double) total / Math.max(1, size)))
        ));
    }

    @GetMapping("/{taskId}")
    public ResponseEntity<?> getTask(@PathVariable("taskId") String taskId) {
        if (taskRegistry != null) {
            Optional<TaskRecord> live = taskRegistry.get(taskId);
            if (live.isPresent()) {
                return ResponseEntity.ok(toMap(live.get()));
            }
        }
        return taskRepository.findById(taskId)
                .map(t -> ResponseEntity.ok(toMap(t)))
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/{taskId}/cancel")
    public ResponseEntity<Map<String, Object>> cancelTask(@PathVariable("taskId") String taskId) {
        if (taskDispatcher == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("ok", false, "error", "TaskDispatcher unavailable"));
        }
        TaskDispatcher.CancelOutcome outcome =
                taskDispatcher.cancelAndAwaitConfirmation(taskId, "Cancelled by operator via REST");
        return ResponseEntity.ok(Map.of(
                "ok", outcome.accepted(),
                "taskId", taskId,
                "message", outcome.message()));
    }

    @GetMapping("/{taskId}/audit")
    public ResponseEntity<List<Map<String, Object>>> getTaskAudit(
            @PathVariable("taskId") String taskId,
            @RequestParam(name = "page", defaultValue = "0")  int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        return ResponseEntity.ok(
                auditRepository.findByEntity("TASK", taskId, page, size));
    }

    @GetMapping("/node/{nodeId}")
    public ResponseEntity<List<Map<String, Object>>> tasksByNode(@PathVariable("nodeId") String nodeId) {
        List<TaskRecord> matched = mergedTasks().stream()
                .filter(t -> nodeId.equals(t.getAssignedNodeId()))
                .toList();
        return ResponseEntity.ok(matched.stream().map(TaskController::toMap).toList());
    }

    @GetMapping("/stats")
    public ResponseEntity<Map<String, Object>> stats() {
        List<TaskRecord> all = mergedTasks();
        return ResponseEntity.ok(Map.of(
                "total",       all.size(),
                "queued",      countState(all, "QUEUED"),
                "dispatched",  countState(all, "DISPATCHED"),
                "running",     countState(all, "RUNNING"),
                "completed",   countState(all, "COMPLETED"),
                "failed",      countState(all, "FAILED"),
                "cancelled",   countState(all, "CANCELLED")
        ));
    }

    private List<TaskRecord> mergedTasks() {
        Map<String, TaskRecord> merged = new LinkedHashMap<>();
        if (taskRegistry != null) {
            for (TaskRecord t : taskRegistry.snapshot()) {
                merged.put(t.getTaskId(), t);
            }
        }
        for (TaskRecord t : taskRepository.findAll(0, 500)) {
            merged.putIfAbsent(t.getTaskId(), t);
        }
        List<TaskRecord> sorted = new ArrayList<>(merged.values());
        sorted.sort(Comparator.comparingLong(TaskRecord::getCreatedAtMillis).reversed());
        return sorted;
    }

    private static long countState(List<TaskRecord> list, String state) {
        return list.stream().filter(t -> t.getState().name().equals(state)).count();
    }

    static Map<String, Object> toMap(TaskRecord t) {
        return Map.ofEntries(
                Map.entry("taskId",          t.getTaskId()),
                Map.entry("jobId",           t.getJobId() == null ? "" : t.getJobId()),
                Map.entry("kind",            t.getKind().name()),
                Map.entry("state",           t.getState().name()),
                Map.entry("assignedNodeId",  t.getAssignedNodeId() == null ? "" : t.getAssignedNodeId()),
                Map.entry("attempt",         t.getAttempt()),
                Map.entry("payloadJson",     t.getPayloadJson() == null ? "" : t.getPayloadJson()),
                Map.entry("resultJson",      t.getResultJson() == null ? "" : t.getResultJson()),
                Map.entry("error",           t.getError() == null ? "" : t.getError()),
                Map.entry("createdAtMs",     t.getCreatedAtMillis()),
                Map.entry("dispatchedAtMs",  t.getDispatchedAtMillis()),
                Map.entry("completedAtMs",   t.getCompletedAtMillis())
        );
    }
}
