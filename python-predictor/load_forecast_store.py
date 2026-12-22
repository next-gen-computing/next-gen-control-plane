"""
Loads and hot-reloads the trained LSTM load-forecasting model written by train_load_forecast_model.py,
and serves (predicted_cpu_percent, predicted_memory_percent) forecasts from it. Honestly reports
model_trained=False whenever no model exists yet, the metadata/weights file is missing or malformed, or
the given sequence is shorter than the model's sequenceLength — never fabricates a forecast.

Same mtime-polled hot-reload discipline as ModelStore (Stage G/H) — reload is cheap and correct even in
a single long-running process; retraining itself stays a manual, operator-run step
(train_load_forecast_model.py).
"""

from __future__ import annotations

import json
import logging
import math
import os
import pickle
import threading
import time

import torch

from load_forecast_model import INPUT_SIZE, LoadForecastLSTM, sequence_to_tensor

LOG = logging.getLogger("load_forecast_store")

_MODEL_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "model")
DEFAULT_METADATA_PATH = os.path.join(_MODEL_DIR, "load_forecast_model.json")
DEFAULT_WEIGHTS_PATH = os.path.join(_MODEL_DIR, "load_forecast_weights.pt")
RELOAD_CHECK_INTERVAL_SECONDS = 5.0


def _positive_int(value, name: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < 1:
        raise ValueError(f"{name} must be an integer >= 1 (got {value!r})")
    return value


def _non_negative_int(value, name: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < 0:
        raise ValueError(f"{name} must be a non-negative integer (got {value!r})")
    return value


def _finite_float_list(value, name: str, *, require_positive: bool = False) -> list[float]:
    if not isinstance(value, list) or len(value) != INPUT_SIZE:
        raise ValueError(f"{name} must be a list of length {INPUT_SIZE}")
    result: list[float] = []
    for item in value:
        if isinstance(item, bool) or not isinstance(item, (int, float)):
            raise ValueError(f"{name} must contain only numeric values (got {item!r})")
        fval = float(item)
        if not math.isfinite(fval):
            raise ValueError(f"{name} must contain only finite values (got {item!r})")
        if require_positive and fval <= 0.0:
            raise ValueError(f"{name} values must be strictly positive (got {item!r})")
        result.append(fval)
    return result


class LoadForecastStore:
    """Thread-safe holder for the current LSTM model, reloaded whenever metadata or weights mtime changes."""

    def __init__(self, metadata_path: str = DEFAULT_METADATA_PATH, weights_path: str = DEFAULT_WEIGHTS_PATH):
        self._metadata_path = metadata_path
        self._weights_path = weights_path
        self._lock = threading.Lock()
        self._reload_lock = threading.Lock()
        self._model: dict | None = None
        self._last_mtime: float | None = None
        self._last_weights_mtime: float | None = None
        self._last_checked = 0.0
        self._maybe_reload(force=True)

    def _maybe_reload(self, force: bool = False) -> None:
        with self._reload_lock:
            now = time.time()
            if not force and (now - self._last_checked) < RELOAD_CHECK_INTERVAL_SECONDS:
                return
            self._last_checked = now

            try:
                mtime = os.path.getmtime(self._metadata_path)
            except OSError:
                with self._lock:
                    if self._model is not None:
                        LOG.warning("Load-forecast metadata %s disappeared; reverting to untrained",
                                    self._metadata_path)
                    self._model = None
                    self._last_mtime = None
                    self._last_weights_mtime = None
                return

            try:
                weights_mtime = os.path.getmtime(self._weights_path)
            except OSError:
                weights_mtime = None

            if mtime == self._last_mtime and weights_mtime == self._last_weights_mtime:
                return

            try:
                if weights_mtime is None:
                    raise OSError(f"weights file not found: {self._weights_path}")
                with open(self._metadata_path, "r", encoding="utf-8") as f:
                    meta = json.load(f)
                if not isinstance(meta, dict):
                    raise ValueError(f"load-forecast metadata did not contain a JSON object (got {type(meta).__name__})")
                hidden_size = _positive_int(meta["hiddenSize"], "hiddenSize")
                sequence_length = _positive_int(meta["sequenceLength"], "sequenceLength")
                mean = _finite_float_list(meta["featureMean"], "featureMean")
                std = _finite_float_list(meta["featureStd"], "featureStd", require_positive=True)
                training_example_count = _non_negative_int(meta["trainingExampleCount"], "trainingExampleCount")
                raw_horizon = meta["horizonSeconds"]
                if isinstance(raw_horizon, bool) or not isinstance(raw_horizon, (int, float)):
                    raise ValueError(f"horizonSeconds must be numeric (got {raw_horizon!r})")
                horizon_seconds = float(raw_horizon)
                if not math.isfinite(horizon_seconds) or horizon_seconds < 0.0:
                    raise ValueError(f"horizonSeconds must be finite and >= 0 (got {raw_horizon!r})")

                net = LoadForecastLSTM(hidden_size=hidden_size)
                state_dict = torch.load(self._weights_path, map_location="cpu", weights_only=True)
                net.load_state_dict(state_dict)
                net.eval()
                model = {
                    "net": net,
                    "sequence_length": sequence_length,
                    "mean": mean,
                    "std": std,
                    "training_example_count": training_example_count,
                    "horizon_seconds": horizon_seconds,
                }
            except (OSError, ValueError, KeyError, TypeError, OverflowError, RuntimeError, EOFError,
                    IndexError, pickle.UnpicklingError) as e:
                # Stage Z: an EMPTY .pt file raises EOFError, and GARBAGE bytes raise
                # pickle.UnpicklingError from torch's own weights_only unpickler (empirically confirmed
                # against this project's actual pinned torch version — IndexError/RuntimeError are kept too
                # as real possibilities for other corruption shapes, e.g. a truncated-but-zip-structured
                # file) — all previously uncaught here, escaping through predict() into GetPrediction and
                # breaking EVERY subsequent prediction call (not falling back to the already-loaded good
                # in-memory model) until the file was manually fixed. Same "log and keep serving the
                # last-good model" behavior already correct for every other corruption mode.
                LOG.warning("Could not load load-forecast model %s: %s", self._metadata_path, e)
                return

            with self._lock:
                self._model = model
                self._last_mtime = mtime
                self._last_weights_mtime = weights_mtime
            LOG.info("Loaded load-forecast model (seq_len=%d) trained on %d examples",
                      model["sequence_length"], model["training_example_count"])

    def predict(self, recent_samples: list[dict]) -> tuple[float, float, bool, int]:
        """Returns (predicted_cpu_percent, predicted_memory_percent, model_trained, training_example_count)."""
        self._maybe_reload()
        with self._lock:
            model = self._model
        if model is None:
            return 0.0, 0.0, False, 0
        if len(recent_samples) < model["sequence_length"]:
            # A model exists but this caller's sequence is too short to feed it — honestly untrained
            # for THIS prediction, not a fabricated forecast from insufficient history.
            return 0.0, 0.0, False, model["training_example_count"]

        sequence = recent_samples[-model["sequence_length"]:]
        try:
            input_tensor = sequence_to_tensor(sequence, model["mean"], model["std"])
            with torch.no_grad():
                output = model["net"](input_tensor)
            # The model was trained on standardized targets (cpu_percent/memory_percent share feature
            # indices 0/1 of the same standardization space as the inputs) — de-standardize back to real
            # percent values before returning.
            predicted_cpu = float(output[0, 0].item() * model["std"][0] + model["mean"][0])
            predicted_memory = float(output[0, 1].item() * model["std"][1] + model["mean"][1])
        except (ValueError, TypeError, RuntimeError, OverflowError) as e:
            LOG.warning("Rejecting load-forecast prediction due to invalid input or model error: %s", e)
            return 0.0, 0.0, False, 0
        if not (math.isfinite(predicted_cpu) and math.isfinite(predicted_memory)):
            LOG.warning("Rejecting non-finite load-forecast output: cpu=%r memory=%r",
                        predicted_cpu, predicted_memory)
            return 0.0, 0.0, False, 0
        return predicted_cpu, predicted_memory, True, model["training_example_count"]

    def status(self) -> tuple[bool, int]:
        """Atomic snapshot of store-level (is_trained, training_example_count)."""
        with self._lock:
            model = self._model
        if model is None:
            return False, 0
        return True, model["training_example_count"]

    def horizon_seconds(self) -> float | None:
        """The currently-loaded model's forecast horizon, or None if untrained."""
        with self._lock:
            model = self._model
        return model["horizon_seconds"] if model is not None else None
