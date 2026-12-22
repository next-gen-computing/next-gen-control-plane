"use client";

import { useEffect, useState, useCallback, useRef } from "react";
import { Shell } from "@/components/Shell";
import { API_CHANGE_EVENT, getApiBase } from "@/lib/utils";

type AuditEvent = Record<string, unknown>;

function pickField(ev: AuditEvent, ...keys: string[]): string {
  for (const k of keys) {
    const val = ev[k];
    if (val != null && val !== "") {
      return typeof val === "string" ? val : JSON.stringify(val);
    }
  }
  const lowerMap = new Map<string, unknown>();
  for (const [k, v] of Object.entries(ev)) {
    lowerMap.set(k.toLowerCase(), v);
  }
  for (const k of keys) {
    const val = lowerMap.get(k.toLowerCase());
    if (val != null && val !== "") {
      return typeof val === "string" ? val : JSON.stringify(val);
    }
  }
  return "";
}

function formatAuditTime(raw: string): string {
  if (!raw) return "—";
  const d = new Date(raw);
  return Number.isNaN(d.getTime()) ? raw : d.toLocaleString();
}

export default function AuditPage() {
  const [events, setEvents]   = useState<AuditEvent[]>([]);
  const [total, setTotal]     = useState(0);
  const [page, setPage]       = useState(0);
  const [pages, setPages]     = useState(1);
  const [loading, setLoading] = useState(true);
  const [error, setError]     = useState<string | null>(null);
  const hasLoadedRef          = useRef(false);

  const fetch_ = useCallback(async (isBackground = false) => {
    if (!isBackground && !hasLoadedRef.current) setLoading(true);
    const api = getApiBase();
    try {
      const res = await fetch(`${api}/api/v1/audit?page=${page}&size=50`);
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const d = await res.json();
      setEvents(d.events ?? []);
      setTotal(d.total ?? 0);
      setPages(d.totalPages ?? 1);
      setError(null);
      hasLoadedRef.current = true;
    } catch (e) {
      setError(e instanceof Error ? e.message : "Failed to load audit log");
    } finally {
      setLoading(false);
    }
  }, [page]);

  useEffect(() => {
    const initId = setTimeout(() => fetch_(false), 0);
    const id = setInterval(() => fetch_(true), 5000);
    const onApi = () => {
      hasLoadedRef.current = false;
      fetch_(false);
    };
    window.addEventListener(API_CHANGE_EVENT, onApi);
    return () => {
      clearTimeout(initId);
      clearInterval(id);
      window.removeEventListener(API_CHANGE_EVENT, onApi);
    };
  }, [fetch_]);

  return (
    <Shell>
      <div className="page">
        <div className="page-header">
          <h1 className="page-title">Audit Log</h1>
          <p className="page-sub">Immutable event trail — every cluster state change, newest first.</p>
        </div>

        {error && (
          <div className="alert alert-error">
            <span className="alert-icon">⚠</span>
            <span>Failed to fetch audit events — {error}</span>
          </div>
        )}

        <div className="alert alert-info" style={{ marginBottom: 20 }}>
          <span className="alert-icon">ℹ</span>
          <div style={{ width: "100%" }}>
            Audit events are written when tasks/jobs/nodes change state.
            Events appear here once the Spring Boot server is running with a database connected.
            <span style={{ float: "right", opacity: 0.7 }}>{total.toLocaleString()} events</span>
          </div>
        </div>

        <div className="card">
          {loading ? (
            <div style={{ padding: 24 }}>
              {[1,2,3,4,5,6,7,8].map(i => (
                <div key={i} style={{ display: "flex", gap: 12, marginBottom: 10 }}>
                  {[120,100,140,80,160].map((w, j) => (
                    <div key={j} className="skeleton" style={{ height: 12, width: w, borderRadius: 4 }} />
                  ))}
                </div>
              ))}
            </div>
          ) : events.length === 0 ? (
            <div className="empty-state">
              <div className="empty-icon">◻</div>
              <div className="empty-text">{error ? "Unable to display audit events" : "No audit events yet"}</div>
              <div className="empty-sub">
                {error ? "Resolve the API error above and retry." : "Events appear when tasks, jobs, or nodes change state."}
              </div>
            </div>
          ) : (
            <>
              <div className="table-wrap">
                <table>
                  <thead>
                    <tr>
                      {["Time", "Actor", "Action", "Entity", "ID", "Details"].map(h => <th key={h}>{h}</th>)}
                    </tr>
                  </thead>
                  <tbody>
                    {events.map((ev, i) => {
                      const rowId = pickField(ev, "id", "ID") || String(i);
                      const occurredAt = pickField(ev, "occurred_at", "OCCURRED_AT", "timestamp", "createdAt", "created_at");
                      const actorId = pickField(ev, "actor_id", "ACTOR_ID", "actorId") || "system";
                      const action = pickField(ev, "action", "ACTION", "event_type", "eventType") || "EVENT";
                      const entityType = pickField(ev, "entity_type", "ENTITY_TYPE", "entityType") || "—";
                      const entityId = pickField(ev, "entity_id", "ENTITY_ID", "entityId") || "—";
                      const details = pickField(ev, "details_json", "DETAILS_JSON", "details", "payload") || "—";
                      return (
                        <tr key={rowId}>
                          <td style={{ color: "var(--text3)", fontSize: 11, whiteSpace: "nowrap" }}>
                            {formatAuditTime(occurredAt)}
                          </td>
                          <td><span className="mono" style={{ color: "var(--text3)" }}>{actorId}</span></td>
                          <td>
                            <span className={`action-${action}`} style={{ fontWeight: 600, fontSize: 12 }}>
                              {action}
                            </span>
                          </td>
                          <td>
                            <span style={{ fontSize: 11, background: "var(--bg2)", padding: "2px 7px", borderRadius: 5, color: "var(--text3)" }}>
                              {entityType}
                            </span>
                          </td>
                          <td>
                            <span
                              className="mono"
                              title={entityId}
                              style={{ maxWidth: 180, overflow: "hidden", textOverflow: "ellipsis", display: "inline-block", verticalAlign: "middle" }}
                            >
                              {entityId}
                            </span>
                          </td>
                          <td style={{ fontSize: 11, color: "var(--text3)", maxWidth: 260, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }} title={details}>
                            {details}
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>

              {pages > 1 && (
                <div className="pagination">
                  <span className="page-info">Page {page + 1} of {pages}</span>
                  <div style={{ display: "flex", gap: 8 }}>
                    <button className="page-btn" disabled={page === 0} onClick={() => setPage(p => p - 1)}>← Prev</button>
                    <button className="page-btn" disabled={page >= pages - 1} onClick={() => setPage(p => p + 1)}>Next →</button>
                  </div>
                </div>
              )}
            </>
          )}
        </div>
      </div>
    </Shell>
  );
}
