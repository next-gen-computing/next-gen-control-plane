package com.nextgen.controlplane.risk;

import com.nextgen.controlplane.NodeHistory;
import com.nextgen.controlplane.NodeRecord;

import java.util.List;

/**
 * <b>Layer 1 — Deterministic Heuristic Risk Scorer (Rule-Based).</b>
 *
 * <p>This interface represents the <em>first</em> of two distinct failure-prediction layers in the
 * Next-Gen Control Plane's predictive fault-tolerance pipeline:
 *
 * <pre>
 *   ┌─────────────────────────────────────────────────────────────────────────┐
 *   │  LAYER 1  —  RuleBasedRiskScorer  (this interface / in-process Java)   │
 *   │  Deterministic heuristics on live telemetry, zero-latency, no ML.      │
 *   │  Rules: battery &lt; 15%, RTT monotonically rising (5 samples),           │
 *   │          memory ≥ 90% and non-decreasing.                              │
 *   │  Risk score ∈ [0, 1]; threshold ≥ 0.5 → atRisk = true.                │
 *   ├─────────────────────────────────────────────────────────────────────────┤
 *   │  LAYER 2  —  Python XGBoost/LSTM Microservice  (python-predictor/)     │
 *   │  Learned classifier trained on 14 telemetry features from the          │
 *   │  Alibaba PAI cluster trace (300,000 samples, 1,644 machines).          │
 *   │  Called asynchronously via HTTP REST from RiskMonitor when available;  │
 *   │  Layer 1 fires first and independently as a synchronous circuit-       │
 *   │  breaker — the system never waits for the ML layer to protect a node.  │
 *   └─────────────────────────────────────────────────────────────────────────┘
 * </pre>
 *
 * <p><b>Why two layers?</b> Layer 1 (this interface) provides deterministic, real-time protection
 * with no external dependencies — a battery event or rising RTT trend triggers immediate migration
 * within the same 4-second monitoring cycle. Layer 2 (python-predictor/) provides broader learned
 * generalisation across the 14-feature telemetry space, reaching ROC-AUC ≈ 0.91 on physical-host
 * telemetry and ≈ 0.66 on cloud workload traces (Alibaba PAI) where the correlation between workload
 * state and hardware failure is inherently weaker.
 *
 * <p><b>Reviewer note (IEEE submission):</b> The 76.27% held-out accuracy figure cited in the paper
 * refers to the <em>Layer 2 XGBoost classifier</em> ({@code python-predictor/train_risk_model.py})
 * evaluated on a machine-held-out split of the Alibaba trace. It does NOT apply to Layer 1; Layer 1
 * is deterministic and has no "accuracy" in the ML sense — it always fires exactly when its three
 * threshold conditions are met. The two layers must not be conflated in the paper's evaluation section.
 *
 * <p>{@link RuleBasedRiskScorer} implements this interface now, with hand-tuned thresholds, as the
 * production Layer 1 scorer. Once real outcome data has been collected (Stage E), an
 * {@code MLRiskScorer implements RiskScorer} can be swapped in for {@code RiskMonitor} with zero
 * caller-side changes — this interface is intentionally the seam.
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
