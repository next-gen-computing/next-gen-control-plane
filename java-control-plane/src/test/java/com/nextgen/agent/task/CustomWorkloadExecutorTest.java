package com.nextgen.agent.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextgen.controlplane.task.TaskKindDomain;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class CustomWorkloadExecutorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void executesCsvDatasetSlicePreservingHeaderAndMetrics() throws Exception {
        CustomWorkloadExecutor executor = new CustomWorkloadExecutor();
        assertEquals(TaskKindDomain.CUSTOM_WORKLOAD, executor.kind());

        String csv = String.join("\n",
                "id,amount,latency",
                "1,10.0,2.0",
                "2,20.0,4.0",
                "3,30.0,6.0",
                "4,40.0,8.0");

        String payload = """
                {
                  "task_name": "sales-slice",
                  "entrypoint": "sales.csv",
                  "shard_index": 0,
                  "shard_total": 2,
                  "shard_weight": 0.5,
                  "line_start": 1,
                  "line_end": 3,
                  "files": [{"name": "sales.csv", "content": %s}]
                }
                """.formatted(MAPPER.writeValueAsString(csv));

        List<String> streamedLogs = new ArrayList<>();
        String resultJson = executor.execute("task-csv-1", payload, (line, stderr) -> streamedLogs.add(line));
        JsonNode result = MAPPER.readTree(resultJson);

        assertTrue(result.path("ok").asBoolean());
        assertEquals(0, result.path("exit_code").asInt());
        assertFalse(result.path("sha256").asText().isBlank());
        String stdout = result.path("stdout").asText();
        assertTrue(stdout.contains("Total Lines: 5"));
        assertTrue(stdout.contains("Header / Columns: id,amount,latency"));
        assertTrue(stdout.contains("Shard Rows Processed: 2"));
        assertEquals(50.0, result.path("metrics").path("numeric_sums").path("amount").asDouble(), 0.001);
        assertFalse(streamedLogs.isEmpty());
    }

    @Test
    void rejectsPathTraversalCleanly() {
        CustomWorkloadExecutor.CustomWorkloadSpec spec = new CustomWorkloadExecutor.CustomWorkloadSpec(
                "evil", "", "run.sh", "",
                List.of(new CustomWorkloadExecutor.FileEntry("../../outside.txt", "pwn", "utf-8")),
                0, 1, 1.0, -1L, -1L, List.of(), 10L);

        CustomWorkloadExecutor.CustomExecutionOutcome outcome =
                CustomWorkloadExecutor.executeLocal("task-traversal", spec, null, null, null);

        assertFalse(outcome.ok());
        assertTrue(outcome.stderr().contains("Unsafe path rejected"));
    }

    @Test
    void executesPythonOrShellOrJavaWhenAvailableAndSupportsCancel() throws Exception {
        CustomWorkloadExecutor executor = new CustomWorkloadExecutor();

        // Pure Java single-file execution works on every JVM running tests without external Python/Node deps
        String javaCode = """
                public class HelloCluster {
                    public static void main(String[] args) {
                        System.out.println("CLUSTER_OK:" + (args.length > 0 ? args[0] : "none")
                                + ":SHARD=" + System.getenv("NX_SHARD_INDEX"));
                    }
                }
                """;
        String payload = """
                {
                  "entrypoint": "HelloCluster.java",
                  "arguments": "arg42",
                  "shard_index": 2,
                  "shard_total": 4,
                  "files": [{"name": "HelloCluster.java", "content": %s}]
                }
                """.formatted(MAPPER.writeValueAsString(javaCode));

        String resultJson = executor.execute("task-java-1", payload, null);
        JsonNode res = MAPPER.readTree(resultJson);
        assertTrue(res.path("ok").asBoolean());
        assertTrue(res.path("stdout").asText().contains("CLUSTER_OK:arg42:SHARD=2"));

        // Verify cooperative cancel terminates long-running Java process promptly
        String sleepJava = """
                public class SlowWorker {
                    public static void main(String[] args) throws Exception {
                        System.out.println("STARTED");
                        System.out.flush();
                        Thread.sleep(30000);
                    }
                }
                """;
        String sleepPayload = """
                {
                  "entrypoint": "SlowWorker.java",
                  "timeout_seconds": 60,
                  "files": [{"name": "SlowWorker.java", "content": %s}]
                }
                """.formatted(MAPPER.writeValueAsString(sleepJava));

        CountDownLatch startedLatch = new CountDownLatch(1);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread workerThread = new Thread(() -> {
            try {
                executor.execute("task-cancel-1", sleepPayload, (line, err) -> {
                    if (line.contains("STARTED")) startedLatch.countDown();
                });
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        workerThread.start();
        assertTrue(startedLatch.await(15, TimeUnit.SECONDS), "SlowWorker should start promptly");
        executor.cancel("task-cancel-1");
        workerThread.join(10_000);
        assertFalse(workerThread.isAlive(), "Cancelled worker thread must exit promptly");
        assertNotNull(thrown.get());
        assertTrue(thrown.get().getMessage().contains("cancelled")
                || thrown.get().getMessage().contains("code"));
    }
}
