package com.nextgen.cli;

import com.nextgen.agent.AgentCredentials;
import com.nextgen.agent.ControlPlaneConnection;
import com.nextgen.controlplane.ControlPlaneEndpoints;
import com.nextgen.proto.ControlPlaneProto;
import com.nextgen.proto.ControlPlaneServiceGrpc;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CliExecutionTest {

    private Server server;

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void blockingStubHelperAppliesDeadlineAndExecutesRpc(@TempDir Path tempDir) throws Exception {
        server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(new ControlPlaneServiceGrpc.ControlPlaneServiceImplBase() {
                    @Override
                    public void getNodes(ControlPlaneProto.Empty request,
                                         io.grpc.stub.StreamObserver<ControlPlaneProto.NodeList> responseObserver) {
                        responseObserver.onNext(ControlPlaneProto.NodeList.newBuilder()
                                .addNodes(ControlPlaneProto.NodeInfo.newBuilder()
                                        .setNodeId("worker-alpha")
                                        .setStatus(ControlPlaneProto.NodeStatus.NODE_STATUS_ALIVE)
                                        .build())
                                .build());
                        responseObserver.onCompleted();
                    }
                })
                .build()
                .start();

        ControlPlaneConnection connection = new ControlPlaneConnection(
                ControlPlaneEndpoints.single("127.0.0.1", server.getPort()),
                false,
                new AgentCredentials(tempDir));

        try {
            var stub = Cli.blockingStub(connection);
            assertNotNull(stub.getCallOptions().getDeadline());
            ControlPlaneProto.NodeList list = stub.getNodes(ControlPlaneProto.Empty.getDefaultInstance());
            assertEquals(1, list.getNodesCount());
            assertEquals("worker-alpha", list.getNodes(0).getNodeId());
        } finally {
            connection.invalidateCurrentChannel();
        }
    }

    @Test
    void nxNodesCommandConnectsAndPrintsClusterNodes() throws Exception {
        server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(new ControlPlaneServiceGrpc.ControlPlaneServiceImplBase() {
                    @Override
                    public void getNodes(ControlPlaneProto.Empty request,
                                         io.grpc.stub.StreamObserver<ControlPlaneProto.NodeList> responseObserver) {
                        responseObserver.onNext(ControlPlaneProto.NodeList.newBuilder()
                                .addNodes(ControlPlaneProto.NodeInfo.newBuilder()
                                        .setNodeId("edge-laptop-1")
                                        .setStatus(ControlPlaneProto.NodeStatus.NODE_STATUS_ALIVE)
                                        .build())
                                .build());
                        responseObserver.onCompleted();
                    }
                })
                .build()
                .start();

        PrintStream originalOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured));
            Cli.main(new String[]{"nodes", "--control-plane", "127.0.0.1:" + server.getPort()});
        } finally {
            System.setOut(originalOut);
        }

        String out = captured.toString();
        assertTrue(out.contains("edge-laptop-1"), () -> "Expected node output, got: " + out);
    }
}
