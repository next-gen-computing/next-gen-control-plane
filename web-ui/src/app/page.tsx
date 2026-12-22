"use client";

import Link from "next/link";
import { useEffect, useState, useCallback, useRef } from "react";
import { Shell } from "@/components/Shell";
import { API_CHANGE_EVENT, getApiBase } from "@/lib/utils";

interface NodeInfo {
  nodeId: string; hostname: string; ip: string; port: number;
  status: string; cpuUsage: number | null; memoryUsage: number | null;
  cpuStale: boolean; memoryStale: boolean; atRisk?: boolean;
  cpuCores: number; totalMemoryBytes: number; heartbeatAgeMs: number;
}

interface Stats {
  totalNodes: number; aliveNodes: number; deadNodes: number;
  activeTasks: number; completedTasks: number; failedTasks: number;
  avgCpuPct: number | null; avgMemPct: number | null;
}

interface HistPoint { t: string; avgCpu: number | null; avgMem: number | null; }

function usageColor(pct: number) {
  if (pct < 60) return "low";
  if (pct < 85) return "medium";
  return "high";
}

function fmtBytes(b: number) {
  if (!b) return "—";
  if (b > 1e9) return `${(b / 1e9).toFixed(1)} GB`;
  return `${(b / 1e6).toFixed(0)} MB`;
}

// Tiny sparkline SVG built from data points while preserving null telemetry gaps
function Sparkline({ data, color, gradId, label }: { data: (number | null)[]; color: string; gradId: string; label: string }) {
  const h = 120, w = 500;
  const validValues = data.filter((v): v is number => v != null && Number.isFinite(v));
  const max = Math.max(...validValues, 1);
  const latest = data.length > 0 ? data[data.length - 1] : null;
  const denom = Math.max(1, data.length - 1);
  const toX = (i: number) => (data.length === 1 ? w / 2 : (i / denom) * w);
  const toY = (v: number) => h - (v / max) * h * 0.85 - 10;

  const segments: { x: number; y: number }[][] = [];
  let current: { x: number; y: number }[] = [];
  data.forEach((v, i) => {
    if (v != null && Number.isFinite(v)) {
      current.push({ x: toX(i), y: toY(v) });
    } else if (current.length > 0) {
      segments.push(current);
      current = [];
    }
  });
  if (current.length > 0) segments.push(current);

  return (
    <div className="card" style={{ marginBottom: 0 }}>
      <div className="card-header">
        <span className="card-title">{label}</span>
        <span style={{ fontSize: 11, color: "var(--text3)" }}>
          {latest != null && Number.isFinite(latest) ? `${latest.toFixed(1)}%` : "—"}
        </span>
      </div>
      <div style={{ padding: "0 20px 20px", height: 140 }}>
        <svg viewBox={`0 0 ${w} ${h}`} preserveAspectRatio="none" style={{ width: "100%", height: "100%", display: "block" }}>
          <defs>
            <linearGradient id={`grad-${gradId}`} x1="0" y1="0" x2="0" y2="1">
              <stop offset="0%" stopColor={color} stopOpacity="0.3" />
              <stop offset="100%" stopColor={color} stopOpacity="0.02" />
            </linearGradient>
          </defs>
          {segments.map((seg, idx) => {
            if (seg.length === 1) {
              const p = seg[0];
              return <circle key={idx} cx={p.x} cy={p.y} r="4" fill={color} />;
            }
            const pts = seg.map((p) => `${p.x},${p.y}`).join(" ");
            const first = seg[0];
            const last = seg[seg.length - 1];
            const areaPath = `M ${first.x},${h} L ${pts} L ${last.x},${h} Z`;
            return (
              <g key={idx}>
                <path d={areaPath} fill={`url(#grad-${gradId})`} />
                <polyline points={pts} className="chart-line" stroke={color} />
              </g>
            );
          })}
          {validValues.length === 0 && (
            <text x={w / 2} y={h / 2} textAnchor="middle" fill="var(--text3)" fontSize="14" fontFamily="Inter">
              Waiting for data…
            </text>
          )}
        </svg>
      </div>
    </div>
  );
}

export default function DashboardPage() {
  const [stats, setStats]   = useState<Stats | null>(null);
  const [nodes, setNodes]   = useState<NodeInfo[]>([]);
  const [error, setError]   = useState<string | null>(null);
  const [hist, setHist]     = useState<HistPoint[]>([]);
  const histRef = useRef<HistPoint[]>([]);

  const fetch_ = useCallback(async () => {
    const api = getApiBase();
    try {
      const [sRes, nRes] = await Promise.all([
        fetch(`${api}/api/v1/cluster/stats`),
        fetch(`${api}/api/v1/nodes`),
      ]);
      if (!sRes.ok || !nRes.ok) {
        throw new Error(`HTTP stats=${sRes.status} nodes=${nRes.status}`);
      }
      const s = await sRes.json();
      const n = await nRes.json();
      setStats(s);
      setNodes(n.nodes ?? []);
      setError(null);

      // Keep rolling 20-point history, preserving null telemetry gaps
      const rawCpu = s.avgCpuPct;
      const rawMem = s.avgMemPct;
      const newPt: HistPoint = {
        t: new Date().toLocaleTimeString(),
        avgCpu: rawCpu != null && Number.isFinite(Number(rawCpu)) ? +Number(rawCpu).toFixed(1) : null,
        avgMem: rawMem != null && Number.isFinite(Number(rawMem)) ? +Number(rawMem).toFixed(1) : null,
      };
      histRef.current = [...histRef.current.slice(-19), newPt];
      setHist([...histRef.current]);
    } catch (e) {
      setError(e instanceof Error ? e.message : "Cannot reach API");
    }
  }, []);

  useEffect(() => {
    const initId = setTimeout(fetch_, 0);
    const id = setInterval(fetch_, 2000);
    const onApi = () => {
      histRef.current = [];
      setHist([]);
      fetch_();
    };
    window.addEventListener(API_CHANGE_EVENT, onApi);
    return () => {
      clearTimeout(initId);
      clearInterval(id);
      window.removeEventListener(API_CHANGE_EVENT, onApi);
    };
  }, [fetch_]);

  const cpuHistory = hist.map(h => h.avgCpu);
  const memHistory = hist.map(h => h.avgMem);

  return (
    <Shell>
      <div className="page">
        <div className="page-header" style={{ display: "flex", justifyContent: "space-between", alignItems: "center", flexWrap: "wrap", gap: 12 }}>
          <div>
            <h1 className="page-title">Cluster Dashboard</h1>
            <p className="page-sub">Real-time overview of your distributed compute cluster.</p>
          </div>
          <Link
            href="/submit"
            style={{
              padding: "9px 16px",
              borderRadius: 10,
              background: "linear-gradient(135deg, var(--primary) 0%, var(--cyan) 100%)",
              color: "#fff",
              fontWeight: 700,
              fontSize: 13,
              textDecoration: "none",
            }}
          >
            🚀 Launch Workload
          </Link>
        </div>

        {error && (
          <div className="alert alert-error">
            <span className="alert-icon">⚠</span>
            <div>
              <strong>API unreachable</strong> — {error}
              <br /><span style={{ opacity: 0.8 }}>Start the Spring Boot server with <code>ROLE=server</code> and <code>spring.profiles.active=dev</code></span>
            </div>
          </div>
        )}

        {/* Stat grid */}
        <div className="stat-grid">
          {[
            { icon: "▣", label: "Total Nodes",   value: stats?.totalNodes     ?? "—" },
            { icon: "●", label: "Healthy",        value: stats?.aliveNodes     ?? "—" },
            { icon: "○", label: "Offline",        value: stats?.deadNodes      ?? "—" },
            { icon: "⚡", label: "Active Tasks",  value: stats?.activeTasks    ?? "—" },
            { icon: "✓", label: "Tasks Done",     value: stats?.completedTasks ?? "—" },
            { icon: "✕", label: "Tasks Failed",   value: stats?.failedTasks    ?? "—" },
          ].map(({ icon, label, value }) => (
            <div key={label} className="stat-card">
              <div className="stat-icon">{icon}</div>
              <div className="stat-value">{String(value)}</div>
              <div className="stat-label">{label}</div>
            </div>
          ))}
        </div>

        {/* Charts */}
        <div className="chart-row">
          <Sparkline data={cpuHistory} color="var(--primary)" gradId="cpu" label="CPU Usage % (cluster avg)" />
          <Sparkline data={memHistory} color="var(--cyan)"    gradId="mem" label="Memory Usage % (cluster avg)" />
        </div>

        {/* Node grid */}
        <div className="card">
          <div className="card-header">
            <span className="card-title">Node Registry</span>
            <span style={{ fontSize: 11, color: "var(--text3)" }}>{nodes.length} nodes</span>
          </div>
          {nodes.length === 0 ? (
            <div className="empty-state">
              <div className="empty-icon">▣</div>
              <div className="empty-text">No nodes registered</div>
              <div className="empty-sub">Start a node agent to populate this grid.</div>
            </div>
          ) : (
            <div className="node-grid">
              {nodes.map(node => {
                const cpu = node.cpuUsage != null ? node.cpuUsage : null;
                const mem = node.memoryUsage != null ? node.memoryUsage : null;
                const statusUpper = (node.status || "").toUpperCase();
                const isDead = ["DEAD", "OFFLINE", "SUSPECTED_DEAD", "UNREACHABLE", "FAILED", "DEREGISTERED"].includes(statusUpper);
                const isAtRisk = !isDead && (statusUpper === "AT_RISK" || Boolean(node.atRisk));
                const cardCls = isDead ? " dead" : isAtRisk ? " risk" : "";
                const dotCls = isDead ? "dead" : isAtRisk ? "risk" : "alive";
                const badgeCls = isDead ? "badge-dead" : isAtRisk ? "badge-risk" : "badge-alive";
                return (
                  <div key={node.nodeId} className={`node-card${cardCls}`}>
                    <div className="node-top">
                      <span className={`node-dot ${dotCls}`} />
                      <span className="node-name">{node.hostname || node.nodeId.slice(0, 20)}</span>
                      <span className={`node-badge ${badgeCls}`}>{isAtRisk && statusUpper === "ALIVE" ? "AT_RISK" : node.status}</span>
                    </div>
                    <div className="node-ip">{node.ip}:{node.port}</div>
                    <div className="progress-row">
                      <div className="progress-label">
                        <span>CPU</span>
                        <span className="mono">{cpu != null ? `${cpu.toFixed(0)}%` : "—"}</span>
                      </div>
                      <div className="progress-track">
                        <div className={`progress-fill ${usageColor(cpu ?? 0)}`}
                          style={{ width: `${cpu != null ? Math.min(cpu, 100) : 0}%` }} />
                      </div>
                    </div>
                    <div className="progress-row">
                      <div className="progress-label">
                        <span>RAM</span>
                        <span className="mono">{mem != null ? `${mem.toFixed(0)}%` : "—"}</span>
                      </div>
                      <div className="progress-track">
                        <div className={`progress-fill ${usageColor(mem ?? 0)}`}
                          style={{ width: `${mem != null ? Math.min(mem, 100) : 0}%` }} />
                      </div>
                    </div>
                    <div style={{ fontSize: 11, color: "var(--text3)", marginTop: 8 }}>
                      {node.cpuCores} cores · {fmtBytes(node.totalMemoryBytes)}
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      </div>
    </Shell>
  );
}
