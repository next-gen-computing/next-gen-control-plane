package com.nextgen.controlplane.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextgen.controlplane.db.AuditRepository;
import com.nextgen.controlplane.db.JobRepository;
import com.nextgen.controlplane.db.TaskRepository;
import com.nextgen.controlplane.job.JobCoordinator;
import com.nextgen.controlplane.job.JobRecord;
import com.nextgen.controlplane.job.JobRegistry;
import com.nextgen.controlplane.spring.RegistryBeans;
import com.nextgen.controlplane.task.TaskDispatcher;
import com.nextgen.controlplane.task.TaskKindDomain;
import com.nextgen.controlplane.task.TaskRecord;
import com.nextgen.controlplane.task.TaskRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * REST controller for job queries and live job submission/cancellation.
 *
 * <p>Reads merge live in-memory {@link JobRegistry}/{@link TaskRegistry} state with persistent DB
 * history so clusters without external DB storage still serve accurate real-time jobs and tasks.
 */
@RestController
@RequestMapping("/api/v1/jobs")
public class JobController {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final AuditRepository auditRepository;
    private final JobRegistry jobRegistry;
    private final TaskRegistry taskRegistry;
    private final JobCoordinator jobCoordinator;
    private final TaskDispatcher taskDispatcher;

    public JobController(JobRepository jobRepository,
                         TaskRepository taskRepository,
                         AuditRepository auditRepository) {
        this(jobRepository, taskRepository, auditRepository, null, null, null, null);
    }

    @Autowired
    public JobController(JobRepository jobRepository,
                         TaskRepository taskRepository,
                         AuditRepository auditRepository,
                         @Autowired(required = false) JobRegistry jobRegistry,
                         @Autowired(required = false) TaskRegistry taskRegistry,
                         @Autowired(required = false) RegistryBeans.JobCoordinatorHolder coordinatorHolder,
                         @Autowired(required = false) RegistryBeans.TaskDispatcherHolder dispatcherHolder) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.auditRepository = auditRepository;
        this.jobRegistry = jobRegistry;
        this.taskRegistry = taskRegistry;
        this.jobCoordinator = coordinatorHolder != null ? coordinatorHolder.coordinator() : null;
        this.taskDispatcher = dispatcherHolder != null ? dispatcherHolder.dispatcher() : null;
    }

    public static class SubmitJobRestRequest {
        public String jobId;
        public String kind;
        public Object payload;
        public String payloadJson;
        public int subTaskCount;
        public List<String> targetNodeIds = new ArrayList<>();
    }

    @PostMapping("/submit")
    public ResponseEntity<Map<String, Object>> submitJob(@RequestBody SubmitJobRestRequest request) {
        if (jobCoordinator == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("ok", false, "error", "Cluster JobCoordinator is not running in standalone DB mode"));
        }
        String jobId = (request.jobId != null && !request.jobId.isBlank())
                ? request.jobId.trim() : "JOB-" + System.currentTimeMillis();
        String kindStr = request.kind != null ? request.kind.trim().toUpperCase(Locale.ROOT) : "PRIME_COUNT_RANGE";
        TaskKindDomain kind;
        try {
            kind = TaskKindDomain.valueOf(kindStr);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false, "error", "Unsupported job kind: " + kindStr));
        }

        try {
            String payloadJson;
            if (request.payloadJson != null && !request.payloadJson.isBlank()) {
                payloadJson = request.payloadJson;
            } else if (request.payload != null) {
                payloadJson = MAPPER.writeValueAsString(request.payload);
            } else {
                return ResponseEntity.badRequest().body(Map.of(
                        "ok", false, "error", "Either 'payload' object or 'payloadJson' string is required"));
            }

            JobRecord job = jobCoordinator.submitJob(jobId, kind, payloadJson, request.subTaskCount);
            List<String> assignedNodes = new ArrayList<>();
            if (taskRegistry != null) {
                for (String tid : job.getTaskIds()) {
                    String node = taskRegistry.get(tid).map(TaskRecord::getAssignedNodeId).orElse("");
                    if (!node.isBlank() && !assignedNodes.contains(node)) {
                        assignedNodes.add(node);
                    }
                }
            }
            Map<String, Object> response = new LinkedHashMap<>(toMap(job));
            response.put("ok", true);
            response.put("assignedNodes", assignedNodes);
            return ResponseEntity.accepted().body(response);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false, "error", e.getMessage() != null ? e.getMessage() : "Job submission failed"));
        }
    }

    @PostMapping("/{jobId}/cancel")
    public ResponseEntity<Map<String, Object>> cancelJob(@PathVariable("jobId") String jobId) {
        if (taskDispatcher == null || jobRegistry == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("ok", false, "error", "TaskDispatcher unavailable"));
        }
        Optional<JobRecord> jobOpt = jobRegistry.get(jobId);
        if (jobOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        int cancelledCount = 0;
        for (String tid : jobOpt.get().getTaskIds()) {
            var outcome = taskDispatcher.cancelAndAwaitConfirmation(tid, "Cancelled by user via REST");
            if (outcome.accepted()) {
                cancelledCount++;
            }
        }
        return ResponseEntity.ok(Map.of("ok", true, "jobId", jobId, "cancelledTasks", cancelledCount));
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> listJobs(
            @RequestParam(name = "page", defaultValue = "0")  int page,
            @RequestParam(name = "size", defaultValue = "50") int size,
            @RequestParam(name = "state", required = false)   String state) {

        Map<String, JobRecord> merged = new LinkedHashMap<>();
        if (jobRegistry != null) {
            for (JobRecord j : jobRegistry.snapshot()) {
                merged.put(j.getJobId(), j);
            }
        }
        for (JobRecord j : jobRepository.findAll(0, Math.max(size, 200))) {
            merged.putIfAbsent(j.getJobId(), j);
        }

        List<JobRecord> filtered = merged.values().stream()
                .filter(j -> state == null || state.isBlank()
                        || j.getState().name().equalsIgnoreCase(state.trim()))
                .sorted(Comparator.comparingLong(JobRecord::getCreatedAtMillis).reversed())
                .toList();

        long total = filtered.size();
        int from = Math.min(filtered.size(), Math.max(0, page * size));
        int to = Math.min(filtered.size(), from + size);

        return ResponseEntity.ok(Map.of(
                "jobs",       filtered.subList(from, to).stream().map(JobController::toMap).toList(),
                "total",      total,
                "page",       page,
                "size",       size,
                "totalPages", Math.max(1, (int) Math.ceil((double) total / Math.max(1, size)))
        ));
    }

    @GetMapping("/{jobId}")
    public ResponseEntity<?> getJob(@PathVariable("jobId") String jobId) {
        if (jobRegistry != null) {
            Optional<JobRecord> live = jobRegistry.get(jobId);
            if (live.isPresent()) {
                return ResponseEntity.ok(toMap(live.get()));
            }
        }
        return jobRepository.findById(jobId)
                .map(j -> ResponseEntity.ok(toMap(j)))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{jobId}/tasks")
    public ResponseEntity<List<Map<String, Object>>> getJobTasks(@PathVariable("jobId") String jobId) {
        if (jobRegistry != null && taskRegistry != null) {
            Optional<JobRecord> liveJob = jobRegistry.get(jobId);
            if (liveJob.isPresent()) {
                List<Map<String, Object>> liveTasks = new ArrayList<>();
                for (String tid : liveJob.get().getTaskIds()) {
                    taskRegistry.get(tid).ifPresent(t -> liveTasks.add(TaskController.toMap(t)));
                }
                if (!liveTasks.isEmpty()) {
                    return ResponseEntity.ok(liveTasks);
                }
            }
        }
        return ResponseEntity.ok(
                taskRepository.findByJobId(jobId).stream()
                        .map(TaskController::toMap)
                        .toList());
    }

    @GetMapping("/{jobId}/audit")
    public ResponseEntity<List<Map<String, Object>>> getJobAudit(
            @PathVariable("jobId") String jobId,
            @RequestParam(name = "page", defaultValue = "0")  int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        return ResponseEntity.ok(auditRepository.findByEntity("JOB", jobId, page, size));
    }

    private static Map<String, Object> toMap(JobRecord j) {
        return Map.of(
                "jobId",              j.getJobId(),
                "kind",               j.getKind().name(),
                "state",              j.getState().name(),
                "taskCount",          j.getTaskIds().size(),
                "taskIds",            j.getTaskIds(),
                "combinedResultJson", j.getCombinedResultJson() == null ? "" : j.getCombinedResultJson(),
                "supersedesJobId",    j.getSupersedesJobId() == null ? "" : j.getSupersedesJobId(),
                "createdAtMs",        j.getCreatedAtMillis(),
                "updatedAtMs",        j.getUpdatedAtMillis()
        );
    }
}
