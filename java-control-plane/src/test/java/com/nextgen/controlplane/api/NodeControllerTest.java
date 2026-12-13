package com.nextgen.controlplane.api;

import com.nextgen.controlplane.NodeRegistry;
import com.nextgen.controlplane.task.TaskKindDomain;
import com.nextgen.controlplane.task.TaskRegistry;
import com.nextgen.proto.ControlPlaneProto;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class NodeControllerTest {

    @Test
    void listNodesHandlesEmptyClusterWithoutNullPointerException() {
        NodeRegistry registry = new NodeRegistry();
        NodeController controller = new NodeController(registry, null);

        ResponseEntity<Map<String, Object>> response = controller.listNodes();
        assertEquals(200, response.getStatusCode().value());

        Map<String, Object> body = response.getBody();
        assertNotNull(body);
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) body.get("summary");
        assertEquals(0, summary.get("totalNodes"));
        assertNull(summary.get("avgCpu"));
        assertNull(summary.get("avgMemory"));
    }

    @Test
    void listNodesHandlesStaleCpuTelemetryWithoutNullPointerException() {
        NodeRegistry registry = new NodeRegistry();
        registry.register("win-node-1", "127.0.0.1", 0, "WIN-HOST",
                ControlPlaneProto.NodeCapabilities.newBuilder().setCpuCores(8).build(), "1.0");
        registry.recordHeartbeat("win-node-1", -1.0f, false, 64.5f, true, 1L);

        NodeController controller = new NodeController(registry, null);
        ResponseEntity<Map<String, Object>> response = controller.listNodes();
        assertEquals(200, response.getStatusCode().value());

        Map<String, Object> body = response.getBody();
        assertNotNull(body);
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) body.get("summary");
        assertEquals(1, summary.get("totalNodes"));
        assertEquals(1L, summary.get("aliveNodes"));
        assertNull(summary.get("avgCpu"));
        assertEquals(64.5, (Double) summary.get("avgMemory"), 0.01);
    }

    @Test
    @SuppressWarnings("unchecked")
    void listNodesSurfacesLiveTaskRegistryExecutionTimer() {
        NodeRegistry nodeRegistry = new NodeRegistry();
        nodeRegistry.register("worker-1", "10.0.0.2", 0, "WIN-WORKER",
                ControlPlaneProto.NodeCapabilities.newBuilder().setCpuCores(8).build(), "1.0");
        nodeRegistry.recordHeartbeat("worker-1", 40.0f, true, 50.0f, true, 1L);

        TaskRegistry taskRegistry = new TaskRegistry();
        taskRegistry.createAndQueue("JOB-1-0", "JOB-1", TaskKindDomain.CUSTOM_WORKLOAD,
                "{\"task_name\":\"train.py\",\"entrypoint\":\"train.py\",\"shard_index\":0,\"shard_total\":2}");
        taskRegistry.markDispatched("JOB-1-0", "worker-1");
        taskRegistry.markRunning("JOB-1-0", "worker-1");

        NodeController controller = new NodeController(nodeRegistry, null, taskRegistry);
        ResponseEntity<Map<String, Object>> response = controller.listNodes();
        assertEquals(200, response.getStatusCode().value());

        Map<String, Object> body = response.getBody();
        assertNotNull(body);
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) body.get("nodes");
        assertEquals(1, nodes.size());
        Map<String, Object> active = (Map<String, Object>) nodes.get(0).get("activeTask");
        assertNotNull(active, "Live TaskRegistry running task must surface on NodeController");
        assertEquals("JOB-1-0", active.get("taskId"));
        assertEquals("RUNNING", active.get("status"));
        assertTrue(String.valueOf(active.get("taskName")).contains("train.py"));
    }
}
