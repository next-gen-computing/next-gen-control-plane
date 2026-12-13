package com.nextgen.controlplane.job;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextgen.agent.task.CustomWorkloadExecutor;
import com.nextgen.controlplane.NodeRegistry;
import com.nextgen.controlplane.RoundRobinScheduler;
import com.nextgen.controlplane.task.NodeTaskChannelRegistry;
import com.nextgen.controlplane.task.TaskDispatcher;
import com.nextgen.controlplane.task.TaskKindDomain;
import com.nextgen.controlplane.task.TaskRecord;
import com.nextgen.controlplane.task.TaskRegistry;
import com.nextgen.controlplane.task.TaskStateDomain;
import com.nextgen.proto.ControlPlaneProto;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

class CustomWorkloadJobCoordinatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void splitsDatasetProportionallyByNodeCapacityAndReducesResultsAcrossCluster() throws Exception {
        NodeRegistry nodeRegistry = new NodeRegistry();
        nodeRegistry.register("fast-node", "10.0.0.10", 0, "FAST-HOST",
                ControlPlaneProto.NodeCapabilities.newBuilder()
                        .setCpuCores(16)
                        .setTotalMemoryBytes(32_000_000_000L)
                        .build(), "1.0");
        nodeRegistry.recordHeartbeat("fast-node", 10.0f, true, 20.0f, true, 1L);

        nodeRegistry.register("slow-node", "10.0.0.11", 0, "SLOW-HOST",
                ControlPlaneProto.NodeCapabilities.newBuilder()
                        .setCpuCores(2)
                        .setTotalMemoryBytes(4_000_000_000L)
                        .build(), "1.0");
        nodeRegistry.recordHeartbeat("slow-node", 50.0f, true, 60.0f, true, 1L);

        TaskRegistry taskRegistry = new TaskRegistry();
        JobRegistry jobRegistry = new JobRegistry();
        NodeTaskChannelRegistry channelRegistry = new NodeTaskChannelRegistry();
        TaskDispatcher dispatcher = new TaskDispatcher(taskRegistry, channelRegistry);
        JobCoordinator coordinator = new JobCoordinator(
                taskRegistry, dispatcher, jobRegistry, nodeRegistry, new RoundRobinScheduler());

        CustomWorkloadExecutor executor = new CustomWorkloadExecutor();
        ExecutorService workerPool = Executors.newCachedThreadPool();
        Map<String, Integer> dispatchedCountByNode = new ConcurrentHashMap<>();

        for (String nodeId : List.of("fast-node", "slow-node")) {
            channelRegistry.register(nodeId, new StreamObserver<>() {
                @Override
                public void onNext(ControlPlaneProto.ServerTaskCommand cmd) {
                    if (!cmd.hasDispatch()) return;
                    dispatchedCountByNode.merge(nodeId, 1, Integer::sum);
                    ControlPlaneProto.TaskDispatch dispatch = cmd.getDispatch();
                    workerPool.submit(() -> {
                        try {
                            taskRegistry.markRunning(dispatch.getTaskId(), nodeId);
                            String out = executor.execute(dispatch.getTaskId(), dispatch.getPayloadJson(), null);
                            taskRegistry.markCompleted(dispatch.getTaskId(), nodeId, out)
                                    .ifPresent(coordinator::onSubTaskTerminal);
                        } catch (Exception e) {
                            taskRegistry.markFailed(dispatch.getTaskId(), nodeId, e.getMessage())
                                    .ifPresent(coordinator::onSubTaskTerminal);
                        }
                    });
                }
                @Override public void onError(Throwable t) {}
                @Override public void onCompleted() {}
            });
        }

        StringBuilder csv = new StringBuilder("row,val\n");
        for (int i = 1; i <= 20; i++) {
            csv.append(i).append(",").append(i * 10).append("\n");
        }

        String payload = MAPPER.createObjectNode()
                .put("task_name", "csv-cluster-sum")
                .put("entrypoint", "data.csv")
                .set("files", MAPPER.createArrayNode().add(
                        MAPPER.createObjectNode().put("name", "data.csv").put("content", csv.toString())))
                .toString();

        // 4 shards -> fast-node must receive more shards / larger weight than slow-node
        JobRecord job = coordinator.submitJob("JOB-CW-1", TaskKindDomain.CUSTOM_WORKLOAD, payload, 4);
        assertEquals(4, job.getTaskIds().size());

        long deadline = System.currentTimeMillis() + 10_000L;
        while (!jobRegistry.get("JOB-CW-1").orElseThrow().getState().isTerminal()
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        workerPool.shutdownNow();

        JobRecord finished = jobRegistry.get("JOB-CW-1").orElseThrow();
        assertEquals(JobStateDomain.COMPLETED, finished.getState());
        assertTrue(dispatchedCountByNode.getOrDefault("fast-node", 0)
                > dispatchedCountByNode.getOrDefault("slow-node", 0),
                "Higher-capacity fast-node must get strictly more shards than slow-node: " + dispatchedCountByNode);

        JsonNode combined = MAPPER.readTree(finished.getCombinedResultJson());
        assertEquals(4, combined.path("completed_count").asInt());
        assertEquals(0, combined.path("failed_count").asInt());
        // Sum of 10+20+...+200 = 2100 across all 20 partitioned rows with zero double-counting!
        assertEquals(2100.0, combined.path("aggregated_metrics").path("numeric_sums").path("val").asDouble(), 0.001);
        assertEquals(20L, combined.path("aggregated_metrics").path("numeric_counts").path("val").asLong());
    }

    @Test
    void failsHonestlyWhenRequestedTargetNodeIsNotAlive() {
        NodeRegistry nodeRegistry = new NodeRegistry();
        TaskRegistry taskRegistry = new TaskRegistry();
        JobRegistry jobRegistry = new JobRegistry();
        NodeTaskChannelRegistry channelRegistry = new NodeTaskChannelRegistry();
        TaskDispatcher dispatcher = new TaskDispatcher(taskRegistry, channelRegistry);
        JobCoordinator coordinator = new JobCoordinator(
                taskRegistry, dispatcher, jobRegistry, nodeRegistry, new RoundRobinScheduler());

        String payload = """
                {
                  "entrypoint": "app.py",
                  "target_node_ids": ["non-existent-node"],
                  "files": [{"name": "app.py", "content": "print(1)"}]
                }
                """;
        JobRecord job = coordinator.submitJob("JOB-CW-MISSING", TaskKindDomain.CUSTOM_WORKLOAD, payload, 1);
        JobRecord done = jobRegistry.get(job.getJobId()).orElseThrow();
        assertEquals(JobStateDomain.FAILED, done.getState());
        TaskRecord shard = taskRegistry.get(done.getTaskIds().get(0)).orElseThrow();
        assertEquals(TaskStateDomain.FAILED, shard.getState());
        assertTrue(shard.getError().contains("not alive"));
    }
}
