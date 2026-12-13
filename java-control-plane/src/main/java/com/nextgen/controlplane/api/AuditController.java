package com.nextgen.controlplane.api;

import com.nextgen.controlplane.NodeRecord;
import com.nextgen.controlplane.NodeRegistry;
import com.nextgen.controlplane.db.AuditRepository;
import com.nextgen.controlplane.db.NodeRepository;
import com.nextgen.controlplane.db.TaskRepository;
import com.nextgen.controlplane.db.JobRepository;
import com.nextgen.controlplane.job.JobRegistry;
import com.nextgen.controlplane.task.TaskRecord;
import com.nextgen.controlplane.task.TaskRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * REST controller for the audit log and cluster-wide analytics.
 */
@RestController
public class AuditController {

    private final AuditRepository auditRepository;
    private final NodeRepository  nodeRepository;
    private final TaskRepository  taskRepository;
    private final JobRepository   jobRepository;
    private final NodeRegistry    nodeRegistry;
    private final TaskRegistry    taskRegistry;
    private final JobRegistry     jobRegistry;

    public AuditController(AuditRepository auditRepository,
                           NodeRepository  nodeRepository,
                           TaskRepository  taskRepository,
                           JobRepository   jobRepository) {
        this(auditRepository, nodeRepository, taskRepository, jobRepository, null, null, null);
    }

    @Autowired
    public AuditController(AuditRepository auditRepository,
                           NodeRepository  nodeRepository,
                           TaskRepository  taskRepository,
                           JobRepository   jobRepository,
                           @Autowired(required = false) NodeRegistry nodeRegistry,
                           @Autowired(required = false) TaskRegistry taskRegistry,
                           @Autowired(required = false) JobRegistry  jobRegistry) {
        this.auditRepository = auditRepository;
        this.nodeRepository  = nodeRepository;
        this.taskRepository  = taskRepository;
        this.jobRepository   = jobRepository;
        this.nodeRegistry    = nodeRegistry;
        this.taskRegistry    = taskRegistry;
        this.jobRegistry     = jobRegistry;
    }

    @GetMapping("/api/v1/audit")
    public ResponseEntity<Map<String, Object>> listAudit(
            @RequestParam(name = "page", defaultValue = "0")  int page,
            @RequestParam(name = "size", defaultValue = "50") int size) {

        List<Map<String, Object>> events = auditRepository.findAll(page, size);
        long total = auditRepository.count();

        return ResponseEntity.ok(Map.of(
                "events",     events,
                "total",      total,
                "page",       page,
                "size",       size,
                "totalPages", Math.max(1, (int) Math.ceil((double) total / Math.max(1, size)))
        ));
    }

    @GetMapping("/api/v1/audit/entity/{entityType}/{entityId}")
    public ResponseEntity<List<Map<String, Object>>> auditForEntity(
            @PathVariable("entityType") String entityType,
            @PathVariable("entityId")   String entityId,
            @RequestParam(name = "page", defaultValue = "0")  int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        return ResponseEntity.ok(
                auditRepository.findByEntity(entityType.toUpperCase(), entityId, page, size));
    }

    @GetMapping("/api/v1/audit/actor/{actorId}")
    public ResponseEntity<List<Map<String, Object>>> auditForActor(
            @PathVariable("actorId") String actorId,
            @RequestParam(name = "page", defaultValue = "0")  int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        return ResponseEntity.ok(auditRepository.findByActor(actorId, page, size));
    }

    /**
     * GET /api/v1/cluster/stats — aggregate counts across live cluster registries + DB history.
     * Emits both nested maps ({@code nodes}, {@code tasks}, {@code jobs}, {@code audit}) and
     * flat summary fields ({@code totalNodes}, {@code aliveNodes}, {@code avgCpuPct}, etc.).
     */
    @GetMapping("/api/v1/cluster/stats")
    public ResponseEntity<Map<String, Object>> clusterStats() {
        long totalNodes;
        long aliveNodes;
        long deadNodes;
        Double avgCpuPct = null;
        Double avgMemPct = null;

        if (nodeRegistry != null) {
            List<NodeRecord> liveNodes = nodeRegistry.snapshot();
            totalNodes = liveNodes.size();
            aliveNodes = liveNodes.stream().filter(n -> "ALIVE".equals(n.getStatusName())).count();
            deadNodes = totalNodes - aliveNodes;

            double cpu = liveNodes.stream()
                    .filter(n -> !n.isCpuStale())
                    .mapToDouble(NodeRecord::getCpuUsage)
                    .average().orElse(Double.NaN);
            double mem = liveNodes.stream()
                    .filter(n -> !n.isMemoryStale())
                    .mapToDouble(NodeRecord::getMemoryUsage)
                    .average().orElse(Double.NaN);
            if (!Double.isNaN(cpu)) avgCpuPct = Math.round(cpu * 100.0) / 100.0;
            if (!Double.isNaN(mem)) avgMemPct = Math.round(mem * 100.0) / 100.0;
        } else {
            totalNodes = nodeRepository.count();
            aliveNodes = nodeRepository.findByStatus("ALIVE").size();
            deadNodes = nodeRepository.findByStatus("DEAD").size();
        }

        long totalTasks;
        long queuedTasks;
        long runningTasks;
        long completedTasks;
        long failedTasks;

        if (taskRegistry != null) {
            List<TaskRecord> liveTasks = taskRegistry.snapshot();
            totalTasks = Math.max(liveTasks.size(), taskRepository.count());
            queuedTasks = liveTasks.stream().filter(t -> "QUEUED".equals(t.getState().name())).count();
            runningTasks = liveTasks.stream().filter(t ->
                    "RUNNING".equals(t.getState().name()) || "DISPATCHED".equals(t.getState().name())).count()
                    + CustomTaskExecutionController.NODE_ACTIVE_TASKS.size();
            completedTasks = Math.max(
                    liveTasks.stream().filter(t -> "COMPLETED".equals(t.getState().name())).count(),
                    taskRepository.countByState("COMPLETED"));
            failedTasks = Math.max(
                    liveTasks.stream().filter(t -> "FAILED".equals(t.getState().name())).count(),
                    taskRepository.countByState("FAILED"));
        } else {
            totalTasks = taskRepository.count();
            queuedTasks = taskRepository.countByState("QUEUED");
            runningTasks = taskRepository.countByState("RUNNING") + CustomTaskExecutionController.NODE_ACTIVE_TASKS.size();
            completedTasks = taskRepository.countByState("COMPLETED");
            failedTasks = taskRepository.countByState("FAILED");
        }

        long jobsTotal = jobRegistry != null
                ? Math.max(jobRegistry.snapshot().size(), jobRepository.count())
                : jobRepository.count();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("nodes", Map.of("total", totalNodes, "alive", aliveNodes, "dead", deadNodes));
        body.put("tasks", Map.of(
                "total", totalTasks,
                "queued", queuedTasks,
                "running", runningTasks,
                "completed", completedTasks,
                "failed", failedTasks
        ));
        body.put("jobs", Map.of("total", jobsTotal));
        body.put("audit", Map.of("totalEvents", auditRepository.count()));

        // Flat top-level summary fields consumed directly by the Next.js Web Dashboard
        body.put("totalNodes", totalNodes);
        body.put("aliveNodes", aliveNodes);
        body.put("deadNodes", deadNodes);
        body.put("activeTasks", queuedTasks + runningTasks);
        body.put("completedTasks", completedTasks);
        body.put("failedTasks", failedTasks);
        body.put("avgCpuPct", avgCpuPct);
        body.put("avgMemPct", avgMemPct);

        return ResponseEntity.ok(body);
    }

    @GetMapping("/api/v1/health")
    public ResponseEntity<Map<String, String>> health() {
        return ResponseEntity.ok(Map.of("status", "UP", "service", "next-gen-control-plane"));
    }
}
