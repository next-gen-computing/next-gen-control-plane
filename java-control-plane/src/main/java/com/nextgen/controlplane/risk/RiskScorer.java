package com.nextgen.controlplane.risk;

import com.nextgen.controlplane.NodeHistory;
import com.nextgen.controlplane.NodeRecord;

import java.util.List;

/**
 * Failure-risk scoring interface ({@link RiskMonitor}'s pluggable risk-assessment seam).
 *
 * <p>The Next-Gen Control Plane implements a <b>dual-layer risk architecture</b> separating
 * deterministic in-process heuristics from optional learned ML inference:
 *
 * <pre>
 *   ┌────────────────────────────────────────────────────────────────────────────┐
 *   │  LAYER 1 — RuleBasedRiskScorer  (in-process Java, default active scorer)  │
 *   │  Deterministic heuristics on live telemetry, zero external dependencies.  │
 *   │  Rules: battery &lt; 15% on DC, strictly rising RTT (5 samples), mem ≥ 90%. │
 *   │  Weight 0.5 per triggered rule; threshold ≥ 0.5 → atRisk = true.          │
 *   ├────────────────────────────────────────────────────────────────────────────┤
 *   │  LAYER 2 — MLRiskScorer  (gRPC client to python-predictor :50052, opt-in) │
 *   │  Enabled via ML_RISK_SCORER_ENABLED=true. Calls PredictorService via      │
 *   │  gRPC with a 500 ms deadline (XGBoost 14-feature classifier + optional     │
 *   │  LSTM memory-forecast bump). On model_trained=false, timeout, or error,   │
 *   │  synchronously delegates to Layer 1 RuleBasedRiskScorer as circuit-breaker│
 *   └────────────────────────────────────────────────────────────────────────────┘
 * </pre>
 *
 * <p><b>Why two layers?</b> Layer 1 provides deterministic, real-time protection within every
 * 4-second monitoring cycle with zero external dependencies. Layer 2 ({@code MLRiskScorer} +
 * {@code python-predictor/}) adds learned XGBoost classification and sequential LSTM load
 * forecasting over gRPC, while guaranteeing instant fallback to Layer 1 whenever ML is disabled,
 * untrained, or unavailable.
 *
 * <p><b>Reviewer note (IEEE submission):</b> Checked-in {@code python-predictor/model/risk_model.json}
 * reports 73.40% validation accuracy (73.69% train) across 35,000 example-split Alibaba rows, whereas
 * the strict machine-held-out protocol across 300,000 rows in
 * {@code python-predictor/benchmark_alibaba_trace.py} reports 0.6632 ROC-AUC / 61.77% accuracy on
 * workload outcomes. Neither figure applies to Layer 1 {@link RuleBasedRiskScorer}, which is
 * deterministic and evaluated separately on host degradation telemetry in
 * {@code benchmarks/risk_classification_benchmark.py}. See {@code docs/MEASUREMENT_NOTES.md}.
 */
public interface RiskScorer {

    /**
     * @param node          the node's current registry record (status, identity — NOT history).
     * @param recentHistory this node's recent {@code NodeHistory} samples, oldest first. May be empty
     *                      for a node that has never heartbeated with the new signal fields, or has
     *                      no history yet.
     */
    RiskAssessment score(NodeRecord node, List<NodeHistory.Sample> recentHistory);

    /**
     * @param riskScore a value in {@code [0, 1]}; higher means more likely to fail soon.
     * @param atRisk    whether this assessment crosses the scorer's own threshold for action.
     * @param reasons   human-readable explanations, for logging and (Stage E) training-data capture —
     *                  never empty when {@code atRisk} is true.
     */
    record RiskAssessment(double riskScore, boolean atRisk, List<String> reasons) {
    }
}
