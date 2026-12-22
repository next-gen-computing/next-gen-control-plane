# Contributing to Next-Gen Control Plane

Thank you for contributing to **Next-Gen Control Plane**! Every fix, benchmark reproduction, security improvement, and feature strengthens the cluster orchestrator.

---

> [!IMPORTANT]
> Reporting a security issue? Do **not** open a public issue or PR. Follow the private disclosure instructions in **[SECURITY.md](SECURITY.md#1-supported-versions--vulnerability-disclosure)**.

---

## Table of Contents

1. [Code of Conduct](#code-of-conduct)
2. [Getting Started](#getting-started)
3. [Development & Test Verification](#development--test-verification)
4. [Style & Correctness Guidelines](#style--correctness-guidelines)
5. [Commit Message Convention](#commit-message-convention)
6. [Pull Request Checklist](#pull-request-checklist)
7. [Recognition](#recognition)

---

## Code of Conduct

All project contributors commit to:
- Respectful, constructive technical code reviews focused on correctness and empirical evidence
- Honest telemetry and reproducible verification (no mocked claims presented as live behavior)
- Clear communication around limitations and scope cuts

---

## Getting Started

1. Fork the repository on GitHub and clone locally:
   ```bash
   git clone https://github.com/YOUR_USERNAME/next-gen-control-plane.git
   cd next-gen-control-plane
   ```
   **What this command does:** Downloads a local copy of your forked repository (`git clone`) and enters the project root directory (`cd`).
2. Install prerequisites (OpenJDK 21 LTS, Maven 3.9+, Python 3.11+, Node.js 20+ for `web-ui`) as detailed in **[DEVELOPMENT.md](DEVELOPMENT.md)**.
3. Create a dedicated feature or fix branch:
   ```bash
   git checkout -b fix/describe-change
   ```
   **What this command does:** Creates a new Git branch named `fix/describe-change` (`-b`) from the current commit and switches your working tree to it.

---

## Development & Test Verification

Run verification suites for all modules touched by your change (see **[DEVELOPMENT.md](DEVELOPMENT.md)** for full CI parity instructions):

```bash
# Java Multi-Module Build, Tests & Enforced JaCoCo Coverage Checks
mvn install

# Single module re-test (install parent + core first if modifying java-control-plane)
mvn -pl java-control-plane test
mvn -pl desktop-ui test
mvn -pl cli test

# Python Predictor Suite
cd python-predictor && pytest tests/ -v

# Web UI Lint & Security Audit
cd web-ui && npm run lint && npm audit
```

**What these commands do:**
- `mvn install` builds every Java module, runs all JUnit tests, enforces JaCoCo coverage gates, and installs JARs into `~/.m2`.
- `mvn -pl <module> test` runs only the unit/integration tests for that specified module (`-pl` = project list).
- `cd python-predictor && pytest tests/ -v` enters `python-predictor/` and executes all Python unit tests with verbose output (`-v`).
- `cd web-ui && npm run lint && npm audit` enters `web-ui/`, runs ESLint static checks (`npm run lint`), and checks dependencies for known vulnerabilities (`npm audit`). (Use `npm.cmd` on Windows PowerShell if `npm.ps1` is blocked.)

### Real Enforced JaCoCo Coverage Gates

CI fails automatically if a build drops below the configured thresholds:

| Module | Instruction Minimum | Branch Minimum | Exclusions |
|---|---:|---:|---|
| `java-control-plane` | **55%** (`0.55`) | **40%** (`0.40`) | Generated protobuf stubs & REST controllers (`api/**`) |
| `desktop-ui` | **30%** (`0.30`) | **14%** (`0.14`) | JavaFX UI views (`view/**`, `DesktopApp*`) |

---

## Style & Correctness Guidelines

<details>
<summary><b>Click to expand Java, Python, TypeScript & Telemetry Guidelines</b></summary>

### Java (`java-control-plane`, `desktop-ui`, `cli`)
- Target **Java 21** idioms (`record`, `var`, switch expressions), 4-space indentation, `<= 120` chars/line.
- Use **SLF4J** (`LoggerFactory`) — never commit `System.out.println()`.
- **No Fake Metrics:** Missing or unreadable telemetry must report unavailable (`cpu_available=false`), never `0.0` or `Math.random()`.
- **ConcurrentHashMap Discipline:** Mutate `NodeRecord` atomically via `compute` / `computeIfPresent`; never log, write metrics, or call external I/O inside a remapping lambda.
- Run real in-process gRPC / socket / file tests instead of mocking out the mechanism under test.

### Python (`python-predictor`, `benchmarks`)
- Target **Python 3.11+**, type hints on public APIs, PEP 8 formatting (`<= 100` chars), `logging` module (not `print` in services).
- Share `features.extract_features(...)` identically between offline training scripts and online gRPC serving.

### Next.js Dashboard (`web-ui`)
- TypeScript strictness, App Router conventions, clean `npm run lint` and `npm audit` (0 high/critical advisories).

</details>

---

## Commit Message Convention

This project does **not** use Conventional Commits (`feat:` / `fix:` / `docs:` prefixes). Write a **plain imperative subject naming the real change**, followed by a body explaining **why**—what failed, how it was observed, and what invariant holds now:

```text
Fix TaskExecutionService.shutdown() to actually wait for in-flight work

executor.shutdown() alone stops new submissions but doesn't block until an
already-running background history write finishes. Caught by a real,
reproducible test failure (a Windows DirectoryNotEmptyException from JUnit's
@TempDir cleanup racing an in-flight write) while re-running the full
desktop-ui suite — not a flaky test, a genuine shutdown-ordering bug.

Now uses the same bounded awaitTermination(5s) + shutdownNow() fallback
idiom DockerResourcesMonitoringService.stopMonitoring() already uses
elsewhere in this codebase.
```

---

## Pull Request Checklist

Using [`.github/pull_request_template.md`](.github/pull_request_template.md):

- [ ] Tests pass across all affected modules (`mvn install`, `pytest tests/ -v`, `npm run lint` & `npm audit`)
- [ ] Enforced JaCoCo coverage thresholds (`55%` core / `30%` UI) remain satisfied
- [ ] Security changes reviewed against [SECURITY.md](SECURITY.md) (no plaintext secrets/tokens logged; owner-only ACLs respected)
- [ ] Documentation & `[Unreleased]` in [`CHANGELOG.md`](CHANGELOG.md) reflect user-visible or API changes
- [ ] Imperative commit subjects & explanatory reasoning in commit bodies

---

## Recognition

Contributors are recognized in git commit history and [`CHANGELOG.md`](CHANGELOG.md) release entries (no separate `CONTRIBUTORS.md` is maintained).

---

*Maintained by Team Next-Gen*
