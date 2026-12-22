"""
Next-Gen Control Plane — Python Predictor Service (Phase-3: real trained models)

gRPC server on port 50052 implementing PredictorService.GetPrediction. Serves two independent, real
predictions:
  - failure classification, from whatever train_risk_model.py most recently wrote to
    model/risk_model.json (ModelStore — logistic_regression or xgboost, Stage H)
  - load forecasting, from whatever train_load_forecast_model.py most recently wrote to
    model/load_forecast_model.json + model/load_forecast_weights.pt (LoadForecastStore — an LSTM,
    Stage I)
Both hot-reload by mtime polling and honestly report their own model_trained=False (never a fabricated
number) whenever no model has been trained yet — one being trained and the other not is a normal,
expected state, not an error. Matches the discipline MLRiskScorer.java (the Java caller) already expects
and falls back on.

Prometheus metrics on port 9091.
"""

import logging
import math
import os
import signal
import sys
import threading
import time
from concurrent import futures

import grpc
from prometheus_client import Counter, Gauge, Histogram, start_http_server

from auto_retrain import DEFAULT_MAX_SNAPSHOT_ROWS, SUPPORTED_MODEL_TYPES, AutoRetrainer
from load_forecast_store import LoadForecastStore
from model_store import ModelStore

# ── Generated stubs (created at Docker build time, or locally via grpc_tools.protoc) ────
import control_plane_pb2 as pb2
import control_plane_pb2_grpc as pb2_grpc

# ── Logging ───────────────────────────────────────────
logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s - %(message)s",
    datefmt="%H:%M:%S",
)
LOG = logging.getLogger("predictor")

# ── Prometheus Metrics ────────────────────────────────
PREDICTION_REQUESTS = Counter(
    "prediction_requests_total",
    "Total GetPrediction requests received",
)
PREDICTION_LATENCY = Histogram(
    "prediction_latency_seconds",
    "Latency of GetPrediction calls",
)
MODEL_TRAINED = Gauge(
    "predictor_model_trained",
    "1 when a real trained model is loaded, 0 when serving the untrained fallback",
)
MODEL_TRAINING_EXAMPLES = Gauge(
    "predictor_model_training_examples",
    "Number of examples the currently-loaded model was trained on",
)
LOAD_MODEL_TRAINED = Gauge(
    "predictor_load_model_trained",
    "1 when a real trained LSTM load-forecast model is loaded, 0 when none exists yet",
)
LOAD_MODEL_TRAINING_EXAMPLES = Gauge(
    "predictor_load_model_training_examples",
    "Number of (sequence -> future reading) pairs the currently-loaded load-forecast model was trained on",
)
AUTO_RETRAIN_PROMOTIONS = Gauge(
    "predictor_auto_retrain_promotions_total",
    "Candidate models that passed the regression check and replaced the live model",
)
AUTO_RETRAIN_REJECTIONS = Gauge(
    "predictor_auto_retrain_rejections_total",
    "Candidate models that regressed beyond tolerance and were saved for review instead of promoted",
)
AUTO_RETRAIN_LAST_RUN = Gauge(
    "predictor_auto_retrain_last_run_epoch_millis",
    "When the auto-retrain background thread last completed a check-and-maybe-retrain cycle",
)
AUTO_RETRAIN_LAST_CANDIDATE_VAL_ACCURACY = Gauge(
    "predictor_auto_retrain_last_candidate_val_accuracy",
    "Validation accuracy of the most recent auto-retrain candidate, promoted or not",
)


def _trend_sample_to_dict(sample) -> dict:
    """Mirrors the exact key names RiskOutcomeLogger/RiskSnapshotLogger write on the Java side, so the
    same features.extract_features(...) works identically whether called from training or serving."""
    return {
        "recordedAtMillis": sample.recorded_at_epoch_millis,
        "cpuPercent": sample.cpu_percent,
        "cpuAvailable": sample.cpu_available,
        "memoryPercent": sample.memory_percent,
        "memoryAvailable": sample.memory_available,
        "batteryPercent": sample.battery_percent,
        "batteryAvailable": sample.battery_available,
        "charging": sample.charging,
        "chargingKnown": sample.charging_known,
        "onAcPower": sample.on_ac_power,
        "onAcPowerKnown": sample.on_ac_power_known,
        "previousRttSeconds": sample.previous_rtt_seconds,
        "previousRttAvailable": sample.previous_rtt_available,
    }


class PredictorServiceServicer(pb2_grpc.PredictorServiceServicer):
    """Phase-3: serves real predictions from ModelStore (failure classification) and, independently,
    LoadForecastStore (load forecasting) — honest model_trained=False on either until each has a real
    model of its own."""

    def __init__(self, model_store: ModelStore, load_forecast_store: LoadForecastStore | None = None):
        self._model_store = model_store
        self._load_forecast_store = load_forecast_store or LoadForecastStore()

    def GetPrediction(self, request, context):
        start = time.time()
        PREDICTION_REQUESTS.inc()

        LOG.info(
            "🔮 GetPrediction: node_id=%s, cpu=%.1f%%, mem=%.1f%%, samples=%d",
            request.node_id, request.cpu, request.memory, len(request.recent_samples),
        )

        recent_samples = [_trend_sample_to_dict(s) for s in request.recent_samples]
        failure_probability, model_trained, training_example_count = self._model_store.predict(recent_samples)
        model_type = self._model_store.model_type() or ""

        if model_trained and (
            not math.isfinite(failure_probability) or not (0.0 <= failure_probability <= 1.0)
        ):
            LOG.warning("Clamping invalid failure_probability=%r to untrained fallback", failure_probability)
            failure_probability = 0.0
            model_trained = False
            training_example_count = 0
            model_type = ""
        elif not model_trained:
            failure_probability = 0.0
            model_type = ""

        predicted_cpu, predicted_memory, load_model_trained, load_training_example_count = (
            self._load_forecast_store.predict(recent_samples)
        )
        horizon_seconds = (self._load_forecast_store.horizon_seconds() or 0.0) if load_model_trained else 0.0
        if load_model_trained and not (math.isfinite(predicted_cpu) and math.isfinite(predicted_memory)):
            LOG.warning(
                "Falling back to untrained load forecast due to non-finite output: cpu=%r mem=%r",
                predicted_cpu, predicted_memory,
            )
            predicted_cpu = 0.0
            predicted_memory = 0.0
            load_model_trained = False
            load_training_example_count = 0
            horizon_seconds = 0.0
        if not math.isfinite(horizon_seconds) or horizon_seconds < 0.0:
            LOG.warning("Clamping invalid horizon_seconds=%r to 0.0", horizon_seconds)
            horizon_seconds = 0.0

        # Update global gauges from store-level state rather than per-request outcomes so a single
        # bad request (e.g. NaN input or short sequence) never flips cluster-wide readiness to 0.
        store_model_trained, store_model_examples = self._model_store.status()
        store_load_trained, store_load_examples = self._load_forecast_store.status()
        MODEL_TRAINED.set(1 if store_model_trained else 0)
        MODEL_TRAINING_EXAMPLES.set(store_model_examples)
        LOAD_MODEL_TRAINED.set(1 if store_load_trained else 0)
        LOAD_MODEL_TRAINING_EXAMPLES.set(store_load_examples)

        if model_trained:
            recommendation = "AT_RISK" if failure_probability >= 0.5 else "HEALTHY"
        else:
            recommendation = "UNTRAINED — no model has been trained yet (see train_risk_model.py)"

        # predicted_load is the LSTM's real forecast once trained; falls back to the original
        # instantaneous-cpu stub (never a crash, never a fabricated forecast) when it isn't.
        # Stage BB: `request.cpu else 0.0` used Python truthiness, and bool(nan) is True (NaN != 0) —
        # a NaN request.cpu passed the truthy check and was divided straight into a NaN predicted_load
        # in an otherwise "valid" (model_trained-independent) response field. math.isfinite rejects it.
        if load_model_trained:
            predicted_load = predicted_cpu / 100.0
            if not math.isfinite(predicted_load):
                LOG.warning("Falling back to untrained load forecast due to non-finite predicted_load=%r", predicted_load)
                predicted_load = 0.0
                predicted_memory = 0.0
                load_model_trained = False
                load_training_example_count = 0
                horizon_seconds = 0.0
        else:
            raw_load = request.cpu / 100.0 if (request.cpu and math.isfinite(request.cpu)) else 0.0
            predicted_load = raw_load if math.isfinite(raw_load) else 0.0

        response = pb2.PredictionResponse(
            predicted_load=predicted_load,
            failure_probability=failure_probability,
            recommendation=recommendation,
            model_trained=model_trained,
            training_example_count=training_example_count,
            model_type=model_type,
            predicted_memory_percent=predicted_memory if load_model_trained else 0.0,
            load_model_trained=load_model_trained,
            load_model_training_example_count=load_training_example_count,
            horizon_seconds=horizon_seconds,
        )

        elapsed = time.time() - start
        PREDICTION_LATENCY.observe(elapsed)
        LOG.info("✅ Prediction returned in %.3fs: trained=%s, fail_prob=%.2f (n=%d); "
                 "load_trained=%s, predicted_cpu=%.1f%%, predicted_mem=%.1f%% (n=%d)",
                 elapsed, model_trained, failure_probability, training_example_count,
                 load_model_trained, predicted_cpu, predicted_memory, load_training_example_count)

        return response


def _env_bool(name: str, default: bool) -> bool:
    value = os.environ.get(name)
    return default if value is None else value.strip().lower() in ("1", "true", "yes")


def _env_float(name: str, default: float, *, min_value: float | None = None,
               max_value: float | None = None) -> float:
    raw = os.environ.get(name)
    if raw is None or not raw.strip():
        return default
    try:
        value = float(raw)
    except ValueError:
        LOG.warning("Invalid %s=%r; using default %s", name, raw, default)
        return default
    if not math.isfinite(value):
        LOG.warning("Non-finite %s=%r; using default %s", name, raw, default)
        return default
    if min_value is not None and value < min_value:
        LOG.warning("%s=%s is below minimum %s; using %s", name, value, min_value, min_value)
        return min_value
    if max_value is not None and value > max_value:
        LOG.warning("%s=%s is above maximum %s; using %s", name, value, max_value, max_value)
        return max_value
    return value


def _env_int(name: str, default: int, *, min_value: int | None = None,
             max_value: int | None = None) -> int:
    raw = os.environ.get(name)
    if raw is None or not raw.strip():
        return default
    try:
        value = int(raw)
    except ValueError:
        LOG.warning("Invalid %s=%r; using default %s", name, raw, default)
        return default
    if min_value is not None and value < min_value:
        LOG.warning("%s=%s is below minimum %s; using %s", name, value, min_value, min_value)
        return min_value
    if max_value is not None and value > max_value:
        LOG.warning("%s=%s is above maximum %s; using %s", name, value, max_value, max_value)
        return max_value
    return value


def _configure_torch_threads() -> None:
    torch_mod = sys.modules.get("torch")
    if torch_mod is None:
        return
    num_threads = _env_int("PREDICTOR_TORCH_NUM_THREADS", 1, min_value=1)
    try:
        torch_mod.set_num_threads(num_threads)
        LOG.info("Configured torch intra-op threads=%d", num_threads)
    except RuntimeError as e:
        LOG.warning("Could not configure torch thread count: %s", e)


def _sync_auto_retrain_metrics(retrainer: AutoRetrainer) -> None:
    AUTO_RETRAIN_PROMOTIONS.set(retrainer.promotions_total)
    AUTO_RETRAIN_REJECTIONS.set(retrainer.rejections_total)
    if retrainer.last_outcome is not None and retrainer.last_outcome.candidate_val_accuracy is not None:
        AUTO_RETRAIN_LAST_CANDIDATE_VAL_ACCURACY.set(retrainer.last_outcome.candidate_val_accuracy)
    AUTO_RETRAIN_LAST_RUN.set(int(time.time() * 1000))


def serve():
    _configure_torch_threads()

    # Start Prometheus metrics endpoint on port 9091
    start_http_server(9091)
    LOG.info("📊 Prometheus metrics server started on port 9091")

    model_store = ModelStore()
    load_forecast_store = LoadForecastStore()

    # Initialize store-level readiness gauges immediately on startup.
    store_model_trained, store_model_examples = model_store.status()
    store_load_trained, store_load_examples = load_forecast_store.status()
    MODEL_TRAINED.set(1 if store_model_trained else 0)
    MODEL_TRAINING_EXAMPLES.set(store_model_examples)
    LOAD_MODEL_TRAINED.set(1 if store_load_trained else 0)
    LOAD_MODEL_TRAINING_EXAMPLES.set(store_load_examples)

    # Off by default — every existing deployment is unaffected until an operator opts in, same
    # precedent RISK_SNAPSHOT_LOGGING_ENABLED and ML_RISK_SCORER_ENABLED already set. See
    # auto_retrain.py's module docstring for why promotion is gated on not regressing, not automatic.
    auto_retrainer = None
    if _env_bool("AUTO_RETRAIN_ENABLED", False):
        outcomes_path = os.environ.get("RISK_OUTCOMES_PATH", "")
        snapshots_path = os.environ.get("RISK_SNAPSHOTS_PATH", "")
        if not outcomes_path.strip() or not snapshots_path.strip():
            LOG.warning(
                "AUTO_RETRAIN_ENABLED=true but RISK_OUTCOMES_PATH=%r / RISK_SNAPSHOTS_PATH=%r "
                "has an empty path; auto-retrain cycles will skip until both paths are configured",
                outcomes_path, snapshots_path,
            )
        model_type = os.environ.get("AUTO_RETRAIN_MODEL_TYPE", "xgboost").strip() or "xgboost"
        if model_type not in SUPPORTED_MODEL_TYPES:
            LOG.warning("Invalid AUTO_RETRAIN_MODEL_TYPE=%r; falling back to 'xgboost'", model_type)
            model_type = "xgboost"
        auto_retrainer = AutoRetrainer(
            outcomes_path=outcomes_path,
            snapshots_path=snapshots_path,
            check_interval_seconds=_env_float("AUTO_RETRAIN_CHECK_INTERVAL_SECONDS", 3600.0, min_value=1.0),
            min_new_examples=_env_int("AUTO_RETRAIN_MIN_NEW_EXAMPLES", 20, min_value=1),
            max_regression=_env_float("AUTO_RETRAIN_MAX_REGRESSION", 0.02, min_value=0.0, max_value=1.0),
            model_type=model_type,
            max_snapshot_rows=_env_int("AUTO_RETRAIN_MAX_SNAPSHOT_ROWS", DEFAULT_MAX_SNAPSHOT_ROWS, min_value=1),
            on_cycle_complete=_sync_auto_retrain_metrics,
        )
        auto_retrainer.start()
    else:
        LOG.info("Auto-retrain disabled (set AUTO_RETRAIN_ENABLED=true to turn it on)")

    stop_event = threading.Event()
    if threading.current_thread() is threading.main_thread():
        def _handle_shutdown(signum, _frame):
            LOG.info("Received signal %s; initiating graceful shutdown...", signum)
            stop_event.set()

        signal.signal(signal.SIGTERM, _handle_shutdown)
        signal.signal(signal.SIGINT, _handle_shutdown)

    # Start gRPC server on port 50052
    server = grpc.server(futures.ThreadPoolExecutor(max_workers=4))
    pb2_grpc.add_PredictorServiceServicer_to_server(
        PredictorServiceServicer(model_store, load_forecast_store), server
    )
    server.add_insecure_port("[::]:50052")
    server.start()

    LOG.info("══════════════════════════════════════════════════")
    LOG.info("  🐍 Predictor gRPC server RUNNING on port 50052  ")
    LOG.info("══════════════════════════════════════════════════")

    try:
        while not stop_event.is_set():
            # wait_for_termination returns True on timeout and False once the server actually stops.
            if not server.wait_for_termination(timeout=0.5):
                break
    except KeyboardInterrupt:
        LOG.info("Predictor server interrupted...")
    finally:
        LOG.info("Predictor server shutting down...")
        if auto_retrainer is not None:
            auto_retrainer.stop()
        server.stop(grace=5)


if __name__ == "__main__":
    serve()
