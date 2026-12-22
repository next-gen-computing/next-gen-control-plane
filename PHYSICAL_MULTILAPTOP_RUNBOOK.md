# Physical Multi-Laptop Verification Runbook — Next-Gen Control Plane

This runbook walks you through verifying **Next-Gen Control Plane** across **three physical laptops** (plus an optional mobile hotspot / separate network test) and **simultaneous Web UI + Desktop UI** operation.

> **Important Honesty Note:** Automated single-host tests and local simulations cannot substitute for physical Wi-Fi, NAT, hotspot, and multi-laptop hardware testing. Run every checklist item below and record the actual observed outputs before claiming physical multi-laptop verification.

---

## 1. Recommended Physical Topology

```
   ┌──────────────────────────────────────────────────────────────┐
   │  LAPTOP 1 — MAIN SERVER  (e.g., 10.119.18.67)                │
   │  • Java Control Plane   (:50051 gRPC, :8080 Web/REST/WS,     │
   │                          :8085 legacy API, :9090 metrics)    │
   │  • Next.js Web UI       (:3000)                              │
   │  • Python AI Predictor  (:50052 gRPC, :9091 metrics) [OPT]   │
   │  • PostgreSQL 16        (Docker full-stack) OR H2 (JAR mode) │
   └──────────────────────────────────────────────────────────────┘
               ▲                          ▲                 ▲
               │ Outbound gRPC :50051     │ Outbound :50051 │ REST/gRPC
               │ (0 inbound ports)        │ (0 inbound)     │
   ┌───────────┴──────────┐   ┌───────────┴──────────┐   ┌──┴──────────────────┐
   │ LAPTOP 2 — WORKER 1  │   │ LAPTOP 3 — WORKER 2  │   │ OPERATOR            │
   │ Same LAN / Wi-Fi     │   │ Mobile Hotspot /     │   │ • Browser :3000     │
   │ ROLE=agent           │   │ Separate Internet    │   │ • Browser :8080     │
   │                      │   │ ROLE=agent           │   │ • JavaFX Desktop UI │
   └──────────────────────┘   └──────────────────────┘   └─────────────────────┘
```

*(Only **Laptop 1** needs reachable inbound ports on the LAN/public address. **Laptop 2 and Laptop 3 require ZERO open inbound ports.**)*

---

## 2. Step 1 — Build All Artifacts on Laptop 1 (Once)

From the repo root (`next-gen-control-plane/`):

```powershell
# 1. Install parent POM & build control-plane (needed by desktop-ui and cli)
mvn.cmd install -N -q
mvn.cmd package -pl java-control-plane -DskipTests

# 2. Build Desktop UI & CLI shaded JARs
mvn.cmd package -pl desktop-ui,cli -DskipTests

# 3. Verify Web UI production build
cd web-ui
npm ci
npm run build
cd ..
```

Copy `java-control-plane\target\control-plane-1.0-SNAPSHOT-all.jar` (and `desktop-ui\target\desktop-ui-1.0-SNAPSHOT.jar` if using Desktop UI) to Laptop 2 and Laptop 3. (Both need Java 21 installed: `java -version`.)

---

## 3. Step 2 — Find Laptop 1's Real LAN IP & Open Windows Firewall

On **Laptop 1** (PowerShell):

```powershell
ipconfig | Select-String "IPv4"
```

Pick the **Wi-Fi / Ethernet LAN IP** (e.g., `10.119.18.67`). **Ignore** virtual adapter IPs such as `172.17.x.x`, `172.24.x.x`, or `192.168.56.x` (Docker/WSL/Hyper-V/VirtualBox).

Run PowerShell **as Administrator** on Laptop 1 to allow inbound LAN access to the Control Plane & Web UI:

```powershell
New-NetFirewallRule -DisplayName "NextGen-gRPC-50051" -Direction Inbound -Protocol TCP -LocalPort 50051 -Action Allow
New-NetFirewallRule -DisplayName "NextGen-Web-8080"  -Direction Inbound -Protocol TCP -LocalPort 8080  -Action Allow
New-NetFirewallRule -DisplayName "NextGen-UI-3000"   -Direction Inbound -Protocol TCP -LocalPort 3000  -Action Allow
```

*(Laptop 2 and Laptop 3 need **NO** firewall rules at all!)*

---

## 4. Step 3 — Start Laptop 1 (Choose Mode A: Docker Full-Stack OR Mode B: Direct JAR)

### Mode A — Clean Docker Full-Stack (PostgreSQL 16 + Predictor + Control Plane + Web UI)

On **Laptop 1**:

```powershell
# Optional: enable Layer-2 ML predictor and/or TLS
$env:ML_RISK_SCORER_ENABLED = "true"
$env:TLS_ENABLED = "false"
$env:TLS_SAN_HOSTS = "10.119.18.67,localhost,127.0.0.1"

docker compose -f docker-compose.full-stack.yml up --build -d
docker compose -f docker-compose.full-stack.yml ps
```

Check health:
- Control Plane metrics: `http://127.0.0.1:9090/metrics`
- Predictor metrics: `http://127.0.0.1:9091/metrics`
- Embedded console: `http://10.119.18.67:8080/dashboard`
- Next.js Web UI: `http://10.119.18.67:3000` *(automatically talks to `http://10.119.18.67:8080` — no rebuild needed!)*

Optional Prometheus monitoring:
```powershell
docker compose -f docker-compose.full-stack.yml --profile monitoring up -d
# Open http://127.0.0.1:9464/targets — verify control-plane and predictor are UP
```

### Mode B — Direct JAR Mode (Fastest for College Exhibition / No Docker Needed)

**Terminal 1 — Optional Python AI Predictor (Laptop 1):**
```powershell
cd python-predictor
python predictor_service.py
```

**Terminal 2 — Control Plane (Laptop 1):**
```powershell
$env:ROLE = "server"
$env:TLS_ENABLED = "false"
$env:ML_RISK_SCORER_ENABLED = "true"   # set "false" to test rules-only
$env:PREDICTOR_HOST = "127.0.0.1"
$env:PREDICTOR_PORT = "50052"
$env:TLS_SAN_HOSTS = "10.119.18.67,localhost,127.0.0.1"
$env:ENROLLMENT_TOKENS = "laptop2-worker,laptop3-worker"
java -jar java-control-plane\target\control-plane-1.0-SNAPSHOT-all.jar
```

*(Note: when `TLS_ENABLED=true`, distribute the public `ca.crt` from `%USERPROFILE%\.nextgen\pki\ca.crt` to Laptop 2/3, set `NEXTGEN_CA_CERT` path, and copy each single-use token printed once at server startup.)*

---

## 5. Step 4 — Connect Laptop 2 (Same LAN) & Laptop 3 (Mobile Hotspot)

On **Laptop 2** (PowerShell, **replace `10.119.18.67` with Laptop 1's real IP**):

```powershell
$env:ROLE = "agent"
$env:NODE_ID = "laptop-2"
$env:CONTROL_PLANE_HOST = "10.119.18.67"
$env:CONTROL_PLANE_PORT = "50051"
$env:TLS_ENABLED = "false"
# Optional: override advertised IP if Laptop 2 also has WSL/Docker virtual adapters
# $env:NODE_IP = "<laptop-2-wifi-ip>"
java -jar control-plane-1.0-SNAPSHOT-all.jar
```

On **Laptop 3** (connected to a **mobile hotspot / separate network**):
- First confirm reachability to Laptop 1's public/hotspot-routable IP (if both are on different private Wi-Fi routers with no public IP/tunnel, place Laptop 1 on the mobile hotspot too OR expose port `50051` via a router port-forward/VM/relay — note that **two laptops behind two separate private NATs cannot reach each other without at least one reachable server address**).
```powershell
$env:ROLE = "agent"
$env:NODE_ID = "laptop-3"
$env:CONTROL_PLANE_HOST = "<LAPTOP1-REACHABLE-IP>"
$env:CONTROL_PLANE_PORT = "50051"
$env:TLS_ENABLED = "false"
java -jar control-plane-1.0-SNAPSHOT-all.jar
```

---

## 6. Step 5 — Run Simultaneous Operator UIs

1. **Web UI (Next.js):** `http://10.119.18.67:3000` (check `/`, `/nodes`, `/submit`, `/tasks`, `/jobs`, `/audit`).
2. **Embedded Console:** `http://10.119.18.67:8080/dashboard` (and `/prime`, `/workloads`, `/nodes`, `/scanner`, `/logs`).
3. **JavaFX Desktop UI (connect to running server — do NOT click "Launch Server" if Laptop 1 is already running `:50051`/`:8080`!):**
   ```powershell
   java -jar desktop-ui\target\desktop-ui-1.0-SNAPSHOT.jar
   ```
   Choose **Connect to existing Control Plane** → `10.119.18.67:50051`.

---

## 7. Step 6 — Mandatory Verification Checklist (Record Actual Outputs)

| # | Test Scenario | Steps | Expected Result | Actual Result (Fill In) |
|---|---|---|---|---|
| 1 | **Multi-laptop connectivity** | Connect Laptop 2 + Laptop 3 outbound | Both show `ALIVE` on `:3000/nodes`, `:8080/nodes`, and Desktop UI with real CPU/RAM/Battery & non-virtual IPs | `[ ] PASS  IPs: ____` |
| 2 | **Capacity-aware prime split** | Submit `PRIME_COUNT_RANGE [2..1,000,000)` on `/prime` or `/submit` | Exact answer **`78,498`**; stronger laptop receives larger range share | `[ ] PASS  Count: ____` |
| 3 | **Custom workload execution** | Submit a CSV/folder job on `/submit` | Executes on chosen worker(s); returns stdout/stderr cleanly; empty subset rejected | `[ ] PASS` |
| 4 | **Proactive migration / failover** | Kill or disconnect Laptop 2 mid-task (or unplug battery / throttle RTT) | Task migrates or retries to Laptop 3; job still finishes; stale replies rejected | `[ ] PASS  MTTR: ____ ms` |
| 5 | **AI predictor outage fallback** | Stop `python-predictor` (`Ctrl+C` or `docker compose stop predictor`) | Control Plane stays UP, trips circuit breaker after 3 failures, falls back to Layer-1 rules; recovers when restarted | `[ ] PASS` |
| 6 | **Simultaneous Desktop + Web UI** | Keep `:3000`, `:8080`, and Desktop App open during a job | Zero port collisions, zero UI freeze, consistent node/task counts across all three | `[ ] PASS` |
| 7 | **Separate network / hotspot reconnect** | Toggle Wi-Fi off 10s on Laptop 3, turn back on | Agent reconnects via backoff (`1s → 30s`) without restarting Laptop 1 | `[ ] PASS` |
| 8 | **Clean Docker stack rebuild** | `docker compose -f docker-compose.full-stack.yml down -v` then `up --build -d` | `db`, `predictor`, `control-plane`, `web-ui` all reach `healthy`/`running`; Flyway migrates Postgres cleanly | `[ ] PASS` |
| 9 | **Graceful shutdown** | `Ctrl+C` on server & agents (or `docker compose stop`) | Predictor catches `SIGTERM`, server flushes snapshot, closes ports cleanly | `[ ] PASS` |
