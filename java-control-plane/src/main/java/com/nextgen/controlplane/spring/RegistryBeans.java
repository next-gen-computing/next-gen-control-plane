package com.nextgen.controlplane.spring;

import com.nextgen.controlplane.NodeRegistry;
import com.nextgen.controlplane.job.JobCoordinator;
import com.nextgen.controlplane.task.TaskDispatcher;
import com.nextgen.controlplane.task.TaskRegistry;
import com.nextgen.controlplane.job.JobRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring {@code @Configuration} that exposes the gRPC server's live in-memory registries
 * as Spring beans, so REST controllers and the WebSocket broadcaster can access them.
 *
 * <p>The registry instances are created by {@link com.nextgen.controlplane.ControlPlaneServer}
 * before the Spring context starts and are set via static setters on this class. This avoids
 * any circular dependency between the Spring context and the manually-wired gRPC server.
 *
 * <p>Pattern: static holder → {@code @Bean} factory method → injected into controllers.
 * The Spring context is started AFTER the gRPC server has set all three registries, so all
 * beans are guaranteed to receive non-null instances.
 */
@Configuration
public class RegistryBeans {

    // ── Static holders — set by ControlPlaneServer before Spring context starts ──

    private static NodeRegistry   nodeRegistry;
    private static TaskRegistry   taskRegistry;
    private static JobRegistry    jobRegistry;
    private static JobCoordinator jobCoordinator;
    private static TaskDispatcher taskDispatcher;

    public record JobCoordinatorHolder(JobCoordinator coordinator) {}
    public record TaskDispatcherHolder(TaskDispatcher dispatcher) {}

    /** Called by {@code ControlPlaneServer.start()} before {@code startSpringContext()}. */
    public static void setRegistries(NodeRegistry nodes, TaskRegistry tasks, JobRegistry jobs) {
        setRegistries(nodes, tasks, jobs, null, null);
    }

    /** Called by {@code ControlPlaneServer.start()} to wire live coordinators alongside registries. */
    public static void setRegistries(NodeRegistry nodes, TaskRegistry tasks, JobRegistry jobs,
                                     JobCoordinator coordinator, TaskDispatcher dispatcher) {
        RegistryBeans.nodeRegistry   = nodes;
        RegistryBeans.taskRegistry   = tasks;
        RegistryBeans.jobRegistry    = jobs;
        RegistryBeans.jobCoordinator = coordinator;
        RegistryBeans.taskDispatcher = dispatcher;
    }

    // ── Spring @Bean factory methods ─────────────────────────────────────────

    @Bean
    public NodeRegistry nodeRegistry() {
        if (nodeRegistry == null) {
            nodeRegistry = new NodeRegistry();
        }
        return nodeRegistry;
    }

    @Bean
    public TaskRegistry taskRegistry() {
        if (taskRegistry == null) {
            taskRegistry = new TaskRegistry();
        }
        return taskRegistry;
    }

    @Bean
    public JobRegistry jobRegistry() {
        if (jobRegistry == null) {
            jobRegistry = new JobRegistry();
        }
        return jobRegistry;
    }

    @Bean
    public JobCoordinatorHolder jobCoordinatorHolder() {
        return new JobCoordinatorHolder(jobCoordinator);
    }

    @Bean
    public TaskDispatcherHolder taskDispatcherHolder() {
        return new TaskDispatcherHolder(taskDispatcher);
    }
}
