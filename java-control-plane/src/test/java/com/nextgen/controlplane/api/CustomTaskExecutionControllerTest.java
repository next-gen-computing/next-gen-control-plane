package com.nextgen.controlplane.api;

import com.nextgen.controlplane.NodeRegistry;
import com.nextgen.controlplane.db.AuditRepository;
import com.nextgen.controlplane.db.TaskRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class CustomTaskExecutionControllerTest {

    private CustomTaskExecutionController controller;
    private TaskRepository taskRepository;
    private AuditRepository auditRepository;
    private NodeRegistry nodeRegistry;

    @BeforeEach
    void setUp() {
        taskRepository = Mockito.mock(TaskRepository.class);
        auditRepository = Mockito.mock(AuditRepository.class);
        nodeRegistry = Mockito.mock(NodeRegistry.class);
        controller = new CustomTaskExecutionController(taskRepository, auditRepository, nodeRegistry);
    }

    @Test
    void testExecuteCsvDatasetAnalysis() {
        CustomTaskExecutionController.CustomTaskRequest request = new CustomTaskExecutionController.CustomTaskRequest();
        request.targetNodeId = "test-node-analytics";
        request.entrypoint = "data.csv";
        request.files = List.of(
                new CustomTaskExecutionController.TaskFileItem(
                        "data.csv",
                        "id,metric_a,metric_b\n1,10.5,20.2\n2,30.1,40.9\n"
                )
        );

        ResponseEntity<Map<String, Object>> response = controller.executeCustomTask(request);
        assertNotNull(response);
        assertEquals(200, response.getStatusCode().value());
        Map<String, Object> body = response.getBody();
        assertNotNull(body);

        assertTrue((Boolean) body.get("ok"));
        assertEquals("COMPLETED", body.get("status"));
        String stdout = (String) body.get("stdout");
        assertTrue(stdout.contains("Total Lines: 3"));
        assertTrue(stdout.contains("Header / Columns: id,metric_a,metric_b"));
        assertNotNull(body.get("sha256"));
    }

    @Test
    void testExecuteGenericDataFile() {
        CustomTaskExecutionController.CustomTaskRequest request = new CustomTaskExecutionController.CustomTaskRequest();
        request.targetNodeId = "test-node-file";
        request.entrypoint = "payload.bin";
        request.files = List.of(
                new CustomTaskExecutionController.TaskFileItem(
                        "payload.bin",
                        "BINARY_RAW_CONTENT_TEST"
                )
        );

        ResponseEntity<Map<String, Object>> response = controller.executeCustomTask(request);
        assertNotNull(response);
        assertEquals(200, response.getStatusCode().value());
        Map<String, Object> body = response.getBody();
        assertNotNull(body);

        assertTrue((Boolean) body.get("ok"));
        assertEquals("COMPLETED", body.get("status"));
        String stdout = (String) body.get("stdout");
        assertTrue(stdout.contains("Processed file: payload.bin"));
    }

    @Test
    void testExecuteCustomTaskDispatchesViaClusterJobCoordinatorWhenWired() {
        NodeRegistry realNodeRegistry = new NodeRegistry();
        realNodeRegistry.register("remote-worker-1", "10.20.30.40", 0, "WORKER-HOST",
                com.nextgen.proto.ControlPlaneProto.NodeCapabilities.newBuilder()
                        .setCpuCores(8).setTotalMemoryBytes(16_000_000_000L).build(), "1.0");
        realNodeRegistry.recordHeartbeat("remote-worker-1", 15.0f, true, 30.0f, true, 1L);

        com.nextgen.controlplane.task.TaskRegistry taskRegistry = new com.nextgen.controlplane.task.TaskRegistry();
        com.nextgen.controlplane.job.JobRegistry jobRegistry = new com.nextgen.controlplane.job.JobRegistry();
        com.nextgen.controlplane.task.NodeTaskChannelRegistry channelRegistry =
                new com.nextgen.controlplane.task.NodeTaskChannelRegistry();
        com.nextgen.controlplane.task.TaskDispatcher dispatcher =
                new com.nextgen.controlplane.task.TaskDispatcher(taskRegistry, channelRegistry);
        com.nextgen.controlplane.job.JobCoordinator coordinator =
                new com.nextgen.controlplane.job.JobCoordinator(
                        taskRegistry, dispatcher, jobRegistry, realNodeRegistry,
                        new com.nextgen.controlplane.RoundRobinScheduler());

        com.nextgen.agent.task.CustomWorkloadExecutor workerExec = new com.nextgen.agent.task.CustomWorkloadExecutor();
        channelRegistry.register("remote-worker-1", new io.grpc.stub.StreamObserver<>() {
            @Override
            public void onNext(com.nextgen.proto.ControlPlaneProto.ServerTaskCommand cmd) {
                if (!cmd.hasDispatch()) return;
                var d = cmd.getDispatch();
                new Thread(() -> {
                    try {
                        taskRegistry.markRunning(d.getTaskId(), "remote-worker-1");
                        String out = workerExec.execute(d.getTaskId(), d.getPayloadJson(), null);
                        taskRegistry.markCompleted(d.getTaskId(), "remote-worker-1", out)
                                .ifPresent(coordinator::onSubTaskTerminal);
                    } catch (Exception e) {
                        taskRegistry.markFailed(d.getTaskId(), "remote-worker-1", e.getMessage())
                                .ifPresent(coordinator::onSubTaskTerminal);
                    }
                }).start();
            }
            @Override public void onError(Throwable t) {}
            @Override public void onCompleted() {}
        });

        CustomTaskExecutionController clusterController = new CustomTaskExecutionController(
                taskRepository, auditRepository, realNodeRegistry, taskRegistry, jobRegistry,
                new com.nextgen.controlplane.spring.RegistryBeans.JobCoordinatorHolder(coordinator));

        CustomTaskExecutionController.CustomTaskRequest req = new CustomTaskExecutionController.CustomTaskRequest();
        req.targetNodeId = "remote-worker-1";
        req.entrypoint = "data.csv";
        req.files = List.of(new CustomTaskExecutionController.TaskFileItem("data.csv", "a,b\n1,2\n3,4\n"));

        ResponseEntity<Map<String, Object>> resp = clusterController.executeCustomTask(req);
        assertEquals(200, resp.getStatusCode().value());
        Map<String, Object> body = resp.getBody();
        assertNotNull(body);
        assertTrue((Boolean) body.get("ok"), "Expected ok=true but got body=" + body);
        assertEquals("CLUSTER_GRPC", body.get("executionMode"));
        assertTrue(String.valueOf(body.get("stdout")).contains("Total Lines: 3"));
    }
}
