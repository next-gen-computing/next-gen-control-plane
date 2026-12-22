package com.nextgen.controlplane;

import com.nextgen.controlplane.capacity.HeuristicNodeCapacityScorer;
import com.nextgen.controlplane.job.JobRegistry;
import com.nextgen.agent.DockerCapabilityDetector;
import com.nextgen.controlplane.raft.ApplyClock;
import com.nextgen.controlplane.raft.GrpcRaftTransport;
import com.nextgen.controlplane.raft.RaftConsensusServiceImpl;
import com.nextgen.controlplane.raft.RaftControlPlaneWriter;
import com.nextgen.controlplane.raft.RaftLeaderRedirectInterceptor;
import com.nextgen.controlplane.raft.RaftLog;
import com.nextgen.controlplane.raft.RaftNode;
import com.nextgen.controlplane.raft.RaftPeer;
import com.nextgen.controlplane.raft.RaftStateMachine;
import com.nextgen.controlplane.raft.RaftTimings;
import com.nextgen.controlplane.risk.MLRiskScorer;
import com.nextgen.controlplane.risk.RiskScorer;
import com.nextgen.controlplane.risk.RuleBasedRiskScorer;
import com.nextgen.controlplane.task.NodeTaskChannelRegistry;
import com.nextgen.controlplane.task.ProactiveMigrator;
import com.nextgen.controlplane.task.QueuedTaskReconciler;
import com.nextgen.controlplane.task.TaskRegistry;
import com.nextgen.controlplane.training.JobOutcomeLogger;
import com.nextgen.controlplane.training.RiskOutcomeLogger;
import com.nextgen.controlplane.training.RiskSnapshotLogger;
import com.nextgen.security.CertificateAuthority;
import com.nextgen.security.EnrollmentTokenInterceptor;
import com.nextgen.security.EnrollmentTokenStore;
import com.nextgen.security.MtlsPolicyInterceptor;
import com.nextgen.security.PeerIdentityInterceptor;
import com.nextgen.security.PkiPaths;
import com.nextgen.security.RateLimitInterceptor;
import com.nextgen.security.SecurityPolicy;
import com.nextgen.security.TlsConfig;
import com.sun.net.httpserver.HttpServer;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.prometheus.client.Gauge;
import io.prometheus.client.exporter.HTTPServer;
import io.prometheus.client.hotspot.DefaultExports;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Starts the ControlPlane gRPC server, the Prometheus metrics exporter, and the Dashboard HTTP
 * server.
 *
 * <p>Every port and bind address is configurable so the control plane can run behind a public
 * address without code changes. See {@code ARCHITECTURE.md} for the connectivity model.
 */
public class ControlPlaneServer {
    private static final Logger LOG = LoggerFactory.getLogger(ControlPlaneServer.class);

    private static final int DEFAULT_GRPC_PORT = 50051;
    private static final int DEFAULT_METRICS_PORT = 9090;
    private static final int DEFAULT_DASHBOARD_PORT = 8085;
    private static final int DEFAULT_WEB_PORT = 8080;
    /** A separate port from {@code GRPC_PORT} and {@code PREDICTOR_PORT} (50052) — the
     * {@code RaftConsensus} service binds here, outside {@link MtlsPolicyInterceptor} entirely,
     * since a peer replica presents no node certificate. */
    private static final int DEFAULT_RAFT_PORT = 50053;

    /** Guards against double-registering the registry collector if start() runs twice in one JVM. */
    private static volatile boolean collectorRegistered = false;

    public static void start() throws IOException, InterruptedException {
        int grpcPort = EnvConfig.intValue("GRPC_PORT", DEFAULT_GRPC_PORT);
        int metricsPort = EnvConfig.intValue("METRICS_PORT", DEFAULT_METRICS_PORT);
        int dashboardPort = EnvConfig.intValue("DASHBOARD_PORT", DEFAULT_DASHBOARD_PORT);
        int webPort = EnvConfig.intValue("SERVER_PORT", DEFAULT_WEB_PORT);
        long heartbeatTimeoutMs =
                EnvConfig.longValue("HEARTBEAT_TIMEOUT_MS", HeartbeatMonitor.DEFAULT_TIMEOUT_MS);
        long heartbeatCheckMs =
                EnvConfig.longValue("HEARTBEAT_CHECK_INTERVAL_MS", HeartbeatMonitor.DEFAULT_CHECK_INTERVAL_MS);
        long riskCheckMs =
                EnvConfig.longValue("RISK_CHECK_INTERVAL_MS", RiskMonitor.DEFAULT_CHECK_INTERVAL_MS);

        // ── Raft (default OFF — every existing single-node deployment is untouched until an operator
        // opts in, following the ML_RISK_SCORER_ENABLED precedent exactly) ───────────────────────────
        boolean raftEnabled = EnvConfig.booleanValue("RAFT_ENABLED", false);
        String raftNodeId = EnvConfig.stringValue("RAFT_NODE_ID", "");
        List<RaftPeer> raftMembers = RaftPeer.parse(EnvConfig.stringValue("RAFT_PEERS", ""));
        int raftPort = EnvConfig.intValue("RAFT_PORT", DEFAULT_RAFT_PORT);
        String raftAdvertisedAddress =
                EnvConfig.stringValue("RAFT_ADVERTISED_ADDRESS", "localhost:" + grpcPort);
        Path raftDir = Paths.get(EnvConfig.stringValue("RAFT_DIR",
                Paths.get(System.getProperty("user.home", "."), ".nextgen", "raft").toString()));
        RaftTimings raftTimings = new RaftTimings(
                EnvConfig.longValue("RAFT_HEARTBEAT_INTERVAL_MS", RaftTimings.DEFAULT_HEARTBEAT_INTERVAL_MS),
                EnvConfig.longValue("RAFT_ELECTION_TIMEOUT_MIN_MS", RaftTimings.DEFAULT_ELECTION_TIMEOUT_MIN_MS),
                EnvConfig.longValue("RAFT_ELECTION_TIMEOUT_MAX_MS", RaftTimings.DEFAULT_ELECTION_TIMEOUT_MAX_MS),
                EnvConfig.longValue("RAFT_PROPOSE_TIMEOUT_MS", RaftTimings.DEFAULT_PROPOSE_TIMEOUT_MS));
        if (raftEnabled && raftNodeId.isBlank()) {
            throw new IllegalStateException("RAFT_ENABLED=true requires RAFT_NODE_ID to be set");
        }
        if (raftEnabled && raftMembers.isEmpty()) {
            throw new IllegalStateException(
                    "RAFT_ENABLED=true requires RAFT_PEERS (\"id=host:port,...\", including self)");
        }

        // The registries stamp every timestamp from this clock. Under Raft it must return the LEADER's
        // proposal time while a command is being applied (see ApplyClock's Javadoc) so all replicas
        // stamp byte-identical values; otherwise it's just the real wall clock, exactly as before.
        ApplyClock applyClock = raftEnabled ? new ApplyClock() : null;
        LongSupplier registryClock = raftEnabled ? applyClock : System::currentTimeMillis;

        // Shared node registry. The backing map is kept accessible so collaborators constructed from
        // a raw map continue to observe the same state.
        NodeRegistry registry = new NodeRegistry(new ConcurrentHashMap<>(), registryClock);

        // Node counts are reported at scrape time from the registry itself, so they cannot drift out
        // of date the way an imperatively-updated gauge did.
        if (!collectorRegistered) {
            new NodeRegistryCollector(registry).register();
            collectorRegistered = true;
        }

        // Real training data lives under one shared directory — (signal snapshot → eventual outcome)
        // for risk, and (node properties + allocated share → duration/outcome) for job splitting.
        // Computed here (rather than where it's first used further down) because Stage HH's registry
        // snapshot below needs it too, before taskRegistry/jobRegistry are even constructed.
        Path dataDir = Paths.get(EnvConfig.stringValue("NEXTGEN_DATA_DIR",
                Paths.get(System.getProperty("user.home", "."), ".nextgen", "data").toString()));

        // Stage HH: in single-node (RAFT_ENABLED=false) mode only — the Raft path has its own durable
        // WAL and always replays from index 1 on restart, so mixing in a stale periodic snapshot there
        // would risk resurrecting overwritten data on a freshly-elected leader. See
        // RegistrySnapshotStore's own Javadoc for why a periodic snapshot, not a WAL, was chosen here.
        Path registrySnapshotFile = dataDir.resolve("registry_snapshot.json");
        com.nextgen.controlplane.persistence.RegistrySnapshotStore.Loaded restored = raftEnabled
                ? new com.nextgen.controlplane.persistence.RegistrySnapshotStore.Loaded(
                        new ConcurrentHashMap<>(), new ConcurrentHashMap<>())
                : com.nextgen.controlplane.persistence.RegistrySnapshotStore.load(registrySnapshotFile);

        TaskRegistry taskRegistry = new TaskRegistry(restored.tasks(), registryClock);
        JobRegistry jobRegistry = new JobRegistry(restored.jobs(), registryClock);

        // Constructed here (earlier than every other security/PKI piece further down) because Stage
        // II's RaftStateMachine — built inside startRaft() right below — needs to already reference
        // THIS exact store to replicate MintEnrollmentTokenCommand/ConsumeEnrollmentTokenCommand into
        // it; its replicationSink itself is wired in further below, once `raft.node()` exists (see
        // EnrollmentTokenStore.setReplicationSink's own Javadoc for why that's necessarily two steps).
        SecurityPolicy securityPolicy = SecurityPolicy.fromEnvironment();
        EnrollmentTokenStore tokenStore =
                new EnrollmentTokenStore(Clock.systemUTC(), securityPolicy.enrollmentTokenTtl());

        RaftComponents raft = raftEnabled
                ? startRaft(raftNodeId, raftMembers, raftAdvertisedAddress, raftDir, raftTimings, raftPort,
                        registry, taskRegistry, jobRegistry, applyClock, tokenStore)
                : RaftComponents.disabled();
        ControlPlaneWriter writer = raftEnabled
                ? new RaftControlPlaneWriter(raft.node(), raftTimings.proposeTimeoutMs())
                : null;
        if (raftEnabled) {
            tokenStore.setReplicationSink(
                    new com.nextgen.controlplane.raft.RaftEnrollmentTokenReplicator(
                            raft.node(), raftTimings.proposeTimeoutMs()));
        }

        com.nextgen.controlplane.persistence.RegistrySnapshotStore snapshotStore = null;
        if (!raftEnabled) {
            snapshotStore = new com.nextgen.controlplane.persistence.RegistrySnapshotStore(registrySnapshotFile,
                    taskRegistry, jobRegistry,
                    EnvConfig.longValue("REGISTRY_SNAPSHOT_INTERVAL_MS", 5_000L));
            Thread registrySnapshotThread = new Thread(snapshotStore, "registry-snapshot");
            registrySnapshotThread.setDaemon(true);
            registrySnapshotThread.start();
        }
        final com.nextgen.controlplane.persistence.RegistrySnapshotStore finalSnapshotStore = snapshotStore;

        HeuristicNodeCapacityScorer capacityScorer = new HeuristicNodeCapacityScorer(
                EnvConfig.doubleValue("CAPACITY_CPU_CORE_WEIGHT", HeuristicNodeCapacityScorer.DEFAULT_CPU_CORE_WEIGHT),
                EnvConfig.doubleValue("CAPACITY_MEMORY_GB_WEIGHT", HeuristicNodeCapacityScorer.DEFAULT_MEMORY_GB_WEIGHT),
                EnvConfig.doubleValue("CAPACITY_HEADROOM_FLOOR", HeuristicNodeCapacityScorer.DEFAULT_HEADROOM_FLOOR),
                EnvConfig.doubleValue("CAPACITY_STALE_HEADROOM_FACTOR",
                        HeuristicNodeCapacityScorer.DEFAULT_STALE_HEADROOM_FACTOR),
                EnvConfig.doubleValue("CAPACITY_RISK_PENALTY_WEIGHT",
                        HeuristicNodeCapacityScorer.DEFAULT_RISK_PENALTY_WEIGHT),
                EnvConfig.doubleValue("CAPACITY_MIN_RISK_FACTOR", HeuristicNodeCapacityScorer.DEFAULT_MIN_RISK_FACTOR),
                EnvConfig.doubleValue("CAPACITY_MIN_WEIGHT_FLOOR", HeuristicNodeCapacityScorer.DEFAULT_MIN_WEIGHT_FLOOR));
        JobOutcomeLogger jobOutcomeLogger = JobOutcomeLogger.toFile(dataDir.resolve("job_outcomes.jsonl"));

        // Constructed here (not inside buildGrpcServer, and before the heartbeat monitor below) so
        // this same instance's TaskRegistry, NodeTaskChannelRegistry, NodeHistory and JobCoordinator
        // can also be wired into HeartbeatMonitor's outcome logging and into RiskMonitor/
        // ProactiveMigrator further down — they must all observe the one real, live state, not a
        // second, independently-empty copy. Always uses the full constructor now: writer/raftNode are
        // simply null in the non-Raft case, which is exactly what the old 6-arg convenience constructor
        // did internally — zero behavior change.
        ControlPlaneServiceImpl serviceImpl = new ControlPlaneServiceImpl(registry, new RoundRobinScheduler(),
                taskRegistry, new NodeTaskChannelRegistry(), capacityScorer, jobOutcomeLogger,
                jobRegistry, writer, raft.node());

        // Tracks when THIS replica most recently became leader — read by HeartbeatMonitor's grace
        // period below, written by the leadership listener registered further down (once the tokens/
        // reconciler it also drives exist). Long.MAX_VALUE ("never") until a real election happens.
        AtomicLong becameLeaderAtMillis = new AtomicLong(Long.MAX_VALUE);
        // A follower's registry receives zero heartbeats (heartbeats are deliberately leader-local,
        // never replicated) — sweeping there would mark every node dead for no reason. A freshly-
        // promoted leader also needs a grace period: its inherited NodeRecords have frozen
        // lastHeartbeatMillis a follower never advanced, so its very first sweep would instantly mark
        // everything dead without this. Neither concern exists when Raft is off.
        BooleanSupplier heartbeatShouldSweep = !raftEnabled ? () -> true
                : () -> raft.node().isLeader()
                        && (System.currentTimeMillis() - becameLeaderAtMillis.get()) > heartbeatTimeoutMs;
        BooleanSupplier riskShouldSweep = !raftEnabled ? () -> true : () -> raft.node().isLeader();

        RiskOutcomeLogger riskOutcomeLogger = new RiskOutcomeLogger(dataDir.resolve("risk_outcomes.jsonl"));

        // Stage GG (+ follow-on): opt-in real external alerting on node-down/at-risk events. Each
        // channel is independently opt-in, matching every other opt-in feature's default-off precedent
        // (ML_RISK_SCORER_ENABLED, RISK_SNAPSHOT_LOGGING_ENABLED, ...) — any combination of zero, one, or
        // all three may be configured at once; CompositeAlertNotifier fans out to whichever are real.
        java.util.List<com.nextgen.controlplane.alert.AlertNotifier> configuredAlertChannels =
                new java.util.ArrayList<>();

        String alertWebhookUrl = EnvConfig.stringValue("ALERT_WEBHOOK_URL", "");
        if (!alertWebhookUrl.isBlank()) {
            configuredAlertChannels.add(new com.nextgen.controlplane.alert.WebhookAlertNotifier(alertWebhookUrl));
            LOG.info("🔔 Alert webhook configured: node-down/at-risk events will POST to {}", alertWebhookUrl);
        }

        String alertSmtpHost = EnvConfig.stringValue("ALERT_EMAIL_SMTP_HOST", "");
        String alertEmailTo = EnvConfig.stringValue("ALERT_EMAIL_TO", "");
        if (!alertSmtpHost.isBlank() && !alertEmailTo.isBlank()) {
            configuredAlertChannels.add(new com.nextgen.controlplane.alert.EmailAlertNotifier(
                    alertSmtpHost,
                    EnvConfig.intValue("ALERT_EMAIL_SMTP_PORT", 587),
                    EnvConfig.stringValue("ALERT_EMAIL_USERNAME", ""),
                    EnvConfig.stringValue("ALERT_EMAIL_PASSWORD", ""),
                    EnvConfig.booleanValue("ALERT_EMAIL_USE_TLS", true),
                    EnvConfig.stringValue("ALERT_EMAIL_FROM", "nextgen-control-plane@localhost"),
                    java.util.Arrays.stream(alertEmailTo.split(","))
                            .map(String::trim).filter(s -> !s.isBlank()).toList()));
            LOG.info("🔔 Alert email configured: node-down/at-risk events will be sent via {} to {}",
                    alertSmtpHost, alertEmailTo);
        }

        if (EnvConfig.booleanValue("ALERT_DESKTOP_NOTIFICATIONS_ENABLED", false)) {
            configuredAlertChannels.add(new com.nextgen.controlplane.alert.DesktopNotificationAlertNotifier());
            LOG.info("🔔 Alert desktop notifications enabled");
        }

        com.nextgen.controlplane.alert.AlertNotifier alertNotifier = switch (configuredAlertChannels.size()) {
            case 0 -> null;
            case 1 -> configuredAlertChannels.get(0);
            default -> new com.nextgen.controlplane.alert.CompositeAlertNotifier(configuredAlertChannels);
        };

        // Start build-context TTL sweep daemon (Stage N) — evicts uploaded tarballs older than
        // BUILD_CONTEXT_TTL_MINUTES so they don't accumulate forever on disk.
        Thread buildContextSweepThread = new Thread(serviceImpl.buildContextStore(), "build-context-sweep");
        buildContextSweepThread.setDaemon(true);
        buildContextSweepThread.start();

        // Stage X: evicts relay-port reservations that never got a first TunnelPort attach — without
        // this, a provider task that never dispatches/starts/opens its stream leaks a real bound
        // ServerSocket forever (see PortRelayManager's own Javadoc).
        Thread relaySweepThread = new Thread(serviceImpl.portRelayManager(), "relay-reservation-sweep");
        relaySweepThread.setDaemon(true);
        relaySweepThread.start();

        // Start heartbeat monitor daemon
        Thread monitorThread = new Thread(
                new HeartbeatMonitor(registry, heartbeatTimeoutMs, heartbeatCheckMs,
                        serviceImpl.nodeHistory(), riskOutcomeLogger, heartbeatShouldSweep, alertNotifier),
                "heartbeat-monitor");
        monitorThread.setDaemon(true);
        monitorThread.start();

        RuleBasedRiskScorer ruleBasedScorer = new RuleBasedRiskScorer(
                EnvConfig.doubleValue("RISK_LOW_BATTERY_THRESHOLD_PERCENT",
                        RuleBasedRiskScorer.DEFAULT_LOW_BATTERY_THRESHOLD_PERCENT),
                EnvConfig.doubleValue("RISK_MEMORY_CEILING_PERCENT",
                        RuleBasedRiskScorer.DEFAULT_MEMORY_CEILING_PERCENT),
                EnvConfig.intValue("RISK_TREND_WINDOW", RuleBasedRiskScorer.DEFAULT_TREND_WINDOW),
                EnvConfig.doubleValue("RISK_AT_RISK_THRESHOLD", RuleBasedRiskScorer.DEFAULT_AT_RISK_THRESHOLD));

        // Default OFF: the model starts genuinely untrained (every predictor response reports
        // model_trained=false until train_risk_model.py has run against real accumulated data), so
        // there is zero behavior change for any existing deployment until an operator opts in.
        RiskScorer riskScorer = EnvConfig.booleanValue("ML_RISK_SCORER_ENABLED", false)
                ? new MLRiskScorer(ruleBasedScorer,
                        EnvConfig.stringValue("PREDICTOR_HOST", "predictor"),
                        EnvConfig.intValue("PREDICTOR_PORT", 50052),
                        EnvConfig.longValue("ML_RISK_PREDICTOR_DEADLINE_MS", MLRiskScorer.DEFAULT_PREDICTOR_DEADLINE_MS),
                        EnvConfig.doubleValue("ML_RISK_AT_RISK_THRESHOLD", MLRiskScorer.DEFAULT_AT_RISK_THRESHOLD))
                : ruleBasedScorer;

        // Opt-in, default OFF: continuous per-sweep logging has a real, ongoing disk-growth cost that
        // RiskOutcomeLogger's rare failure events don't — see RiskSnapshotLogger's Javadoc.
        RiskSnapshotLogger snapshotLogger = EnvConfig.booleanValue("RISK_SNAPSHOT_LOGGING_ENABLED", false)
                ? new RiskSnapshotLogger(dataDir.resolve("risk_snapshots.jsonl"))
                : null;

        ProactiveMigrator migrator = new ProactiveMigrator(
                serviceImpl.taskRegistry(), serviceImpl.taskDispatcher(), serviceImpl.channelRegistry(),
                registry, new RoundRobinScheduler(), serviceImpl.jobCoordinator(), writer);

        // Start risk monitor daemon — the predictive counterpart to the heartbeat monitor above.
        Thread riskMonitorThread = new Thread(
                new RiskMonitor(registry, serviceImpl.nodeHistory(), riskScorer, migrator, riskCheckMs,
                        snapshotLogger, riskShouldSweep, alertNotifier),
                "risk-monitor");
        riskMonitorThread.setDaemon(true);
        riskMonitorThread.start();

        // Prometheus JVM metrics
        DefaultExports.initialize();
        HTTPServer metricsServer = new HTTPServer.Builder().withPort(metricsPort).build();
        LOG.info("📊 Prometheus metrics server started on port {}", metricsPort);

        // ── Dashboard HTTP server (port 8085) ──────────────────────────────
        // Provides the legacy /api/nodes JSON endpoint, plus an automatic HTTP 302 redirect
        // on root "/" to the primary Spring Boot Web Dashboard on port 8080 so multi-laptop
        // operators never get 404 whether browsing port 8080 or port 8085.
        HttpServer dashboardServer = HttpServer.create(new InetSocketAddress(dashboardPort), 0);

        // API endpoint for live node data — 503s with a leader hint on a follower
        dashboardServer.createContext("/api/nodes", new DashboardApiHandler(registry, raft.node()));

        // Root handler: redirect all non-API web traffic to configured Spring Boot dashboard port
        dashboardServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/api/nodes")) {
                return; // Handled by /api/nodes handler
            }
            String clientHost = extractRedirectHost(exchange.getRequestHeaders().getFirst("Host"));
            String targetLocation = "http://" + clientHost + ":" + webPort + "/";
            String safeLocation = escapeHtml(targetLocation);
            byte[] responseBytes = ("<!DOCTYPE html><html><head><meta http-equiv='refresh' content='0;url="
                    + safeLocation + "'></head><body>Redirecting to Control Plane Dashboard: <a href='"
                    + safeLocation + "'>" + safeLocation + "</a></body></html>").getBytes(java.nio.charset.StandardCharsets.UTF_8);

            exchange.getResponseHeaders().set("Location", targetLocation);
            exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
            exchange.sendResponseHeaders(302, responseBytes.length);
            try (java.io.OutputStream os = exchange.getResponseBody()) {
                os.write(responseBytes);
            }
        });

        dashboardServer.setExecutor(null); // default executor
        dashboardServer.start();

        // ── Security: PKI, enrolment, certificate policy ───
        PkiPaths pkiPaths = PkiPaths.fromEnvironment();
        CertificateAuthority ca = new CertificateAuthority(pkiPaths, Clock.systemUTC());
        registerPkiGauge();

        // Redispatches (or fails) any task orphaned QUEUED by a leader dying between accept and
        // dispatch — see QueuedTaskReconciler's Javadoc. Only ever invoked on a become-leader edge.
        QueuedTaskReconciler queuedTaskReconciler = new QueuedTaskReconciler(
                taskRegistry, registry, serviceImpl.taskDispatcher(), new RoundRobinScheduler(), writer);

        ExecutorService leadershipCallbackExecutor = null;
        if (raftEnabled) {
            // Dispatch leadership callbacks off Raft's tick/replicator threads so blocking
            // propose().get() calls in token minting or queued-task reconciliation can never stall
            // heartbeats or elections.
            leadershipCallbackExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "raft-leadership-callback");
                t.setDaemon(true);
                return t;
            });
            ExecutorService callbackExec = leadershipCallbackExecutor;
            // A follower can't issue tokens (enrolment is leader-gated below, same as certificate
            // issuance) or accept its own dispatches — both re-run every time THIS replica newly wins
            // an election, not just once at process start. Stage II: EnrollmentTokenStore's
            // replicationSink (wired above, right after `raft` was built) means a token minted by THIS
            // leader is already known to whichever replica wins the NEXT election too — re-minting here
            // is now a defense-in-depth refresh for the configured node ids, not the only mechanism
            // keeping a freshly-elected leader from being stuck with zero valid tokens.
            raft.node().onLeadershipChange(status -> callbackExec.execute(() -> {
                if (!status.isLeader()) {
                    serviceImpl.closeLeaderLocalStreams(status);
                }
                if (status.isLeader()) {
                    becameLeaderAtMillis.set(System.currentTimeMillis());
                    mintConfiguredTokens(tokenStore);
                    queuedTaskReconciler.reconcile();
                } else {
                    becameLeaderAtMillis.set(Long.MAX_VALUE);
                }
            }));
        } else {
            mintConfiguredTokens(tokenStore);
        }
        final ExecutorService finalLeadershipCallbackExecutor = leadershipCallbackExecutor;

        Server grpcServer =
                buildGrpcServer(grpcPort, serviceImpl, securityPolicy, ca, tokenStore, raft.node()).start();

        LOG.info("══════════════════════════════════════════════════");
        LOG.info("  🚀 ControlPlane gRPC server RUNNING on port {}  ", grpcPort);
        if (raftEnabled) {
            LOG.info("  🗳️ Raft consensus port {} (node '{}', peers: {})", raftPort, raftNodeId, raftMembers);
        }
        LOG.info("  🌐 LAN IPs (use these from other laptops):");
        printLanIps(webPort);
        LOG.info("══════════════════════════════════════════════════");

        // ── Spring Boot REST API + DB + WebSocket ─────────────────────────────
        // Share the live in-memory registries with the Spring context so controllers
        // can serve real data without a second, independently-empty copy.
        // Started AFTER the gRPC server is up so node registrations can already arrive
        // while Spring's embedded Tomcat is still initializing.
        com.nextgen.controlplane.spring.RegistryBeans.setRegistries(
                registry, taskRegistry, jobRegistry,
                serviceImpl.jobCoordinator(), serviceImpl.taskDispatcher());
        com.nextgen.controlplane.spring.ControlPlaneSpringApp.startSpringContext(new String[0]);

        // Start LAN discovery beacon on UDP port 50055 for Google Quick Share / AirDrop nearby discovery
        com.nextgen.controlplane.discovery.LanDiscoveryBeacon.getInstance().start(
                grpcPort, webPort, EnvConfig.stringValue("CLUSTER_NAME", "Next-Gen Control Plane"));

        LOG.info("  💻 Web Dashboard:   http://localhost:{}/ (also on http://localhost:{}/)", webPort, dashboardPort);
        LOG.info("  🌍 REST API:        http://localhost:{}/api/v1", webPort);
        LOG.info("  📡 LAN Discovery:   UDP 50055 (Quick Share beacon active)");
        LOG.info("  🔌 WebSocket (STOMP) ws://localhost:{}/ws", webPort);
        LOG.info("  📊 Node JSON API:   http://localhost:{}/api/nodes", dashboardPort);
        LOG.info("══════════════════════════════════════════════════");

        final MLRiskScorer mlRiskScorer = (riskScorer instanceof MLRiskScorer ml) ? ml : null;

        // Graceful shutdown hook
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            LOG.info("Shutting down ControlPlane server...");
            com.nextgen.controlplane.discovery.LanDiscoveryBeacon.getInstance().stop();
            if (finalSnapshotStore != null) {
                finalSnapshotStore.snapshotNow();
            }
            if (finalLeadershipCallbackExecutor != null) {
                finalLeadershipCallbackExecutor.shutdownNow();
            }
            shutdownGrpcServer(grpcServer, "gRPC");
            shutdownGrpcServer(raft.consensusServer(), "Raft consensus");
            if (raft.node() != null) {
                raft.node().close();
            }
            if (raft.transport() != null) {
                raft.transport().shutdown();
            }
            if (mlRiskScorer != null) {
                mlRiskScorer.close();
            }
            serviceImpl.closePredictorChannel();
            serviceImpl.portRelayManager().close();
            dashboardServer.stop(2);
            metricsServer.close();
            com.nextgen.controlplane.spring.ControlPlaneSpringApp.closeSpringContext();
            LOG.info("ControlPlane server stopped.");
        }));

        // Block main thread until server terminates
        grpcServer.awaitTermination();
    }


    /** Every live Raft collaborator {@code start()} needs a handle to later (shutdown, leadership
     * listener) — bundled so each can be assigned exactly once (a ternary, not a reassigned local),
     * keeping every field usable from the shutdown-hook lambda without extra indirection. */
    private record RaftComponents(RaftNode node, GrpcRaftTransport transport, Server consensusServer) {
        static RaftComponents disabled() {
            return new RaftComponents(null, null, null);
        }
    }

    /**
     * Builds and starts every Raft collaborator for one replica: the durable log, the state machine
     * wired to the three ALREADY-CONSTRUCTED registries (never a private second copy), the gRPC
     * transport, the node itself, and the {@code RaftConsensus} service bound to {@code raftPort} — a
     * separate port from {@code GRPC_PORT}, deliberately outside {@link MtlsPolicyInterceptor} since a
     * peer replica is not a node and presents no node certificate.
     */
    private static RaftComponents startRaft(String raftNodeId, List<RaftPeer> members, String advertisedAddress,
                                            Path raftDir, RaftTimings timings, int raftPort,
                                            NodeRegistry registry, TaskRegistry taskRegistry,
                                            JobRegistry jobRegistry, ApplyClock applyClock,
                                            EnrollmentTokenStore tokenStore) throws IOException {
        RaftLog log = new RaftLog(raftDir.resolve(raftNodeId));
        RaftStateMachine stateMachine =
                new RaftStateMachine(registry, taskRegistry, jobRegistry, applyClock, tokenStore);
        GrpcRaftTransport transport = new GrpcRaftTransport();
        RaftNode node = new RaftNode(raftNodeId, advertisedAddress, members, log, stateMachine, transport, timings);

        Server consensusServer = NettyServerBuilder.forPort(raftPort)
                .addService(new RaftConsensusServiceImpl(node))
                .build()
                .start();

        node.start();
        return new RaftComponents(node, transport, consensusServer);
    }

    /**
     * Assembles the gRPC server against a fresh, internally-constructed {@link ControlPlaneServiceImpl}.
     *
     * <p>Kept for existing callers (tests) that only have a {@link NodeRegistry} and don't need to
     * reach the service instance afterward. {@link #start} needs the instance itself — to wire
     * {@code RiskMonitor}/{@code ProactiveMigrator} onto its live {@code TaskRegistry}/
     * {@code NodeHistory}/{@code JobCoordinator}, not a second, independently-empty copy — so it uses
     * the overload below instead.
     */
    public static Server buildGrpcServer(int grpcPort, NodeRegistry registry, SecurityPolicy policy,
                                         CertificateAuthority ca, EnrollmentTokenStore tokenStore)
            throws IOException {
        return buildGrpcServer(grpcPort, new ControlPlaneServiceImpl(registry, new RoundRobinScheduler()),
                policy, ca, tokenStore);
    }

    /**
     * Assembles the gRPC server around an already-constructed {@link ControlPlaneServiceImpl}.
     *
     * <p>With {@code TLS_ENABLED=true} this is a Netty server presenting the CA-signed server
     * certificate and requesting (not requiring) a client certificate; {@link MtlsPolicyInterceptor}
     * then enforces per-method policy. With TLS off it is a plaintext server and the interceptors run
     * in permissive audit mode, so an existing deployment keeps working while its readiness for
     * enforcement becomes observable.
     */
    public static Server buildGrpcServer(int grpcPort, ControlPlaneServiceImpl serviceImpl, SecurityPolicy policy,
                                         CertificateAuthority ca, EnrollmentTokenStore tokenStore)
            throws IOException {
        return buildGrpcServer(grpcPort, serviceImpl, policy, ca, tokenStore, null);
    }

    /**
     * As the 5-arg overload above, plus {@code raftNode}: when non-null, both services are additionally
     * gated to the current Raft leader via {@link RaftLeaderRedirectInterceptor} — a non-leader replica
     * answers {@code UNAVAILABLE} with a leader-hint trailer instead of serving the call.
     *
     * <p>Gating {@code NodeEnrollmentServiceImpl} this way (not just {@code ControlPlaneServiceImpl}) is
     * what makes a shared PKI volume across replicas safe: {@link CertificateAuthority#issueClientCertificate}
     * writes to {@code serial.txt}/{@code index.txt} under a JVM-local {@code synchronized} lock, which
     * three independent JVMs sharing those files would otherwise race on. Routing every issuance through
     * one replica at a time removes the race without needing any change to {@code CertificateAuthority}
     * itself. Enrolment token minting and consumption are Raft-replicated via
     * {@link com.nextgen.controlplane.raft.RaftEnrollmentTokenReplicator}; {@code ControlPlaneServer.start()}
     * additionally re-mints configured tokens on every become-leader edge as a defense-in-depth refresh.
     *
     * <p>{@code null} (every call site except {@code ControlPlaneServer.start()} under Raft) preserves
     * the interceptor chain exactly as it was before this parameter existed — the strongest possible
     * signal that {@code RAFT_ENABLED=false} changes nothing.
     */
    public static Server buildGrpcServer(int grpcPort, ControlPlaneServiceImpl serviceImpl, SecurityPolicy policy,
                                         CertificateAuthority ca, EnrollmentTokenStore tokenStore, RaftNode raftNode)
            throws IOException {
        ServerBuilder<?> builder;
        if (policy.tlsEnabled()) {
            CertificateAuthority.ServerMaterial material = ca.ensureServerCertificate(policy.sanHosts());
            builder = NettyServerBuilder.forPort(grpcPort)
                    .sslContext(TlsConfig.serverContext(ca, material));
            LOG.info("🔐 Mutual TLS enabled (SANs: {})", policy.sanHosts());
        } else {
            builder = NettyServerBuilder.forPort(grpcPort);
            LOG.warn("⚠ TLS is DISABLED (TLS_ENABLED=false). Certificate policy runs in audit mode; "
                    + "see controlplane_mtls_would_deny_total for what enforcement would reject.");
        }
        applyKeepAlive(builder);

        MtlsPolicyInterceptor mtlsPolicy =
                new MtlsPolicyInterceptor(policy, ca.denylist(), Clock.systemUTC());
        PeerIdentityInterceptor peerIdentity = new PeerIdentityInterceptor();
        NodeEnrollmentServiceImpl enrollmentImpl =
                new NodeEnrollmentServiceImpl(ca, tokenStore, policy, serviceImpl.registry());

        if (raftNode == null) {
            builder.addService(ServerInterceptors.intercept(serviceImpl, mtlsPolicy, peerIdentity));
            // Rate limiting is attached to enrolment ONLY. Heartbeats run at one every two seconds per
            // node and must never share a policy sized for a once-per-node-lifetime operation.
            builder.addService(ServerInterceptors.intercept(enrollmentImpl,
                    mtlsPolicy, peerIdentity, new EnrollmentTokenInterceptor(),
                    new RateLimitInterceptor(policy.rateLimit(), System::nanoTime)));
        } else {
            // Chained FIRST here so it runs LAST — interceptors listed later in
            // ServerInterceptors.intercept(...) run EARLIER, so mtlsPolicy/peerIdentity authenticate the
            // caller before raftRedirect ever runs (see RaftLeaderRedirectInterceptor's own Javadoc).
            RaftLeaderRedirectInterceptor raftRedirect = new RaftLeaderRedirectInterceptor(raftNode::leadership);
            builder.addService(ServerInterceptors.intercept(serviceImpl, raftRedirect, mtlsPolicy, peerIdentity));
            builder.addService(ServerInterceptors.intercept(enrollmentImpl,
                    raftRedirect, mtlsPolicy, peerIdentity, new EnrollmentTokenInterceptor(),
                    new RateLimitInterceptor(policy.rateLimit(), System::nanoTime)));
        }

        // Stage Q: cloud/single-machine mode. Deliberately NEVER wrapped with raftRedirect — see
        // LocalDockerExecution's own proto Javadoc for why (tied to THIS host's Docker daemon, not
        // "whichever replica is leader"). Not registered at all unless both the operator opted in AND a
        // real Docker daemon is confirmed reachable right now — disabled/unavailable means this RPC is
        // UNIMPLEMENTED, never a silent no-op.
        if (EnvConfig.booleanValue("LOCAL_DOCKER_EXEC_ENABLED", false)) {
            DockerCapabilityDetector.DockerCapability docker = new DockerCapabilityDetector().detect();
            if (docker.available()) {
                builder.addService(ServerInterceptors.intercept(
                        new LocalDockerExecutionServiceImpl(), mtlsPolicy, peerIdentity));
                LOG.info("☁️ Local Docker execution (cloud mode) ENABLED — Docker {} confirmed on this host",
                        docker.dockerVersion());
            } else {
                LOG.warn("⚠ LOCAL_DOCKER_EXEC_ENABLED=true but Docker is not reachable on this host — "
                        + "LocalDockerExecution will NOT be registered (calls fail with UNIMPLEMENTED)");
            }
        }

        return builder.build();
    }

    /**
     * Keepalive tuned for an internet path rather than loopback.
     *
     * <p>Client and server settings must be tuned as a pair: if a client pings more often than
     * {@code permitKeepAliveTime} allows, the server answers GOAWAY with {@code ENHANCE_YOUR_CALM}
     * and kills the connection. The client defaults (30s ping, 10s timeout) sit comfortably inside
     * the 20s floor permitted here.
     */
    static void applyKeepAlive(ServerBuilder<?> builder) {
        if (!(builder instanceof NettyServerBuilder netty)) {
            return;
        }
        netty.keepAliveTime(EnvConfig.longValue("GRPC_KEEPALIVE_TIME_MS", 30_000L), TimeUnit.MILLISECONDS)
                .keepAliveTimeout(EnvConfig.longValue("GRPC_KEEPALIVE_TIMEOUT_MS", 10_000L),
                        TimeUnit.MILLISECONDS)
                .permitKeepAliveTime(EnvConfig.longValue("GRPC_PERMIT_KEEPALIVE_TIME_MS", 20_000L),
                        TimeUnit.MILLISECONDS)
                // Agents are idle between heartbeats; without this the server would reject their
                // keepalive pings for having no active calls.
                .permitKeepAliveWithoutCalls(true)
                .maxConnectionIdle(EnvConfig.longValue("GRPC_MAX_CONNECTION_IDLE_MS", 300_000L),
                        TimeUnit.MILLISECONDS);
    }

    /** Exposes whether key-material permissions could actually be restricted on this filesystem. */
    private static void registerPkiGauge() {
        if (pkiGaugeRegistered) {
            return;
        }
        Gauge.build()
                .name("controlplane_pki_permissions_enforced")
                .help("1 when owner-only permissions were applied to key material, 0 when the "
                        + "filesystem could not express them, -1 before any attempt")
                .create()
                .setChild(new Gauge.Child() {
                    @Override
                    public double get() {
                        return PkiPaths.permissionsEnforced();
                    }
                })
                .register();
        pkiGaugeRegistered = true;
    }

    /**
     * Mints enrolment tokens for the node ids listed in {@code ENROLLMENT_TOKENS}.
     *
     * <p>The plaintext token is printed to the log exactly once, at startup, because an operator has
     * to be able to hand it to the node somehow. It is never persisted in plaintext — only its
     * SHA-256 is retained — and it is single-use.
     */
    private static void mintConfiguredTokens(EnrollmentTokenStore tokenStore) {
        String configured = EnvConfig.stringValue("ENROLLMENT_TOKENS", "");
        if (configured.isEmpty()) {
            return;
        }
        for (String nodeId : configured.split(",")) {
            String trimmed = nodeId.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            // Stage II: under Raft, mint() now blocks on replicating the token before returning (see
            // EnrollmentTokenStore.mint's Javadoc) — a quorum hiccup right at startup/election is a
            // real, recoverable-later condition, not something that should crash the server or abort
            // an election-change callback; log and move on to the next configured node id instead.
            try {
                String token = tokenStore.mint(trimmed);
                LOG.info("🎫 Enrolment token for '{}': {}", trimmed, token);
                LOG.info("   Pass it to the node as NEXTGEN_ENROLLMENT_TOKEN. It is single-use.");
            } catch (RuntimeException e) {
                LOG.warn("Could not mint/replicate an enrolment token for '{}': {}", trimmed, e.getMessage());
            }
        }
    }

    private static volatile boolean pkiGaugeRegistered = false;

    private static void shutdownGrpcServer(Server server, String label) {
        if (server == null) {
            return;
        }
        server.shutdown();
        try {
            if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("{} server did not terminate within 5s; forcing shutdownNow()", label);
                server.shutdownNow();
            }
        } catch (InterruptedException e) {
            server.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    static String extractRedirectHost(String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) {
            return "localhost";
        }
        String sanitized = hostHeader.trim().replaceAll("[\\r\\n]", "");
        if (sanitized.isEmpty()) {
            return "localhost";
        }
        if (sanitized.startsWith("[")) {
            int close = sanitized.indexOf(']');
            return close > 0 ? sanitized.substring(0, close + 1) : "localhost";
        }
        int firstColon = sanitized.indexOf(':');
        if (firstColon < 0) {
            return sanitized;
        }
        // Multiple colons without brackets indicates a bare IPv6 literal.
        if (sanitized.indexOf(':', firstColon + 1) >= 0) {
            return "[" + sanitized + "]";
        }
        return sanitized.substring(0, firstColon);
    }

    private static String escapeHtml(String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static void printLanIps(int webPort) {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;

                String displayName = ni.getDisplayName().toLowerCase();
                // Skip virtual adapters (Docker, WSL, Hyper-V, VirtualBox, VMware)
                if (displayName.contains("docker") || displayName.contains("wsl") ||
                    displayName.contains("hyper-v") || displayName.contains("vethernet") ||
                    displayName.contains("virtualbox") || displayName.contains("vmware") ||
                    displayName.contains("vmnet") || displayName.contains("virbr") ||
                    displayName.contains("vbox") || displayName.contains("virtual")) {
                    continue;
                }

                Enumeration<InetAddress> addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress addr = addresses.nextElement();
                    if (addr.getHostAddress().contains(":")) continue; // skip IPv6
                    LOG.info("     → Dashboard UI: http://{}:{}/ (or http://{}:{}/)", addr.getHostAddress(), webPort, addr.getHostAddress(), EnvConfig.intValue("DASHBOARD_PORT", 8085));
                    LOG.info("     → Worker gRPC:  {}:{}", addr.getHostAddress(), EnvConfig.intValue("GRPC_PORT", 50051));
                }
            }
        } catch (Exception e) {
            LOG.warn("Could not enumerate network interfaces", e);
        }
    }
}
