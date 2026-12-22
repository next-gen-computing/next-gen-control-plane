<div align="center">

<img src="docs/assets/deployment-3d-topologies.svg" alt="Next-Gen Control Plane 3D Deployment Topologies" width="100%"/>

# Deployment & Execution Runbook — Next-Gen Control Plane

*Complete step-by-step operator guide for running **every execution mode**: Single-Laptop Dev Cluster, Wi-Fi/Hotspot LAN mTLS Cluster, CGNAT Cloud WAN, `nx` CLI Workflows, Native Desktop UI, Web Dashboards, Python ML Predictor, Native 3-Replica Raft HA, and Docker Compose Stacks.*

</div>

---

> [!IMPORTANT]
> **Looking for build setup, unit tests, JaCoCo gates, or CI rules?** See **[DEVELOPMENT.md](DEVELOPMENT.md)**.  
> Deploying across untrusted Wi-Fi or public WAN networks? Set **`TLS_ENABLED=true`**, persist `${NEXTGEN_PKI_DIR}`, restrict REST/JSON ports `:8080`/`:8085` behind private networks or authenticating proxies, and review **[SECURITY.md](SECURITY.md)** before exposing `:50051`.

---

## Table of Contents

1. [Execution Modes Matrix](#1-execution-modes-matrix)
2. [Mode 1 — Single-Laptop Local Cluster (Plaintext Dev JARs)](#2-mode-1--single-laptop-local-cluster-plaintext-dev-jars)
3. [Mode 2 — Physical Hotspot / Wi-Fi LAN Cluster (Zero-Trust EC P-256 mTLS)](#3-mode-2--physical-hotspot--wi-fi-lan-cluster-zero-trust-ec-p-256-mtls)
4. [Mode 3 — WAN & Cloud VPS Clusters Over CGNAT](#4-mode-3--wan--cloud-vps-clusters-over-cgnat)
5. [Mode 4 — `nx` CLI Workflows (Enrol, Distributed Compose, Cloud, Fleet)](#5-mode-4--nx-cli-workflows-enrol-distributed-compose-cloud-fleet)
6. [Mode 5 — Native Desktop UI Client (JavaFX 21 WebView)](#6-mode-5--native-desktop-ui-client-javafx-21-webview)
7. [Mode 6 — Web Operator Dashboards (Embedded `:8080` & Next.js `:3000`)](#7-mode-6--web-operator-dashboards-embedded-8080--nextjs-3000)
8. [Mode 7 — Python ML Predictor Sidecar (XGBoost + PyTorch LSTM, `:50052`)](#8-mode-7--python-ml-predictor-sidecar-xgboost--pytorch-lstm-50052)
9. [Mode 8 — Embedded 3-Replica Raft HA Cluster (Native Multi-Process)](#9-mode-8--embedded-3-replica-raft-ha-cluster-native-multi-process)
10. [Mode 9 — Docker Compose Stacks (Standard, Raft HA & Enterprise Full Stack)](#10-mode-9--docker-compose-stacks-standard-raft-ha--enterprise-full-stack)
11. [Port Reference & Operational Gotchas](#11-port-reference--operational-gotchas)

---

## 1. Execution Modes Matrix

| Mode | Runtime Components | Consensus / DB | Security Posture | Inbound Ports Required on Workers |
|---|---|---|---|---|
| **1. Single-Laptop JARs** | 1× Control Plane + 1..N× Workers | Single JVM / H2 dev | `TLS_ENABLED=false` (audit mode) | **`0`** |
| **2. Hotspot / Wi-Fi LAN** | Laptop Server + Physical Edge Laptops | Single JVM / H2 or Postgres | **EC P-256 mTLS** + one-time tokens + optional Quarantine Gate | **`0`** |
| **3. WAN / CGNAT Cloud** | Cloud VPS Server + Remote Laptops | Single or Raft / Postgres | **EC P-256 mTLS** (`ca.crt` anti-TOFU) + sealed enrollment | **`0`** |
| **4. `nx` CLI** | Shaded `nextgen-cli` against `:50051` | Leader-redirect aware | Optional mTLS client cert (`nx enrol` + `--tls`) | N/A |
| **5. Native Desktop UI** | JavaFX `21.0.2` WebView + `LocalUiServer` | Leader-redirect aware | PBKDF2 local accounts + optional gRPC TLS | N/A |
| **6. Web Dashboards** | Built-in `:8080/` **or** Next.js `:3000` | Backs onto `:8080/api/v1` | Internal/reverse-proxied operator access | N/A |
| **7. Python ML Predictor** | `predictor_service.py` (`:50052` / `:9091`) | Stateful XGBoost + LSTM | Loopback/private bridge + 500 ms L1 circuit breaker | N/A |
| **8. Native 3-Replica Raft** | `pki-init` + 3× Server JVMs + Workers | Embedded Raft WAL/votes | Shared PKI dir (`pki-init` first), optional mTLS | **`0`** |
| **9. Docker Compose Stacks** | `docker-compose*.yml` stacks | Single, Raft HA, or Postgres 16 | Configurable mTLS / private Compose bridges | **`0`** |

> [!NOTE]
> All native JAR commands below assume your working directory is `next-gen-control-plane/` after running **`mvn clean install -DskipTests`** once with JDK 21 and Maven 3.9+ active. Both `ENV_VAR=...` environment variables and `-DENV_VAR=...` JVM system properties work identically across all Java entrypoints via `EnvConfig`.

---

## 2. Mode 1 — Single-Laptop Local Cluster (Plaintext Dev JARs)

Launch a coordinating server and two independent worker processes on the same host (each worker requires a unique `NODE_ID` and `NODE_METRICS_PORT` when sharing localhost):

### Step 1 — Start Control Plane Server (Terminal 1)

```powershell
# Windows PowerShell
$env:ROLE = "server"
$env:TLS_ENABLED = "false"
$env:SPRING_PROFILES_ACTIVE = "dev"
$env:METRICS_PORT = "9090"
java -jar .\java-control-plane\target\control-plane-1.0-SNAPSHOT-all.jar
```

```bash
# Linux / macOS Bash
ROLE=server TLS_ENABLED=false SPRING_PROFILES_ACTIVE=dev METRICS_PORT=9090 \
java -jar java-control-plane/target/control-plane-1.0-SNAPSHOT-all.jar
```

**What these commands do:** Launches the Control Plane server from the shaded fat JAR in local plaintext dev mode (`ROLE=server` runs gRPC `:50051` + Spring Boot UI `:8080`, `TLS_ENABLED=false` disables mTLS certificates, `SPRING_PROFILES_ACTIVE=dev` uses in-memory H2 instead of PostgreSQL, and `METRICS_PORT=9090` exposes Prometheus metrics). PowerShell uses `$env:VAR = "..."` while Bash prefixes the command inline.

Wait until you see:
- `ControlPlane gRPC server RUNNING on port 50051`
- `Started application ...` (`Spring Boot REST API` on `:8080`)

### Step 2 — Connect Worker Agents (Terminals 2 & 3)

```powershell
# Terminal 2 — Worker 1
$env:ROLE = "agent"
$env:NODE_ID = "local-worker-1"
$env:CONTROL_PLANE_HOST = "localhost"
$env:CONTROL_PLANE_PORT = "50051"
$env:NODE_METRICS_PORT = "9191"
$env:TLS_ENABLED = "false"
java -jar .\java-control-plane\target\control-plane-1.0-SNAPSHOT-all.jar

# Terminal 3 — Worker 2 (using JVM -D flags as an alternative)
java -DROLE=agent -DNODE_ID=local-worker-2 -DCONTROL_PLANE_HOST=localhost `
     -DCONTROL_PLANE_PORT=50051 -DNODE_METRICS_PORT=9192 -DTLS_ENABLED=false `
     -jar .\java-control-plane\target\control-plane-1.0-SNAPSHOT-all.jar
```

```bash
# Linux / macOS Bash — Worker 1 & Worker 2
ROLE=agent NODE_ID=local-worker-1 CONTROL_PLANE_HOST=localhost CONTROL_PLANE_PORT=50051 NODE_METRICS_PORT=9191 TLS_ENABLED=false \
java -jar java-control-plane/target/control-plane-1.0-SNAPSHOT-all.jar

ROLE=agent NODE_ID=local-worker-2 CONTROL_PLANE_HOST=localhost CONTROL_PLANE_PORT=50051 NODE_METRICS_PORT=9192 TLS_ENABLED=false \
java -jar java-control-plane/target/control-plane-1.0-SNAPSHOT-all.jar
```

**What these commands do:** Starts two independent worker agents on the same laptop (`ROLE=agent`). Each worker uses a unique `NODE_ID` and `NODE_METRICS_PORT` (`9191`, `9192`) so their identities and Prometheus endpoints do not collide, then dials outbound to `CONTROL_PLANE_HOST:CONTROL_PLANE_PORT` (`localhost:50051`) with `TLS_ENABLED=false`. Terminal 3 in the PowerShell snippet shows the equivalent `-D<KEY>=<VALUE>` JVM system-property syntax.

### Step 3 — Verify Connectivity & Endpoints

```powershell
# PowerShell — Verify Spring REST API, Legacy JSON API, Metrics & Built-in Web UI
Invoke-RestMethod http://localhost:8080/api/v1/nodes
Invoke-RestMethod http://localhost:8085/api/nodes
Invoke-WebRequest http://localhost:9090/metrics | Select-Object StatusCode
```

```bash
# Bash
curl -s http://localhost:8080/api/v1/nodes | jq
curl -s http://localhost:8085/api/nodes | jq
curl -s http://localhost:9090/metrics | grep controlplane_
```

**What these commands do:** Sends HTTP GET checks to confirm the running server responds correctly:
- `:8080/api/v1/nodes` returns the Spring Boot REST list of registered worker nodes, live CPU/RAM, and active tasks.
- `:8085/api/nodes` queries the lightweight legacy JSON endpoint.
- `:9090/metrics` checks the Prometheus scrape endpoint and filters for `controlplane_` metrics (PowerShell `Invoke-RestMethod` parses JSON directly; Bash `curl -s` fetches silently and pipes to `jq` / `grep`).

---

## 3. Mode 2 — Physical Hotspot / Wi-Fi LAN Cluster (Zero-Trust EC P-256 mTLS)

Connect 2–10 physical Windows/macOS/Linux laptops over Wi-Fi or phone hotspot with encrypted mTLS certificates and **zero open ports on worker laptops**.

```mermaid
flowchart LR
    W1["Worker Laptop #1 (Windows)<br/>0 Inbound Ports<br/>NEXTGEN_ENROLLMENT_TOKEN + ca.crt"] -- "Outbound mTLS :50051" --> CP
    W2["Worker Laptop #2 (macOS)<br/>0 Inbound Ports"] -- "Outbound mTLS :50051" --> CP
    W3["Worker Laptop #3 (Linux)<br/>0 Inbound Ports"] -- "Outbound mTLS :50051" --> CP
    CP["Control Plane Laptop<br/>LAN IP :50051 + EC P-256 CA"]
```

### Step 1 — Inspect Server LAN IP & Start Control Plane with Bootstrap Identities

> [!CAUTION]
> **`ENROLLMENT_TOKENS` lists authorized `nodeId`s — NOT literal secrets!**  
> When `ENROLLMENT_TOKENS=laptop-win,laptop-mac` is set, `ControlPlaneServer` **mints a unique 256-bit cryptographic single-use token for each `nodeId`** and prints `🎫 Enrolment token for 'laptop-win': <SECRET>` **once** in server logs (storing only its SHA-256 hash). Copy the server-printed secret onto the matching worker!

```powershell
# 1. Inspect Wi-Fi / LAN IPv4 address on Windows Server Laptop (example: 192.168.43.150)
ipconfig | Select-String "IPv4"

# 2. Allow inbound TCP :50051 on Server Laptop ONLY (Run in Admin PowerShell once)
New-NetFirewallRule -DisplayName "NextGen Control Plane" -Direction Inbound -LocalPort 50051,8080,8085 -Protocol TCP -Action Allow

# 3. Start Server Laptop (prints minted tokens once for 'laptop-win' and 'laptop-mac')
$env:ROLE = "server"
$env:TLS_ENABLED = "true"
$env:TLS_SAN_HOSTS = "192.168.43.150,localhost,127.0.0.1"
$env:ENROLLMENT_TOKENS = "laptop-win,laptop-mac"
$env:SPRING_PROFILES_ACTIVE = "dev"
java -jar .\java-control-plane\target\control-plane-1.0-SNAPSHOT-all.jar
```

```bash
# Linux / macOS Server Laptop:
hostname -I    # example: 192.168.43.150
ROLE=server TLS_ENABLED=true \
TLS_SAN_HOSTS=192.168.43.150,localhost,127.0.0.1 \
ENROLLMENT_TOKENS=laptop-win,laptop-mac \
SPRING_PROFILES_ACTIVE=dev \
java -jar java-control-plane/target/control-plane-1.0-SNAPSHOT-all.jar
```

**What these commands do:**
- `ipconfig | Select-String "IPv4"` (Windows) or `hostname -I` (Linux/macOS) prints the server laptop's LAN/hotspot IP address so workers know where to connect.
- `New-NetFirewallRule ... -LocalPort 50051,8080,8085 -Protocol TCP -Action Allow` opens inbound TCP ports on the **server laptop only** (`50051` gRPC, `8080` Web UI/REST, `8085` legacy JSON). Workers need zero inbound rules.
- Starting the server with `TLS_ENABLED=true` turns on EC P-256 mTLS; `TLS_SAN_HOSTS` embeds valid IP/DNS Subject Alternative Names into the generated server certificate; `ENROLLMENT_TOKENS` authorizes node IDs `laptop-win` and `laptop-mac` and prints a unique single-use secret for each ID at boot.

Look for the minted secrets in the server console:

```text
🎫 Enrolment token for 'laptop-win': <256-BIT-BASE64URL-SECRET>
```

### Step 2 — Ship Public `ca.crt` & Connect Each Physical Worker

Copy **only** `${NEXTGEN_PKI_DIR}/ca.crt` (~1 KB public root certificate—**never** `ca.key`) onto each worker laptop, then connect outbound using **`NEXTGEN_ENROLLMENT_TOKEN`**:

```powershell
# Worker Laptop #1 (PowerShell)
$env:ROLE = "agent"
$env:NODE_ID = "laptop-win"
$env:CONTROL_PLANE_HOST = "192.168.43.150"
$env:CONTROL_PLANE_PORT = "50051"
$env:TLS_ENABLED = "true"
$env:NEXTGEN_CA_CERT = "C:\path\to\ca.crt"
$env:NEXTGEN_ENROLLMENT_TOKEN = "<PASTE-PRINTED-SECRET-FOR-laptop-win>"
java -jar .\java-control-plane\target\control-plane-1.0-SNAPSHOT-all.jar
```

```bash
# Worker Laptop #2 (macOS / Linux Bash)
ROLE=agent NODE_ID=laptop-mac \
CONTROL_PLANE_HOST=192.168.43.150 CONTROL_PLANE_PORT=50051 \
TLS_ENABLED=true NEXTGEN_CA_CERT=./ca.crt \
NEXTGEN_ENROLLMENT_TOKEN="<PASTE-PRINTED-SECRET-FOR-laptop-mac>" \
java -jar java-control-plane/target/control-plane-1.0-SNAPSHOT-all.jar
```

**What these commands do:** Joins a physical worker laptop (`NODE_ID`) over encrypted mTLS (`TLS_ENABLED=true`) to the server's LAN IP (`CONTROL_PLANE_HOST:CONTROL_PLANE_PORT`). `NEXTGEN_CA_CERT` pins the out-of-band public root CA certificate to prevent TOFU/MITM attacks, and `NEXTGEN_ENROLLMENT_TOKEN` authenticates the one-time certificate enrollment request using the secret printed by the server.

> [!TIP]
> **Running multiple enrolled workers on the SAME laptop for mTLS testing?** Give each worker its own credential directory with `$env:NEXTGEN_AGENT_PKI_DIR = ".\pki-w2"` (default `~/.nextgen/agent`) so agents do not overwrite each other's issued `node.key` / `node.crt`.  
> **Zero-Trust Quarantine Mode (`SECURITY_ENFORCE_ADMISSION=true`):** Set `SECURITY_ENFORCE_ADMISSION=true` on the server to hold remote non-loopback nodes in `PENDING_APPROVAL` until approved in the Radar Console or via `POST /api/v1/discovery/approve-request`. Once initial workers finish enrolling, set `ENROLLMENT_ENABLED=false` to reject further anonymous `Enroll` calls without disrupting active mTLS streams.

---

## 4. Mode 3 — WAN & Cloud VPS Clusters Over CGNAT

Deploy workers across home broadband (`100.64.0.0/10` CGNAT) or campus networks connecting to a cloud VPS:

1. Provision a cloud VM with a static IP (`203.0.113.50`) and DNS record (`control.mycluster.org`).
2. Open **only** TCP **`50051`** in your cloud security group. Keep `:8080`, `:8085`, `:5432`, `:50052`, and `:9090` private behind VPC/SSH tunnels or an authenticating reverse proxy.
3. Launch the server with persistent PKI and data storage:
   ```bash
   TLS_ENABLED=true \
   TLS_SAN_HOSTS=control.mycluster.org,203.0.113.50 \
   ENROLLMENT_TOKENS=nyc-node,lon-node,blr-node \
   NEXTGEN_PKI_DIR=/var/lib/nextgen/pki \
   NEXTGEN_DATA_DIR=/var/lib/nextgen/data \
   SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:5432/nextgen \
   SPRING_DATASOURCE_USERNAME=nextgen \
   SPRING_DATASOURCE_PASSWORD=<STRONG_DB_PASSWORD> \
   java -jar java-control-plane/target/control-plane-1.0-SNAPSHOT-all.jar
   ```
   **What this command does:** Starts a production-style cloud Control Plane server with mTLS (`TLS_ENABLED=true`), DNS/IP SANs (`TLS_SAN_HOSTS`), pre-authorized worker IDs (`ENROLLMENT_TOKENS`), persistent directories for CA keys and uploaded build contexts (`NEXTGEN_PKI_DIR`, `NEXTGEN_DATA_DIR`), and an external PostgreSQL database (`SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD`).
4. Distribute `ca.crt` and each node's printed single-use token out-of-band, then start remote workers with `CONTROL_PLANE_HOST=control.mycluster.org` and `TLS_ENABLED=true`. Keepalives (`30s`/`10s`) hold connections open across NAT tables cleanly.

---

## 5. Mode 4 — `nx` CLI Workflows (Enrol, Distributed Compose, Cloud, Fleet)

The shaded CLI (`cli/target/nextgen-cli-1.0-SNAPSHOT.jar`) provides fleet inspection, mTLS operator enrollment, and distributed multi-node Docker Compose orchestration (see `examples/hello-cluster/docker-compose.yml`).

### Step 1 — Enroll CLI Credentials (Required Only When `TLS_ENABLED=true`)

Mint a token for an operator identity on the server (`ENROLLMENT_TOKENS=cli-op`), copy `ca.crt` and the printed token, then enroll once (credentials save to `${NEXTGEN_CLI_DIR}`, default `~/.nextgen/cli`):

```bash
java -jar cli/target/nextgen-cli-1.0-SNAPSHOT.jar enrol \
  --control-plane 192.168.43.150:50051 \
  --ca-cert ./ca.crt \
  --token <PRINTED-TOKEN>
```

**What this command does:** Runs the `nx` CLI `enrol` subcommand to generate a local EC keypair, verify the server against `--ca-cert ./ca.crt`, exchange your single-use `--token` over gRPC (`--control-plane`), and store the signed mTLS client certificate in `~/.nextgen/cli` (`NEXTGEN_CLI_DIR`).

### Step 2 — Common CLI Commands

Pass `--control-plane <host:port>` (plus `--tls` whenever server `TLS_ENABLED=true`):

```bash
# Inspect live fleet health, CPU/RAM capabilities & risk assessments
java -jar cli/target/nextgen-cli-1.0-SNAPSHOT.jar nodes --control-plane localhost:50051
# With mTLS enabled:
java -jar cli/target/nextgen-cli-1.0-SNAPSHOT.jar nodes --control-plane 192.168.43.150:50051 --tls

# Deploy a distributed Compose stack across idle Docker-capable workers (prints a <JOB_ID>)
java -jar cli/target/nextgen-cli-1.0-SNAPSHOT.jar up examples/hello-cluster/docker-compose.yml \
  --project demo --build --control-plane localhost:50051

# Follow job status (optional [job-id]) and streamed build/container logs
java -jar cli/target/nextgen-cli-1.0-SNAPSHOT.jar ps <JOB_ID> --control-plane localhost:50051
java -jar cli/target/nextgen-cli-1.0-SNAPSHOT.jar logs <JOB_ID> --follow --control-plane localhost:50051

# Sequential zero-downtime rolling update & depth-1 rollback
java -jar cli/target/nextgen-cli-1.0-SNAPSHOT.jar update <JOB_ID> examples/hello-cluster/docker-compose.yml \
  --project demo --build --control-plane localhost:50051
java -jar cli/target/nextgen-cli-1.0-SNAPSHOT.jar rollback <JOB_ID> --control-plane localhost:50051

# Tear down job services cleanly
java -jar cli/target/nextgen-cli-1.0-SNAPSHOT.jar down <JOB_ID> --control-plane localhost:50051
```

**What these commands do:**
- `nodes` prints registered worker nodes, hardware specs, and health/risk status (add `--tls` when the server enforces mTLS).
- `up <compose-file> --project demo --build` parses the Docker Compose YAML, ships the build context tarball with SHA-256 verification (`--build`), schedules services across Docker-capable workers, and prints `<JOB_ID>`.
- `ps <JOB_ID>` displays current container/job state; `logs <JOB_ID> --follow` streams live build and container logs continuously (`--follow`).
- `update <JOB_ID> <compose-file>` performs a sequential rolling update of existing job services; `rollback <JOB_ID>` reverts to the previous saved deployment revision.
- `down <JOB_ID>` stops and cleans up all deployed containers for that job across the worker fleet.

Additional supported CLI commands implemented in [`Cli.java`](cli/src/main/java/com/nextgen/cli/Cli.java):
- `container ls`, `container <start|stop|restart|rm> <node-id> <container-id>`
- `images`, `images <pull|rm> <node-id> <image-ref>`, `images tag <node-id> <source-ref> <target-ref>`
- `volumes`, `volumes <create|rm> <node-id> <name>`, `networks`, `networks <create|rm> <node-id> <name>`
- `secret set <name> <value-or-@file>` (AES-256-GCM encrypted project secrets via `SecretStore`)
- `cloud up --target <host:port> [--build] <compose-file>` (runs on the server host's Docker engine when `LOCAL_DOCKER_EXEC_ENABLED=true`)

> [!NOTE]
> **Submitting `PRIME_COUNT_RANGE` or Folder/Script Custom Tasks:** The `nx` CLI manages Docker Compose and fleet inspection. Submit capacity-weighted `PRIME_COUNT_RANGE` jobs via the gRPC `ControlPlaneService/SubmitJob` API or the **Desktop UI / Web Dashboard**, and submit folder/script workloads via **`POST /api/v1/tasks/custom/execute`** or the Web/Desktop task panel.

---

## 6. Mode 5 — Native Desktop UI Client (JavaFX 21 WebView)

The Desktop Operator App hosts an HTML/CSS/JS frontend over an embedded loopback HTTP/SSE server (`LocalUiServer`) wired directly to gRPC clients—supporting `PBKDF2` local accounts, server/worker onboarding (`TaskChannelClient` + `DockerStateChannelClient` active when joined as a worker node so Desktop nodes execute distributed jobs cleanly), live telemetry radar, cluster tasks (`CUSTOM_WORKLOAD` dispatched over gRPC), and Docker inventory.

```powershell
# Option A — Run via Maven JavaFX plugin (recommended for interactive dev)
mvn -pl desktop-ui javafx:run -Dcontrol.plane.host=localhost -Dcontrol.plane.port=50051

# Option B — Run the standalone shaded fat JAR directly (uses Launcher wrapper)
java -Dcontrol.plane.host=localhost -Dcontrol.plane.port=50051 `
     -jar .\desktop-ui\target\desktop-ui-1.0-SNAPSHOT.jar
```

**What these commands do:** Launches the JavaFX 21 Desktop Operator App pointed at the Control Plane gRPC endpoint specified by `-Dcontrol.plane.host` and `-Dcontrol.plane.port`. Option A builds/runs from source via the `javafx:run` Maven plugin on module `desktop-ui` (`-pl desktop-ui`); Option B launches the pre-built standalone fat JAR directly without requiring Maven.

For multi-node Raft endpoints, pass `-DCONTROL_PLANE_ENDPOINTS=host1:50051,host2:50051,host3:50051` (or set `$env:CONTROL_PLANE_ENDPOINTS`).

---

## 7. Mode 6 — Web Operator Dashboards (Embedded `:8080` & Next.js `:3000` / Public Deployment)

Control Plane exposes **two** browser UI options whenever `ROLE=server` runs:

1. **Zero-Dependency Built-in Web UI (Always Running on `:8080`):**  
   Open [`http://localhost:8080/dashboard`](http://localhost:8080/dashboard) right after the server starts. Each view is served on its own dedicated route (legacy JSON API sits at `http://localhost:8085/api/nodes` and Spring REST endpoints live under `/api/v1/{nodes,jobs,tasks,audit,topology,discovery}`):
   - [`/dashboard`](http://localhost:8080/dashboard) (also `/`, `/ui`) — KPI overview, 3D cluster topology canvas, Quick Distributed Prime Demo, and recent jobs.
   - [`/prime`](http://localhost:8080/prime) — Dedicated **Distributed Prime Number Calculation Demo** (`PRIME_COUNT_RANGE` with `100K`–`10M` presets, live shard tracking, cancel, and proactive-migration probe).
   - [`/workloads`](http://localhost:8080/workloads) (also `/tasks`) — Custom folder/script/dataset runner (`POST /api/v1/tasks/custom/execute`) with capacity-weighted share preview, 4s Predictor status, and SHA-256 verification.
   - [`/nodes`](http://localhost:8080/nodes) (also `/fleet`) — Live worker fleet table, CPU/RAM, risk score, and active task timers.
   - [`/scanner`](http://localhost:8080/scanner) (also `/radar`) — Interactive 3D green radar scanner, pending Zero-Trust join requests, and copyable `ROLE=agent` join commands.
   - [`/logs`](http://localhost:8080/logs) (also `/events`) — Cluster audit events and multi-laptop connection guide.
2. **Next.js `16.5.1` + React `19.3` Web Dashboard (`web-ui/` on `:3000` or Hosted Anywhere):**
   ```powershell
   # Option A — Self-hosted / local Next.js against Control Plane REST API on :8080
   cd web-ui
   npm.cmd install      # On Windows use npm.cmd if PowerShell ExecutionPolicy blocks npm.ps1
   npm.cmd run build    # Produces standalone build (.next/standalone)
   npm.cmd run start    # Opens http://localhost:3000
   ```
   **What these commands do:** Enters `web-ui/`, downloads locked npm packages (`npm.cmd install`), compiles the optimized production Next.js bundle into `.next/standalone` (`npm.cmd run build`), and starts the production web server on `http://localhost:3000` (`npm.cmd run start`).
   - **Real-World Workload Runner (`/submit`):** Upload folders/scripts (`.py`, `.java`, `.jar`, `.js`, `.sh`, `.csv`, `.json`) or submit distributed `PRIME_COUNT_RANGE` jobs across selected worker nodes (`Auto Capacity Split`, `Single`, `Subset`, or `Local Controller`) with live per-node timers, SHA-256 verification, and cancellation.
   - **Public / Remote Cloud Deployment (Vercel, Netlify, Docker `web-ui/Dockerfile`, VPS):** Deploy `web-ui/` anywhere with no hardcoded rebuild required—operators can pass `?api=https://your-control-plane.example.com` in the URL or change the target cluster REST endpoint dynamically in the sidebar (`🌐`) or Connection Diagnostics modal. Place `:8080` behind a TLS-terminating, authenticating reverse proxy before public exposure (see [SECURITY.md](SECURITY.md)).

---

## 8. Mode 7 — Python ML Predictor Sidecar (XGBoost + PyTorch LSTM, `:50052`)

Run the optional ML risk predictor sidecar alongside the Control Plane Server. If the Python process stops or exceeds the 500 ms RPC deadline, `MLRiskScorer` transparently falls back to deterministic Layer 1 `RuleBasedRiskScorer` with zero task-placement stall.

### Step 1 — Start Python Predictor Service (Terminal A)

```bash
cd python-predictor
pip install -r requirements.txt
python predictor_service.py    # Listens gRPC :50052 & Prometheus :9091
```

**What these commands do:** Moves into `python-predictor/`, installs the pinned Python ML/gRPC libraries (`requirements.txt`), and starts the gRPC risk-prediction microservice listening on `:50052` (inference RPCs) and `:9091` (Prometheus metrics).

> [!NOTE]
> On cold start (especially Windows Defender scan paths), importing `torch` + `xgboost` takes **~25–35 seconds** before ports `:50052` and `:9091` begin listening. Wait for the `PredictorService running on port 50052` startup log before judging readiness.

### Step 2 — Launch Control Plane with ML Scorer Enabled (Terminal B)

```powershell
$env:ROLE = "server"
$env:SPRING_PROFILES_ACTIVE = "dev"
$env:ML_RISK_SCORER_ENABLED = "true"
$env:PREDICTOR_HOST = "127.0.0.1"
$env:PREDICTOR_PORT = "50052"
# Optional continuous dataset logging & automated regression-guarded retrain:
# $env:RISK_SNAPSHOT_LOGGING_ENABLED = "true"
java -jar .\java-control-plane\target\control-plane-1.0-SNAPSHOT-all.jar
```

**What this command does:** Starts the Control Plane server in dev mode (`SPRING_PROFILES_ACTIVE=dev`) with Layer-2 ML failure-risk scoring turned on (`ML_RISK_SCORER_ENABLED=true`), pointing its 500 ms circuit-broken gRPC client at the Python Predictor running on `127.0.0.1:50052`. Uncomment `RISK_SNAPSHOT_LOGGING_ENABLED="true"` to append labeled telemetry snapshots for retraining.

Verify `:9091/metrics` increments `prediction_requests_total` once workers connect and enter the 4-second `RiskMonitor` sweep.

---

## 9. Mode 8 — Embedded 3-Replica Raft HA Cluster (Native Multi-Process)

Run a fault-tolerant 3-replica Raft cluster on one host or across 3 servers (shared `NEXTGEN_PKI_DIR`, **separate** `RAFT_DIR` per replica so `state.meta` and CRC32 `log.wal` never collide):

```powershell
# Step 1 — Bootstrap shared EC P-256 PKI once before replicas start (prevents CA creation race)
New-Item -ItemType Directory -Force .\raft_pki, .\raft_wal | Out-Null
$env:ROLE = "pki-init"; $env:TLS_ENABLED = "false"
$env:TLS_SAN_HOSTS = "localhost,127.0.0.1"
$env:NEXTGEN_PKI_DIR = (Resolve-Path .\raft_pki).Path
java -jar .\java-control-plane\target\control-plane-1.0-SNAPSHOT-all.jar
```

**What these commands do:** Creates empty directories for shared PKI certificates (`.\raft_pki`) and Raft WAL storage (`.\raft_wal`), then runs the JAR once in `ROLE="pki-init"` mode to initialize the shared root CA and metadata atomically before the three Raft replicas boot (preventing a race condition where replicas overwrite each other's CA).

Start the 3 replicas in separate terminals (with unique gRPC, Raft, Metrics, Dashboard, and Spring ports when sharing localhost):

```powershell
$PEERS = "cp-1=127.0.0.1:51052,cp-2=127.0.0.1:51053,cp-3=127.0.0.1:51054"

# Terminal 1 (cp-1)
java -DROLE=server -DRAFT_ENABLED=true -DRAFT_NODE_ID=cp-1 -DRAFT_PORT=51052 `
     -DGRPC_PORT=50051 -DMETRICS_PORT=9091 -DDASHBOARD_PORT=8085 -DSERVER_PORT=8081 `
     -DRAFT_ADVERTISED_ADDRESS=127.0.0.1:50051 -DRAFT_PEERS="$PEERS" `
     -DRAFT_DIR=.\raft_wal -DNEXTGEN_PKI_DIR=.\raft_pki -DSPRING_PROFILES_ACTIVE=dev `
     -DTLS_ENABLED=false -jar .\java-control-plane\target\control-plane-1.0-SNAPSHOT-all.jar

# Terminal 2 (cp-2) -> increment ports: 50052->NO (use 50061 for gRPC), 51053 Raft, 9092, 8086, 8082
# Terminal 3 (cp-3) -> increment ports: 50071 gRPC, 51054 Raft, 9093, 8087, 8083
```

**What this command does:** Starts Raft replica `cp-1` with embedded 3-node consensus (`RAFT_ENABLED=true`, `RAFT_NODE_ID=cp-1`). `RAFT_PEERS` lists all three peers' internal Raft ports (`51052–51054`), `RAFT_ADVERTISED_ADDRESS` publishes this replica's client gRPC address for leader redirects, `RAFT_DIR` stores CRC32 write-ahead logs (`log.wal`) and fsynced votes (`state.meta`), and the remaining `-D` flags assign unique local ports (`GRPC_PORT`, `METRICS_PORT`, `DASHBOARD_PORT`, `SERVER_PORT`).

Connect workers using comma-separated **`CONTROL_PLANE_ENDPOINTS`**:

```powershell
$env:ROLE = "agent"
$env:NODE_ID = "raft-worker-1"
$env:CONTROL_PLANE_ENDPOINTS = "127.0.0.1:50051,127.0.0.1:50061,127.0.0.1:50071"
$env:NODE_METRICS_PORT = "9191"
$env:TLS_ENABLED = "false"
java -jar .\java-control-plane\target\control-plane-1.0-SNAPSHOT-all.jar
```

**What this command does:** Connects worker `raft-worker-1` to the 3-node Raft cluster using a comma-separated candidate list (`CONTROL_PLANE_ENDPOINTS`). If a follower rejects the connection or the active leader dies, the worker automatically follows `NOT_LEADER` redirects and reconnects to the newly elected leader.

Killing the active leader triggers automatic election failover (~`916 ms` chaos benchmark mean); surviving followers step up, closed task channels receive `NOT_LEADER` redirects (`CloseLeaderLocalStreams`) and reconnect immediately to the new leader without manual intervention.

---

## 10. Mode 9 — Docker Compose Stacks (Standard, Raft HA & Enterprise Full Stack)

Three purpose-built Compose definitions live at the repository root:

| Command | File | Services Launched | Key Host Ports |
|---|---|---|---|
| `docker compose up -d --build` | [`docker-compose.yml`](docker-compose.yml) | Single `control-plane`, `predictor`, `prometheus` | gRPC `50051`, HTTP `8080`, JSON `8085`, Predictor `50052`/`9091`, Prom UI `9464` |
| `docker compose -f docker-compose.raft.yml up -d --build` | [`docker-compose.raft.yml`](docker-compose.raft.yml) | One-shot `pki-init`, 3× Raft replicas, `predictor`, `prometheus` | Replicas gRPC `50051`/`50061`/`50071`, JSON `8085`/`8086`/`8087`, Prom UI `9464` |
| `docker compose -f docker-compose.full-stack.yml up -d --build` | [`docker-compose.full-stack.yml`](docker-compose.full-stack.yml) | PostgreSQL `16` (`db`), `java-cp` (Flyway + Spring REST), `web-ui` (Next.js `16.5.1`) | Web UI `3000`, HTTP `8080`, gRPC `50051`, JSON `8085`, Metrics `9091`, DB `5432` |

To also launch Prometheus with the Full Stack file, pass `--profile monitoring`:

```bash
docker compose -f docker-compose.full-stack.yml --profile monitoring up -d --build
```

**What this command does:** Launches `docker-compose.full-stack.yml` with the optional `monitoring` profile enabled (`--profile monitoring`) so Prometheus starts alongside PostgreSQL 16, the Java Control Plane, and the Next.js Web UI; `-d` runs in the background and `--build` rebuilds images from source.

Simulating heterogeneous worker containers locally against a host server:

```bash
docker run -d --name worker-laptop --memory=512m --cpus=1 \
  -e ROLE=agent -e CONTROL_PLANE_HOST=host.docker.internal -e TLS_ENABLED=false \
  <built-java-cp-image>
```

**What this command does:** Starts a resource-capped simulated worker container (`--memory=512m` RAM, `--cpus=1` vCPU) named `worker-laptop` running detached (`-d`). It sets `ROLE=agent` and `TLS_ENABLED=false`, pointing at `host.docker.internal` (Docker's hostname for your host laptop) so you can test capacity-weighted scheduling across heterogeneous workers locally.

---

## 11. Port Reference & Operational Gotchas

### Port & Firewall Policy

| Port | Protocol | Direction | Service | Public Exposure Policy |
|---|---|---|---|---|
| `50051` | TCP / HTTP/2 | Inbound to Server | gRPC Core, Enrollment, TaskChannel & L4 Relay | **Only required public server port.** Never open on workers. |
| `8080` | TCP / HTTP | Inbound to Server | Spring Boot `3.5.16` REST `/api/v1/*`, STOMP `/ws` & Built-in UI | Private network / SSH tunnel / behind authenticating reverse proxy |
| `8085` | TCP / HTTP | Inbound to Server | Legacy `/api/nodes` + 302 redirect (returns `503` on Raft followers) | Private network / health scripts only |
| `3000` | TCP / HTTP | Inbound to Web UI | Next.js `16.5.1` Operator Web Dashboard | Operator portal |
| `50052` | TCP / HTTP/2 | Internal | Python Predictor gRPC (default Raft peer base port inside Compose) | Private bridge / loopback only |
| `9090` / `9091` / `9464` | TCP / HTTP | Internal | Prometheus metrics & Prometheus web console | Monitoring VPC / internal network only |

### Common Gotchas & Solutions

| Symptom | Root Cause & Verified Fix |
|---|---|
| **`ENROLLMENT_TOKEN` rejected (`UNAUTHENTICATED`)** | `NodeAgent` reads **`NEXTGEN_ENROLLMENT_TOKEN`** (never `ENROLLMENT_TOKEN`), and `ENROLLMENT_TOKENS` on the server lists *node IDs*—copy the secret printed by `🎫 Enrolment token for '<nodeId>': ...`. |
| **Worker fails on laptop restart when `TLS_ENABLED=true`** | Server restarted without persistent `${NEXTGEN_PKI_DIR}` volume, regenerating a new root CA. Mount `${NEXTGEN_PKI_DIR}` persistently and re-copy `ca.crt` if replaced. |
| **`Failed to delete ... control-plane-1.0-SNAPSHOT-all.jar`** on Windows | An active Java server or worker still holds the shaded JAR open. Stop background Java terminals before running `mvn clean`. |
| **`RELAY_ADVERTISED_HOST` container link failure** on Docker Desktop | When testing multi-worker containers on one host, set `RELAY_ADVERTISED_HOST=host.docker.internal` on the server so consumer containers dial out of their bridge cleanly. |
| **PowerShell backslash parse error** (`Missing argument in parameter list`) | Do not paste Bash `\` line continuations into PowerShell. Use separate `$env:VAR = "..."` lines or PowerShell backtick `` ` `` continuations. |
| **Port collision (`address already in use`)** between JAR & Compose | Override exposed ports inline: `GRPC_PORT=50061 HTTP_PORT=8081 DASHBOARD_PORT=8086 docker compose -f docker-compose.full-stack.yml up -d`. |
