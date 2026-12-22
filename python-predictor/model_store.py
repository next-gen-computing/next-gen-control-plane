"""
Loads and hot-reloads the trained risk model written by train_risk_model.py, and serves predictions
from it. Honestly reports model_trained=False whenever no model file exists yet, or the file cannot be
parsed — never fabricates a score.

Reload is by mtime polling (cheap, and correct even if predictor_service.py is a single long-running
process) — see the module docstring in train_risk_model.py for why retraining itself is a manual,
operator-run step, not automatic.

Stage H: risk_model.json now carries a "modelType" ("logistic_regression" or "xgboost"; absent/old files
default to "logistic_regression" for backward compatibility with a model already on disk). For
"xgboost", the booster's own native serialization lives in a sidecar file next to risk_model.json,
referenced by the metadata's "boosterPath".
"""

from __future__ import annotations

import json
import logging
import math
import os
import threading
import time

import numpy as np
import xgboost as xgb

from features import FEATURE_NAMES, extract_features

LOG = logging.getLogger("model_store")

DEFAULT_MODEL_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "model", "risk_model.json")
RELOAD_CHECK_INTERVAL_SECONDS = 5.0
SUPPORTED_MODEL_TYPES = ("logistic_regression", "xgboost")
EXPECTED_FEATURE_COUNT = len(FEATURE_NAMES)


def _as_finite_1d(value, name: str) -> np.ndarray:
    if not isinstance(value, list) or len(value) != EXPECTED_FEATURE_COUNT:
        raise ValueError(f"{name} must be a list of length {EXPECTED_FEATURE_COUNT}")
    if any(isinstance(v, bool) or not isinstance(v, (int, float)) for v in value):
        raise ValueError(f"{name} must contain only numeric values")
    arr = np.array(value, dtype=np.float64)
    if arr.shape != (EXPECTED_FEATURE_COUNT,) or not np.all(np.isfinite(arr)):
        raise ValueError(f"{name} must contain {EXPECTED_FEATURE_COUNT} finite values")
    return arr


def _as_non_negative_int(value, name: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < 0:
        raise ValueError(f"{name} must be a non-negative integer (got {value!r})")
    return value


def _as_finite_float(value, name: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ValueError(f"{name} must be a finite number (got {value!r})")
    result = float(value)
    if not math.isfinite(result):
        raise ValueError(f"{name} must be finite (got {value!r})")
    return result


class ModelStore:
    """Thread-safe holder for the current model, reloaded whenever the file or sidecar mtime changes."""

    def __init__(self, model_path: str = DEFAULT_MODEL_PATH):
        self._model_path = model_path
        self._lock = threading.Lock()
        self._reload_lock = threading.Lock()
        self._model: dict | None = None
        self._last_mtime: float | None = None
        self._last_sidecar_path: str | None = None
        self._last_sidecar_mtime: float | None = None
        self._last_checked = 0.0
        self._maybe_reload(force=True)

    def _resolve_booster_path(self, raw_booster_path) -> str:
        if not isinstance(raw_booster_path, str) or not raw_booster_path.strip():
            raise ValueError(f"boosterPath must be a non-empty string (got {raw_booster_path!r})")
        if os.path.isabs(raw_booster_path):
            raise ValueError(f"boosterPath must be relative to the model directory (got {raw_booster_path!r})")
        model_dir_real = os.path.realpath(os.path.dirname(os.path.abspath(self._model_path)))
        booster_path = os.path.realpath(os.path.join(model_dir_real, raw_booster_path))
        if os.path.commonpath([model_dir_real, booster_path]) != model_dir_real or booster_path == model_dir_real:
            raise ValueError(f"boosterPath escapes model directory: {raw_booster_path!r}")
        return booster_path

    def _maybe_reload(self, force: bool = False) -> None:
        with self._reload_lock:
            now = time.time()
            if not force and (now - self._last_checked) < RELOAD_CHECK_INTERVAL_SECONDS:
                return
            self._last_checked = now

            try:
                mtime = os.path.getmtime(self._model_path)
            except OSError:
                with self._lock:
                    if self._model is not None:
                        LOG.warning("Model file %s disappeared; reverting to untrained", self._model_path)
                    self._model = None
                    self._last_mtime = None
                    self._last_sidecar_path = None
                    self._last_sidecar_mtime = None
                return

            current_sidecar_mtime: float | None = None
            if self._last_sidecar_path is not None:
                try:
                    current_sidecar_mtime = os.path.getmtime(self._last_sidecar_path)
                except OSError:
                    current_sidecar_mtime = None

            if mtime == self._last_mtime and current_sidecar_mtime == self._last_sidecar_mtime:
                return

            try:
                with open(self._model_path, "r", encoding="utf-8") as f:
                    raw = json.load(f)
                # Stage Z: valid JSON that isn't an object (e.g. a real possibility from a non-atomic
                # partial overwrite mid-write) previously reached raw.get(...) below and raised an
                # uncaught AttributeError — not in the except clause's type list — breaking every
                # subsequent prediction call until the file was manually fixed.
                if not isinstance(raw, dict):
                    raise ValueError(f"model file did not contain a JSON object (got {type(raw).__name__})")
                model_type = raw.get("modelType", "logistic_regression")
                if not isinstance(model_type, str) or model_type not in SUPPORTED_MODEL_TYPES:
                    raise ValueError(f"unsupported modelType: {model_type!r}")
                mean = _as_finite_1d(raw["featureMean"], "featureMean")
                std = _as_finite_1d(raw["featureStd"], "featureStd")
                # Checked-in risk_model.json and train_risk_model.py emit 0.0 for constant features;
                # reject negative std and safely map 0.0 -> 1.0 during standardization.
                if np.any(std < 0.0):
                    raise ValueError("featureStd must not contain negative values")
                model = {
                    "type": model_type,
                    "mean": mean,
                    "std": std,
                    "training_example_count": _as_non_negative_int(raw["trainingExampleCount"], "trainingExampleCount"),
                    "trained_at_epoch_millis": _as_non_negative_int(raw.get("trainedAtEpochMillis", 0), "trainedAtEpochMillis"),
                }
                sidecar_path: str | None = None
                sidecar_mtime: float | None = None
                if model_type == "xgboost":
                    sidecar_path = self._resolve_booster_path(raw["boosterPath"])
                    sidecar_mtime = os.path.getmtime(sidecar_path)
                    booster = xgb.Booster()
                    booster.load_model(sidecar_path)
                    if booster.num_features() != EXPECTED_FEATURE_COUNT:
                        raise ValueError(
                            f"xgboost booster expects {booster.num_features()} features "
                            f"(expected {EXPECTED_FEATURE_COUNT})"
                        )
                    model["booster"] = booster
                else:
                    model["weights"] = _as_finite_1d(raw["weights"], "weights")
                    model["bias"] = _as_finite_float(raw["bias"], "bias")
            except (OSError, ValueError, KeyError, TypeError, OverflowError, xgb.core.XGBoostError) as e:
                LOG.warning("Could not load model file %s: %s", self._model_path, e)
                return

            with self._lock:
                self._model = model
                self._last_mtime = mtime
                self._last_sidecar_path = sidecar_path
                self._last_sidecar_mtime = sidecar_mtime
            LOG.info("Loaded %s model trained on %d examples", model["type"], model["training_example_count"])

    def predict(self, recent_samples: list[dict]) -> tuple[float, bool, int]:
        """Returns (failure_probability, model_trained, training_example_count)."""
        self._maybe_reload()
        with self._lock:
            model = self._model
        if model is None:
            return 0.0, False, 0

        try:
            x = extract_features(recent_samples)
            std_safe = np.where(model["std"] == 0.0, 1.0, model["std"])
            z = (x - model["mean"]) / std_safe
            if not np.all(np.isfinite(z)):
                raise ValueError("standardized feature vector contains a non-finite value")

            if model["type"] == "xgboost":
                probability = float(model["booster"].predict(xgb.DMatrix(z.reshape(1, -1)))[0])
            else:
                logit = float(np.dot(model["weights"], z) + model["bias"])
                if not math.isfinite(logit):
                    raise ValueError("computed logit is non-finite")
                clipped_logit = float(np.clip(logit, -30.0, 30.0))
                probability = float(1.0 / (1.0 + np.exp(-clipped_logit)))
        except (ValueError, TypeError, OverflowError, xgb.core.XGBoostError) as e:
            # Stage BB: a NaN/Inf anywhere in the request's trend samples must not silently flow through
            # to a confidently-wrong verdict — see extract_features' own Javadoc-style note above it.
            # Same tuple shape as "no model loaded" at all: an honest untrained response, not a crash.
            LOG.warning("Rejecting prediction request due to invalid features or model output: %s", e)
            return 0.0, False, 0

        if not math.isfinite(probability) or not (0.0 <= probability <= 1.0):
            LOG.warning("Rejecting non-finite or out-of-range failure probability: %r", probability)
            return 0.0, False, 0
        return probability, True, model["training_example_count"]

    def status(self) -> tuple[bool, int]:
        """Atomic snapshot of store-level (is_trained, training_example_count)."""
        with self._lock:
            model = self._model
        if model is None:
            return False, 0
        return True, model["training_example_count"]

    def model_type(self) -> str | None:
        """The currently-loaded model's type ("logistic_regression"/"xgboost"), or None if untrained."""
        with self._lock:
            model = self._model
        return model["type"] if model is not None else None
