# Developer & Contributor Guide — Next-Gen Control Plane

Build architecture, local compilation, multi-module test verification, JaCoCo quality gates, GitHub Actions CI parity, and engineering standards for **Next-Gen Control Plane**.

> [!TIP]
> Looking for step-by-step instructions to **launch clusters, workers, mTLS, Raft HA, Desktop/Web UIs, Python Predictor, or Docker Compose stacks**? See **[DEPLOYMENT.md](DEPLOYMENT.md)**—operator runtime commands live there so development and deployment docs stay strictly separated without duplication.

---

## 1. Development Scope vs. Deployment Scope

| Concern | Covered in [`DEVELOPMENT.md`](DEVELOPMENT.md) | Covered in [`DEPLOYMENT.md`](DEPLOYMENT.md) |
|---|---|---|
| **Primary Audience** | Contributors, maintainers, CI verification | Cluster operators, evaluators, end users |
| **Core Tasks** | Building from source, Protobuf codegen, unit/integration testing, JaCoCo gates, PR standards | Running every runtime mode (Single Laptop, LAN mTLS, WAN CGNAT, `nx` CLI, Desktop UI, Web UI, Python ML, Raft HA, Docker) |
| **Database & Security Mode** | Automated JUnit/Pytest harnesses (in-memory H2, in-process gRPC, loopback sockets) | Real multi-host PKI bootstrap, CA distribution, token minting, PostgreSQL + Flyway, firewalls |

---

## 2. Prerequisites & Toolchain Matrix

| Tool | Minimum Version | Purpose | Verify |
|---|---|---|---|
| **Java JDK** | **21 LTS** | `java-control-plane`, `desktop-ui`, `cli` | `java -version` |
| **Apache Maven** | **3.9+** | Multi-module JVM reactor, `protobuf-maven-plugin`, Shade & JaCoCo `0.8.15` | `mvn -version` |
| **Node.js & npm** | **20+** | Next.js `16.5.1` Web Dashboard (`web-ui/`) lint, audit & builds | `node -v && npm -v` |
| **Python** | **3.11+** | Predictor service (`xgboost`, `torch`), pytest (`84` tests) & benchmark scripts | `python --version` |
| **Docker & Compose** | **24+ / v2+** | Integration smoke tests & Compose workload testing | `docker compose version` |

---

## 3. Building From Source

> [!IMPORTANT]
> **Working Directory Rule:** Always invoke Maven from the repository root (`next-gen-control-plane/` containing parent `pom.xml`) so downstream modules (`desktop-ui`, `cli`) resolve `com.nextgen:control-plane` consistently.

```bash
# Build parent, generate Protobuf/gRPC stubs, compile all 3 Java modules & build shaded fat JARs
mvn clean install -DskipTests
```

**What this command does:** Removes old `target/` directories (`clean`), compiles the parent reactor and all three JVM modules (`java-control-plane`, `desktop-ui`, `cli`), generates Java Protobuf/gRPC classes from `proto/control_plane.proto`, builds runnable shaded fat JARs, installs them into your local `~/.m2` repository (`install`), and skips tests (`-DskipTests`) for speed.

### Build Outputs

| Module | Artifact Produced | Entry Point / Notes |
|---|---|---|
| `pom.xml` | Parent reactor & BOM pins | Spring Boot `3.5.16`, Jackson `2.23.0`, gRPC `1.83.1`, Protobuf `3.25.8` |
| `java-control-plane` | `java-control-plane/target/control-plane-1.0-SNAPSHOT-all.jar` | Shaded runnable JAR (`Main`: `server`, `agent`, `pki-init`); unclassified JAR is core library for `desktop-ui`/`cli` |
| `desktop-ui` | `desktop-ui/target/desktop-ui-1.0-SNAPSHOT.jar` | Shaded JavaFX `21.0.2` WebView JAR (`Launcher` wraps `DesktopApp` so `java -jar` avoids module-path errors) |
| `cli` | `cli/target/nextgen-cli-1.0-SNAPSHOT.jar` | Shaded `nx` CLI (`com.nextgen.cli.Cli`) |

> [!NOTE]
> **Maven Toolchain Profile (`-Puse-toolchain`):** Standard builds compile directly against your active `JAVA_HOME` JDK 21 with **no** `~/.m2/toolchains.xml` required. Only copy `desktop-ui/toolchains.xml.sample` to `~/.m2/toolchains.xml` and pass `-Puse-toolchain` if your default system `JAVA_HOME` points to a different JDK version.

### Regenerating Python Protobuf Stubs

If you edit [`proto/control_plane.proto`](proto/control_plane.proto), regenerate Python gRPC bindings under `python-predictor/` (Java stubs regenerate automatically during `mvn compile`):

```bash
cd python-predictor
python -m grpc_tools.protoc -I../proto --python_out=. --grpc_python_out=. ../proto/control_plane.proto
```

**What this command does:** Moves into `python-predictor/` and runs the gRPC Python compiler (`grpc_tools.protoc`) to regenerate Python message classes (`--python_out=.`) and gRPC client/server stubs (`--grpc_python_out=.`) from `../proto/control_plane.proto` using `../proto` as the import root (`-I../proto`).

---

## 4. Test Suites & End-to-End Verification

### Full Multi-Module Suite

```bash
# 1. All Java unit/integration suites + JaCoCo enforcement across reactor
mvn install

# 2. Or isolate single modules (install parent & core library first when modifying java-control-plane)
mvn -N install -q
mvn -pl java-control-plane test
mvn -pl desktop-ui test
mvn -pl cli test

# 3. Python Predictor & Alibaba benchmark tests (84 tests)
cd python-predictor
pip install -r requirements.txt pytest
pytest tests/ -v

# 4. Next.js Web UI static checks & supply-chain audit (0 vulnerabilities)
cd ../web-ui
npm install
npm run lint
npm audit
```

**What these commands do:**
- `mvn install` compiles all Java modules, executes every unit/integration test suite, verifies JaCoCo minimum coverage thresholds, and installs built JARs locally.
- `mvn -N install -q` installs only the root parent POM (`-N` = non-recursive) quietly (`-q`) so single-module commands like `mvn -pl <module> test` (`-pl` = project list) resolve shared dependency versions without rebuilding the entire reactor.
- `pip install -r requirements.txt pytest` installs pinned ML/gRPC dependencies plus `pytest`; `pytest tests/ -v` executes the Python predictor test suite with verbose per-test output (`-v`).
- `npm install` installs the locked Node.js packages in `web-ui/`, `npm run lint` runs ESLint checks across TypeScript/React code, and `npm audit` checks installed packages against known npm security advisories. (On Windows PowerShell, use `npm.cmd` if `npm.ps1` is blocked by ExecutionPolicy.)

### Integration & Chaos Harnesses

```bash
# Containerized server smoke test against docker-compose.yml
docker compose up --build -d
python scripts/integration-test.py
docker compose down

# End-to-end cluster functional validation (expects running server + agents)
python scripts/e2e-test.py --server 127.0.0.1:50051

# Reproducible benchmark & chaos suite (outputs JSON artifacts under benchmarks/results/)
python benchmarks/run_chaos_benchmarks.py
```

**What these commands do:**
- `docker compose up --build -d` rebuilds and starts the default `docker-compose.yml` stack in the background; `python scripts/integration-test.py` runs live HTTP/gRPC smoke checks against those containers; `docker compose down` stops and removes the temporary containers and network afterward.
- `python scripts/e2e-test.py --server 127.0.0.1:50051` runs end-to-end distributed job/task validation against an already running Control Plane server and connected worker agents at `127.0.0.1:50051`.
- `python benchmarks/run_chaos_benchmarks.py` runs all six reproducible chaos/performance benchmark scripts and writes updated JSON reports into `benchmarks/results/`.

---

## 5. Enforced JaCoCo Coverage Gates & CI Parity

Both JVM core modules fail the Maven build automatically (`jacoco:check`) if coverage regresses below these minimums:

| Module | Instruction Min | Branch Min | Deliberate Exclusions | Config File |
|---|---:|---:|---|---|
| `java-control-plane` | **55%** (`0.55`) | **40%** (`0.40`) | Generated `com/nextgen/proto/**`, Spring REST controllers (`com/nextgen/controlplane/api/**`) | [`java-control-plane/pom.xml`](java-control-plane/pom.xml) |
| `desktop-ui` | **30%** (`0.30`) | **14%** (`0.14`) | JavaFX toolkit views requiring live display (`view/**`, `DesktopApp*`) | [`desktop-ui/pom.xml`](desktop-ui/pom.xml) |

Generated HTML reports are written to `<module>/target/site/jacoco/index.html`.

### GitHub Actions CI Pipeline ([`.github/workflows/ci.yml`](.github/workflows/ci.yml))

```mermaid
flowchart LR
    J1["build-java<br/>install parent + core -> mvn test<br/>upload JaCoCo report"] --> J2["build-desktop-and-cli<br/>xvfb-run desktop-ui test + cli test"]
    J3["build-python<br/>CPU torch index -> protoc -> pytest tests/"]
    J4["integration-test<br/>docker compose up -> scripts/integration-test.py"]
    J5["code-quality<br/>placeholder & secret scan"]
```

---

## 6. Repository Codebase Map

```text
next-gen-control-plane/
├── pom.xml                       # Root parent POM (Java 21, Spring Boot 3.5.16, Jackson 2.23.0 BOM, JaCoCo 0.8.15)
├── proto/control_plane.proto     # Shared gRPC contract across Server, Agent, CLI, Desktop UI, and Predictor
├── java-control-plane/           # Server, NodeAgent, embedded Raft, Hamilton-Hare & Risk engines, EC P-256 PKI
├── desktop-ui/                   # JavaFX 21 WebView desktop client, LocalUiServer (SSE), PBKDF2 accounts
├── cli/                          # 'nx' distributed Compose & fleet CLI (Cli.java, ComposeFileParser.java)
├── web-ui/                       # Next.js 16.5.1 + React 19.3 + Tailwind v4 web dashboard
├── python-predictor/             # gRPC :50052 service (14-feature XGBoost + PyTorch LSTM + AutoRetrainer)
├── benchmarks/                   # 6 chaos/comparison/scalability benchmark scripts & benchmarks/results/*.json
├── examples/                     # Minimal Compose workload (examples/hello-cluster/docker-compose.yml)
├── scripts/                      # integration-test.py, e2e-test.py, operational helpers
├── deploy/                       # Prometheus configs (prometheus.yml, prometheus.raft.yml)
├── docs/                         # 3D vector SVGs under docs/assets/ & MEASUREMENT_NOTES.md
├── SECURITY.md, DEPLOYMENT.md, ARCHITECTURE.md, ALGORITHMS.md, BENCHMARKS.md, CONTRIBUTING.md, CHANGELOG.md
└── docker-compose*.yml           # Standard, 3-Replica Raft HA & Enterprise Full-Stack definitions
```

---

## 7. Engineering, Telemetry & Commit Standards

- **Java 21 (`java-control-plane/`, `desktop-ui/`, `cli/`):**
  - Prefer `var`, immutable `record`s, and switch expressions; 4-space indent, `<= 120` chars/line; use SLF4J loggers (`LoggerFactory`) — never `System.out.println` in production packages.
  - Guard shared registry mutations through `ConcurrentHashMap.compute` / `computeIfPresent` with zero I/O, metrics, or logging inside the remapping lambda ([`ARCHITECTURE.md`](ARCHITECTURE.md#7-data-integrity--concurrency-invariants)).
  - **Honest Telemetry Rule:** Unreadable CPU or memory telemetry must set `cpu_available=false` (`null` in JSON APIs) — never synthesize `0.0` or random values. Wait: `NodeController` must use `LinkedHashMap` (not `Map.of(...)`) whenever optional numeric fields like `avgCpu` or `avgMemory` can be `null`.
- **Python 3.11+ (`python-predictor/`, `benchmarks/`):** Type hints on service boundaries, `logging` module instead of bare `print` inside long-running services, PEP 8 (`<= 100` chars), and shared [`features.py`](python-predictor/features.py) feature extraction across training and online gRPC inference.
- **Commit Messages:** Write **plain imperative subjects naming the real change** with a body explaining *why* — do **not** add `feat:` / `fix:` Conventional Commit prefixes ([`CONTRIBUTING.md`](CONTRIBUTING.md#commit-message-convention)).
- **Configuration Truth:** Canonical environment variables live in [`README.md`](README.md#-configuration-reference); exact operator commands live in [`DEPLOYMENT.md`](DEPLOYMENT.md).
