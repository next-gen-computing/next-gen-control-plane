<div align="center">

<img src="docs/assets/architecture-3d-stack.svg" alt="Next-Gen Control Plane 5-Layer 3D Architecture" width="100%"/>

# System Architecture — Next-Gen Control Plane

*How the live runtime behaves when deployed: network topology, outbound-only NAT traversal, mTLS trust chain, Raft replication boundaries, distributed Docker relay, alerting, concurrency invariants, and honest data integrity rules.*

</div>

---

> [!NOTE]
> Where an architectural component exists as opt-in or carries explicit scope limits (for example `RAFT_ENABLED=true`, `LOCAL_DOCKER_EXEC_ENABLED=true`, or single-operator L4 relay boundaries), this document states that explicitly rather than describing optional paths as unconditionally active.

---

## Table of Contents

1. [Runtime Roles & Port Surface](#1-runtime-roles--port-surface)
2. [WAN Connectivity & Zero-Ingress NAT Traversal](#2-wan-connectivity--zero-ingress-nat-traversal)
3. [mTLS Trust Model & Certificate Lifecycle](#3-mtls-trust-model--certificate-lifecycle)
4. [Embedded Raft Consensus & Replication Boundaries](#4-embedded-raft-consensus--replication-boundaries)
5. [Distributed Container Execution & L4 Relay](#5-distributed-container-execution--l4-relay)
6. [Alerting Architecture](#6-alerting-architecture)
7. [Data Integrity & Concurrency Invariants](#7-data-integrity--concurrency-invariants)
8. [Historical Evolution & Interface Cleanup](#8-historical-evolution--interface-cleanup)

---

## 1. Runtime Roles & Port Surface

`com.nextgen.Main` reads `ROLE` at startup and launches exactly one core mode (plus an optional Web/REST Tomcat context when running as `server`):

| `ROLE` | Started Engine | Network Bindings |
|---|---|---|
| `server` (default) | `ControlPlaneServer` + Spring Boot `3.5.16` | gRPC `:50051` (`GRPC_PORT`), Spring REST/WS `:8080`, Legacy Node JSON API `:8085`, Prometheus `:9090` |
| `agent` | `NodeAgent` (worker mode) | Prometheus metrics `:9091` only (`NODE_METRICS_PORT`) — **zero worker gRPC/task inbound ports** |
| `pki-init` | One-shot CA bootstrap (`docker-compose.raft.yml`) | Writes root CA & server certificates to shared `${NEXTGEN_PKI_DIR}` then exits |

```mermaid
flowchart LR
    subgraph Operators["Operator Surfaces"]
        NextUI["Next.js 16.5 Web UI (:3000)"]
        Desktop["JavaFX 21 Desktop App<br/>(WebView + LocalUiServer SSE)"]
        Prom["Prometheus v2.54<br/>(Scrape :9090)"]
        CLI["nx CLI"]
    end

    subgraph CP["Control Plane Server (ROLE=server)"]
        direction TB
        Sched["NodeRegistry · TaskRegistry · JobRegistry<br/>RoundRobinScheduler · HeuristicNodeCapacityScorer"]
        Mon["HeartbeatMonitor (6s timeout / 3s sweep)<br/>RiskMonitor (4s cycle) -> ProactiveMigrator"]
        Sec["CertificateAuthority (EC P-256)<br/>RateLimit · MtlsPolicy · PeerIdentity · Denylist"]
        Relay["PortRelayManager (TunnelPort) · BuildContextStore"]
    end

    Pred["Python Predictor<br/>(XGBoost + LSTM, gRPC :50052)"]

    subgraph Workers["Commodity Worker Nodes (ROLE=agent)"]
        W1["Windows Laptop<br/>(Zero Inbound Ports)"]
        W2["macOS Laptop<br/>(Zero Inbound Ports)"]
        W3["Linux / Cloud Container<br/>(Zero Inbound Ports)"]
    end

    NextUI -- "HTTP REST (:8080)" --> CP
    Desktop -- "gRPC (:50051)" --> CP
    CLI -- "gRPC (:50051)" --> CP
    Prom -- "GET /metrics" --> CP
    CP -- "500 ms gRPC deadline" --> Pred
    W1 -- "Outbound HTTP/2 mTLS -> :50051" --> CP
    W2 -- "Outbound HTTP/2 mTLS -> :50051" --> CP
    W3 -- "Outbound HTTP/2 mTLS -> :50051" --> CP
```

Operator interaction spans two maintained interfaces: the **Next.js 16.5 + React 19 Web Dashboard** (`web-ui`, port `3000`, deployable anywhere with runtime endpoint switching and `/submit` cluster runner) backed by Spring Boot 3.5.16 (`:8080`), and the native **JavaFX 21 Desktop Application** (`desktop-ui`) wrapping an HTML/CSS/JS frontend via `LocalUiServer` over REST/SSE (and opening full `TaskChannelClient` + `DockerStateChannelClient` streams when joined as a worker node). Arbitrarily uploaded scripts, folders, and datasets run across connected workers via `TASK_KIND_CUSTOM_WORKLOAD` (`CustomWorkloadExecutor`) with capacity-weighted sharding in `JobCoordinator`. For deployment scenarios, see **[DEPLOYMENT.md](DEPLOYMENT.md)**; for security controls, see **[SECURITY.md](SECURITY.md)**.

---

## 2. WAN Connectivity & Zero-Ingress NAT Traversal

### Who Dials Whom

**Workers always dial out; the Control Plane never dials a worker.**

A laptop behind residential Carrier-Grade NAT (CGNAT), dynamic hotspot tethering, or a strict university firewall initiates an outbound TCP/HTTP2 connection to the Control Plane (`CONTROL_PLANE_HOST` / `CONTROL_PLANE_PORT`). Consumer routers automatically maintain the stateful outbound NAT mapping so bidirectional streams (`Heartbeat`, `TaskChannel`, `TunnelPort`) carry tasks, cancels, build chunks, and relayed bytes back to the node **without UPnP, STUN/TURN, port forwarding, or worker firewall rules**. Only the Control Plane requires a single reachable address on `GRPC_PORT` (`50051`).

### Detecting Dead Connections via Paired Keepalive

Silent NAT expiry or laptop sleep leaves a half-open TCP socket undetected by either end until a write fails or heartbeats time out. gRPC HTTP/2 keepalives close that gap, configured strictly **as a server/client pair** (a client pinging faster than `GRPC_PERMIT_KEEPALIVE_TIME_MS` receives `GOAWAY / ENHANCE_YOUR_CALM`):

| Setting | Default | Scope | Purpose |
|---|---|---|---|
| `GRPC_KEEPALIVE_TIME_MS` | `30000` | Both | HTTP/2 ping frequency on idle streams |
| `GRPC_KEEPALIVE_TIMEOUT_MS` | `10000` | Both | ACK wait deadline before declaring transport dead |
| `GRPC_PERMIT_KEEPALIVE_TIME_MS` | `20000` | Server | Minimum inter-ping period allowed from agents |
| `GRPC_MAX_CONNECTION_IDLE_MS` | `300000` | Server | Server idle transport tear-down window |

`keepAliveWithoutCalls` is enabled on agents so pings continue firing even when no task stream RPC is mid-flight.

### Unlimited Jittered Recovery & Re-Registration

Agent reconnect failures pass through `BackoffPolicy`: exponential backoff from `1s` up to `30s` with `20%` random jitter (preventing fleet-wide thundering herds on Control Plane recovery) and **unlimited retries**. Two recovery paths are distinguished cleanly:
- **Transient disconnect:** Backoff recovers and increments `node_reconnects_total`.
- **Control Plane restart (in-memory registry cleared):** Server replies with `reregistration_required`, prompting immediate worker re-registration instead of endless `UNKNOWN_NODE` errors.

### Transport Telemetry Discipline

| Metric | Owner | Meaning |
|---|---|---|
| `node_heartbeat_rtt_seconds` | Agent | Histogram measured locally via `System.nanoTime()` (tail latency stays visible) |
| `node_reconnects_total` | Agent | Total session recoveries |
| `node_clock_skew_seconds` | Agent | NTP-style clock offset estimate vs server |
| `controlplane_heartbeat_interarrival_seconds` | Server | Observed gap between sequential node heartbeats |
| `controlplane_heartbeat_processing_seconds` | Server | Server-side processing histogram |

> [!IMPORTANT]
> **Deliberately not measured:** Subtracting client send timestamps from server receive timestamps across unsynchronized hosts is rejected because clock skew would present fabricated precision as "one-way network latency." Only local RTT and skew estimates are recorded; RTT is relayed one tick late (`previousRttSeconds`).

---

## 3. mTLS Trust Model & Certificate Lifecycle

*(Full cryptographic specifications, rate-limit parameters, encryption at rest, and resolved Dependabot advisories live in **[SECURITY.md](SECURITY.md)**.)*

```mermaid
flowchart LR
    T["1. Single-Use 256-bit Token<br/>(SHA-256 Digest Only)"] --> E["2. Worker Generates Local EC P-256 Key<br/>Sends Self-Signed PKCS#10 CSR<br/>(Header: x-nextgen-enrollment-token)"]
    E --> CA["3. CA Verifies Proof-of-Possession<br/>Discards CSR Subject -> Issues 30d Cert<br/>Bound to Token nodeId + SPIFFE URI"]
    CA --> R["4. Agent Tears Down Bootstrap Channel<br/>Opens New mTLS Channel (No Post-Handshake Auth)"]
    R --> O["5. Operational RPCs Checked Per-Call<br/>Expiry + CertificateDenylist Serial Lookup"]
```

Key architectural invariants built into [`com.nextgen.security`](java-control-plane/src/main/java/com/nextgen/security/):
- **Single-port `ClientAuth.OPTIONAL` + Per-RPC Policy:** Only `nextgen.v1.NodeEnrollment/Enroll` accepts anonymous calls (closeable anytime via `ENROLLMENT_ENABLED=false`). Every operational RPC verifies caller certificate presence, expiry, and `CertificateDenylist`.
- **Non-Upgradeable Channels & Dual Renewal:** Because gRPC/Netty lacks TLS 1.3 post-handshake auth, both initial `Enroll` and periodic `RenewCertificate` (`CertificateRenewalLoop`, checked hourly within `CERT_RENEW_WINDOW_MINUTES` = 7 days) **must obtain the RPC stub before overwriting in-memory keys and invalidate/rebuild the cached `ManagedChannel` afterward**, because issuance immediately revokes the prior serial number on the server.
- **Per-RPC Serial Denylist (Not CRL):** Revoking a compromised or re-enrolled node immediately terminates its next RPC over already-open HTTP/2 streams (`revocationTakesEffectOnAnOpenConnection`).
- **Permissive Rollout Mode (`TLS_ENABLED=false`):** Interceptors stay wired and publish `controlplane_mtls_would_deny_total{reason}` so operators audit compliance before toggling enforcement.
- **Persistent PKI Volume Required:** Always mount `${NEXTGEN_PKI_DIR}` (`~/.nextgen/pki`) to persistent storage so restarts do not regenerate the Root CA and lock out enrolled nodes.

---

## 4. Embedded Raft Consensus & Replication Boundaries

**Opt-in (`RAFT_ENABLED=false` by default).** Enabling Raft transitions the Control Plane into a 3-replica fault-tolerant cluster (`com.nextgen.controlplane.raft`) without external stores (`etcd` / `ZooKeeper` / `Consul`).

### The Core Separation Rule

**Raft commands record decisions already made, never raw time-dependent inputs.** Leader-local reads (heartbeat freshness, live `NodeRecord` snapshots, `RoundRobinScheduler` cursors, capacity weights, `RiskScorer` assessments) happen strictly on the leader before proposing. `RaftStateMachine.apply()` replays deterministic outcomes via `ApplyClock` onto standard `NodeRegistry`, `TaskRegistry`, `JobRegistry`, and `EnrollmentTokenStore` instances.

| Raft-Replicated (Must Survive Failover) | Leader-Local Only (Self-Healing or Live Socket) |
|---|---|
| Node `register` / `deregister` tombstones | `recordHeartbeat` (rebuilds naturally within 2s heartbeat interval) |
| Every `TaskRegistry` / `JobRegistry` mutation (`Submit`, `Dispatch`, `Running`, `Complete`, `Fail`, `Migrate`, `Retry`) | `HeartbeatMonitor.sweepExpired` & `RiskMonitor.updateRisk` raw sweeps (their resulting mutations replicate as commands) |
| Enrollment token minting & consumption (SHA-256 digests via `TokenReplicationSink`) | `NodeHistory`, `RoundRobinScheduler` cursor, `NodeTaskChannelRegistry` (socket handles live only on the connected replica) |

### Crash-Safe WAL & Safety Guarantees

Two files reside under `${RAFT_DIR}/${RAFT_NODE_ID}/`:
- **`state.meta`:** `currentTerm` and `votedFor`, atomically fsynced **before any `RequestVote` reply leaves the process** (prevents split-vote double-voting after power loss).
- **`log.wal`:** Append-only plain-text records (`index \t term \t base64(command) \t CRC32`). Crash recovery replays sequentially and **truncates cleanly at any partial/corrupt tail line** failing CRC32, parsing, or contiguous index checks.

Implemented safety invariants (tested by `RaftSafetyInvariantTest` randomized fault injection & `ReplicatedControlPlaneIntegrationTest`):
1. **Figure-8 prior-term commit rule (`log.termAt(N) == currentTerm`)** + leader-election no-op barrier (§5.4.2).
2. **Follower grace period & `QueuedTaskReconciler`:** Newly promoted leaders defer heartbeat expiration sweeps until live heartbeats arrive and immediately scan/redispatch any task left `QUEUED` if the old leader crashed between `SubmitTask` and `DispatchTask`.
3. **Leader Redirect Interceptor (`RaftLeaderRedirectInterceptor`):** Runs *after* `MtlsPolicyInterceptor` authentication; followers return `Status.UNAVAILABLE` with trailers `x-nextgen-raft-leader` (`id=host:port`) and `x-nextgen-raft-term`. Clients (`ControlPlaneClient` / `ControlPlaneConnection`) follow hints within their shared deadline without penalizing retry slots.
4. **Shared PKI Synchronization:** Enrollment serial issuance routes strictly to the current leader, initialized once beforehand by `ROLE=pki-init` in `docker-compose.raft.yml`.

### Explicit Raft Scope Boundaries
- **Static Membership:** `RAFT_PEERS` (`id=host:port,...`) is read at startup; dynamic cluster reconfiguration is out of scope.
- **No Compaction / Pre-Vote / `AppendEntries` Batching:** Full WAL replay runs from index `1` on boot; partition quorum loss causes leader step-down within one election timeout rather than serving unbounded stale reads.

---

## 5. Distributed Container Execution & L4 Relay

Multi-service `docker compose` jobs submitted through the `nx` CLI or Desktop UI preserve the strict zero-ingress worker rule by routing builds and cross-node TCP traffic through the Control Plane relay:

### Build-Context Shipping (`UploadBuildContext`)
1. `nx` tars local build contexts and streams chunks to the Control Plane; `BuildContextStore` writes `${NEXTGEN_DATA_DIR}/build-contexts/` (TTL eviction via `BUILD_CONTEXT_TTL_MINUTES`, default 24h) and returns SHA-256 for immediate client verification. (Large tarballs intentionally bypass `log.wal`.)
2. `TaskDispatcher` streams the tarball down the selected worker's open `TaskChannel` as `ServerTaskCommand{build_context_chunk}` messages *before* the `TaskDispatch` payload arrives (`NodeBuildContextStore`).
3. `DockerComposeServiceExecutor` re-verifies SHA-256 prior to invoking `tar` + `docker build`, failing immediately on hash mismatch.

### Cross-Node Service Networking (`PortRelayManager`)
- Service providers open outbound `rpc TunnelPort` streams to the Control Plane; `PortRelayManager` reserves TCP listener ports (`RELAY_PORT_RANGE_START`/`_END`) and bridges inbound consumer connections multiplexed by `tunnel_id`.
- `JobCoordinator` resolves Compose `depends_on` peers and injects `<PEER>_HOST` (`RELAY_ADVERTISED_HOST`, e.g., `host.docker.internal` when testing virtual multi-worker processes on a single Docker Desktop host) and `<PEER>_PORT` (externally reserved relay port) into consuming containers before launch.
- When `replicas > 1`, [`PortRelayManager`](java-control-plane/src/main/java/com/nextgen/controlplane/task/PortRelayManager.java) stores backends in a `CopyOnWriteArrayList` and performs **accept-time round-robin pinning** per TCP connection, isolating dropped backends cleanly while keeping healthy replicas serving.

### Single-Host Cloud Execution (`LocalDockerExecutionServiceImpl`)
- Opt-in via `LOCAL_DOCKER_EXEC_ENABLED=true` **and** verified reachable local Docker daemon (`docker info`). Never wrapped by `RaftLeaderRedirectInterceptor` because it targets the specific host's Docker engine directly (`nx cloud up`).
- **Explicit Compose Subset:** Supports `image`, `build.context`/`dockerfile`, `command`, `environment`, `ports`, `depends_on`, and `replicas`. Bounded `JobEventBroadcaster` history (`500` events/job) supports `nx logs` replay; transparent DNS across workers, resumable chunk uploads, and cross-node volume replication remain out of scope.

---

## 6. Alerting Architecture

[`AlertNotifier`](java-control-plane/src/main/java/com/nextgen/controlplane/alert/) hooks into both reactive (`HeartbeatMonitor`: `ALIVE → SUSPECTED_DEAD`) and predictive (`RiskMonitor`: rising edge of `atRisk`) transitions through `CompositeAlertNotifier`:

| Channel | Class | Transport / Configuration |
|---|---|---|
| **HTTP Webhook** | `WebhookAlertNotifier` | JSON HTTP POST compatible with Slack / Discord / PagerDuty / custom hooks |
| **SMTP Email** | `EmailAlertNotifier` | Real SMTP via Jakarta/Angus Mail (`ALERT_EMAIL_SMTP_HOST`, `ALERT_EMAIL_TO`, etc.) |
| **OS Desktop Toast** | `DesktopNotificationAlertNotifier` | JDK `java.awt.SystemTray` (`ALERT_DESKTOP_NOTIFICATIONS_ENABLED=true`); safe no-op if headless |

Each notifier executes asynchronously inside isolated `try/catch` boundaries on dedicated dispatch threads so an unreachable webhook or SMTP server never stalls a `HeartbeatMonitor` or `RiskMonitor` sweep.

---

## 7. Data Integrity & Concurrency Invariants

> [!CAUTION]
> **Engineering Principle — Honest Telemetry:** A metric that could not be measured is **never** coerced to `0.0`.

- `OperatingSystemMXBean.getCpuLoad() < 0` propagates on the wire as `cpu_available=false`.
- `NodeRegistry` keeps the last known percentage marked `cpu_stale=true` / `memory_stale=true`; API JSON emits `null` + stale flags, and UIs render `n/a` and break trend lines across outages.
- Stale readings are excluded from cluster averages; Risk rules abstain on missing samples rather than emitting false alarms.
- **Registry Concurrency (`NodeRecord`):** `NodeRecord` is immutable and mutated strictly via `ConcurrentHashMap.compute` / `computeIfPresent`. Remapping lambdas **must never** log, touch Prometheus counters, perform I/O, or re-enter the same map—side effects execute solely on returned transition objects after `compute` releases the bin lock.
- **Desktop Task Separation:** Cluster-wide tasks (`ClusterTasksMonitoringService` via `ListTasks`) intentionally stay separate from locally submitted device histories (`TaskExecutionService`).

---

## 8. Historical Evolution & Interface Cleanup

- Legacy unused artifacts referenced in early prototypes (`com.nextgen.desktop.v2` Hibernate SQLite module and the standalone static HTML/nginx `dashboard/` directory) were permanently removed from the codebase (detailed in [`CHANGELOG.md`](CHANGELOG.md)).
- The live operator experience consists of two active frontends: the **JavaFX 21 Desktop Application** (`desktop-ui`, backed by `LocalUiServer` + gRPC) and the **Next.js 16.5.1 + React 19 Web Dashboard** (`web-ui/`, communicating with Spring Boot `:8080`).
