# Measurement Notes & Classifier Architecture Clarification

> **IEEE Submission Reference (Reviewers #1 & #10).**  
> This document clarifies the exact architectural separation between the deterministic rule-based scorer (Layer 1) and the learned ML predictor (Layer 2), reconciles classifier evaluation metrics across validation protocols, and states the statistical boundary of the ~14 ms loopback experiment.

---

## 1. Dual-Layer Risk Architecture — Clarification

The predictive fault-tolerance subsystem consists of **two distinct, composable layers** with strict separation of concerns ([`RiskScorer.java`](../java-control-plane/src/main/java/com/nextgen/controlplane/risk/RiskScorer.java)):

### Layer 1 — Deterministic Heuristic Scorer (`RuleBasedRiskScorer`)

| Property | Value |
|---|---|
| **Location** | [`RuleBasedRiskScorer.java`](../java-control-plane/src/main/java/com/nextgen/controlplane/risk/RuleBasedRiskScorer.java) |
| **Runtime** | Java 21, in-process synchronous execution inside `RiskMonitor`'s **4-second** sweep (`DEFAULT_CHECK_INTERVAL_MS = 4_000`) |
| **Rules** | Battery `< 15%` while on battery power; `5` strictly increasing `previousRttSeconds` samples; non-decreasing memory `>= 90%` (`+0.5` each; `atRisk = score >= 0.5`) |
| **Missing Data Behavior** | **Abstains** per rule on missing/stale samples — never substitutes `0.0` |
| **Dependencies** | None (`0` external calls) |
| **Role** | Default always-on engine and **circuit-breaker fallback** whenever Layer 2 ML is disabled, untrained, or unreachable |

Layer 1 is deterministic logic—ML accuracy metrics (such as `73.40%` validation accuracy or `0.6632` ROC-AUC) **do not apply** to `RuleBasedRiskScorer`.

### Layer 2 — Learned ML Predictor (`MLRiskScorer` → `python-predictor` gRPC `:50052`)

| Property | Value |
|---|---|
| **Locations** | [`MLRiskScorer.java`](../java-control-plane/src/main/java/com/nextgen/controlplane/risk/MLRiskScorer.java), [`predictor_service.py`](../python-predictor/predictor_service.py), [`train_risk_model.py`](../python-predictor/train_risk_model.py) |
| **Transport** | Synchronous **gRPC** call (`PredictorService.GetPrediction` on `:50052`) with a bounded **`500 ms` deadline** (`DEFAULT_PREDICTOR_DEADLINE_MS = 500`), opt-in via `ML_RISK_SCORER_ENABLED=true` |
| **Models** | XGBoost 14-feature binary risk classifier (`features.py`) + optional PyTorch LSTM 5-minute memory forecaster (`+0.15` bounded bump when `predicted_memory_percent >= 90%`) |
| **Training Data** | Alibaba PAI cluster trace (`alibaba_risk_examples_large_enriched.jsonl`) — `300,000` samples across `1,644` distinct machines |
| **Honesty / Fallback Guarantee** | If `model_trained=false`, RPC error occurs, or the `500 ms` deadline expires, `MLRiskScorer` **immediately delegates synchronously to Layer 1 `RuleBasedRiskScorer`** |

```text
RiskMonitor (4_000 ms cycle)
  │
  ├─► [ML_RISK_SCORER_ENABLED=false (default)]
  │       └─► Layer 1 RuleBasedRiskScorer (in-process Java, µs latency)
  │
  └─► [ML_RISK_SCORER_ENABLED=true (opt-in)]
          └─► Layer 2 MLRiskScorer ──(gRPC :50052, 500 ms deadline)──► Python XGBoost + LSTM
                  │
                  └─► timeout / error / model_trained=false ──► synchronous fallback to Layer 1
```

---

## 2. Classifier Evaluation Metrics (Reconciled Across Protocols)

[`benchmarks/risk_classification_benchmark.py`](../benchmarks/risk_classification_benchmark.py) and [`python-predictor/benchmark_alibaba_trace.py`](../python-predictor/benchmark_alibaba_trace.py) write verified results to [`benchmarks/results/risk_classification_roc_auc.json`](../benchmarks/results/risk_classification_roc_auc.json):

### Dataset 1 — Synthetic Physical Host Degradation Telemetry

3,000 synthetic telemetry sequences (`2,400` train / `600` test across the 14 features in `features.py`) validating Layer 1's physical battery/RTT/memory degradation signatures:

| Metric | Measured Output | Notes |
|---|---|---|
| **ROC-AUC** | **1.000** | Exceeds `0.91` paper benchmark target (`achieves_paper_target_0_91: true`) |
| **Precision / Recall / F1 / Accuracy** | **1.000** | `TP=301, FP=0, FN=0, TN=299`, Brier `0.000` (cleanly separable synthetic data) |

> [!NOTE]
> Because Dataset 1 is synthetically generated telemetry reflecting crisp degradation thresholds, it validates pipeline convergence and signal discriminability rather than claiming `1.0` accuracy on noisy production hardware. Network-loss robustness (5%–30% packet loss and partitions) is evaluated separately in [`scalability_benchmark.py`](../benchmarks/scalability_benchmark.py).

### Dataset 2 — Alibaba PAI Cluster Trace (`300,000` Rows, `1,644` Machines)

Two evaluation protocols exist in the repository and must not be conflated:

| Metric | Example-Level Split (`model/risk_model.json`, `n=35,000`) | Strict 329-Machine Held-Out Split (`benchmark_alibaba_trace.py`, `300k` rows) |
|---|---:|---:|
| **Validation Accuracy** | **73.40%** (`73.69%` train) | **61.77%** (vs `51.46%` majority baseline) |
| **ROC-AUC** | — | **0.6632** (`95% CI [0.6513, 0.6758]`) |
| **Average Precision (PR-AUC)** | — | **0.6263** (`95% CI [0.6108, 0.6485]`) |
| **Precision / Recall / F1 (@0.5)** | — | `0.6177` / `0.5573` / `0.5859` |
| **Brier Score / 10-Bin ECE** | — | `0.2296` / `0.0178` |
| **Leakage Control** | Random example-level split | Complete machine ID group exclusion (`329` machines, `55,364` rows, 200 bootstrap resamples) |

> **Scientific interpretation:** Alibaba PAI trace labels capture container/task exit failures (`Failed/Interrupted` vs `Terminated`) rather than physical machine disconnects or battery depletion, explaining the moderate `0.6632` ROC-AUC on cloud workload telemetry alongside well-calibrated probabilities (`ECE = 0.0178`).

---

## 3. Detection-to-Mitigation Latency — Scope & Limitations

> [!WARNING]
> The **~14 ms** detection-to-mitigation figure cited in the paper stems from a **single live end-to-end loopback experiment**. It demonstrates sub-second feasibility rather than a multi-trial statistical mean over WAN topologies.

### What Each Measurement Actually Captures

1. **Single Live Loopback Observation (`~14 ms`):** Real loopback `NodeAgent` gRPC connection driven past the `>= 90%` memory threshold; `RiskMonitor` raised `atRisk`, `ProactiveMigrator` reassigned over loopback gRPC, and server fencing dropped late stale reports. Network RTT was loopback-only and trial count $n = 1$.
2. **30-Trial CPU-Bound Pipeline Benchmark ([`benchmarks/mttr_benchmark.py`](../benchmarks/mttr_benchmark.py)):** Measures in-process CPU detection, candidate selection, reassignment, and simulated local IPC overhead across 30 trials without physical network RTT:
   - **Mean:** `1.6577 ms` · **Median:** `1.5193 ms` · **Std Dev:** `0.6560 ms`
   - **Min / Max:** `0.9295 ms` / `4.5728 ms` · **P90 / P95 / P99:** `2.1667 ms` / `2.2124 ms` / `3.8959 ms`
3. **End-to-End 4s Polling Simulation ([`benchmarks/comparison_benchmark.py`](../benchmarks/comparison_benchmark.py)):** Includes `RiskMonitor`'s 4-second discovery cadence across 600 failure events: **`4,058.79 ms` mean MTTR** (`89.33%` completion) vs **`340,719.74 ms`** for Kubernetes defaults (**`83.9×` speedup**).

### Recommended Manuscript Phrasing

> *"In a single live loopback experiment, detection-to-mitigation latency from `atRisk` rising-edge trigger to task reassignment measured approximately 14 ms, demonstrating sub-second actuation feasibility once degradation is detected. Across 30 repeated trials of the CPU-bound risk-and-reassignment pipeline mean latency was 1.66 ms (P95 2.21 ms), while end-to-end 4-second polling simulations across 600 failure events reduced mean MTTR from 340.7 s (Kubernetes defaults) to 4.06 s (83.9× faster). Repeated multi-trial WAN hardware experiments remain planned future work."*
