<div align="center">

<img src="docs/assets/hero-3d-banner.svg" alt="Next-Gen Control Plane 3D Isometric Control Architecture" width="100%"/>

# Next-Gen Control Plane

**Zero-Trust Edge Compute Orchestrator & Predictive Fault-Tolerant Control Plane**

[![Build](https://img.shields.io/badge/version-1.0--SNAPSHOT-0ea5e9?style=for-the-badge)](pom.xml)
[![Java](https://img.shields.io/badge/Java-21_LTS-f97316?style=for-the-badge&logo=openjdk&logoColor=white)](https://openjdk.org)
[![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.5.16-10b981?style=for-the-badge&logo=springboot&logoColor=white)](java-control-plane/pom.xml)
[![Next.js](https://img.shields.io/badge/Next.js-16.5.1-0f172a?style=for-the-badge&logo=nextdotjs&logoColor=white)](web-ui/package.json)
[![gRPC](https://img.shields.io/badge/gRPC-1.83.1_HTTP%2F2-22d3ee?style=for-the-badge)](proto/control_plane.proto)
[![Security](https://img.shields.io/badge/Security-EC_P--256_mTLS-34d399?style=for-the-badge)](SECURITY.md)
[![License](https://img.shields.io/badge/License-MIT-6366f1?style=for-the-badge)](LICENSE)

<p>
  <b>Zero Inbound Worker Ports</b> &nbsp;•&nbsp;
  <b>Embedded 3-Replica Raft (Figure-8 Safe)</b> &nbsp;•&nbsp;
  <b>Dual-Layer Predictive Risk &amp; 4s Proactive Migration</b> &nbsp;•&nbsp;
  <b>Hamilton-Hare Capacity Splitting</b> &nbsp;•&nbsp;
  <b>Multi-Node Docker Relay</b>
</p>

[Overview](#-executive-overview) • [Architecture](#-system-architecture) • [Quick Start](#-quick-start) • [Security](SECURITY.md) • [Algorithms](ALGORITHMS.md) • [Benchmarks](BENCHMARKS.md) • [Configuration](#-configuration-reference) • [Docs](#-documentation-hub)

</div>

---

## 🌟 Executive Overview

**Next-Gen Control Plane** aggregates heterogeneous commodity hardware—laptops behind home Carrier-Grade NAT (CGNAT), lab workstations behind university firewalls, and cloud VMs—into a unified, self-healing compute and container orchestrator.

Conventional datacenter orchestrators assume flat routable networks with open worker ports and rely on passive timeout windows (40s–340s in Kubernetes defaults) before rescuing work from a failing node. Next-Gen Control Plane rethinks all three constraints:

- **Outbound-Only Zero-Ingress Networking:** Every worker (`ROLE=agent`) opens long-lived HTTP/2 gRPC streams **outbound** to port `50051`. Workers never bind listening ports, operating across residential CGNAT and strict corporate firewalls without VPNs or port forwarding.
- **Zero-Dependency Embedded Consensus:** Opt-in 3-replica pure-Java Raft consensus (`RAFT_ENABLED=true`) with Figure-8 prior-term commit safety, fsynced vote persistence (`state.meta`), and CRC32-checksummed write-ahead logs (`log.wal`).
- **Dual-Layer Predictive Failover & Fencing:** `RiskMonitor` sweeps node telemetry every **4 seconds**. Layer 1 deterministic Java heuristics fire immediately on hardware degradation signals; optional Layer 2 ML (`XGBoost` + `PyTorch LSTM` via gRPC `:50052`) adds learned risk prediction with a synchronous **500 ms circuit breaker** back to Layer 1. Server-side stream fencing drops delayed stale reports from migrated nodes (`controlplane_stale_task_reports_total`).
- **Capacity-Weighted Job Splitting:** Distributes parallel numeric ranges proportionally using live CPU/RAM headroom and failure risk scores via the **Hamilton-Hare largest-remainder method**—zero rounding drift and automatic rebalancing across back-to-back submissions.
- **Distributed Multi-Node Docker Execution:** The `nx` CLI (`cli/`) ships local source build contexts with end-to-end SHA-256 verification and links cross-node containers through `PortRelayManager` L4 accept-time load-balanced tunnels.

---

## 🏗️ System Architecture

<p align="center">
  <img src="docs/assets/architecture-3d-stack.svg" alt="Next-Gen Control Plane 5-Layer 3D System Architecture" width="100%"/>
</p>

```mermaid
flowchart TB
    subgraph Operators["Operator Interfaces"]
        WebUI["Next.js 16.5 Web Dashboard (:3000)"]
        DesktopUI["JavaFX 21 Desktop App (WebView + LocalUiServer SSE)"]
        NxCLI["nx CLI (up / ps / update / rollback / cloud)"]
    end

    subgraph ControlPlane["Control Plane Server (ROLE=server)"]
        direction LR
        API["Spring Boot 3.5.16 REST (:8080)<br/>Legacy Node API (:8085) · Prom (:9090)"]
        Security["Zero-Trust Security Chain<br/>TLS 1.3 · RateLimit · PeerID · Per-RPC Denylist"]
        Scheduler["RoundRobinScheduler · HeuristicNodeCapacityScorer<br/>RiskMonitor (4s) · HeartbeatMonitor (6s/3s)"]
        Migrator["ProactiveMigrator + Server Fencing<br/>PortRelayManager · BuildContextStore (SHA-256)"]
    end

    subgraph StateML["Consensus, Persistence & ML"]
        Raft["3-Replica Embedded Raft (RAFT_ENABLED=true)<br/>Figure-8 Commit Safety · state.meta · CRC32 log.wal"]
        Predictor["Python Predictor gRPC (:50052 · 500ms CB)<br/>XGBoost (14 Features) + PyTorch LSTM + AutoRetrain"]
        DB["H2 In-Memory (Dev) / PostgreSQL 16 + Flyway"]
    end

    subgraph Edge["Zero-Ingress Edge Workers (ROLE=agent · Outbound HTTP/2 Only)"]
        W1["Home Laptop (CGNAT)<br/>OSHI CPU/RAM/Battery · 0 Inbound Ports"]
        W2["Campus Workstation (Firewall)<br/>Prime & Docker Compose Executor · 0 Inbound Ports"]
        WN["Cloud / Virtual Worker<br/>EC P-256 mTLS Client Cert · 0 Inbound Ports"]
    end

    WebUI -- "HTTP REST Polling" --> API
    DesktopUI -- "gRPC / Redirects" --> Security
    NxCLI -- "gRPC UploadBuildContext / SubmitJob" --> Security
    Security --> Scheduler --> Migrator
    ControlPlane <--> Raft
    Scheduler -- "gRPC :50052 (500ms deadline)" --> Predictor
    API --> DB
    W1 -- "Outbound mTLS (:50051)<br/>Heartbeat / TaskChannel / TunnelPort" --> Security
    W2 -- "Outbound mTLS (:50051)" --> Security
    WN -- "Outbound mTLS (:50051)" --> Security
```

### Core Technical Pillars

| Pillar | Implementation | Key Property | Reference |
|---|---|---|---|
| **1. Zero-Trust NAT Traversal** | Outbound gRPC HTTP/2 streams, keepalive (`30s`/`10s`) + jittered exponential `BackoffPolicy` (`1s–30s`) | **Zero open worker ports**; survives IP changes and CGNAT | [ARCHITECTURE.md](ARCHITECTURE.md) |
| **2. Cryptographic PKI & mTLS** | Embedded EC P-256 CA, single-use 256-bit SHA-256 enrollment tokens, CSR subject overwrite, per-RPC serial denylist | Revocation kills **already-open streams** on next RPC | [SECURITY.md](SECURITY.md) |
| **3. Embedded Raft Consensus** | Hand-rolled 3-replica Raft with `ApplyClock` determinism, fsynced votes, Figure-8 check, `QueuedTaskReconciler` | **0 split-brain**, **916.1 ms** mean chaos failover | [ARCHITECTURE.md](ARCHITECTURE.md#consensus--replication) |
| **4. 4s Proactive Failover** | Rising-edge `RiskMonitor` (`4_000 ms`) + `ProactiveMigrator` + atomic server fencing | **83.9× faster** end-to-end MTTR than Kubernetes defaults | [ALGORITHMS.md](ALGORITHMS.md#4-proactive-migration-the-projects-core-differentiator) |
| **5. Capacity Apportionment** | `(Cores×1.0 + RAM_GB×0.25) × headroom × riskFactor` with Hamilton-Hare largest-remainder | Exact integer boundary sum, non-zero floors for stale telemetry | [ALGORITHMS.md](ALGORITHMS.md#2-heuristic-capacity-aware-job-splitting) |
| **6. Multi-Node Docker Relay** | `UploadBuildContext` SHA-256 tarball shipping + L4 accept-time round-robin `TunnelPort` relay | Cross-node `depends_on` services without worker ingress | [ARCHITECTURE.md](ARCHITECTURE.md#distributed-container-execution) |

---

## ⚡ Quick Start

> [!TIP]
> See **[DEPLOYMENT.md](DEPLOYMENT.md)** for full step-by-step instructions across all **5 supported topologies**: Single Laptop, Wi-Fi/Hotspot LAN, WAN over CGNAT, Desktop UI, and Multi-Container Docker/Raft stacks.

### Option A — Full Enterprise Stack (Docker Compose)
Launches PostgreSQL 16 (with Flyway migrations), Spring Boot 3.5.16 + gRPC Control Plane, Next.js 16.5.1 Web Dashboard, and Prometheus:

```bash
docker compose -f docker-compose.full-stack.yml up -d --build
```

**What this command does:** Builds and starts the full containerized stack (`PostgreSQL 16`, Java Control Plane, Next.js Web Dashboard, and optional monitoring) using `docker-compose.full-stack.yml`:
- `-f docker-compose.full-stack.yml` selects the full-stack Compose definition instead of the default `docker-compose.yml`.
- `up` creates networks/volumes (if missing) and starts all defined containers.
- `-d` runs the containers detached in the background so your terminal remains usable.
- `--build` rebuilds application Docker images from local source before starting them.

- **Next.js Web Dashboard:** [`http://localhost:3000`](http://localhost:3000)
- **Built-in Spring Console Pages:** [`/dashboard`](http://localhost:8080/dashboard) · [`/prime`](http://localhost:8080/prime) · [`/workloads`](http://localhost:8080/workloads) · [`/nodes`](http://localhost:8080/nodes) · [`/scanner`](http://localhost:8080/scanner) · [`/logs`](http://localhost:8080/logs)
- **Spring REST API:** [`http://localhost:8080/api/nodes`](http://localhost:8080/api/nodes)
- **Legacy Node JSON Endpoint:** [`http://localhost:8085/api/nodes`](http://localhost:8085/api/nodes)
- **Control Plane gRPC & Metrics:** `localhost:50051` · [`http://localhost:9091/metrics`](http://localhost:9091/metrics) (`9090` in standard compose / local JAR)

### Option B — Local Fat JAR (Server + Worker on Laptop)

```powershell
# 1. Build all modules (requires JDK 21 & Maven 3.9+)
mvn clean install -DskipTests

# 2. Terminal 1 — Start Control Plane Server (dev H2 DB, plaintext mTLS audit mode)
$env:ROLE = "server"; $env:TLS_ENABLED = "false"; $env:SPRING_PROFILES_ACTIVE = "dev"
java -jar java-control-plane/target/control-plane-1.0-SNAPSHOT-all.jar

# 3. Terminal 2 — Connect Worker Node (no open ports required on worker)
$env:ROLE = "agent"; $env:CONTROL_PLANE_HOST = "localhost"; $env:TLS_ENABLED = "false"
java -jar java-control-plane/target/control-plane-1.0-SNAPSHOT-all.jar
```

**What these commands do:**
- `mvn clean install -DskipTests` deletes previous build outputs (`clean`), compiles and packages all Java modules plus installs them into your local Maven cache (`install`), and skips running automated tests (`-DskipTests`) for a fast initial build.
- Terminal 1 starts the Control Plane JVM from the shaded fat JAR: `ROLE="server"` enables the gRPC server (`:50051`) and Spring Boot web console (`:8080`), `TLS_ENABLED="false"` runs plaintext local dev mode (no certificates required), and `SPRING_PROFILES_ACTIVE="dev"` activates the in-memory H2 database instead of requiring PostgreSQL.
- Terminal 2 starts a worker agent JVM from the same fat JAR: `ROLE="agent"` opens an outbound-only gRPC worker stream to `CONTROL_PLANE_HOST` (`localhost:50051`) with `TLS_ENABLED="false"` so it can execute distributed prime/custom workloads without opening any inbound ports.

### Option C — Native JavaFX Desktop App & `nx` CLI

```bash
# Launch Desktop App (hosted HTML/CSS/JS inside JavaFX WebView + LocalUiServer SSE)
mvn -pl desktop-ui javafx:run

# Submit a distributed Docker Compose project across idle Docker-capable workers
java -jar cli/target/nextgen-cli-1.0-SNAPSHOT.jar up examples/hello-cluster/docker-compose.yml \
  --project demo --control-plane localhost:50051
```

**What these commands do:**
- `mvn -pl desktop-ui javafx:run` selects only the `desktop-ui` Maven module (`-pl desktop-ui`) and launches the native JavaFX desktop application via its Maven plugin (`javafx:run`).
- `java -jar cli/target/nextgen-cli-1.0-SNAPSHOT.jar up ...` invokes the `nx` CLI `up` subcommand to parse `examples/hello-cluster/docker-compose.yml`, group services under project name `demo` (`--project demo`), and submit the workload to the Control Plane at `localhost:50051` (`--control-plane localhost:50051`).

---

## 💻 Verified Technology Stack

| Layer | Verified Versions | Purpose |
|---|---|---|
| **Core Control Plane & Agent** | Java 21 LTS, Spring Boot `3.5.16`, Tomcat `10.1.63`, Jackson `2.23.0`, gRPC `1.83.1`, Protobuf `3.25.8` | Multi-protocol gRPC/HTTP2 engine, REST API, Flyway persistence |
| **Database & Migrations** | PostgreSQL `16` (`postgresql` JDBC `42.7.15`), H2 `2.3.232`, Flyway `10.20.1`, HikariCP | Schema migrations, node/job/audit persistence |
| **Embedded Consensus** | Custom Java Raft (`com.nextgen.controlplane.raft`) | 3-replica quorum, Figure-8 commit safety, CRC32 `log.wal`, `state.meta` fsync |
| **Web Operator Dashboard** | Next.js `16.5.1`, React `19.3.0`, TypeScript `5`, Tailwind CSS `v4`, Recharts `3.10.1`, Zustand `5` | Browser cluster dashboard, audit log view, job/node monitoring |
| **Desktop Operator App & CLI** | JavaFX `21.0.2`, `LocalUiServer` (HTTP/SSE), Angus Mail `2.0.5`, Picocli/SnakeYAML `2.2` | Native GUI, local `PBKDF2` accounts, `nx` CLI orchestrator |
| **ML Predictor Sidecar** | Python 3.11+, `grpcio 1.68.0`, `xgboost 3.2.0`, `torch 2.13.0`, `numpy 2.1.3`, `pandas 3.0.5` | 14-feature XGBoost risk classifier, PyTorch LSTM load forecaster, `AutoRetrainer` |
| **PKI & Cryptography** | BouncyCastle `1.85`, JDK TLS 1.3 (`EC secp256r1`), `AES/GCM/NoPadding` (`256-bit`), `PBKDF2WithHmacSHA256` | Zero-TOFU mTLS CA, live serial denylist, encrypted `SecretStore` |
| **Observability & Quality** | OSHI `6.6.5`, Prometheus `prometheus_client 0.21.0` / `v2.54.x`, JUnit 5, JaCoCo `0.8.15` | Real OS telemetry (`cpu_available=false` on gaps), coverage enforcement (`55%`/`30%`) |

---

## 📊 Chaos Benchmarks & Validation Summary

All scripts and JSON outputs live under [`benchmarks/`](benchmarks/) and [`benchmarks/results/`](benchmarks/results/). To preserve scientific accuracy (per IEEE Reviewer #1 and #10 revisions in [`docs/MEASUREMENT_NOTES.md`](docs/MEASUREMENT_NOTES.md)), end-to-end simulation latencies, CPU-bound in-process pipeline latencies, single live experiments, and held-out vs example-level ML metrics are reported separately:

<p align="center">
  <img src="docs/assets/benchmarks-3d-results.svg" alt="Next-Gen Control Plane Empirical Benchmark Results" width="100%"/>
</p>

| Evaluation Suite | Key Verified Metric | Comparison / Scope | Script & Report |
|---|---|---|---|
| **End-to-End Baseline Comparison** | **4,058.79 ms** mean MTTR · **89.33%** task completion | **83.9× faster** than K8s (`340,719.7 ms`), **51.8×** Mesos, **36.7×** Naive across `600` events | [`comparison_benchmark.py`](benchmarks/comparison_benchmark.py) |
| **CPU-Bound Risk Pipeline MTTR** | **1.6577 ms** mean (`1.5193 ms` median, `2.2124 ms` P95) | 30 synthetic trials (excludes live network RTT; **single live loopback test measured ~14 ms**) | [`mttr_benchmark.py`](benchmarks/mttr_benchmark.py) |
| **Raft Partition Chaos Suite** | **25 / 25** experiments passed · **0 split-brain** | Mean leader failover **916.10 ms** (`p95: 994.78 ms`) across Figure-8 & split-vote partitions | [`raft_partition_benchmark.py`](benchmarks/raft_partition_benchmark.py) |
| **Scalability & Stress Suite** | **4.43 µs → 16.39 µs** scheduling latency (`5 → 50` nodes) | `0.8013` Jain index at `100` concurrent tasks; **100%** migrated (`0` lost) across `k=1..10` cascades | [`scalability_benchmark.py`](benchmarks/scalability_benchmark.py) |
| **Risk Classification (XGBoost)** | Alibaba PAI (**300k rows**): **0.6632 ROC-AUC** (held-out) | `61.77%` acc on 329 held-out machines (`73.40%` checked-in `n=35k` example val acc); synthetic physical set achieves `1.0` | [`benchmark_alibaba_trace.py`](python-predictor/benchmark_alibaba_trace.py) |
| **LSTM 5-Min Load Forecast** | **3.942%** CPU RMSE · **1.857%** RAM RMSE | **-47.8%** CPU & **-27.8%** RAM RMSE vs naive persistence (`7.554%` / `2.571%`) | [`load_forecast_benchmark.py`](benchmarks/load_forecast_benchmark.py) |

```bash
# Reproduce all 6 benchmark suites and regenerate JSON reports
python benchmarks/run_chaos_benchmarks.py
```

**What this command does:** Runs the master benchmark orchestrator (`benchmarks/run_chaos_benchmarks.py`), executing all six evaluation suites (MTTR, Raft partition chaos, baseline comparison, scalability/stress, risk classification, and LSTM load forecasting) and overwriting the JSON report artifacts inside `benchmarks/results/`.

---

## ⚙️ Configuration Reference

<details>
<summary><b>Click to expand complete Environment Variable Tables (Server, Agent, Security, Raft, ML & Alerting)</b></summary>

### Core Runtime & Networking

| Variable | Default | Component | Description |
|---|---|---|---|
| `ROLE` | `server` | `Main` | `server`, `agent`, or `pki-init` (one-shot shared CA bootstrap for Raft) |
| `GRPC_PORT` / `SERVER_PORT` | `50051` / `8080` | Server | Inbound HTTP/2 gRPC port (`50051`) & Spring Boot REST/UI/WS port (`8080`) |
| `DASHBOARD_PORT` | `8085` | Server | Legacy lightweight JSON `/api/nodes` + 302 redirect port |
| `METRICS_PORT` / `NODE_METRICS_PORT` | `9090` / `9091` | Both | Prometheus scrape endpoint HTTP ports |
| `CONTROL_PLANE_HOST` / `CONTROL_PLANE_PORT` | `localhost` / `50051` | Agent | Target Control Plane address to dial out to |
| `CONTROL_PLANE_ENDPOINTS` | *none* | Client / Agent | Comma-separated Raft replica candidates (`host1:50051,host2:50051`) |
| `GRPC_KEEPALIVE_TIME_MS` | `30000` | Both | HTTP/2 ping cadence over idle NAT connections |
| `GRPC_KEEPALIVE_TIMEOUT_MS` | `10000` | Both | Keepalive ACK deadline |
| `GRPC_PERMIT_KEEPALIVE_TIME_MS` | `20000` | Server | Minimum keepalive ping interval permitted before `GOAWAY` |
| `GRPC_MAX_CONNECTION_IDLE_MS` | `300000` | Server | Idle TCP transport recycle timeout |

### Zero-Trust TLS, Enrollment & Rate Limiting

| Variable | Default | Component | Description |
|---|---|---|---|
| `TLS_ENABLED` | `false` | Both | Enables TLS 1.3 mTLS enforcement; when `false`, logs permissive `controlplane_mtls_would_deny_total` |
| `TLS_SAN_HOSTS` | `localhost,127.0.0.1` | Server | SAN DNS names/IPs embedded into the generated server certificate |
| `TLS_SSL_PROVIDER` | `JDK` | Server | TLS engine (`JDK` default; `OPENSSL` opt-in if platform verified) |
| `ENROLLMENT_ENABLED` | `true` | Server | Allows anonymous `NodeEnrollment/Enroll`; set `false` after fleet provisioning |
| `ENROLLMENT_TOKENS` | *none* | Server | Comma-separated authorized `nodeId`s; server mints and logs a single-use 256-bit secret per ID at boot |
| `NEXTGEN_ENROLLMENT_TOKEN` | *none* | Agent | Single-use server-printed secret sent via `x-nextgen-enrollment-token` metadata header |
| `ENROLLMENT_TOKEN_TTL_MINUTES` | `60` | Server | Token expiration window |
| `NEXTGEN_PKI_DIR` | `~/.nextgen/pki` | Server / CLI | Server storage directory for `ca.crt`, `ca.key`, server keys, `serial.txt`, `revoked.txt` |
| `NEXTGEN_AGENT_PKI_DIR` | `~/.nextgen/agent` | Agent | Worker storage directory for `node.key`, `node.crt`, and trusted `ca.crt` |
| `NEXTGEN_CLI_DIR` | `~/.nextgen/cli` | `nx` CLI | Operator CLI credential directory (`nx enrol`) |
| `NEXTGEN_CA_CERT` | *auto* | Agent | Path to public out-of-band `ca.crt` (anti-TOFU) |
| `CERT_RENEW_WINDOW_MINUTES` | `10080` (7d) | Agent | Remaining TTL threshold triggering background `RenewCertificate` |
| `CERT_RENEWAL_CHECK_INTERVAL_MS` | `3600000` | Agent | Background certificate expiry check interval |
| `SECURITY_ENFORCE_ADMISSION` | `false` | Server | Quarantines unknown non-loopback nodes into `PENDING_APPROVAL` |
| `ENROLL_RATE_PER_IP_BURST` / `REFILL` | `5` / `1` | Server | Per-IPv4 / IPv6 `/64` prefix token bucket per `ENROLL_RATE_PERIOD_SECONDS` (`60`) |
| `ENROLL_RATE_GLOBAL_BURST` / `REFILL` | `50` / `10` | Server | Global cluster enrollment bucket (`ENROLL_RATE_MAX_KEYS=10000`) |

### Consensus, ML Risk, Storage & Alerting

| Variable | Default | Component | Description |
|---|---|---|---|
| `RAFT_ENABLED` | `false` | Server | Activates embedded 3-replica Raft quorum (`RAFT_NODE_ID`, `RAFT_PEERS`, `RAFT_DIR`) |
| `ML_RISK_SCORER_ENABLED` | `false` | Server | Enables synchronous 500 ms gRPC calls to `PREDICTOR_HOST:PREDICTOR_PORT` (`:50052`) |
| `RISK_SNAPSHOT_LOGGING_ENABLED` | `false` | Server | Records periodic labeled telemetry rows to `risk_snapshots.jsonl` |
| `AUTO_RETRAIN_ENABLED` | `false` | Predictor | Background regression-checked XGBoost retraining loop |
| `NEXTGEN_DATA_DIR` | `~/.nextgen/data` | Server | Stores `build-contexts/`, encrypted `SecretStore` keys, and JSONL logs |
| `BUILD_CONTEXT_TTL_MINUTES` | `1440` (24h) | Server | Staged uploaded tarball eviction TTL |
| `RELAY_PORT_RANGE_START` / `_END` | Port Pool | Server | Host TCP range allocated by `PortRelayManager` (`RELAY_ADVERTISED_HOST`) |
| `LOCAL_DOCKER_EXEC_ENABLED` | `false` | Server | Enables host-local `LocalDockerExecution` (`nx cloud up`) when Docker daemon responds |
| `SPRING_DATASOURCE_URL` | H2 in-memory | Server | JDBC URL (`jdbc:postgresql://db:5432/nextgen` for PostgreSQL + Flyway) |
| `ALERT_EMAIL_SMTP_HOST` / `ALERT_EMAIL_TO` | *none* | Server | Enables SMTP failure/risk alerts (`ALERT_EMAIL_SMTP_PORT`, `ALERT_EMAIL_USE_TLS`, etc.) |
| `ALERT_DESKTOP_NOTIFICATIONS_ENABLED` | `false` | Server | Enables native OS tray alerts when a display is present |

</details>

---

## 📁 Repository Structure

```text
next-gen-control-plane/
├── benchmarks/                     # Reproducible chaos, MTTR, scalability & ML benchmark suite + results JSONs
│   ├── mttr_benchmark.py           # 30-trial proactive MTTR CPU pipeline benchmark
│   ├── raft_partition_benchmark.py # 25-experiment Raft partition chaos harness
│   ├── comparison_benchmark.py     # 600-event head-to-head comparison (NextGen vs K8s/Mesos/Naive)
│   ├── scalability_benchmark.py    # 5->50 node cluster, 100 concurrent tasks, k=1..10 cascades, 6 net modes
│   ├── risk_classification_benchmark.py & load_forecast_benchmark.py
│   └── run_chaos_benchmarks.py     # Master runner writing benchmarks/results/*.json
├── cli/                            # 'nx' CLI (distributed Docker Compose up/ps/down/update/rollback/cloud)
├── deploy/                         # Prometheus scrape configuration
├── desktop-ui/                     # JavaFX 21 WebView desktop operator app, LocalUiServer (SSE) & PBKDF2 accounts
├── docs/
│   ├── assets/                     # 3D isometric vector architecture, security, algorithm & benchmark diagrams
│   └── MEASUREMENT_NOTES.md        # Dual-layer risk scorer architecture & single ~14 ms trial caveats
├── examples/                       # Example multi-service Compose workloads (e.g., hello-cluster)
├── java-control-plane/             # Core Spring Boot 3.5.16 + gRPC 1.83.1 server, NodeAgent, Raft & EC P-256 PKI
├── proto/                          # Shared control_plane.proto service contracts
├── python-predictor/               # gRPC :50052 ML microservice (XGBoost + PyTorch LSTM + AutoRetrainer)
├── scripts/                        # e2e-test.py, integration-test.py, cluster helper scripts
├── web-ui/                         # Next.js 16.5.1 + React 19.3 + Tailwind v4 web dashboard (0 audit vulns)
├── docker-compose.yml              # Control Plane + Predictor + Prometheus stack
├── docker-compose.raft.yml         # Opt-in 3-replica Raft HA cluster + pki-init stack
├── docker-compose.full-stack.yml   # Enterprise PostgreSQL 16 + Spring Boot + Next.js Web UI + Prometheus stack
└── pom.xml                         # Root multi-module Maven reactor (JaCoCo 0.8.15, dependency BOM pins)
```

---

## 📚 Documentation Hub

| Document | Focus | Link |
|---|---|---|
| **Security Architecture & Advisories** | Zero-trust trust chain, PKI/CA, per-RPC revocation, rate limiting, `AES-GCM` / `PBKDF2`, Dependabot fixes | [SECURITY.md](SECURITY.md) |
| **Deployment Topologies Guide** | Single Laptop, Wi-Fi/Hotspot LAN, WAN over CGNAT, Desktop UI, 3 Docker Compose topologies | [DEPLOYMENT.md](DEPLOYMENT.md) |
| **System Architecture Deep Dive** | Outbound gRPC streams, keepalive pairs, Figure-8 Raft replication boundaries, `PortRelayManager`, alerting | [ARCHITECTURE.md](ARCHITECTURE.md) |
| **Algorithmic Specifications** | Binary-search RR, Hamilton-Hare splitting, 4s `RiskMonitor`, XGBoost/LSTM, Raft invariants, rolling updates | [ALGORITHMS.md](ALGORITHMS.md) |
| **Benchmarks & Chaos Verification** | Complete statistical tables for all 6 benchmark suites and one-command reproduction | [BENCHMARKS.md](BENCHMARKS.md) |
| **IEEE Reviewer Measurement Notes** | Layer 1 vs Layer 2 isolation, held-out vs example-split AUC reconciliation, single ~14 ms caveats | [docs/MEASUREMENT_NOTES.md](docs/MEASUREMENT_NOTES.md) |
| **Developer Onboarding & CI** | Multi-module Maven builds, local multi-worker testing, `.github/workflows/ci.yml` breakdown, JaCoCo | [DEVELOPMENT.md](DEVELOPMENT.md) |
| **Web Dashboard (`web-ui/`)** | Next.js 16.5.1 App Router pages, architecture, and containerized deployment | [web-ui/README.md](web-ui/README.md) |
| **Contributing Guidelines** | Imperative commit convention (no Conventional Commits prefixes), PR checklist, code standards | [CONTRIBUTING.md](CONTRIBUTING.md) |
| **Release History** | Full engineering changelog across `[Unreleased]` and `[3.0.0]` / `[2.0.0]` / `[0.0.1]` | [CHANGELOG.md](CHANGELOG.md) |

---

<div align="center">

Open-source software licensed under the **[MIT License](LICENSE)** · Maintained by Team Next-Gen

</div>
