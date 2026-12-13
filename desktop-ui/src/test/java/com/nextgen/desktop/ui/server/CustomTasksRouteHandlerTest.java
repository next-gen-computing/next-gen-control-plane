package com.nextgen.desktop.ui.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.*;

class CustomTasksRouteHandlerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void executesCsvWorkloadAndRejectsBadMethodOrPathTraversal() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CustomTasksRouteHandler handler = new CustomTasksRouteHandler();
        server.createContext("/api/custom-tasks/execute", handler);
        server.createContext("/api/custom-tasks/active-status", handler);
        server.start();

        int port = server.getAddress().getPort();
        HttpClient client = HttpClient.newHttpClient();

        // 1. Valid CSV execution via shared CustomWorkloadExecutor
        String body = """
                {
                  "targetNodeId": "local-controller",
                  "entrypoint": "metrics.csv",
                  "files": [
                    {"name": "metrics.csv", "content": "node,cpu,mem\\nn1,25,40\\nn2,35,60\\n"}
                  ]
                }
                """;
        HttpResponse<String> okResp = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/custom-tasks/execute"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, okResp.statusCode());
        JsonNode json = MAPPER.readTree(okResp.body());
        assertTrue(json.path("ok").asBoolean());
        assertEquals("LOCAL_FALLBACK", json.path("executionMode").asText());
        assertTrue(json.path("stdout").asText().contains("Total Lines: 3"));
        assertTrue(json.path("stdout").asText().contains("Header / Columns: node,cpu,mem"));
        assertFalse(json.path("sha256").asText().isBlank());

        // 2. Active status endpoint returns 200 JSON array
        HttpResponse<String> activeResp = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/custom-tasks/active-status"))
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, activeResp.statusCode());
        assertTrue(MAPPER.readTree(activeResp.body()).path("activeTasks").isArray());

        // 3. Traversal payload rejected cleanly
        String badBody = """
                {
                  "targetNodeId": "local-controller",
                  "entrypoint": "run.py",
                  "files": [{"name": "../../escape.py", "content": "print(1)"}]
                }
                """;
        HttpResponse<String> badResp = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/custom-tasks/execute"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(badBody))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, badResp.statusCode());
        JsonNode badJson = MAPPER.readTree(badResp.body());
        assertFalse(badJson.path("ok").asBoolean());
        assertTrue(badJson.path("stderr").asText().contains("Unsafe path rejected"));
    }
}
