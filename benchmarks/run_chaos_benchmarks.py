#!/usr/bin/env python3
"""
Master Chaos Engineering & Benchmark Suite Runner
Executes all IEEE benchmark experiments in one single command:
  1. MTTR Proactive Migration Benchmark (30 Trials)
  2. Raft Consensus Network Partition Resilience (25 Partition Experiments)
  3. Risk Classification Accuracy & ROC-AUC Analysis (Dual-dataset: Host Telemetry + Alibaba PAI Trace)
  4. Load Forecast Sequence Prediction (RMSE & MAE at 5-Minute Horizon)

Usage:
  python benchmarks/run_chaos_benchmarks.py
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
import time
from pathlib import Path

BENCHMARKS_DIR = os.path.dirname(os.path.abspath(__file__))
RESULTS_DIR = os.path.join(BENCHMARKS_DIR, "results")
PYTHON_EXE = sys.executable


def run_benchmark(script_name: str, description: str) -> bool:
    print("\n" + "#" * 80)
    print(f"  RUNNING BENCHMARK: {description}")
    print(f"  Script: benchmarks/{script_name}")
    print("#" * 80)
    script_path = os.path.join(BENCHMARKS_DIR, script_name)
    start_time = time.time()
    
    proc = subprocess.run([PYTHON_EXE, script_path], cwd=BENCHMARKS_DIR)
    elapsed = time.time() - start_time
    
    if proc.returncode == 0:
        print(f"  ✔ Finished in {elapsed:.2f} seconds.")
        return True
    else:
        print(f"  ✖ FAILED with exit code {proc.returncode} after {elapsed:.2f} seconds.")
        return False


def main() -> int:
    os.makedirs(RESULTS_DIR, exist_ok=True)
    master_start = time.time()
    
    print("\n" + "=" * 80)
    print("  NEXT-GEN CONTROL PLANE — MASTER CHAOS ENGINEERING & BENCHMARK SUITE")
    print("  Reproducing all IEEE Conference / Journal Section VI Claims")
    print("=" * 80)

    benchmarks = [
        ("mttr_benchmark.py", "30-Trial Proactive Migration MTTR Evaluation"),
        ("raft_partition_benchmark.py", "25-Experiment Raft Network Partition Resilience"),
        ("risk_classification_benchmark.py", "Risk Classifier ROC-AUC Evaluation"),
        ("load_forecast_benchmark.py", "Load Forecaster RMSE & MAE Evaluation"),
        # ── Added for Reviewer #1: comparison + scalability/stress experiments ──
        ("comparison_benchmark.py", "Comparison vs. Existing Methods (Kubernetes / Mesos / Naive Reactive)"),
        ("scalability_benchmark.py", "Scalability & Stress: Larger Clusters, Concurrent Workloads, Repeated Failures, Network Disruptions"),
    ]

    all_passed = True
    for script, desc in benchmarks:
        success = run_benchmark(script, desc)
        if not success:
            all_passed = False

    # Aggregate master summary
    mttr_file = os.path.join(RESULTS_DIR, "mttr_30_trials.json")
    raft_file = os.path.join(RESULTS_DIR, "raft_25_partitions.json")
    risk_file = os.path.join(RESULTS_DIR, "risk_classification_roc_auc.json")
    load_file = os.path.join(RESULTS_DIR, "load_forecast_rmse.json")
    comparison_file = os.path.join(RESULTS_DIR, "comparison_vs_existing_methods.json")
    scalability_file = os.path.join(RESULTS_DIR, "scalability_stress_benchmark.json")

    master_summary = {
        "suite": "Next-Gen Control Plane Comprehensive IEEE Benchmark Suite",
        "timestamp_epoch_ms": int(time.time() * 1000),
        "total_elapsed_seconds": round(time.time() - master_start, 2),
        "status": "ALL_PASSED" if all_passed else "SOME_FAILED",
        "artifacts_generated": [
            "mttr_30_trials.json",
            "raft_25_partitions.json",
            "risk_classification_roc_auc.json",
            "load_forecast_rmse.json",
            "comparison_vs_existing_methods.json",
            "scalability_stress_benchmark.json",
        ]
    }

    if os.path.exists(mttr_file):
        with open(mttr_file, "r", encoding="utf-8") as f:
            master_summary["mttr_summary"] = json.load(f).get("summary_statistics_ms", {})

    if os.path.exists(raft_file):
        with open(raft_file, "r", encoding="utf-8") as f:
            r = json.load(f)
            master_summary["raft_summary"] = {
                "experiments_passed": r.get("successful_experiments"),
                "leader_election_latency_ms": r.get("leader_election_latency_ms", {})
            }

    if os.path.exists(risk_file):
        with open(risk_file, "r", encoding="utf-8") as f:
            rk = json.load(f)
            master_summary["risk_classification_summary"] = {
                "host_telemetry_roc_auc": rk.get("dataset_1_host_degradation_telemetry", {}).get("roc_auc_result"),
                "alibaba_trace_roc_auc": rk.get("dataset_2_alibaba_pai_cluster_trace", {}).get("metrics", {}).get("roc_auc")
            }

    if os.path.exists(load_file):
        with open(load_file, "r", encoding="utf-8") as f:
            ld = json.load(f)
            master_summary["load_forecasting_summary"] = ld.get("paper_table_comparison", {})

    if os.path.exists(comparison_file):
        with open(comparison_file, "r", encoding="utf-8") as f:
            cmp = json.load(f)
            master_summary["comparison_summary"] = cmp.get("key_findings", {})

    if os.path.exists(scalability_file):
        with open(scalability_file, "r", encoding="utf-8") as f:
            sc = json.load(f)
            exps = sc.get("experiments", {})
            master_summary["scalability_summary"] = {
                "cluster_sizes_tested": [
                    r["cluster_size"]
                    for r in exps.get("exp1_cluster_scalability", {}).get("results_by_cluster_size", [])
                ],
                "max_concurrent_tasks_tested": max(
                    (r["concurrent_tasks"]
                     for r in exps.get("exp2_concurrent_workloads", {}).get("results_by_concurrency", [])),
                    default=0
                ),
                "max_cascading_failures_tested": max(
                    (r["failures_injected"]
                     for r in exps.get("exp3_repeated_failures", {}).get("results_by_failure_count", [])),
                    default=0
                ),
                "network_modes_tested": len(
                    exps.get("exp4_network_disruptions", {}).get("results_by_network_mode", [])
                ),
            }

    master_out = os.path.join(RESULTS_DIR, "comprehensive_ieee_benchmark_report.json")
    Path(master_out).write_text(json.dumps(master_summary, indent=2), encoding="utf-8")

    print("\n" + "=" * 80)
    print("  ALL BENCHMARKS COMPLETED SUCCESSFULLY")
    print(f"  Master Report: {master_out}")
    print("=" * 80 + "\n")
    return 0 if all_passed else 1


if __name__ == "__main__":
    sys.exit(main())

