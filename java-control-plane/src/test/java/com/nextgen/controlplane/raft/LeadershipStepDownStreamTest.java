package com.nextgen.controlplane.raft;

import com.nextgen.controlplane.ControlPlaneServiceImpl;
import com.nextgen.controlplane.NodeRegistry;
import com.nextgen.controlplane.RoundRobinScheduler;
import com.nextgen.controlplane.task.NodeTaskChannelRegistry;
import com.nextgen.controlplane.task.TaskRegistry;
import com.nextgen.proto.ControlPlaneProto;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class LeadershipStepDownStreamTest {

    @Test
    void notLeaderExceptionIncludesLeaderHintAndTerm() {
        LeadershipStatus status = new LeadershipStatus(RaftRole.FOLLOWER, 8L, "cp-2", "127.0.0.1:50061");
        StatusRuntimeException ex = RaftLeaderRedirectInterceptor.notLeaderException(status);

        assertEquals(Status.Code.UNAVAILABLE, ex.getStatus().getCode());
        assertEquals("cp-2=127.0.0.1:50061", ex.getTrailers().get(RaftLeaderRedirectInterceptor.LEADER_HINT));
        assertEquals("8", ex.getTrailers().get(RaftLeaderRedirectInterceptor.RAFT_TERM));
    }

    @Test
    void closeLeaderLocalStreamsDetachesAndFailsOpenTaskChannelsWithRedirectHint() {
        NodeTaskChannelRegistry channelRegistry = new NodeTaskChannelRegistry();
        ControlPlaneServiceImpl service = new ControlPlaneServiceImpl(
                new NodeRegistry(), new RoundRobinScheduler(), new TaskRegistry(), channelRegistry);

        AtomicReference<Throwable> receivedError = new AtomicReference<>();
        StreamObserver<ControlPlaneProto.ServerTaskCommand> serverOut = new StreamObserver<>() {
            @Override
            public void onNext(ControlPlaneProto.ServerTaskCommand value) {
            }

            @Override
            public void onError(Throwable t) {
                receivedError.set(t);
            }

            @Override
            public void onCompleted() {
            }
        };

        StreamObserver<ControlPlaneProto.NodeTaskEvent> inbound = service.taskChannel(serverOut);
        inbound.onNext(ControlPlaneProto.NodeTaskEvent.newBuilder()
                .setHello(ControlPlaneProto.TaskChannelHello.newBuilder().setNodeId("worker-1").build())
                .build());
        assertTrue(channelRegistry.isConnected("worker-1"));

        int closed = service.closeLeaderLocalStreams(
                new LeadershipStatus(RaftRole.FOLLOWER, 9L, "cp-2", "127.0.0.1:50061"));

        assertEquals(1, closed);
        assertFalse(channelRegistry.isConnected("worker-1"));
        assertInstanceOf(StatusRuntimeException.class, receivedError.get());
        StatusRuntimeException sre = (StatusRuntimeException) receivedError.get();
        assertEquals(Status.Code.UNAVAILABLE, sre.getStatus().getCode());
        assertEquals("cp-2=127.0.0.1:50061", sre.getTrailers().get(RaftLeaderRedirectInterceptor.LEADER_HINT));
    }
}
