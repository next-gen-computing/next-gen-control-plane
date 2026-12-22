"use client";

import { useEffect, useState, useCallback } from "react";
import { Shell } from "@/components/Shell";
import { API_CHANGE_EVENT, getApiBase } from "@/lib/utils";

interface Node {
  nodeId: string; hostname: string; ip: string; port: number;
  status: string; agentVersion: string; osName: string;
  cpuCores: number; totalMemoryBytes: number;
  cpuUsage: number | null; memoryUsage: number | null;
  cpuStale: boolean; memoryStale: boolean; atRisk?: boolean; heartbeatAgeMs: number | null;
}

function fmtBytes(b: number) {
  if (!b) return "—";
  return b > 1e9 ? `${(b / 1e9).toFixed(1)} GB` : `${(b / 1e6).toFixed(0)} MB`;
}

function usageColor(pct: number) {
  if (pct < 60) return "low"; if (pct < 85) return "medium"; return "high";
}

function relTime(ms: number | null | undefined) {
  if (ms == null || !Number.isFinite(ms) || ms < 0) return "—";
  if (ms < 2000) return "just now";
  if (ms < 60000) return `${(ms / 1000).toFixed(0)}s ago`;
  return `${(ms / 60000).toFixed(0)}m ago`;
}

function classifyNodeStatus(node: Node): "alive" | "risk" | "dead" {
  const s = (node.status || "").toUpperCase();
  if (["DEAD", "OFFLINE", "SUSPECTED_DEAD", "UNREACHABLE", "FAILED", "DEREGISTERED"].includes(s)) return "dead";
  if (s === "AT_RISK" || Boolean(node.atRisk)) return "risk";
  return "alive";
}

export default function NodesPage() {
  const [nodes, setNodes]     = useState<Node[]>([]);
  const [loading, setLoading] = useState(true);
  const [expanded, setExpanded] = useState<string | null>(null);
  const [error, setError]     = useState<string | null>(null);

  const fetch_ = useCallback(async () => {
    try {
      const res = await fetch(`${getApiBase()}/api/v1/nodes`);
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const data = await res.json();
      setNodes(data.nodes ?? []);
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : "error");
    } finally { setLoading(false); }
  }, []);

  useEffect(() => {
    const initId = setTimeout(fetch_, 0);
    const id = setInterval(fetch_, 2000);
    window.addEventListener(API_CHANGE_EVENT, fetch_);
    return () => {
      clearTimeout(initId);
      clearInterval(id);
      window.removeEventListener(API_CHANGE_EVENT, fetch_);
    };
  }, [fetch_]);

  const alive  = nodes.filter(n => classifyNodeStatus(n) === "alive").length;
  const atRisk = nodes.filter(n => classifyNodeStatus(n) === "risk").length;
  const dead   = nodes.filter(n => classifyNodeStatus(n) === "dead").length;

  return (
    <Shell>
      <div className="page">
        <div className="page-header">
          <h1 className="page-title">Nodes</h1>
          <p className="page-sub">All registered worker nodes with live metrics.</p>
        </div>

        {error && (
          <div className="alert alert-error">
            <span className="alert-icon">⚠</span>
            <span>API unreachable — {error}</span>
          </div>
        )}

        {/* Summary pills */}
        <div className="filter-row" style={{ marginBottom: 20 }}>
          <span className="pill">{nodes.length} Total</span>
          <span className="pill" style={{ color: "var(--green)", borderColor: "rgba(74,222,128,0.3)", background: "rgba(74,222,128,0.06)" }}>{alive} Healthy</span>
          {atRisk > 0 && (
            <span className="pill" style={{ color: "var(--amber)", borderColor: "rgba(245,158,11,0.35)", background: "rgba(245,158,11,0.08)" }}>{atRisk} At Risk</span>
          )}
          <span className="pill" style={{ color: "var(--red)", borderColor: "rgba(248,113,113,0.3)", background: "rgba(248,113,113,0.06)" }}>{dead} Offline</span>
        </div>

        {/* Node list */}
        {loading ? (
          <div>
            {[1,2,3,4].map(i => (
              <div key={i} className="skeleton" style={{ height: 64, borderRadius: 10, marginBottom: 8 }} />
            ))}
          </div>
        ) : nodes.length === 0 ? (
          <div className="card">
            <div className="empty-state">
              <div className="empty-icon">▣</div>
              <div className="empty-text">No nodes registered</div>
              <div className="empty-sub">Start a node agent to see data here.</div>
            </div>
          </div>
        ) : (
          <div>
            {nodes.map(node => {
              const cpu = node.cpuUsage != null ? node.cpuUsage : null;
              const mem = node.memoryUsage != null ? node.memoryUsage : null;
              const kind = classifyNodeStatus(node);
              const isOpen = expanded === node.nodeId;
              const stateCls = kind === "dead" ? " dead" : kind === "risk" ? " risk" : "";
              const badgeCls = kind === "dead" ? "badge-dead" : kind === "risk" ? "badge-risk" : "badge-alive";
              const displayStatus = kind === "risk" && (node.status || "").toUpperCase() === "ALIVE" ? "AT_RISK" : node.status;

              return (
                <div key={node.nodeId}>
                  <button
                    className={`node-row-btn${stateCls}${isOpen ? " open" : ""}`}
                    onClick={() => setExpanded(isOpen ? null : node.nodeId)}
                  >
                    {/* Status dot */}
                    <span className={`node-dot ${kind}`} />

                    {/* Name + IP */}
                    <div className="node-row-info">
                      <div style={{ display: "flex", alignItems: "center", gap: 8, flexWrap: "wrap" }}>
                        <span className="node-row-name">{node.hostname || node.nodeId.slice(0, 24)}</span>
                        <span className={`node-badge ${badgeCls}`}>{displayStatus}</span>
                        {node.cpuStale && <span className="node-badge badge-risk">CPU STALE</span>}
                        {node.memoryStale && <span className="node-badge badge-risk">RAM STALE</span>}
                      </div>
                      <div className="node-row-ip">{node.ip}:{node.port}</div>
                    </div>

                    {/* CPU meter */}
                    <div className="mini-meter">
                      <div className="mini-meter-label">
                        <span>CPU</span>
                        <span className="mini-meter-val">{cpu != null ? `${cpu.toFixed(0)}%` : "—"}</span>
                      </div>
                      <div className="progress-track">
                        <div className={`progress-fill ${usageColor(cpu ?? 0)}`} style={{ width: `${cpu != null ? Math.min(cpu, 100) : 0}%` }} />
                      </div>
                    </div>

                    {/* RAM meter */}
                    <div className="mini-meter" style={{ marginLeft: 8 }}>
                      <div className="mini-meter-label">
                        <span>RAM</span>
                        <span className="mini-meter-val">{mem != null ? `${mem.toFixed(0)}%` : "—"}</span>
                      </div>
                      <div className="progress-track">
                        <div className={`progress-fill ${usageColor(mem ?? 0)}`} style={{ width: `${mem != null ? Math.min(mem, 100) : 0}%` }} />
                      </div>
                    </div>

                    {/* Heartbeat */}
                    <span style={{ fontSize: 11, color: "var(--text3)", width: 60, textAlign: "right", flexShrink: 0 }}>
                      {relTime(node.heartbeatAgeMs)}
                    </span>

                    <span className={`chevron${isOpen ? " open" : ""}`}>▾</span>
                  </button>

                  {/* Expanded detail */}
                  {isOpen && (
                    <div className="node-detail">
                      {[
                        ["Node ID",    node.nodeId, true],
                        ["OS",         node.osName || "—",         false],
                        ["Agent Ver",  node.agentVersion || "—",   true],
                        ["CPU Cores",  String(node.cpuCores),       false],
                        ["Total RAM",  fmtBytes(node.totalMemoryBytes), false],
                        ["Port",       String(node.port),           false],
                        ["Heartbeat",  relTime(node.heartbeatAgeMs), false],
                        ["Status",     node.status,                 false],
                      ].map(([label, value, isMono]) => (
                        <div key={label as string} className="detail-item">
                          <label>{label as string}</label>
                          <span style={isMono ? { fontFamily: "'JetBrains Mono', monospace", fontSize: 11, color: "var(--primary2)", wordBreak: "break-all" } : {}}>
                            {value as string}
                          </span>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              );
            })}
          </div>
        )}
      </div>
    </Shell>
  );
}
