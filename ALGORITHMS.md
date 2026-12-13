<div align="center">

<img src="docs/assets/algorithms-3d-pipeline.svg" alt="Next-Gen Control Plane 3D Predictive Failover and Scheduling Pipeline" width="100%"/>

# Algorithms & Formal Models — Which, How, Why, What

*Authoritative reference for every algorithm active in the runtime: exact class locations, equations, design rationales against rejected alternatives, feature flags, and test/benchmark evidence.*

</div>

---

> [!NOTE]
> Every section names its exact Java or Python source file, states whether it runs **by default** or behind an explicit opt-in flag, and links its real verification tests and reproducible benchmarks ([`BENCHMARKS.md`](BENCHMARKS.md), [`docs/MEASUREMENT_NOTES.md`](docs/MEASUREMENT_NOTES.md)).

---

## Table of Contents

1. [Round-Robin Identity Cursor Scheduler](#1-round-robin-identity-cursor-scheduler)
2. [Heuristic Capacity-Aware Job Splitting (Hamilton-Hare)](#2-heuristic-capacity-aware-job-splitting-hamilton-hare)
3. [Deterministic Rule-Based Risk Scoring (Layer 1)](#3-deterministic-rule-based-risk-scoring-layer-1)
4. [Proactive Pre-Failure Migration & Task Fencing](#4-proactive-pre-failure-migration--task-fencing)
5. [XGBoost Failure-Risk Classifier & Circuit Breaker (Layer 2)](#5-xgboost-failure-risk-classifier--circuit-breaker-layer-2)
6. [PyTorch LSTM Sequential Load Forecasting](#6-pytorch-lstm-sequential-load-forecasting)
7. [Embedded Raft Consensus & Figure-8 Commit Safety](#7-embedded-raft-consensus--figure-8-commit-safety)
8. [Distributed Docker Compose Node-Level Exclusivity](#8-distributed-docker-compose-node-level-exclusivity)
9. [Accept-Time Load-Balanced L4 Replica Relay](#9-accept-time-load-balanced-l4-replica-relay)
10. [Confirmed Cancellation & Sequential Rolling Update / Rollback](#10-confirmed-cancellation--sequential-rolling-update--rollback)
11. [Activation Summary Matrix](#11-activation-summary-matrix)

---

## 1. Round-Robin Identity Cursor Scheduler

- **Where:** [`RoundRobinScheduler.java`](java-control-plane/src/main/java/com/nextgen/controlplane/RoundRobinScheduler.java)
- **What:** Picks target nodes for single-task placement and failure replacements fairly without starvation or double-assignment during concurrent arrivals or cluster churn.
- **Why Naive Modulo (`counter.getAndIncrement() % size`) Was Rejected:**
  1. `ConcurrentHashMap.values()` order shifts unpredictably across table resizes.
  2. Changing denominator `size` when nodes join/die breaks modular alignment, starving tail nodes while double-loading earlier indices.
  3. Signed `Integer.MIN_VALUE` overflow makes `Math.abs(...) % size` negative, throwing `IndexOutOfBoundsException`.
- **How:** Binary search over snapshot lists sorted ascending by `nodeId` using a lock-free `AtomicReference<String>` cursor (`cursor.compareAndSet(previous, pick.id)` retry loop):

```text
select(candidates sorted ascending by nodeId):
  loop:
    previous := cursor.get()
    pick := first node in candidates with node.id > previous (wrap to candidates[0])
    if cursor.compareAndSet(previous, pick.id):
      return pick
```

- **Status & Evidence:** **Always on** (fallback under capacity scoring and replacement picker for `ProactiveMigrator`). Verified by `RoundRobinSchedulerTest` concurrent CAS stress assertions.

---

## 2. Heuristic Capacity-Aware Job Splitting (Hamilton-Hare)

- **Where:** [`HeuristicNodeCapacityScorer.java`](java-control-plane/src/main/java/com/nextgen/controlplane/capacity/HeuristicNodeCapacityScorer.java)
- **What:** Splits divisible parallel workloads across $N$ heterogeneous workers proportional to real-time available capacity rather than naive equal division.
- **How:**

$$\text{declared} = \text{cores} \cdot W_{\text{cpu}} + \text{RAM}_{\text{GB}} \cdot W_{\text{mem}}$$

$$\text{weight} = \max\Big(\text{MIN\_WEIGHT\_FLOOR},\; \text{declared} \times \text{headroom}_{\text{cpu}} \times \text{headroom}_{\text{mem}} \times \text{riskFactor}(\text{score})\Big)$$

$$\text{headroom}(\text{stale}, u) = \begin{cases} 0.5 & \text{if } \text{stale} \\ \text{clamp}(1 - u/100,\; 0.1,\; 1.0) & \text{otherwise} \end{cases}, \qquad \text{riskFactor}(r) = \text{clamp}(1 - 0.6r,\; 0.2,\; 1.0)$$

- **Defaults:** $W_{\text{cpu}} = 1.0$, $W_{\text{mem}} = 0.25$, $\text{HEADROOM\_FLOOR} = 0.1$, $\text{STALE\_HEADROOM\_FACTOR} = 0.5$, $\text{RISK\_PENALTY\_WEIGHT} = 0.6$, $\text{MIN\_RISK\_FACTOR} = 0.2$, $\text{MIN\_WEIGHT\_FLOOR} = 0.01$. Unreported capabilities default to `1` so fresh nodes participate fairly.
- **Exact-Sum Partitioning:** Applies the **Hamilton-Hare largest-remainder apportionment** so $\sum \text{subrange\_sizes} = \text{total\_size}$ with zero integer rounding drift and automatic rebalancing as live headroom dips across consecutive submissions.
- **Why Heuristic Now:** `JobOutcomeLogger` captures `(node_properties -> task_duration)` pairs to enable future learned duration models without delaying production heterogeneity today.
- **Status & Evidence:** **Always on** for initial job dispatch (reactive retries and migrations explicitly use round-robin). Proved by `HeuristicNodeCapacityScorerTest` and `SubmitJobIntegrationTest`.

---

## 3. Deterministic Rule-Based Risk Scoring (Layer 1)

- **Where:** [`RuleBasedRiskScorer.java`](java-control-plane/src/main/java/com/nextgen/controlplane/risk/RuleBasedRiskScorer.java)
- **What:** Zero-dependency synchronous health scorer running inside every **4-second** monitoring sweep—serves as the deterministic always-on engine and fallback circuit breaker for Layer 2 ML.
- **How:** Evaluates three independent hardware/network rules against `NodeHistory` samples (`+0.5` each, capped at `1.0`, `atRisk = riskScore >= 0.5`):

| Rule | Condition | Real Signal Used | Missing Data Behavior |
|---|---|---|---|
| **Low Battery** | On DC/battery power (`!onAcPower`) **AND** `batteryPercent < 15%` | OSHI battery sensor | Abstains when battery flag absent |
| **Rising RTT Trend** | Last 5 `previousRttSeconds` samples are **strictly increasing** | Agent's local RTT relayed 1 tick late (no clock-skew fabrication) | Abstains on missing ticks |
| **Memory Saturation** | Non-decreasing memory across window **AND** latest `>= 90%` | Agent physical RAM usage % | Abstains on stale memory |

- **Status & Evidence:** **Always on** default scorer and synchronous fallback under `MLRiskScorer`. Verified by `RuleBasedRiskScorerTest` (isolated rules, multi-rule clamping, and explicit abstention under telemetry gaps).

---

## 4. Proactive Pre-Failure Migration & Task Fencing

- **Where:** [`RiskMonitor.java`](java-control-plane/src/main/java/com/nextgen/controlplane/RiskMonitor.java), [`ProactiveMigrator.java`](java-control-plane/src/main/java/com/nextgen/controlplane/task/ProactiveMigrator.java), [`TaskRegistry.java`](java-control-plane/src/main/java/com/nextgen/controlplane/task/TaskRegistry.java)
- **What:** Migrates in-flight tasks **before** a degrading worker disconnects, while server-side ownership fencing prevents split-brain corruption if the evicted worker submits a late completion.
- **How:** `RiskMonitor` runs on a fixed **4-second** interval (`DEFAULT_CHECK_INTERVAL_MS = 4_000`) alongside `HeartbeatMonitor`:

```text
every 4_000 ms (when leader if Raft enabled), for each ALIVE node:
  assessment := RiskScorer.score(node, recentHistory)
  transition := nodeRegistry.updateRisk(node.id, assessment)   # atomic ConcurrentHashMap computeIfPresent
  if transition.risingEdge:                                    # FALSE -> TRUE transition ONLY
    ProactiveMigrator.migrateAwayFrom(node.id, reason)
    AlertNotifier?.notifyNodeAtRisk(node.id, score, reason)
```

- **Why Rising-Edge Gating Matters:** Firing solely on `false -> true` prevents thrashing healthy replacement nodes on subsequent 4-second ticks while the source node stays flagged.
- **Server-Side Fencing:** `ProactiveMigrator` picks a healthy peer via `RoundRobinScheduler`, issues best-effort `TaskCancel` to the old stream, calls `TaskRegistry.reassign` (bumping attempt count and restarting from original payload — checkpointing is intentionally out of scope), and stamps `assignedNodeId`. Every subsequent `markRunning` / `markCompleted` / `markFailed` compares the **authenticated gRPC stream identity** against `assignedNodeId`, dropping delayed completions from superseded nodes into `controlplane_stale_task_reports_total`.
- **FLP Theoretical Boundary:** Distinguishing slow from abruptly crashed nodes in bounded time is impossible in asynchronous systems (FLP impossibility); sudden power loss without pre-failure telemetry still relies on `HeartbeatMonitor` (`DEFAULT_TIMEOUT_MS = 6_000` / `DEFAULT_CHECK_INTERVAL_MS = 3_000`) as an essential backstop.
- **Status & Evidence:** **Always on.** Proved by `RiskMonitorTest`, `ProactiveMigrationIntegrationTest` (real in-process gRPC failover + fenced stale-report drop), and live telemetry verification (**~14 ms** single live loopback detection-to-mitigation trial; see [`docs/MEASUREMENT_NOTES.md`](docs/MEASUREMENT_NOTES.md) for single-trial scope limits and `4,058.79 ms` vs `340,719.74 ms` Kubernetes end-to-end comparison results in [`BENCHMARKS.md`](BENCHMARKS.md)).

---

## 5. XGBoost Failure-Risk Classifier & Circuit Breaker (Layer 2)

- **Where:** [`train_risk_model.py`](python-predictor/train_risk_model.py), [`features.py`](python-predictor/features.py), [`predictor_service.py`](python-predictor/predictor_service.py), [`MLRiskScorer.java`](java-control-plane/src/main/java/com/nextgen/controlplane/risk/MLRiskScorer.java)
- **Pipeline & Honesty Contract:**
  1. **Sources:** Disjoint JSONL streams — `risk_outcomes.jsonl` (`ALIVE -> SUSPECTED_DEAD` failure positives) and opt-in `risk_snapshots.jsonl` (`RISK_SNAPSHOT_LOGGING_ENABLED=true`, continuous positive/negative trajectory labels).
  2. **14 Engineered Features (`features.py`):** Shared identically across training and serving (`battery_percent`, `on_battery`, `rtt_rising`, `rtt_last_minus_first`, `memory_pressure`, `memory_percent`, `cpu_percent`, `history_length`, `cpu_mean`, `cpu_max`, `memory_mean`, `memory_max`, least-squares `rtt_slope`, `staleness_millis`). Tolerates `NaN` gaps naturally via `xgboost.Booster`.
  3. **Synchronous 500 ms Circuit Breaker:** When enabled (`ML_RISK_SCORER_ENABLED=true`), `MLRiskScorer` invokes `PredictorService.GetPrediction` (`port 50052`) with a strict **`500 ms` deadline**. If the service is unreachable, times out, or honestly returns `model_trained=false`, `MLRiskScorer` synchronously delegates back to Layer 1 `RuleBasedRiskScorer` without blocking the 4-second cycle or fabricating probabilities.
  4. **Regression-Guarded Auto-Retraining:** Opt-in `auto_retrain.py` (`AUTO_RETRAIN_ENABLED=true`) promotes candidate models only if validation accuracy does not regress beyond tolerance against the live booster.
- **Evaluation Protocol Clarification (Important):**
  - Checked-in [`python-predictor/model/risk_model.json`](python-predictor/model/risk_model.json) records **`35,000`** Alibaba training examples with **73.69%** train / **73.40%** validation accuracy under an example-level split.
  - Strict **machine-held-out** group evaluation over the full **300,000**-row Alibaba PAI trace via [`benchmark_alibaba_trace.py`](python-predictor/benchmark_alibaba_trace.py) (329 held-out machines, 55,364 rows, 200 bootstrap resamples) measures **0.6632 ROC-AUC** (`95% CI [0.6513, 0.6758]`), **0.6263 PR-AUC**, **61.77% accuracy** (vs `51.46%` majority baseline), Brier `0.2296`, and `0.0178` 10-bin ECE on cloud *workload exit* labels. Physical edge-host degradation (battery/thermal/RTT disconnect) is evaluated separately in `benchmarks/risk_classification_benchmark.py`.

---

## 6. PyTorch LSTM Sequential Load Forecasting

- **Where:** [`load_forecast_model.py`](python-predictor/load_forecast_model.py), [`load_forecast_store.py`](python-predictor/load_forecast_store.py), [`MLRiskScorer.java`](java-control-plane/src/main/java/com/nextgen/controlplane/risk/MLRiskScorer.java)
- **What:** Forecasts continuous `(cpu_percent, memory_percent)` utilization 5 minutes ahead (`horizon=300s`) directly from raw 5-feature temporal sequences (`[cpu, mem, battery, on_ac_power, previous_rtt]`) that tabular tree aggregation collapses away.
- **How:** Single-layer `torch.nn.LSTM(input_size=5, hidden_size=H, num_layers=1, batch_first=True)` + linear head (`LoadForecastStore` hot-reloads by mtime). When `predicted_memory_percent >= 90%`, `MLRiskScorer` adds a bounded additive risk bump (`+0.15`) to compose with—never overwrite—the primary classifier score. (Sequences shorter than `--sequence-length 10` drop cleanly without artificial padding.)
- **Status & Evidence:** Opt-in (`RISK_SNAPSHOT_LOGGING_ENABLED=true` + trained `.pt` weights). Evaluated in `tests/test_load_forecast_model.py` and [`load_forecast_benchmark.py`](benchmarks/load_forecast_benchmark.py) (**3.942%** CPU RMSE = `-47.8%` error vs `7.554%` persistence; **1.857%** RAM RMSE = `-27.8%` vs `2.571%`).

---

## 7. Embedded Raft Consensus & Figure-8 Commit Safety

- **Where:** [`com.nextgen.controlplane.raft`](java-control-plane/src/main/java/com/nextgen/controlplane/raft/)
- **What:** 3-replica embedded consensus ensuring single-leader linearizability across node registrations, tasks/jobs, and enrollment tokens with zero external coordination clusters.
- **Five Critical Invariants Enforced:**
  1. **Vote Fsync Before Send:** `state.meta` (`currentTerm`, `votedFor`) is fsynced before any `RequestVote` response leaves the JVM (`RaftDurabilityTest`).
  2. **Grant-Only Election Timer Reset:** Election deadlines reset strictly when granting a vote or hearing a valid leader—never on rejected stale votes.
  3. **Conflict-Only Truncation:** Truncates follower tails solely on real term mismatches, never because a delayed `AppendEntries` is shorter.
  4. **Figure-8 Prior-Term Commit Guard (§5.4.2):** `RaftNode.maybeAdvanceCommitIndex` commits index $N$ only when a majority holds it **AND `log.termAt(N) == currentTerm`**, paired with an immediate leader-election no-op entry.
  5. **Quorum Lease Step-Down:** A partitioned leader unable to reach a majority within one election timeout steps down cleanly instead of serving stale reads indefinitely.
- **Determinism via `ApplyClock`:** All replicated timestamp writes execute through `ApplyClock` (returning proposed log timestamps inside `apply()` and wall-clock time outside) so replicas produce byte-identical registry state.
- **Status & Evidence:** Opt-in (`RAFT_ENABLED=true`, `docker-compose.raft.yml`). Proved by `RaftSafetyInvariantTest`, `ReplicatedControlPlaneIntegrationTest`, `RaftConsensusServiceImplTest`, and 25/25 partition chaos runs (**916.10 ms** mean failover, **0 split-brain**, `benchmarks/raft_partition_benchmark.py`). Local JDK 26.0.1 Maven sample (`RaftElectionTimingBenchmarkTest`, 20 trials) additionally measured **1,065.3 ms** cold-start election mean / **1,103.0 ms** failover mean.

---

## 8. Distributed Docker Compose Node-Level Exclusivity

- **Where:** `JobCoordinator.submitDockerComposeJob` (`java-control-plane/src/main/java/com/nextgen/controlplane/job/`)
- **Rule:** Candidate eligibility filters strictly to `alive AND capabilities.dockerAvailable AND taskRegistry.tasksOnNode(nodeId).noneMatch(t -> t.kind == DOCKER_COMPOSE_SERVICE)`.
- **Effect:** Concurrent Compose projects land on disjoint sets of idle Docker-capable hosts rather than serializing globally, while `replicas: N` spreads automatically across $N$ separate nodes before capacity scoring ranks weights (§2). Verified by `JobCoordinatorTest` & `SubmitJobIntegrationTest`.

---

## 9. Accept-Time Load-Balanced L4 Replica Relay

- **Where:** [`PortRelayManager.java`](java-control-plane/src/main/java/com/nextgen/controlplane/task/PortRelayManager.java)
- **Rule:** Replicas open outbound `TunnelPort` streams and register into a `CopyOnWriteArrayList` backend pool per reserved relay port. Incoming consumer TCP connections are pinned once **at accept time** via lock-free round-robin rotation (`CopyOnWriteArrayList` + cursor). Detaching one failed backend drains only its streams while keeping healthy replicas serving without interruption. Verified by `PortRelayManagerTest` & live 2-replica relay validation.

---

## 10. Confirmed Cancellation & Sequential Rolling Update / Rollback

- **Where:** `JobCoordinator.updateJob`, `TaskDispatcher.cancelAndAwaitConfirmation`
- **Mechanism:** `nx update` swaps changed multi-replica services **strictly one replica at a time**: issues `TaskCancel` and polls `TaskRegistry` for confirmed terminal teardown (`cancelAndAwaitConfirmation`), launches the new container, and gates advancing until live `healthcheck:` (or `RUNNING` readiness) clears—guaranteeing at most 1 unavailable replica simultaneously. `nx rollback` reconstructs depth-1 superseded specs directly from stored job payloads. Currently scoped intentionally to direct (non-Raft) deployments.

---

## 11. Activation Summary Matrix

| Algorithm | Runtime Mode | Activation / Opt-In Env Flag |
|---|---|---|
| Identity Cursor Round-Robin | Default (`Always On`) | Built-in |
| Hamilton-Hare Capacity Splitting | Default (`Initial Job Split`) | Built-in |
| Rule-Based Risk Scoring (Layer 1) | Default (`Circuit-Breaker Floor`) | Built-in |
| 4s `RiskMonitor` + `ProactiveMigrator` + Fencing | Default (`Always On`) | Built-in (`4_000 ms` sweep) |
| Node-Level Docker Exclusivity | Default (`Docker Jobs`) | Built-in |
| Accept-Time L4 Replica Relay | Automatic (`replicas > 1`) | Built-in (`PortRelayManager`) |
| Rolling Update & Depth-1 Rollback | Default (Non-Raft path) | Built-in (`nx update` / `nx rollback`) |
| XGBoost 14-Feature Classification (Layer 2) | **Opt-In** | `ML_RISK_SCORER_ENABLED=true` + trained booster |
| Candidate-Guarded Auto-Retrain | **Opt-In** | `AUTO_RETRAIN_ENABLED=true` |
| PyTorch LSTM 5-Min Forecasting | **Opt-In** | `RISK_SNAPSHOT_LOGGING_ENABLED=true` + trained `.pt` |
| 3-Replica Embedded Raft Consensus | **Opt-In** | `RAFT_ENABLED=true` (`docker-compose.raft.yml`) |
