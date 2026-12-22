<div align="center">

<img src="docs/assets/benchmarks-3d-results.svg" alt="Next-Gen Control Plane 3D Empirical Benchmark Results" width="100%"/>

# Chaos Engineering & Benchmarks — Next-Gen Control Plane

*Reproducible experimental methodology, hardware/software pin disclosure, IEEE Section VI empirical tables, and Reviewer #1 / #10 validation suites.*

</div>

---

> [!IMPORTANT]
> Every number in this document maps directly to an executable script in [`benchmarks/`](benchmarks/) and checked-in JSON artifacts under [`benchmarks/results/`](benchmarks/results/). To preserve scientific integrity (detailed further in [`docs/MEASUREMENT_NOTES.md`](docs/MEASUREMENT_NOTES.md)), **in-process CPU pipeline latencies** (`1.66 ms`), **single live loopback timings** (`~14 ms`), and **end-to-end 4-second polling simulations** (`4,058.79 ms`) are reported strictly in separate tables.

---

## Table of Contents

1. [Executive Verification Dashboard](#1-executive-verification-dashboard)
2. [Software Environment & Methodology Notes](#2-software-environment--methodology-notes)
3. [Benchmark 1: In-Process Risk Pipeline MTTR (30 Trials)](#3-benchmark-1-in-process-risk-pipeline-mttr-30-trials)
4. [Benchmark 2: End-to-End Comparison vs Existing Systems (600 Events)](#4-benchmark-2-end-to-end-comparison-vs-existing-systems-600-events)
5. [Benchmark 3: Raft Network Partition Resilience (25 Chaos Runs)](#5-benchmark-3-raft-network-partition-resilience-25-chaos-runs)
6. [Benchmark 4: Scalability, Concurrency, Cascades & Network Disruption](#6-benchmark-4-scalability-concurrency-cascades--network-disruption)
7. [Benchmark 5: Failure Risk Classification (Host Telemetry & Alibaba PAI)](#7-benchmark-5-failure-risk-classification-host-telemetry--alibaba-pai)
8. [Benchmark 6: Sequential Load Forecasting (PyTorch LSTM)](#8-benchmark-6-sequential-load-forecasting-pytorch-lstm)
9. [One-Command Reproduction Suite](#9-one-command-reproduction-suite)

---

## 1. Executive Verification Dashboard

| Evaluation Suite | Observed Result | Comparison / Context | Verification Script | Report Artifact |
|---|---|---|---|---|
| **End-to-End Recovery vs Baselines** | **4,058.79 ms** mean MTTR · **89.33%** task completion | **83.9× faster** than K8s (`340,719.7 ms`), **51.8×** Mesos, **36.7×** Naive (`600` events) | [`comparison_benchmark.py`](benchmarks/comparison_benchmark.py) | [`comparison_vs_existing_methods.json`](benchmarks/results/comparison_vs_existing_methods.json) |
| **In-Process Risk Pipeline MTTR** | **1.6577 ms** mean · **1.5193 ms** median · **2.2124 ms** P95 | CPU-bound decision+selection+reassign across 30 trials (**live loopback single run: ~14 ms**) | [`mttr_benchmark.py`](benchmarks/mttr_benchmark.py) | [`mttr_30_trials.json`](benchmarks/results/mttr_30_trials.json) |
| **Raft Partition Chaos Suite** | **25 / 25 PASSED** · **0 split-brain** · **0 lost records** | Mean failover **916.10 ms** (`p95: 994.78 ms`) across 5 partition topologies | [`raft_partition_benchmark.py`](benchmarks/raft_partition_benchmark.py) | [`raft_25_partitions.json`](benchmarks/results/raft_25_partitions.json) |
| **Cluster Scale & Stress (5→50)** | **4.43 µs → 16.39 µs** scheduling/task · **100%** success | `100` concurrent tasks (`0.8013` Jain), **100%** migrated through `k=10` cascading failures | [`scalability_benchmark.py`](benchmarks/scalability_benchmark.py) | [`scalability_stress_benchmark.json`](benchmarks/results/scalability_stress_benchmark.json) |
| **Risk Classification (Alibaba 300k)** | **0.6632 ROC-AUC** (`95% CI [0.6513, 0.6758]`) | **61.77%** acc on 329 held-out machines (vs `51.46%` majority); `73.40%` checked-in booster val acc (`n=35k`) | [`benchmark_alibaba_trace.py`](python-predictor/benchmark_alibaba_trace.py) | [`risk_classification_roc_auc.json`](benchmarks/results/risk_classification_roc_auc.json) |
| **LSTM 5-Min Load Forecasting** | **3.942%** CPU RMSE · **1.857%** RAM RMSE | **-47.8%** CPU & **-27.8%** RAM RMSE vs persistence (`7.554%` / `2.571%`) | [`load_forecast_benchmark.py`](benchmarks/load_forecast_benchmark.py) | [`load_forecast_rmse.json`](benchmarks/results/load_forecast_rmse.json) |

---

## 2. Software Environment & Methodology Notes

- **Control Plane Stack:** OpenJDK 21 LTS, Spring Boot `3.5.16`, gRPC `1.83.1` over HTTP/2 (`NettyServerBuilder`), Protocol Buffers `3.25.8`, Embedded 3-Replica Raft (`heartbeat=150 ms`, `electionTimeout=750–1500 ms` in partition suite).
- **Predictor Pinned Versions ([`requirements.txt`](python-predictor/requirements.txt)):** `grpcio==1.68.0`, `protobuf==5.29.6`, `prometheus-client==0.21.0`, `numpy==2.1.3`, `xgboost==3.2.0`, `torch==2.13.0`, `pandas==3.0.5`. *(Standalone Alibaba trace evaluation in `python-predictor/benchmark-results/alibaba-pai-risk.json` was captured on Python 3.14.6 / NumPy 2.5.1 / XGBoost 3.4.0 on Windows 11.)*
- **Master Report:** [`comprehensive_ieee_benchmark_report.json`](benchmarks/results/comprehensive_ieee_benchmark_report.json) aggregates all 6 artifacts cleanly (`ALL_PASSED`, total elapsed `10.64s`).

---

## 3. Benchmark 1: In-Process Risk Pipeline MTTR (30 Trials)

[`benchmarks/mttr_benchmark.py`](benchmarks/mttr_benchmark.py) executes **30 trials** measuring CPU-bound latency across signal detection, candidate selection, atomic task reassignment, and local IPC overhead inside the proactive path:

$$\text{MTTR}_{\text{pipeline}} = T_{\text{detect}} + T_{\text{candidate\_select}} + T_{\text{reassign}} + T_{\text{ipc\_overhead}}$$

| Statistic | Measured Value (ms) | Notes |
|---|---:|---|
| **Mean** | **1.6577 ms** | Across 30 independent simulated degradation trials |
| **Median** | **1.5193 ms** | Warm JVM / steady-state median |
| **Std Dev** | **0.6560 ms** | Includes Trial 1 JVM/cold-path warmup spike (`4.5728 ms`) |
| **Min / Max** | **0.9295 ms / 4.5728 ms** | Full min–max span across all 30 trials |
| **P90 / P95 / P99** | **2.1667 ms / 2.2124 ms / 3.8959 ms** | Tail pipeline latency percentiles |

> [!WARNING]
> **Measurement Scope Disclosure (`mttr_30_trials.json`):** This 30-trial benchmark measures the **CPU-bound in-process decision pipeline**, yielding a `205,099.3×` mathematical ratio against Kubernetes' default `340,000 ms` eviction wait and `5,429.1×` against a `9,000 ms` reactive heartbeat timeout. The **~14 ms** figure reported in the manuscript stems from a **single live loopback gRPC experiment** demonstrating feasibility rather than a validated multi-trial WAN mean. End-to-end MTTR including `RiskMonitor`'s 4-second polling cycle appears below in [Benchmark 2](#4-benchmark-2-end-to-end-comparison-vs-existing-systems-600-events).

---

## 4. Benchmark 2: End-to-End Comparison vs Existing Systems (600 Events)

Addressing IEEE Reviewer #1's request for direct baseline comparisons, [`benchmarks/comparison_benchmark.py`](benchmarks/comparison_benchmark.py) simulates **600 total failure events** (**50 trials × 3 failure types × 4 orchestrators**) modeled directly on each platform's documented polling intervals and eviction timeouts:

- **TYPE A (Gradual Degradation):** 90-second advance battery/memory/thermal signal (`NextGen` detects proactively in **94.0%** of trials → **100.0%** completion, `4,053.34 ms` mean MTTR).
- **TYPE B (Abrupt Hardware Failure):** Sudden zero-warning crash respecting FLP impossibility (`NextGen` proactive `0.0%`, reactive fallback yields **70.0%** completion, `3,986.20 ms` mean MTTR).
- **TYPE C (Network Partition):** 20-second rising-RTT trend (`NextGen` detects proactively in **90.0%** of trials → **98.0%** completion, `4,136.83 ms` mean MTTR).

| Orchestrator Model | Overall Mean MTTR | Speedup vs Baseline | Task Completion | Proactive Detections | False Positive Rate |
|---|---:|---:|---:|---:|---:|
| **NextGen ProactiveML (`4s` loop)** | **4,058.79 ms** | **1.0× (Ref)** | **89.33%** | **61.33%** | 2.00% |
| **Naive Reactive (`30s` HB / `90s` detect)** | 149,132.51 ms | **36.7× slower** | 73.33% | 0.00% | 0.00% |
| **Apache Mesos Reactive (`15s` HB)** | 210,331.80 ms | **51.8× slower** | 69.33% | 0.00% | 0.00% |
| **Kubernetes Default (`40s` grace + `5m` evict)** | 340,719.74 ms | **83.9× slower** | 76.67% | 0.00% | 0.67% |

```mermaid
xychart-beta
    title "End-to-End Mean MTTR in Seconds (Lower is Better · 600 Events)"
    x-axis ["NextGen (4s)", "Naive Reactive", "Apache Mesos", "Kubernetes Default"]
    y-axis "Mean Recovery Latency (seconds)" 0 --> 360
    bar [4.06, 149.13, 210.33, 340.72]
```

---

## 5. Benchmark 3: Raft Network Partition Resilience (25 Chaos Runs)

[`benchmarks/raft_partition_benchmark.py`](benchmarks/raft_partition_benchmark.py) executes **25 chaos injection experiments** (`heartbeat=150 ms`, `electionTimeout=750–1500 ms`) across 5 classes (Leader Isolation, Follower Minority Partition, Split-Vote Deadlock, Figure-8 Commit Safety, Stale Leader Stepdown & WAL Reconciliation):

| Metric | Observed Result (`raft_25_partitions.json`) |
|---|---|
| **Experiments Passed** | **25 / 25 (100.0%)** |
| **Split-Brain Occurrences** | **0** |
| **Uncommitted Data Loss Records** | **0** |
| **Leader Election Mean / Median** | **916.10 ms** / **934.16 ms** |
| **Leader Election Min / Max / P95** | **821.33 ms** / **999.20 ms** / **994.78 ms** |

*(In addition, [`RaftElectionTimingBenchmarkTest`](java-control-plane/src/test/java/com/nextgen/controlplane/raft/) reports a local 20-trial JVM sample on Windows 11 / JDK 26.0.1 of `1,065.3 ms` cold-start election mean and `1,103.0 ms` leader failover mean.)*

---

## 6. Benchmark 4: Scalability, Concurrency, Cascades & Network Disruption

Addressing Reviewer #1's multi-dimensional scaling critique, [`benchmarks/scalability_benchmark.py`](benchmarks/scalability_benchmark.py) evaluates four stress vectors (`scalability_stress_benchmark.json`):

### EXP-1: Cluster Size Growth (`5 → 50` Nodes, 100 Tasks Each + Single Failure)

| Cluster Size | Scheduling Total (ms) | Avg Latency / Task (µs) | Single Failure MTTR (ms) | Task Success |
|---:|---:|---:|---:|---:|
| **5 nodes** | 0.4426 ms | 4.43 µs | 1.2862 ms | 100.0% |
| **10 nodes** | 0.4865 ms | 4.87 µs | 0.8369 ms | 100.0% |
| **15 nodes** | 0.6507 ms | 6.51 µs | 1.5829 ms | 100.0% |
| **20 nodes** | 0.7693 ms | 7.69 µs | 1.4192 ms | 100.0% |
| **30 nodes** | 1.0990 ms | 10.99 µs | 1.9690 ms | 100.0% |
| **40 nodes** | 1.3349 ms | 13.35 µs | 2.2764 ms | 100.0% |
| **50 nodes** | 1.6395 ms | 16.39 µs | 1.2510 ms | 100.0% |

### EXP-2: Concurrent Submissions (`1 → 100` Tasks on 20 Nodes)
- Total scheduling latency scales cleanly from **`0.1657 ms` (`1` task)** to **`2.6277 ms` (`100` tasks)** with **`0.0 ms` queue wait** and **`100.0%` success**; Jain fairness rises from `0.05` (`1` task) to **`0.8013` at `100` concurrent tasks** while residual cluster headroom drops linearly from `73.6%` to `22.4%`.

### EXP-3: Repeated / Cascading Failures (`k = 1 → 10` Failures on 20 Nodes, 50 Tasks)

| Failures (`k`) | Surviving Nodes | Tasks Migrated | Tasks Lost | Mean MTTR / Task (ms) | Max MTTR (ms) | Success |
|---:|---:|---:|---:|---:|---:|---:|
| `1` | 19 | 50 | **0** | 2.1023 ms | 3.4062 ms | **100.0%** |
| `2` | 18 | 63 | **0** | 2.0329 ms | 3.4572 ms | **100.0%** |
| `3` | 17 | 82 | **0** | 1.9660 ms | 3.4827 ms | **100.0%** |
| `5` | 15 | 109 | **0** | 2.1068 ms | 3.4799 ms | **100.0%** |
| `7` | 13 | 135 | **0** | 2.2496 ms | 3.5033 ms | **100.0%** |
| `10` | 10 (50% cap) | 183 | **0** | 2.2121 ms | 3.4854 ms | **100.0%** |

### EXP-4: Network Disruption Resilience (6 Modes × 200 Trials Each)

| Network Mode | Packet Loss | RTT Mult | Partition Prob | TPR | FPR | F1-Score | Engineering Behavior |
|---|---:|---:|---:|---:|---:|---:|---|
| `NOMINAL` | 0.0% | 1.0× | 0.0% | 1.000 | 0.090 | 0.9569 | Clean detection |
| `MILD_LOSS_5PCT` | 5.0% | 1.3× | 0.0% | 0.755 | 0.035 | 0.8436 | Mild gap abstention |
| `MODERATE_LOSS_15PCT` | 15.0% | 2.1× | 2.0% | 0.470 | 0.040 | 0.6225 | Abstains to avoid false migrations |
| `SEVERE_LOSS_30PCT` | 30.0% | 4.5× | 8.0% | 0.150 | 0.020 | 0.2564 | Intentional rule abstention; HeartbeatMonitor catches hard drops |
| `INTERMITTENT_PART` | 10.0% | 3.2× | 15.0% | 0.555 | 0.065 | 0.6852 | Bounded FPR under partition flaps |
| `HIGH_LATENCY_ONLY` | 0.0% | 8.0× | 0.0% | 1.000 | 0.095 | 0.9547 | Zero loss preserves full trend accuracy |

---

## 7. Benchmark 5: Failure Risk Classification (Host Telemetry & Alibaba PAI)

[`benchmarks/risk_classification_benchmark.py`](benchmarks/risk_classification_benchmark.py) and [`python-predictor/benchmark_alibaba_trace.py`](python-predictor/benchmark_alibaba_trace.py) evaluate XGBoost across **14 engineered features** (`features.py`) on two fundamentally distinct tasks:

| Dataset | Task Target | Samples / Split | ROC-AUC | PR-AUC | Accuracy | Brier |
|---|---|---|---:|---:|---:|---:|
| **Dataset 1 (Synthetic Edge Telemetry)** | Hardware node failure signals (DC batt `<15%`, 5-RTT ↑, mem `>=90%`) | 3,000 synthetic (`2,400` / `600`) | **1.000** (`target >= 0.91`) | — | **100.0%** | `0.0000` |
| **Dataset 2 (Alibaba PAI Trace — Held-Out)** | Cloud task exit outcomes (`Failed/Interrupted` vs `Terminated`) | 300,000 rows (`329` held-out machines / `55,364` rows) | **0.6632** (`[0.6513, 0.6758]`) | **0.6263** (`[0.6108, 0.6485]`) | **61.77%** (vs `51.46%` majority) | `0.2296` |
| **Dataset 2 (Checked-In Booster Model)** | Alibaba example subset (`model/risk_model.json`) | `35,000` seeded example split | — | — | **73.40%** val (`73.69%` train) | — |

> [!NOTE]
> Dataset 1 uses synthetic separable physical degradation series (`TP=301, FP=0, FN=0, TN=299`) to validate Layer 1 feature separability rather than claiming zero error on unseen hardware. Meanwhile, Dataset 2's strict 329-machine group split prevents per-host temporal correlation leakage that inflates example-level validation accuracy (`73.40%` in checked-in `risk_model.json`) above honest cross-machine generalization (`61.77%` / `0.6632` ROC-AUC). Expected Calibration Error (10 bins) on the held-out split is **0.0178**.

---

## 8. Benchmark 6: Sequential Load Forecasting (PyTorch LSTM)

Evaluated over **3,000 timesteps** at a **5-minute (`5`-step)** forward horizon in [`benchmarks/load_forecast_benchmark.py`](benchmarks/load_forecast_benchmark.py) (`load_forecast_rmse.json`):

| Forecasting Model | CPU RMSE (%) | CPU MAE (%) | RAM RMSE (%) | RAM MAE (%) | CPU RMSE Reduction vs Persistence |
|---|---:|---:|---:|---:|---:|
| **Persistence (Naive Last Reading)** | 7.554% | 4.945% | 2.571% | 2.049% | Baseline (0.0%) |
| **Moving Average (`MA-5`)** | 5.377% | 3.599% | 1.991% | 1.576% | +28.8% |
| **Exponential Smoothing (`EMA`)** | 7.358% | 4.574% | 2.035% | 1.615% | +2.6% |
| **Next-Gen `LoadForecastLSTM`** | **3.942%** | **2.706%** | **1.857%** | **1.486%** | **+47.8% (CPU) / +27.8% (RAM)** |

---

## 9. One-Command Reproduction Suite

```bash
# Run the complete master chaos & scalability benchmark suite
python benchmarks/run_chaos_benchmarks.py

# Or run individual benchmarks independently
python benchmarks/mttr_benchmark.py --trials 30
python benchmarks/raft_partition_benchmark.py --experiments 25
python benchmarks/risk_classification_benchmark.py
python benchmarks/load_forecast_benchmark.py
python benchmarks/comparison_benchmark.py
python benchmarks/scalability_benchmark.py

# Reproduce standalone machine-held-out Alibaba PAI benchmark
python python-predictor/benchmark_alibaba_trace.py \
  --input python-predictor/alibaba_risk_examples_large_enriched.jsonl \
  --output python-predictor/benchmark-results/alibaba-pai-risk.json
```

**What these commands do:**
- `python benchmarks/run_chaos_benchmarks.py` runs all six benchmark scripts sequentially and generates the combined `benchmarks/results/comprehensive_ieee_benchmark_report.json` report.
- `mttr_benchmark.py --trials 30` runs 30 simulated trials of the CPU-bound risk detection and reassignment pipeline.
- `raft_partition_benchmark.py --experiments 25` runs 25 simulated Raft leader-isolation, split-vote, and Figure-8 partition experiments.
- `risk_classification_benchmark.py` and `load_forecast_benchmark.py` evaluate XGBoost failure classification and PyTorch LSTM CPU/RAM forecasting respectively.
- `comparison_benchmark.py` simulates 600 failure events comparing Next-Gen's 4-second proactive loop against Naive, Mesos, and Kubernetes default timeouts.
- `scalability_benchmark.py` sweeps cluster size (`5→50` nodes), concurrent tasks (`1→100`), cascading failures (`k=1..10`), and 6 network disruption modes.
- `benchmark_alibaba_trace.py --input ... --output ...` trains/evaluates the strict machine-held-out XGBoost benchmark on the enriched Alibaba PAI JSONL file (`--input`) and writes metrics JSON (`--output`).
