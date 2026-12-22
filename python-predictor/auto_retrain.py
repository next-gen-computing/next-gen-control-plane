"""
Safe automatic retraining: as real risk_outcomes.jsonl/risk_snapshots.jsonl grow from an actual running
cluster, a background thread periodically trains a *candidate* model and only replaces the live one if
the candidate does not regress — never a silent, unreviewed swap of what the risk model believes.

Why this exists as a gate, not a blind auto-promote: train_risk_model.py's own docstring is explicit
that retraining is meant to be an operator-run, reviewed step — a bad batch of real data (a weird
one-off outage, a burst of mislabeled snapshots) could otherwise silently change live risk assessments
with nobody noticing. This module keeps "the model gets better as real data accumulates" while keeping
that safety property: a candidate that doesn't clear the bar is saved for review, never installed.

Off by default (AUTO_RETRAIN_ENABLED=false) — every existing deployment is unaffected until an operator
opts in, the same precedent RISK_SNAPSHOT_LOGGING_ENABLED and ML_RISK_SCORER_ENABLED already set.

Honest methodology note: the candidate's validation accuracy and the live model's recorded validation
accuracy come from two different random 80/20 splits (the live model's split from whenever it was last
trained, the candidate's from right now) — this is a real, if minor, methodological softness, not a
controlled paired comparison against one fixed held-out set. Flagged here rather than silently assumed
away; a fixed golden validation set that persists across retraining runs is named future work.
"""

from __future__ import annotations

from collections import deque
import json
import logging
import os
import threading
import time
from dataclasses import dataclass

import numpy as np

from features import FEATURE_NAMES, extract_features
from train_risk_model import (
    MIN_TRAINING_EXAMPLES,
    accuracy,
    build_examples,
    read_jsonl,
    train_logistic_regression,
    train_xgboost,
    xgboost_accuracy,
)

LOG = logging.getLogger("auto_retrain")

_MODEL_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "model")
DEFAULT_MODEL_PATH = os.path.join(_MODEL_DIR, "risk_model.json")
DEFAULT_STATE_PATH = os.path.join(_MODEL_DIR, "auto_retrain_state.json")
DEFAULT_REJECTED_CANDIDATE_PATH = os.path.join(_MODEL_DIR, "risk_model_candidate_rejected.json")
XGBOOST_BOOSTER_FILENAME = "xgboost_booster.json"
SUPPORTED_MODEL_TYPES = ("xgboost", "logistic_regression")
DEFAULT_MAX_SNAPSHOT_ROWS = 50_000


def _default_max_snapshot_rows() -> int:
    raw = os.environ.get("AUTO_RETRAIN_MAX_SNAPSHOT_ROWS")
    if raw is None or not raw.strip():
        return DEFAULT_MAX_SNAPSHOT_ROWS
    try:
        value = int(raw)
    except ValueError:
        LOG.warning("Invalid AUTO_RETRAIN_MAX_SNAPSHOT_ROWS=%r; using default %d",
                    raw, DEFAULT_MAX_SNAPSHOT_ROWS)
        return DEFAULT_MAX_SNAPSHOT_ROWS
    if value < 1:
        LOG.warning("AUTO_RETRAIN_MAX_SNAPSHOT_ROWS=%d must be >= 1; using default %d",
                    value, DEFAULT_MAX_SNAPSHOT_ROWS)
        return DEFAULT_MAX_SNAPSHOT_ROWS
    return value


def _read_jsonl_tail(path: str, max_rows: int) -> list[dict]:
    """Reads at most the most recent `max_rows` JSON object lines using per-line UTF-8 decoding."""
    if not path or not os.path.exists(path):
        return []
    rows: deque[dict] = deque(maxlen=max_rows)
    with open(path, "rb") as f:
        for line_num, raw_line in enumerate(f, start=1):
            try:
                line = raw_line.decode("utf-8").strip()
            except UnicodeDecodeError as e:
                LOG.warning("Skipping line %d in %s with invalid UTF-8: %s", line_num, path, e)
                continue
            if not line:
                continue
            try:
                parsed = json.loads(line)
            except json.JSONDecodeError as e:
                LOG.warning("Skipping malformed line %d in %s: %s", line_num, path, e)
                continue
            if not isinstance(parsed, dict):
                LOG.warning("Skipping non-object JSON line %d in %s", line_num, path)
                continue
            rows.append(parsed)
    return list(rows)


def _write_json_atomic(path: str, payload: dict, *, indent: int | None = None) -> None:
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    tmp_path = path + ".tmp"
    with open(tmp_path, "w", encoding="utf-8") as f:
        json.dump(payload, f, indent=indent)
    os.replace(tmp_path, path)


@dataclass
class RetrainOutcome:
    status: str  # "skipped" | "promoted" | "rejected"
    reason: str
    candidate_val_accuracy: float | None = None
    live_val_accuracy: float | None = None
    example_count: int | None = None

    @staticmethod
    def skipped(reason: str) -> "RetrainOutcome":
        return RetrainOutcome("skipped", reason)


class AutoRetrainer:
    def __init__(
        self,
        outcomes_path: str,
        snapshots_path: str,
        model_path: str = DEFAULT_MODEL_PATH,
        state_path: str = DEFAULT_STATE_PATH,
        rejected_candidate_path: str = DEFAULT_REJECTED_CANDIDATE_PATH,
        check_interval_seconds: float = 3600.0,
        min_new_examples: int = 20,
        max_regression: float = 0.02,
        model_type: str = "xgboost",
        horizon_seconds: float = 60.0,
        seed: int = 42,
        max_snapshot_rows: int | None = None,
        on_cycle_complete=None,
    ):
        if model_type not in SUPPORTED_MODEL_TYPES:
            raise ValueError(
                f"Unsupported model_type {model_type!r}; expected one of {SUPPORTED_MODEL_TYPES}"
            )
        resolved_max_rows = _default_max_snapshot_rows() if max_snapshot_rows is None else max_snapshot_rows
        if isinstance(resolved_max_rows, bool) or not isinstance(resolved_max_rows, int) or resolved_max_rows < 1:
            raise ValueError(f"max_snapshot_rows must be an integer >= 1 (got {resolved_max_rows!r})")

        self.outcomes_path = outcomes_path
        self.snapshots_path = snapshots_path
        self.model_path = model_path
        self.state_path = state_path
        self.rejected_candidate_path = rejected_candidate_path
        self.check_interval_seconds = check_interval_seconds
        self.min_new_examples = min_new_examples
        self.max_regression = max_regression
        self.model_type = model_type
        self.horizon_seconds = horizon_seconds
        self.seed = seed
        self.max_snapshot_rows = resolved_max_rows
        # Deliberately kept prometheus-agnostic (this module has no prometheus_client dependency) —
        # predictor_service.py passes a callback that syncs its own metric objects instead, so this
        # class stays testable without a metrics registry involved.
        self._on_cycle_complete = on_cycle_complete

        self._run_lock = threading.Lock()
        self._state_lock = threading.Lock()
        self._promotions_total = 0
        self._rejections_total = 0
        self._last_run_epoch_millis: int | None = None
        self._last_outcome: RetrainOutcome | None = None
        self._thread: threading.Thread | None = None
        self._stop_event = threading.Event()

    # ── Metrics accessors — predictor_service.py reads these into Prometheus gauges ──────
    @property
    def promotions_total(self) -> int:
        with self._state_lock:
            return self._promotions_total

    @property
    def rejections_total(self) -> int:
        with self._state_lock:
            return self._rejections_total

    @property
    def last_outcome(self) -> RetrainOutcome | None:
        with self._state_lock:
            return self._last_outcome

    def _load_state(self) -> dict:
        try:
            with open(self.state_path, "r", encoding="utf-8") as f:
                data = json.load(f)
            return data if isinstance(data, dict) else {}
        except (OSError, ValueError):
            return {}

    def _save_state(self, state: dict) -> None:
        _write_json_atomic(self.state_path, state)

    def _read_live_validation_accuracy(self) -> float | None:
        try:
            with open(self.model_path, "r", encoding="utf-8") as f:
                data = json.load(f)
            if not isinstance(data, dict):
                return None
            return float(data["validationAccuracy"])
        except (OSError, ValueError, KeyError, TypeError):
            return None

    def _extract_valid_examples(self, examples: list) -> tuple[list, np.ndarray, np.ndarray]:
        valid_examples = []
        feature_rows = []
        labels = []
        skipped = 0
        for history, label in examples:
            try:
                features = extract_features(history)
            except (ValueError, TypeError) as e:
                skipped += 1
                LOG.warning("Skipping malformed/non-finite training example during auto-retrain: %s", e)
                continue
            valid_examples.append((history, label))
            feature_rows.append(features)
            labels.append(label)
        if skipped:
            LOG.warning("Skipped %d malformed/non-finite example(s) during auto-retrain", skipped)
        X_raw = np.array(feature_rows, dtype=np.float64) if feature_rows else np.empty((0, len(FEATURE_NAMES)), dtype=np.float64)
        y = np.array(labels, dtype=np.float64)
        return valid_examples, X_raw, y

    def run_once(self) -> RetrainOutcome:
        """One check-and-maybe-retrain cycle. Public and side-effect-observable via the return value
        specifically so tests can drive it deterministically without waiting on the background thread."""
        with self._run_lock:
            outcomes = [r for r in read_jsonl(self.outcomes_path) if isinstance(r, dict)]
            snapshots = _read_jsonl_tail(self.snapshots_path, self.max_snapshot_rows)
            raw_examples = build_examples(outcomes, snapshots, [], self.horizon_seconds)
            examples, X_raw, labels = self._extract_valid_examples(raw_examples)

            state = self._load_state()
            raw_considered = state.get("lastConsideredExampleCount", 0)
            if isinstance(raw_considered, bool) or not isinstance(raw_considered, int) or raw_considered < 0:
                considered_before = 0
            else:
                considered_before = raw_considered

            if len(examples) < considered_before:
                LOG.info(
                    "Example count shrank from %d to %d; resetting lastConsideredExampleCount to 0",
                    considered_before, len(examples),
                )
                considered_before = 0
                self._save_state({
                    "lastConsideredExampleCount": 0,
                    "lastAttemptEpochMillis": int(time.time() * 1000),
                })

            outcome: RetrainOutcome
            if len(examples) < MIN_TRAINING_EXAMPLES:
                outcome = RetrainOutcome.skipped(
                    f"only {len(examples)} example(s) available (< {MIN_TRAINING_EXAMPLES} required)")
            else:
                new_since_last_check = len(examples) - considered_before
                if new_since_last_check < self.min_new_examples:
                    outcome = RetrainOutcome.skipped(
                        f"only {new_since_last_check} new example(s) since the last check "
                        f"(< {self.min_new_examples} required) — real data just hasn't grown enough yet")
                elif len(set(labels.tolist())) < 2:
                    outcome = RetrainOutcome.skipped(
                        "all examples share one label — cannot train a classifier on one class yet "
                        "(enable RISK_SNAPSHOT_LOGGING_ENABLED for negative examples)")
                else:
                    outcome = self._train_and_maybe_promote(examples, X_raw, labels)
                    # Only advance lastConsideredExampleCount when a training run actually executes,
                    # so a temporary single-class skip does not suppress retraining once the second
                    # class arrives.
                    self._save_state({
                        "lastConsideredExampleCount": len(examples),
                        "lastAttemptEpochMillis": int(time.time() * 1000),
                    })

            with self._state_lock:
                self._last_run_epoch_millis = int(time.time() * 1000)
                self._last_outcome = outcome
            LOG.info("Auto-retrain cycle: %s (%s)", outcome.status, outcome.reason)
            return outcome

    def _train_and_maybe_promote(self, examples: list, X_raw: np.ndarray, labels: np.ndarray) -> RetrainOutcome:
        rng = np.random.default_rng(self.seed)
        order = rng.permutation(len(examples))
        split = max(1, int(len(examples) * 0.8))
        train_idx, val_idx = order[:split], order[split:]
        if len(val_idx) == 0:
            val_idx = train_idx

        mean = X_raw[train_idx].mean(axis=0)
        std = X_raw[train_idx].std(axis=0)
        std_safe = np.where(std == 0, 1.0, std)
        X_norm = (X_raw - mean) / std_safe

        model_dir = os.path.dirname(os.path.abspath(self.model_path))
        os.makedirs(model_dir, exist_ok=True)

        if self.model_type == "xgboost":
            booster = train_xgboost(X_norm[train_idx], labels[train_idx], seed=self.seed)
            train_acc = xgboost_accuracy(X_norm[train_idx], labels[train_idx], booster)
            val_acc = xgboost_accuracy(X_norm[val_idx], labels[val_idx], booster)
            # Must end in .json — xgboost's save_model picks its serialization format from the file
            # extension (silently falling back to UBJSON for an unrecognized one like ".candidate"),
            # and the eventual promoted path (XGBOOST_BOOSTER_FILENAME) is JSON, matching what
            # ModelStore.load_model expects.
            candidate_booster_path = os.path.join(model_dir, "xgboost_booster_candidate.json")
            booster.save_model(candidate_booster_path)
            candidate = {
                "modelType": "xgboost",
                "boosterPath": XGBOOST_BOOSTER_FILENAME,
                "featureMean": mean.tolist(), "featureStd": std.tolist(), "featureNames": FEATURE_NAMES,
                "trainingExampleCount": len(examples),
                "trainAccuracy": train_acc, "validationAccuracy": val_acc,
                "trainedAtEpochMillis": int(time.time() * 1000),
            }
        else:
            weights, bias = train_logistic_regression(X_norm[train_idx], labels[train_idx])
            train_acc = accuracy(X_norm[train_idx], labels[train_idx], weights, bias)
            val_acc = accuracy(X_norm[val_idx], labels[val_idx], weights, bias)
            candidate_booster_path = None
            candidate = {
                "modelType": "logistic_regression",
                "weights": weights.tolist(), "bias": bias,
                "featureMean": mean.tolist(), "featureStd": std.tolist(), "featureNames": FEATURE_NAMES,
                "trainingExampleCount": len(examples),
                "trainAccuracy": train_acc, "validationAccuracy": val_acc,
                "trainedAtEpochMillis": int(time.time() * 1000),
            }

        live_val_acc = self._read_live_validation_accuracy()
        should_promote = live_val_acc is None or val_acc >= (live_val_acc - self.max_regression)

        if should_promote:
            if candidate_booster_path:
                os.replace(candidate_booster_path, os.path.join(model_dir, XGBOOST_BOOSTER_FILENAME))
            _write_json_atomic(self.model_path, candidate, indent=2)  # ModelStore's mtime poll picks this up within 5s
            with self._state_lock:
                self._promotions_total += 1
            LOG.info("Promoted new %s model: val_acc=%.3f (previous live: %s) trained on %d examples",
                      self.model_type, val_acc,
                      f"{live_val_acc:.3f}" if live_val_acc is not None else "none yet", len(examples))
            return RetrainOutcome("promoted", "candidate did not regress vs. the live model",
                                   candidate_val_accuracy=val_acc, live_val_accuracy=live_val_acc,
                                   example_count=len(examples))
        else:
            if candidate_booster_path:
                os.replace(candidate_booster_path, os.path.join(model_dir, "xgboost_booster_candidate_rejected.json"))
            _write_json_atomic(self.rejected_candidate_path, candidate, indent=2)
            with self._state_lock:
                self._rejections_total += 1
            LOG.warning(
                "Candidate model REJECTED (not promoted): val_acc=%.3f regressed more than %.3f below "
                "the live model's %.3f — saved to %s for review, live model unchanged",
                val_acc, self.max_regression, live_val_acc, self.rejected_candidate_path)
            return RetrainOutcome("rejected", "candidate regressed beyond the allowed tolerance",
                                   candidate_val_accuracy=val_acc, live_val_accuracy=live_val_acc,
                                   example_count=len(examples))

    # ── Background thread ────────────────────────────────────────────────────────────────
    def start(self) -> None:
        with self._state_lock:
            if self._thread is not None:
                return
            self._stop_event.clear()
            thread = threading.Thread(target=self._loop, name="auto-retrain", daemon=True)
            self._thread = thread
        thread.start()
        LOG.info("Auto-retrain thread started (check every %.0fs, min %d new examples, "
                  "max regression %.1f%%, model_type=%s)",
                  self.check_interval_seconds, self.min_new_examples, self.max_regression * 100, self.model_type)

    def stop(self) -> None:
        self._stop_event.set()
        with self._state_lock:
            thread = self._thread
            self._thread = None
        if thread is not None:
            thread.join(timeout=5.0)

    def _loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                self.run_once()
            except Exception:  # noqa: BLE001 — a bad retrain cycle must never take the predictor down
                LOG.exception("Auto-retrain cycle failed with an unexpected error; will retry next interval")
            if self._on_cycle_complete is not None:
                try:
                    self._on_cycle_complete(self)
                except Exception:  # noqa: BLE001 — a broken metrics callback must not stop retraining
                    LOG.exception("auto-retrain on_cycle_complete callback failed")
            self._stop_event.wait(self.check_interval_seconds)
