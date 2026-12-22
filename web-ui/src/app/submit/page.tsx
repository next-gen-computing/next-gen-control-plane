"use client";

import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import Link from "next/link";
import { Shell } from "@/components/Shell";
import { API_CHANGE_EVENT, formatBytes, formatDuration, getApiBase, stateBadge } from "@/lib/utils";

interface ActiveTaskInfo {
  taskId: string;
  jobId?: string;
  taskName?: string;
  entrypoint?: string;
  status: string;
  elapsedMs?: number;
}

interface ClusterNode {
  nodeId: string;
  hostname: string;
  ip: string;
  port: number;
  status: string;
  cpuCores: number;
  totalMemoryBytes: number;
  osName: string;
  cpuUsage: number | null;
  memoryUsage: number | null;
  riskScore: number;
  atRisk: boolean;
  activeTask?: ActiveTaskInfo;
}

interface UploadedFile {
  name: string;
  content: string;
  size: number;
  encoding?: "utf8" | "base64";
}

const MAX_UPLOAD_FILE_BYTES = 10 * 1024 * 1024;

function isTerminalState(state?: string): boolean {
  const s = (state || "").toUpperCase();
  return s === "COMPLETED" || s === "FAILED" || s === "PARTIAL_FAILURE" || s === "CANCELLED";
}

function arrayBufferToBase64(buffer: ArrayBuffer): string {
  const bytes = new Uint8Array(buffer);
  const chunkSize = 0x8000;
  let binary = "";
  for (let i = 0; i < bytes.length; i += chunkSize) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunkSize));
  }
  return btoa(binary);
}

interface ShardResult {
  task_id?: string;
  node_id?: string;
  hostname?: string;
  state?: string;
  duration_ms?: number;
  exit_code?: number;
  stdout?: string;
  stderr?: string;
  error?: string;
  sha256?: string;
  shard_index?: number;
  shard_total?: number;
  shard_weight?: number;
}

interface ExecutionResponse {
  ok: boolean;
  taskId?: string;
  jobId?: string;
  executionMode?: string;
  status?: string;
  exitCode?: number;
  durationMs?: number;
  stdout?: string;
  stderr?: string;
  sha256?: string;
  targetNodeId?: string;
  assignedNodes?: string[];
  shards?: ShardResult[];
  aggregatedMetrics?: Record<string, unknown>;
}

interface TrackedTask {
  taskId: string;
  kind: string;
  state: string;
  assignedNodeId: string;
  attempt: number;
  createdAtMs: number;
  dispatchedAtMs: number;
  completedAtMs: number;
  resultJson?: string;
  error?: string;
}

interface TrackedJob {
  jobId: string;
  kind: string;
  state: string;
  taskCount: number;
  combinedResultJson: string;
}

type TargetMode = "auto" | "single" | "subset" | "local";
type TabMode = "custom" | "range";

function estimateWeight(n: ClusterNode): number {
  const cores = n.cpuCores > 0 ? n.cpuCores : 1;
  const memGb = n.totalMemoryBytes > 0 ? n.totalMemoryBytes / 1_000_000_000 : 1;
  const declared = cores * 1.0 + memGb * 0.25;
  const cpuHeadroom = n.cpuUsage != null ? Math.max(0.1, Math.min(1.0, 1 - n.cpuUsage / 100)) : 0.5;
  const memHeadroom = n.memoryUsage != null ? Math.max(0.1, Math.min(1.0, 1 - n.memoryUsage / 100)) : 0.5;
  const riskFactor = Math.max(0.2, Math.min(1.0, 1 - 0.6 * (n.riskScore || 0)));
  return Math.max(0.01, declared * cpuHeadroom * memHeadroom * riskFactor);
}

const SAMPLES: Record<string, { label: string; entrypoint: string; args: string; files: UploadedFile[] }> = {
  python: {
    label: "Python Distributed Worker",
    entrypoint: "distributed_worker.py",
    args: "--iterations 150000",
    files: [
      {
        name: "distributed_worker.py",
        size: 620,
        content: `import hashlib, os, platform, sys, time

start = time.time()
shard = int(os.environ.get("NX_SHARD_INDEX", "0"))
total = int(os.environ.get("NX_SHARD_TOTAL", "1"))
weight = float(os.environ.get("NX_SHARD_WEIGHT", "1.0"))
iters = 150000
for i, a in enumerate(sys.argv):
    if a == "--iterations" and i + 1 < len(sys.argv):
        iters = int(sys.argv[i + 1])

scaled = max(1000, int(iters * weight))
acc = hashlib.sha256(f"{platform.node()}-{shard}".encode()).hexdigest()
for step in range(scaled):
    if step % 1000 == 0:
        acc = hashlib.sha256(acc.encode()).hexdigest()

elapsed = (time.time() - start) * 1000.0
print(f"Host={platform.node()} OS={platform.system()} Shard={shard+1}/{total} Weight={weight:.2%} Work={scaled} Digest={acc[:16]} Elapsed={elapsed:.1f}ms")
`,
      },
    ],
  },
  csv: {
    label: "Cluster CSV MapReduce Dataset",
    entrypoint: "cluster_metrics.csv",
    args: "",
    files: [
      {
        name: "cluster_metrics.csv",
        size: 480,
        content: [
          "region,transactions,revenue_usd,latency_ms",
          "us-east,1240,54210.50,14.2",
          "us-west,980,41800.00,19.1",
          "eu-central,1520,69340.75,21.5",
          "ap-south,2110,88910.25,11.8",
          "ap-east,870,36120.00,17.4",
          "sa-east,640,28450.80,26.3",
          "eu-west,1390,61200.40,15.7",
          "ca-central,720,31500.10,16.9",
        ].join("\n"),
      },
    ],
  },
  java: {
    label: "Java Compute Worker",
    entrypoint: "ClusterTask.java",
    args: "50000",
    files: [
      {
        name: "ClusterTask.java",
        size: 420,
        content: `import java.net.InetAddress;

public class ClusterTask {
    public static void main(String[] args) throws Exception {
        long n = args.length > 0 ? Long.parseLong(args[0]) : 50000L;
        long sum = 0;
        for (long i = 1; i <= n; i++) sum += (i * 31L) % 997L;
        String host = InetAddress.getLocalHost().getHostName();
        System.out.printf("JavaWorker host=%s shard=%s/%s checksum=%d%n",
                host,
                System.getenv().getOrDefault("NX_SHARD_INDEX", "0"),
                System.getenv().getOrDefault("NX_SHARD_TOTAL", "1"),
                sum);
    }
}
`,
      },
    ],
  },
};

export default function SubmitWorkloadPage() {
  const [apiBase, setApiBase] = useState<string>("");
  const [tab, setTab] = useState<TabMode>("custom");
  const [nodes, setNodes] = useState<ClusterNode[]>([]);
  const [nodesError, setNodesError] = useState<string | null>(null);

  const [targetMode, setTargetMode] = useState<TargetMode>("auto");
  const [singleNodeId, setSingleNodeId] = useState<string>("");
  const [subsetNodeIds, setSubsetNodeIds] = useState<string[]>([]);

  const [files, setFiles] = useState<UploadedFile[]>([]);
  const [entrypoint, setEntrypoint] = useState<string>("");
  const [argumentsText, setArgumentsText] = useState<string>("");
  const [taskName, setTaskName] = useState<string>("");
  const [subTaskCount, setSubTaskCount] = useState<number>(0);
  const [timeoutSec, setTimeoutSec] = useState<number>(120);
  const [asyncMode, setAsyncMode] = useState<boolean>(true);
  const [dragOver, setDragOver] = useState<boolean>(false);

  const [running, setRunning] = useState<boolean>(false);
  const [logs, setLogs] = useState<string[]>([
    "[READY] Connect worker nodes or choose Target Nodes above, upload a folder/script, and dispatch to the cluster.",
  ]);
  const [execResult, setExecResult] = useState<ExecutionResponse | null>(null);
  const [trackedJob, setTrackedJob] = useState<TrackedJob | null>(null);
  const [trackedTasks, setTrackedTasks] = useState<TrackedTask[]>([]);
  const [nowMs, setNowMs] = useState<number>(0);

  // Range job tab state
  const [rangeStart, setRangeStart] = useState<number>(2);
  const [rangeEnd, setRangeEnd] = useState<number>(2_000_000);
  const [rangeSubTasks, setRangeSubTasks] = useState<number>(8);

  const folderInputRef = useRef<HTMLInputElement | null>(null);
  const fileInputRef = useRef<HTMLInputElement | null>(null);

  const setFolderInputRef = useCallback((el: HTMLInputElement | null) => {
    folderInputRef.current = el;
    if (el) {
      el.setAttribute("webkitdirectory", "");
      el.setAttribute("directory", "");
    }
  }, []);

  useEffect(() => {
    const syncApi = () => {
      const next = getApiBase();
      setApiBase(next);
      setNodes([]);
      setSingleNodeId("");
      setSubsetNodeIds([]);
    };
    const initId = setTimeout(() => setApiBase(getApiBase()), 0);
    window.addEventListener(API_CHANGE_EVENT, syncApi);
    return () => {
      clearTimeout(initId);
      window.removeEventListener(API_CHANGE_EVENT, syncApi);
    };
  }, []);

  const fetchNodes = useCallback(async () => {
    const base = getApiBase();
    try {
      const res = await fetch(`${base}/api/v1/nodes`);
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const data = await res.json();
      const list: ClusterNode[] = data.nodes ?? [];
      setNodes(list);
      setNodesError(null);
      const aliveIds = new Set(
        list.filter((n) => (n.status || "").toUpperCase() === "ALIVE").map((n) => n.nodeId)
      );
      setSingleNodeId((prev) => {
        if (prev && aliveIds.has(prev)) return prev;
        const firstAlive = list.find((n) => (n.status || "").toUpperCase() === "ALIVE");
        return firstAlive ? firstAlive.nodeId : "";
      });
      setSubsetNodeIds((prev) => prev.filter((id) => aliveIds.has(id)));
    } catch (e) {
      setNodesError(e instanceof Error ? e.message : "Failed to load nodes");
    }
  }, []);

  useEffect(() => {
    if (!apiBase) return;
    const initId = setTimeout(fetchNodes, 0);
    const id = setInterval(fetchNodes, 2500);
    return () => {
      clearTimeout(initId);
      clearInterval(id);
    };
  }, [fetchNodes, apiBase]);

  // Live poll tracked job until terminal without tearing the interval on state updates
  const trackedJobId = trackedJob?.jobId ?? null;
  const trackedJobTerminal = trackedJob ? isTerminalState(trackedJob.state) : true;

  useEffect(() => {
    if (!trackedJobId || trackedJobTerminal) return;
    let cancelled = false;

    const timer = setInterval(async () => {
      if (cancelled) return;
      setNowMs(Date.now());
      const base = getApiBase();
      try {
        const [jRes, tRes] = await Promise.all([
          fetch(`${base}/api/v1/jobs/${encodeURIComponent(trackedJobId)}`),
          fetch(`${base}/api/v1/jobs/${encodeURIComponent(trackedJobId)}/tasks`),
        ]);
        if (cancelled || !jRes.ok) return;
        const j: TrackedJob = await jRes.json();
        if (cancelled) return;
        setTrackedJob(j);
        if (tRes.ok) {
          const tasksData = await tRes.json();
          if (!cancelled) setTrackedTasks(tasksData);
        }
        if (isTerminalState(j.state)) {
          setRunning(false);
          if (j.combinedResultJson) {
            try {
              const parsed = JSON.parse(j.combinedResultJson);
              if (parsed.shards || parsed.combined_stdout != null || parsed.combined_stderr != null) {
                const shardList: ShardResult[] = Array.isArray(parsed.shards) ? parsed.shards : [];
                const shardErrLines = shardList
                  .map((sh, idx) => {
                    const parts = [sh.stderr?.trim(), sh.error?.trim()].filter(Boolean);
                    if (!parts.length) return "";
                    const label = sh.hostname || sh.node_id || sh.task_id || `shard-${idx}`;
                    return `[${label}] ${parts.join(" | ")}`;
                  })
                  .filter(Boolean);
                const combinedStderr = [
                  typeof parsed.combined_stderr === "string" ? parsed.combined_stderr.trim() : "",
                  ...shardErrLines,
                ]
                  .filter(Boolean)
                  .join("\n");

                setExecResult({
                  ok: (j.state || "").toUpperCase() === "COMPLETED",
                  jobId: j.jobId,
                  status: j.state,
                  executionMode: "CLUSTER_GRPC",
                  durationMs: parsed.total_duration_ms ?? 0,
                  stdout: parsed.combined_stdout ?? "",
                  stderr: combinedStderr,
                  sha256: parsed.sha256 ?? "",
                  shards: shardList,
                  aggregatedMetrics: parsed.aggregated_metrics,
                });
              }
            } catch {
              // Non-JSON or prime-count result handled in trackedJob card
            }
          }
        }
      } catch {
        // Keep polling on transient blips
      }
    }, 500);

    return () => {
      cancelled = true;
      clearInterval(timer);
    };
  }, [trackedJobId, trackedJobTerminal]);

  const aliveNodes = useMemo(
    () => nodes.filter((n) => (n.status || "").toUpperCase() === "ALIVE"),
    [nodes]
  );

  const selectedTargets = useMemo(() => {
    if (targetMode === "local") return [];
    if (targetMode === "single") {
      return aliveNodes.filter((n) => n.nodeId === singleNodeId);
    }
    if (targetMode === "subset") {
      return aliveNodes.filter((n) => subsetNodeIds.includes(n.nodeId));
    }
    return aliveNodes;
  }, [aliveNodes, singleNodeId, subsetNodeIds, targetMode]);

  const capacityShares = useMemo(() => {
    const weights = selectedTargets.map((n) => ({ node: n, weight: estimateWeight(n) }));
    const total = weights.reduce((acc, w) => acc + w.weight, 0);
    return weights.map((w) => ({
      ...w,
      pct: total > 0 ? Math.round((w.weight / total) * 1000) / 10 : 0,
    }));
  }, [selectedTargets]);

  const appendLog = useCallback((line: string) => {
    const ts = new Date().toLocaleTimeString([], { hour12: false });
    setLogs((prev) => [...prev.slice(-199), `[${ts}] ${line}`]);
  }, []);

  const readFileList = useCallback(
    async (fileList: FileList | File[]) => {
      const items = Array.from(fileList);
      if (items.length === 0) return;
      const loaded: UploadedFile[] = [];
      const skipped: string[] = [];
      for (const f of items) {
        const rel =
          (f as File & { webkitRelativePath?: string }).webkitRelativePath &&
          (f as File & { webkitRelativePath?: string }).webkitRelativePath!.length > 0
            ? (f as File & { webkitRelativePath?: string }).webkitRelativePath!
            : f.name;
        if (f.size > MAX_UPLOAD_FILE_BYTES) {
          skipped.push(`${rel} (${formatBytes(f.size)})`);
          continue;
        }
        if (/\.jar$/i.test(rel)) {
          const buf = await f.arrayBuffer();
          loaded.push({
            name: rel,
            content: arrayBufferToBase64(buf),
            size: f.size,
            encoding: "base64",
          });
        } else {
          const text = await f.text();
          loaded.push({ name: rel, content: text, size: f.size, encoding: "utf8" });
        }
      }
      if (skipped.length > 0) {
        appendLog(
          `WARNING: Skipped ${skipped.length} file(s) exceeding ${formatBytes(MAX_UPLOAD_FILE_BYTES)} limit: ${skipped.join(", ")}`
        );
      }
      if (loaded.length === 0) {
        appendLog("ERROR: No files loaded (all selected files exceeded the 10 MB limit).");
        return;
      }
      setFiles(loaded);
      const preferred =
        loaded.find((f) => /\.(py|java|js|sh|csv|json|jar)$/i.test(f.name)) ?? loaded[0];
      if (preferred) {
        setEntrypoint(preferred.name);
        if (!taskName) setTaskName(preferred.name);
      }
      const jarCount = loaded.filter((f) => f.encoding === "base64").length;
      appendLog(
        `Loaded ${loaded.length} file(s)${jarCount ? ` (${jarCount} binary .jar base64-encoded)` : ""}; selected entrypoint '${preferred?.name ?? ""}'.`
      );
    },
    [appendLog, taskName]
  );

  const loadSample = (key: keyof typeof SAMPLES) => {
    const s = SAMPLES[key];
    setFiles(s.files);
    setEntrypoint(s.entrypoint);
    setArgumentsText(s.args);
    setTaskName(s.label);
    appendLog(`Loaded sample workload: ${s.label} (${s.entrypoint})`);
  };

  const toggleSubsetNode = (nodeId: string) => {
    setSubsetNodeIds((prev) =>
      prev.includes(nodeId) ? prev.filter((id) => id !== nodeId) : [...prev, nodeId]
    );
  };

  const handleDispatchCustom = async (e: React.FormEvent) => {
    e.preventDefault();
    if (files.length === 0) {
      appendLog("ERROR: Load a folder/file or click a sample workload first.");
      return;
    }
    if (targetMode !== "local" && aliveNodes.length === 0) {
      appendLog(
        "ERROR: No ALIVE worker nodes on cluster. Start a worker agent or switch Target Mode to 'Local Controller Host'."
      );
      return;
    }
    if (targetMode !== "local" && selectedTargets.length === 0) {
      appendLog(
        `ERROR: No ALIVE target node selected for mode '${targetMode}'. Select at least one worker node before dispatching.`
      );
      return;
    }

    setRunning(true);
    setExecResult(null);
    setTrackedJob(null);
    setTrackedTasks([]);
    const base = getApiBase();

    const targetIds =
      targetMode === "local"
        ? ["Central Control Plane (Local Host)"]
        : targetMode === "auto"
        ? ["AUTO"]
        : selectedTargets.map((n) => n.nodeId);

    const shardHint =
      targetMode === "local"
        ? 1
        : subTaskCount > 0
        ? subTaskCount
        : Math.max(1, selectedTargets.length);

    appendLog(
      `Dispatching '${entrypoint}' (${files.length} file(s)) to ${
        targetMode === "local" ? "Local Controller" : `${selectedTargets.length} worker(s)`
      } via ${base}...`
    );

    try {
      const res = await fetch(`${base}/api/v1/tasks/custom/execute`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          taskName: taskName || entrypoint,
          entrypoint,
          arguments: argumentsText,
          targetNodeId: targetIds[0] ?? "AUTO",
          targetNodeIds: targetIds,
          subTaskCount: shardHint,
          timeoutSeconds: timeoutSec,
          async: asyncMode && targetMode !== "local",
          files: files.map((f) => ({
            name: f.name,
            content: f.content,
            ...(f.encoding === "base64" ? { encoding: "base64" } : {}),
          })),
        }),
      });
      if (!res.ok) {
        const errText = await res.text().catch(() => "");
        let errMsg = `HTTP ${res.status}`;
        if (errText) {
          try {
            const parsed = JSON.parse(errText);
            errMsg = parsed.error || parsed.stderr || parsed.message || errMsg;
          } catch {
            errMsg = `${errMsg}: ${errText.slice(0, 200)}`;
          }
        }
        setRunning(false);
        appendLog(`ERROR: ${errMsg}`);
        return;
      }
      const data: ExecutionResponse = await res.json();
      setExecResult(data);

      if (res.status === 202 && data.jobId) {
        appendLog(
          `Job ${data.jobId} ACCEPTED (${data.shards?.length ?? shardHint} shard(s)) — streaming live cluster state...`
        );
        setTrackedJob({
          jobId: data.jobId,
          kind: "CUSTOM_WORKLOAD",
          state: data.status || "RUNNING",
          taskCount: shardHint,
          combinedResultJson: "",
        });
      } else {
        setRunning(false);
        appendLog(
          `${data.ok ? "COMPLETED" : "FAILED"} in ${data.durationMs ?? 0}ms [${
            data.executionMode || "CLUSTER"
          }]`
        );
        if (data.stdout) appendLog(data.stdout.trim());
        if (data.stderr) appendLog(`STDERR: ${data.stderr.trim()}`);
      }
    } catch (err) {
      setRunning(false);
      appendLog(`ERROR: ${err instanceof Error ? err.message : "Dispatch failed"}`);
    }
  };

  const handleSubmitRangeJob = async (e: React.FormEvent) => {
    e.preventDefault();
    if (rangeEnd < rangeStart) {
      appendLog("ERROR: rangeEnd must be >= rangeStart.");
      return;
    }
    setRunning(true);
    setExecResult(null);
    setTrackedTasks([]);
    const base = getApiBase();
    appendLog(`Submitting PRIME_COUNT_RANGE [${rangeStart}..${rangeEnd}) across ${rangeSubTasks} shards...`);
    try {
      const res = await fetch(`${base}/api/v1/jobs/submit`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          kind: "PRIME_COUNT_RANGE",
          subTaskCount: rangeSubTasks,
          payload: { range_start: rangeStart, range_end: rangeEnd },
        }),
      });
      if (!res.ok) {
        const errText = await res.text().catch(() => "");
        let errMsg = `HTTP ${res.status}`;
        if (errText) {
          try {
            const parsed = JSON.parse(errText);
            errMsg = parsed.error || parsed.message || errMsg;
          } catch {
            errMsg = `${errMsg}: ${errText.slice(0, 200)}`;
          }
        }
        setRunning(false);
        appendLog(`ERROR: ${errMsg}`);
        return;
      }
      const data = await res.json();
      if (!data.ok) {
        setRunning(false);
        appendLog(`ERROR: ${data.error || "Job submission rejected"}`);
        return;
      }
      appendLog(
        `Job ${data.jobId} submitted (${data.taskCount} sub-tasks) across [${(
          data.assignedNodes || []
        ).join(", ")}]`
      );
      setTrackedJob({
        jobId: data.jobId,
        kind: data.kind,
        state: data.state,
        taskCount: data.taskCount,
        combinedResultJson: data.combinedResultJson || "",
      });
    } catch (err) {
      setRunning(false);
      appendLog(`ERROR: ${err instanceof Error ? err.message : "Failed to submit job"}`);
    }
  };

  const handleCancelJob = async (jobId: string) => {
    const base = getApiBase();
    try {
      const res = await fetch(`${base}/api/v1/jobs/${encodeURIComponent(jobId)}/cancel`, { method: "POST" });
      if (!res.ok) {
        appendLog(`Failed to cancel job ${jobId}: HTTP ${res.status}`);
        return;
      }
      appendLog(`Cancellation sent for job ${jobId}.`);
    } catch {
      appendLog(`Failed to cancel job ${jobId}.`);
    }
  };

  const previewFile = files.find((f) => f.name === entrypoint) ?? files[0];

  return (
    <Shell>
      <div className="page">
        <div className="page-header">
          <div>
            <h1 className="page-title">Run Distributed Workload</h1>
            <p className="page-sub">
              Upload real folders, scripts, or datasets to execute capacity-weighted across live cluster worker nodes via gRPC
            </p>
          </div>
          <div style={{ display: "flex", gap: 8 }}>
            <button
              className={`pill ${tab === "custom" ? "active" : ""}`}
              onClick={() => setTab("custom")}
              type="button"
            >
              📂 Folder &amp; Script Runner
            </button>
              <button
                className={`pill ${tab === "range" ? "active" : ""}`}
                onClick={() => setTab("range")}
                type="button"
              >
                🔢 Prime Number Demo
              </button>
          </div>
        </div>

        {/* Cluster Worker Pool Overview */}
        <div className="card">
          <div className="card-header">
            <span className="card-title">
              1. Cluster Execution Target ({aliveNodes.length} ALIVE / {nodes.length} total nodes)
            </span>
            <div style={{ display: "flex", gap: 6, flexWrap: "wrap" }}>
              <button
                type="button"
                className={`pill ${targetMode === "auto" ? "active" : ""}`}
                onClick={() => setTargetMode("auto")}
              >
                Auto Capacity Split
              </button>
              <button
                type="button"
                className={`pill ${targetMode === "single" ? "active" : ""}`}
                onClick={() => setTargetMode("single")}
              >
                Single Node
              </button>
              <button
                type="button"
                className={`pill ${targetMode === "subset" ? "active" : ""}`}
                onClick={() => setTargetMode("subset")}
              >
                Node Subset
              </button>
              <button
                type="button"
                className={`pill ${targetMode === "local" ? "active" : ""}`}
                onClick={() => setTargetMode("local")}
              >
                Local Controller Host
              </button>
            </div>
          </div>
          <div className="card-body">
            {nodesError && (
              <div className="alert alert-error" style={{ marginBottom: 12 }}>
                <span className="alert-icon">⚠️</span>
                <span>Cannot fetch cluster nodes from {apiBase || "API"}: {nodesError}</span>
              </div>
            )}
            {targetMode === "local" ? (
              <div style={{ fontSize: 13, color: "var(--text2)" }}>
                Workloads will execute directly on the Spring Control Plane host (useful only when no remote workers are connected).
              </div>
            ) : aliveNodes.length === 0 ? (
              <div className="alert alert-warn" style={{ marginBottom: 0 }}>
                <span className="alert-icon">📡</span>
                <span>
                  No ALIVE gRPC worker nodes registered yet on <code>{apiBase || "…"}</code>. Start a worker agent or join via the Desktop App, or switch to Local Controller Host.
                </span>
              </div>
            ) : (
              <div
                style={{
                  display: "grid",
                  gridTemplateColumns: "repeat(auto-fill, minmax(230px, 1fr))",
                  gap: 10,
                }}
              >
                {aliveNodes.map((n) => {
                  const isSelected = selectedTargets.some((s) => s.nodeId === n.nodeId);
                  const share = capacityShares.find((s) => s.node.nodeId === n.nodeId);
                  return (
                    <div
                      key={n.nodeId}
                      onClick={() => {
                        if (targetMode === "single") setSingleNodeId(n.nodeId);
                        else if (targetMode === "subset") toggleSubsetNode(n.nodeId);
                      }}
                      style={{
                        border: isSelected
                          ? "1px solid rgba(56,189,248,0.6)"
                          : "1px solid var(--border)",
                        background: isSelected
                          ? "rgba(56,189,248,0.08)"
                          : "var(--bg2)",
                        borderRadius: 10,
                        padding: 12,
                        cursor: targetMode === "single" || targetMode === "subset" ? "pointer" : "default",
                      }}
                    >
                      <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", gap: 6 }}>
                        <strong style={{ fontSize: 13, color: "var(--text)" }}>
                          {n.hostname || n.nodeId}
                        </strong>
                        <span className={`node-badge ${stateBadge(n.atRisk ? "AT_RISK" : n.status)}`}>
                          {share ? `${share.pct}% share` : n.status}
                        </span>
                      </div>
                      <div style={{ fontSize: 11, color: "var(--text3)", marginTop: 4, fontFamily: "'JetBrains Mono', monospace" }}>
                        {n.ip} • {n.cpuCores || "?"} cores • {formatBytes(n.totalMemoryBytes)}
                      </div>
                      <div style={{ fontSize: 11, color: "var(--text2)", marginTop: 4 }}>
                        CPU: {n.cpuUsage != null ? `${n.cpuUsage.toFixed(1)}%` : "n/a"} | Risk:{" "}
                        {(n.riskScore ?? 0).toFixed(2)}
                      </div>
                      {n.activeTask && (
                        <div style={{ fontSize: 11, color: "var(--cyan)", marginTop: 4 }}>
                          ⚡ Running: {n.activeTask.taskName || n.activeTask.taskId} (
                          {formatDuration(n.activeTask.elapsedMs || 0)})
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>
            )}
          </div>
        </div>

        {tab === "custom" ? (
          <form onSubmit={handleDispatchCustom} className="card">
            <div className="card-header">
              <span className="card-title">2. Upload Folder / Files &amp; Configure Execution</span>
              <div style={{ display: "flex", gap: 6, flexWrap: "wrap" }}>
                <button type="button" className="btn-ghost" onClick={() => loadSample("python")}>
                  🐍 Sample Python
                </button>
                <button type="button" className="btn-ghost" onClick={() => loadSample("csv")}>
                  📊 Sample CSV Dataset
                </button>
                <button type="button" className="btn-ghost" onClick={() => loadSample("java")}>
                  ☕ Sample Java
                </button>
              </div>
            </div>
            <div className="card-body">
              <input
                ref={setFolderInputRef}
                type="file"
                multiple
                style={{ display: "none" }}
                onChange={(e) => e.target.files && readFileList(e.target.files)}
              />
              <input
                ref={fileInputRef}
                type="file"
                multiple
                style={{ display: "none" }}
                onChange={(e) => e.target.files && readFileList(e.target.files)}
              />

              <div
                onDragOver={(e) => {
                  e.preventDefault();
                  setDragOver(true);
                }}
                onDragLeave={() => setDragOver(false)}
                onDrop={(e) => {
                  e.preventDefault();
                  setDragOver(false);
                  if (e.dataTransfer.files?.length) {
                    readFileList(e.dataTransfer.files);
                  }
                }}
                style={{
                  border: `1px dashed ${dragOver ? "var(--cyan)" : "var(--border2)"}`,
                  borderRadius: 10,
                  padding: 18,
                  textAlign: "center",
                  background: dragOver ? "rgba(56,189,248,0.06)" : "var(--bg2)",
                  marginBottom: 16,
                }}
              >
                <div style={{ display: "flex", justifyContent: "center", gap: 10, flexWrap: "wrap", marginBottom: 8 }}>
                  <button
                    type="button"
                    className="pill active"
                    onClick={() => folderInputRef.current?.click()}
                  >
                    📂 Open Folder from Device
                  </button>
                  <button
                    type="button"
                    className="pill"
                    onClick={() => fileInputRef.current?.click()}
                  >
                    📄 Select Files
                  </button>
                </div>
                <div style={{ fontSize: 12, color: "var(--text3)" }}>
                  {files.length > 0
                    ? `${files.length} file(s) staged: ${files.map((f) => f.name).join(", ")}`
                    : "Drag & drop code/data files here, or click Open Folder / Select Files (.py, .java, .jar, .js, .sh, .csv, .json, .txt)"}
                </div>
              </div>

              <div
                style={{
                  display: "grid",
                  gridTemplateColumns: "repeat(auto-fit, minmax(210px, 1fr))",
                  gap: 12,
                  marginBottom: 14,
                }}
              >
                <div>
                  <label style={{ display: "block", fontSize: 11, color: "var(--text3)", marginBottom: 4 }}>
                    Entrypoint File
                  </label>
                  <select
                    value={entrypoint}
                    onChange={(e) => setEntrypoint(e.target.value)}
                    style={{
                      width: "100%",
                      padding: "8px 10px",
                      borderRadius: 8,
                      border: "1px solid var(--border2)",
                      background: "var(--bg2)",
                      color: "var(--text)",
                    }}
                  >
                    {files.length === 0 ? (
                      <option value="">Load files first...</option>
                    ) : (
                      files.map((f) => (
                        <option key={f.name} value={f.name}>
                          {f.name}
                        </option>
                      ))
                    )}
                  </select>
                </div>

                <div>
                  <label style={{ display: "block", fontSize: 11, color: "var(--text3)", marginBottom: 4 }}>
                    CLI Arguments
                  </label>
                  <input
                    type="text"
                    value={argumentsText}
                    onChange={(e) => setArgumentsText(e.target.value)}
                    placeholder="e.g. --epochs 10 --batch 64"
                    style={{
                      width: "100%",
                      padding: "8px 10px",
                      borderRadius: 8,
                      border: "1px solid var(--border2)",
                      background: "var(--bg2)",
                      color: "var(--text)",
                    }}
                  />
                </div>

                <div>
                  <label style={{ display: "block", fontSize: 11, color: "var(--text3)", marginBottom: 4 }}>
                    Shards (0 = Auto per node)
                  </label>
                  <input
                    type="number"
                    min={0}
                    max={128}
                    value={subTaskCount}
                    onChange={(e) => setSubTaskCount(Number(e.target.value) || 0)}
                    style={{
                      width: "100%",
                      padding: "8px 10px",
                      borderRadius: 8,
                      border: "1px solid var(--border2)",
                      background: "var(--bg2)",
                      color: "var(--text)",
                    }}
                  />
                </div>

                <div>
                  <label style={{ display: "block", fontSize: 11, color: "var(--text3)", marginBottom: 4 }}>
                    Timeout (seconds)
                  </label>
                  <input
                    type="number"
                    min={5}
                    max={3600}
                    value={timeoutSec}
                    onChange={(e) => setTimeoutSec(Number(e.target.value) || 120)}
                    style={{
                      width: "100%",
                      padding: "8px 10px",
                      borderRadius: 8,
                      border: "1px solid var(--border2)",
                      background: "var(--bg2)",
                      color: "var(--text)",
                    }}
                  />
                </div>
              </div>

              {previewFile && (
                <details style={{ marginBottom: 14 }}>
                  <summary style={{ cursor: "pointer", fontSize: 12, color: "var(--cyan)", marginBottom: 6 }}>
                    👁️ Preview {previewFile.name} ({formatBytes(previewFile.size)})
                  </summary>
                  <pre
                    style={{
                      background: "var(--bg)",
                      border: "1px solid var(--border)",
                      borderRadius: 8,
                      padding: 12,
                      fontSize: 11,
                      fontFamily: "'JetBrains Mono', monospace",
                      maxHeight: 200,
                      overflow: "auto",
                      color: "#a7f3d0",
                    }}
                  >
                    {previewFile.encoding === "base64"
                      ? `[Binary base64 payload — ${formatBytes(previewFile.size)}]`
                      : previewFile.content}
                  </pre>
                </details>
              )}

              <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", flexWrap: "wrap", gap: 12 }}>
                <label style={{ display: "flex", alignItems: "center", gap: 8, fontSize: 12, color: "var(--text2)", cursor: "pointer" }}>
                  <input
                    type="checkbox"
                    checked={asyncMode}
                    onChange={(e) => setAsyncMode(e.target.checked)}
                  />
                  Live async cluster tracking (poll per-node progress &amp; support cancellation)
                </label>

                <button
                  type="submit"
                  disabled={running}
                  style={{
                    padding: "10px 22px",
                    borderRadius: 10,
                    border: "none",
                    background: "linear-gradient(135deg, var(--primary) 0%, var(--cyan) 100%)",
                    color: "#fff",
                    fontWeight: 700,
                    fontSize: 13,
                    cursor: running ? "wait" : "pointer",
                  }}
                >
                  {running ? "⏳ Executing on Cluster..." : "🚀 Dispatch Workload to Cluster"}
                </button>
              </div>
            </div>
          </form>
        ) : (
          <form onSubmit={handleSubmitRangeJob} className="card">
            <div className="card-header">
              <span className="card-title">2. Submit Distributed Prime-Count Range Job</span>
            </div>
            <div className="card-body">
              <div style={{ display: "flex", gap: 6, flexWrap: "wrap", marginBottom: 14 }}>
                {[
                  { label: "100K (4 shards)", start: 2, end: 100_000, shards: 4 },
                  { label: "500K (4 shards)", start: 2, end: 500_000, shards: 4 },
                  { label: "1M (6 shards)", start: 2, end: 1_000_000, shards: 6 },
                  { label: "5M (8 shards)", start: 2, end: 5_000_000, shards: 8 },
                  { label: "10M (12 shards)", start: 2, end: 10_000_000, shards: 12 },
                ].map((preset) => (
                  <button
                    key={preset.label}
                    type="button"
                    className="pill"
                    onClick={() => {
                      setRangeStart(preset.start);
                      setRangeEnd(preset.end);
                      setRangeSubTasks(preset.shards);
                    }}
                  >
                    {preset.label}
                  </button>
                ))}
              </div>
              <div
                style={{
                  display: "grid",
                  gridTemplateColumns: "repeat(auto-fit, minmax(200px, 1fr))",
                  gap: 12,
                  marginBottom: 16,
                }}
              >
                <div>
                  <label style={{ display: "block", fontSize: 11, color: "var(--text3)", marginBottom: 4 }}>
                    Range Start
                  </label>
                  <input
                    type="number"
                    min={0}
                    value={rangeStart}
                    onChange={(e) => setRangeStart(Number(e.target.value) || 0)}
                    style={{
                      width: "100%",
                      padding: "8px 10px",
                      borderRadius: 8,
                      border: "1px solid var(--border2)",
                      background: "var(--bg2)",
                      color: "var(--text)",
                    }}
                  />
                </div>
                <div>
                  <label style={{ display: "block", fontSize: 11, color: "var(--text3)", marginBottom: 4 }}>
                    Range End
                  </label>
                  <input
                    type="number"
                    min={1}
                    value={rangeEnd}
                    onChange={(e) => setRangeEnd(Number(e.target.value) || 1000)}
                    style={{
                      width: "100%",
                      padding: "8px 10px",
                      borderRadius: 8,
                      border: "1px solid var(--border2)",
                      background: "var(--bg2)",
                      color: "var(--text)",
                    }}
                  />
                </div>
                <div>
                  <label style={{ display: "block", fontSize: 11, color: "var(--text3)", marginBottom: 4 }}>
                    Sub-Tasks (Capacity-Weighted)
                  </label>
                  <input
                    type="number"
                    min={1}
                    max={256}
                    value={rangeSubTasks}
                    onChange={(e) => setRangeSubTasks(Number(e.target.value) || 1)}
                    style={{
                      width: "100%",
                      padding: "8px 10px",
                      borderRadius: 8,
                      border: "1px solid var(--border2)",
                      background: "var(--bg2)",
                      color: "var(--text)",
                    }}
                  />
                </div>
              </div>
              <button
                type="submit"
                disabled={running}
                style={{
                  padding: "10px 22px",
                  borderRadius: 10,
                  border: "none",
                  background: "linear-gradient(135deg, var(--primary) 0%, var(--cyan) 100%)",
                  color: "#fff",
                  fontWeight: 700,
                  fontSize: 13,
                  cursor: running ? "wait" : "pointer",
                }}
              >
                {running ? "⏳ Running Distributed Job..." : "⚡ Submit Range Job"}
              </button>
            </div>
          </form>
        )}

        {/* Live Tracked Job Progress */}
        {trackedJob && (
          <div className="card">
            <div className="card-header">
              <span className="card-title">
                Live Job: <code>{trackedJob.jobId}</code> ({trackedJob.kind})
              </span>
              <div style={{ display: "flex", alignItems: "center", gap: 10 }}>
                <span className={`node-badge ${stateBadge(trackedJob.state)}`}>{trackedJob.state}</span>
                {["PENDING", "QUEUED", "RUNNING"].includes((trackedJob.state || "").toUpperCase()) && (
                  <button
                    type="button"
                    className="btn-ghost"
                    style={{ color: "var(--red)" }}
                    onClick={() => handleCancelJob(trackedJob.jobId)}
                  >
                    ⏹ Cancel Job
                  </button>
                )}
              </div>
            </div>
            <div className="card-body">
              {trackedTasks.length > 0 && (
                <div className="table-wrap" style={{ marginBottom: 12 }}>
                  <table>
                    <thead>
                      <tr>
                        <th>Task ID</th>
                        <th>Worker Node</th>
                        <th>State</th>
                        <th>Attempt</th>
                        <th>Duration</th>
                      </tr>
                    </thead>
                    <tbody>
                      {trackedTasks.map((t) => {
                        const dur =
                          t.completedAtMs > 0 && t.dispatchedAtMs > 0
                            ? t.completedAtMs - t.dispatchedAtMs
                            : t.dispatchedAtMs > 0
                            ? Math.max(0, nowMs - t.dispatchedAtMs)
                            : 0;
                        return (
                          <tr key={t.taskId}>
                            <td className="mono">{t.taskId}</td>
                            <td className="mono">{t.assignedNodeId || "QUEUED"}</td>
                            <td>
                              <span className={`node-badge ${stateBadge(t.state)}`}>{t.state}</span>
                            </td>
                            <td>{t.attempt}</td>
                            <td className="mono">{formatDuration(dur)}</td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                </div>
              )}
              {trackedJob.combinedResultJson && trackedJob.kind === "PRIME_COUNT_RANGE" && (
                <div style={{ fontSize: 13, color: "var(--green)", fontFamily: "'JetBrains Mono', monospace" }}>
                  Reduced Result: {trackedJob.combinedResultJson}
                </div>
              )}
            </div>
          </div>
        )}

        {/* Execution Output & Shard Results */}
        {execResult && (
          <div className="card">
            <div className="card-header">
              <span className="card-title">
                Cluster Output Summary ({execResult.executionMode || "CLUSTER"})
              </span>
              <span className={`node-badge ${stateBadge(execResult.status || (execResult.ok ? "COMPLETED" : "FAILED"))}`}>
                {execResult.status || (execResult.ok ? "COMPLETED" : "FAILED")} •{" "}
                {formatDuration(execResult.durationMs || 0)}
              </span>
            </div>
            <div className="card-body">
              {execResult.sha256 && (
                <div className="alert alert-info" style={{ marginBottom: 12 }}>
                  <span className="alert-icon">🔒</span>
                  <span>
                    SHA-256 Digest: <code style={{ wordBreak: "break-all" }}>{execResult.sha256}</code>
                  </span>
                </div>
              )}

              {execResult.shards && execResult.shards.length > 0 && (
                <div className="table-wrap" style={{ marginBottom: 14 }}>
                  <table>
                    <thead>
                      <tr>
                        <th>Shard Task</th>
                        <th>Worker Node</th>
                        <th>Weight</th>
                        <th>Duration</th>
                        <th>State</th>
                      </tr>
                    </thead>
                    <tbody>
                      {execResult.shards.map((s, idx) => (
                        <tr key={s.task_id || idx}>
                          <td className="mono">{s.task_id || `shard-${idx}`}</td>
                          <td className="mono">
                            {s.hostname || s.node_id || "unknown"}
                            {s.node_id && s.hostname && s.hostname !== s.node_id ? ` (${s.node_id})` : ""}
                          </td>
                          <td className="mono">
                            {s.shard_weight != null ? `${(s.shard_weight * 100).toFixed(1)}%` : "—"}
                          </td>
                          <td className="mono">{formatDuration(s.duration_ms || 0)}</td>
                          <td>
                            <span className={`node-badge ${stateBadge(s.state || "COMPLETED")}`}>
                              {s.state || "COMPLETED"}
                            </span>
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}

              {execResult.stdout && (
                <pre
                  style={{
                    background: "var(--bg)",
                    border: "1px solid var(--border)",
                    borderRadius: 8,
                    padding: 12,
                    fontSize: 12,
                    fontFamily: "'JetBrains Mono', monospace",
                    maxHeight: 280,
                    overflow: "auto",
                    whiteSpace: "pre-wrap",
                    color: "#e2e8f0",
                  }}
                >
                  {execResult.stdout}
                </pre>
              )}
              {execResult.stderr && (
                <pre
                  style={{
                    background: "rgba(239,68,68,0.08)",
                    border: "1px solid rgba(239,68,68,0.25)",
                    borderRadius: 8,
                    padding: 12,
                    fontSize: 12,
                    fontFamily: "'JetBrains Mono', monospace",
                    marginTop: 10,
                    whiteSpace: "pre-wrap",
                    color: "#fca5a5",
                  }}
                >
                  {execResult.stderr}
                </pre>
              )}
            </div>
          </div>
        )}

        {/* Console Log */}
        <div className="card">
          <div className="card-header">
            <span className="card-title">Execution Console</span>
            <Link href="/jobs" className="btn-ghost" style={{ textDecoration: "none" }}>
              View All Cluster Jobs →
            </Link>
          </div>
          <div className="card-body">
            <pre
              style={{
                background: "var(--bg)",
                border: "1px solid var(--border)",
                borderRadius: 8,
                padding: 12,
                fontSize: 11.5,
                fontFamily: "'JetBrains Mono', monospace",
                maxHeight: 220,
                overflow: "auto",
                color: "#94a3b8",
                whiteSpace: "pre-wrap",
              }}
            >
              {logs.join("\n")}
            </pre>
          </div>
        </div>
      </div>
    </Shell>
  );
}
