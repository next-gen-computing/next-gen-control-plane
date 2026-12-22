package com.nextgen.controlplane.ws;

import com.nextgen.controlplane.NodeRecord;
import com.nextgen.controlplane.NodeRegistry;
import com.nextgen.controlplane.task.TaskRecord;
import com.nextgen.controlplane.task.TaskRegistry;
import com.nextgen.controlplane.job.JobRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Scheduled broadcaster that pushes live cluster state to WebSocket subscribers.
 *
 * <p>Runs every 750 ms (matching the existing SSE poll interval in {@code LocalUiServer}) and
 * broadcasts to STOMP topics. The new Next.js frontend subscribes to these topics via
 * {@code @stomp/stompjs}; the existing JavaFX desktop-ui continues using SSE.
 *
 * <p>Topics pushed:
 * <ul>
 *   <li>{@code /topic/nodes}   — full node list snapshot</li>
 *   <li>{@code /topic/cluster} — aggregate summary (counts, averages)</li>
 *   <li>{@code /topic/tasks}   — running/recent task list</li>
 * </ul>
 */
@Component
@EnableScheduling
public class ClusterBroadcaster {
    private static final Logger LOG = LoggerFactory.getLogger(ClusterBroadcaster.class);

    private final SimpMessagingTemplate messaging;
    private final NodeRegistry   nodeRegistry;
    private final TaskRegistry   taskRegistry;
    private final JobRegistry    jobRegistry;

    public ClusterBroadcaster(SimpMessagingTemplate messaging,
                               NodeRegistry   nodeRegistry,
                               TaskRegistry   taskRegistry,
                               JobRegistry    jobRegistry) {
        this.messaging    = messaging;
        this.nodeRegistry = nodeRegistry;
        this.taskRegistry = taskRegistry;
        this.jobRegistry  = jobRegistry;
    }

    @Scheduled(fixedDelay = 750)
    public void broadcastNodes() {
        try {
            long now = System.currentTimeMillis();
            List<NodeRecord> nodes = nodeRegistry.snapshot();

            // Node list
            List<Map<String, Object>> nodeMaps = nodes.stream()
                    .map(n -> toNodeMap(n, now))
                    .toList();
            messaging.convertAndSend("/topic/nodes", nodeMaps);

            // Cluster summary
            long alive = nodes.stream().filter(n -> n.getStatus().name().equals("ALIVE")).count();
            double avgCpu = nodes.stream()
                    .filter(n -> !n.isCpuStale())
                    .mapToDouble(NodeRecord::getCpuUsage)
                    .average().orElse(-1);
            double avgMem = nodes.stream()
                    .filter(n -> !n.isMemoryStale())
                    .mapToDouble(NodeRecord::getMemoryUsage)
                    .average().orElse(-1);

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("totalNodes",     nodes.size());
            summary.put("healthyNodes",   alive);
            summary.put("offlineNodes",   nodes.size() - alive);
            summary.put("avgCpuUsage",    avgCpu < 0 ? null : avgCpu);
            summary.put("avgMemoryUsage", avgMem < 0 ? null : avgMem);
            summary.put("timestamp",      now);
            messaging.convertAndSend("/topic/cluster", summary);
        } catch (Exception e) {
            LOG.debug("WebSocket broadcast error (non-fatal): {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 1500)
    public void broadcastTasks() {
        try {
            // Send only active tasks to avoid flooding large histories
            List<Map<String, Object>> activeTasks = taskRegistry.snapshot().stream()
                    .filter(t -> {
                        String s = t.getState().name();
                        return s.equals("QUEUED") || s.equals("DISPATCHED") || s.equals("RUNNING");
                    })
                    .map(t -> Map.<String, Object>of(
                            "taskId",         t.getTaskId(),
                            "kind",           t.getKind().name(),
                            "state",          t.getState().name(),
                            "assignedNodeId", t.getAssignedNodeId() == null ? "" : t.getAssignedNodeId(),
                            "createdAtMs",    t.getCreatedAtMillis()
                    ))
                    .toList();
            messaging.convertAndSend("/topic/tasks", activeTasks);
        } catch (Exception e) {
            LOG.debug("WebSocket tasks broadcast error (non-fatal): {}", e.getMessage());
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────
    private static Map<String, Object> toNodeMap(NodeRecord n, long now) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id",               n.getNodeId());
        map.put("name",             n.getHostname());
        map.put("ip",               n.getIp());
        map.put("status",           n.getStatusName());
        map.put("cpuUsage",         n.isCpuStale() ? null : n.getCpuUsage());
        map.put("memoryUsage",      n.isMemoryStale() ? null : n.getMemoryUsage());
        map.put("cpuStale",         n.isCpuStale());
        map.put("memoryStale",      n.isMemoryStale());
        map.put("cpuCores",         n.getCapabilities().getCpuCores());
        map.put("totalMemoryBytes", n.getCapabilities().getTotalMemoryBytes());
        map.put("heartbeatAgeMs",   now - n.getLastHeartbeatMillis());
        return map;
    }
}
