"use client";

import React, { useCallback, useEffect, useState } from "react";
import Link from "next/link";
import { usePathname } from "next/navigation";
import { ConnectionErrorModal } from "./ConnectionErrorModal";
import { API_CHANGE_EVENT, getApiBase, resetApiBase, setApiBase } from "@/lib/utils";

const NAV = [
  { href: "/",       icon: "📊", label: "Dashboard" },
  { href: "/submit", icon: "🚀", label: "Run Workload" },
  { href: "/nodes",  icon: "🖥️", label: "Nodes" },
  { href: "/tasks",  icon: "⚙️", label: "Tasks" },
  { href: "/jobs",   icon: "📦", label: "Jobs" },
  { href: "/audit",  icon: "📋", label: "Audit Log" },
];

export function Shell({ children }: { children: React.ReactNode }) {
  const path = usePathname();
  const [apiOk, setApiOk] = useState<boolean | null>(null);
  const [showErrorModal, setShowErrorModal] = useState(false);
  const [apiBase, setApiBaseState] = useState<string>("");
  const [editingEndpoint, setEditingEndpoint] = useState(false);
  const [draftUrl, setDraftUrl] = useState<string>("");

  const checkHealth = useCallback((base: string) => {
    if (!base) return;
    const controller = new AbortController();
    const timeoutId = setTimeout(() => controller.abort(), 3000);
    fetch(`${base}/api/v1/health`, { signal: controller.signal })
      .then((res) => {
        if (res.ok) {
          setApiOk(true);
          setShowErrorModal(false);
        } else {
          setApiOk(false);
        }
      })
      .catch(() => {
        setApiOk(false);
      })
      .finally(() => {
        clearTimeout(timeoutId);
      });
  }, []);

  useEffect(() => {
    const syncAndCheck = () => {
      const current = getApiBase();
      setApiBaseState(current);
      setDraftUrl(current);
      checkHealth(current);
    };
    syncAndCheck();
    const timer = setInterval(() => checkHealth(getApiBase()), 5000);
    window.addEventListener(API_CHANGE_EVENT, syncAndCheck);
    return () => {
      clearInterval(timer);
      window.removeEventListener(API_CHANGE_EVENT, syncAndCheck);
    };
  }, [checkHealth]);

  const handleSaveEndpoint = (e: React.FormEvent) => {
    e.preventDefault();
    const next = setApiBase(draftUrl);
    setApiBaseState(next);
    setDraftUrl(next);
    setEditingEndpoint(false);
    setApiOk(null);
    checkHealth(next);
  };

  return (
    <div className="shell">
      <aside className="sidebar">
        <div className="sidebar-logo">
          <div className="logo-icon">⚡</div>
          <div className="logo-title">Next-Gen<br />Control Plane</div>
          <div className="logo-sub">Distributed Cluster UI</div>
        </div>

        <nav className="sidebar-nav">
          {NAV.map((item) => {
            const active =
              item.href === "/" ? path === "/" : path.startsWith(item.href);
            return (
              <Link
                key={item.href}
                href={item.href}
                className={`nav-item${active ? " active" : ""}`}
              >
                <span className="nav-icon">{item.icon}</span>
                <span>{item.label}</span>
              </Link>
            );
          })}
        </nav>

        <div className="sidebar-footer">
          <div
            className="conn-status"
            onClick={() => {
              if (apiOk === false) setShowErrorModal(true);
              else setEditingEndpoint((prev) => !prev);
            }}
            style={{ cursor: "pointer" }}
            title="Click to inspect connection or change target Control Plane URL"
          >
            <span
              className={`conn-dot ${
                apiOk === true ? "alive" : apiOk === false ? "error" : ""
              }`}
            />
            <span>
              {apiOk === true
                ? "Cluster Connected"
                : apiOk === false
                ? "API Offline (Inspect)"
                : "Connecting…"}
            </span>
          </div>

          <button
            type="button"
            onClick={() => setEditingEndpoint((prev) => !prev)}
            style={{
              marginTop: 8,
              width: "100%",
              padding: "6px 8px",
              borderRadius: 6,
              border: "1px solid var(--border)",
              background: "rgba(255,255,255,0.03)",
              color: "var(--text2)",
              fontSize: 10,
              fontFamily: "'JetBrains Mono', monospace",
              textAlign: "left",
              cursor: "pointer",
              overflow: "hidden",
              textOverflow: "ellipsis",
              whiteSpace: "nowrap",
            }}
            title={apiBase ? `Active Control Plane: ${apiBase}` : "Resolving Control Plane endpoint…"}
          >
            <span aria-hidden="true">🌐</span> {apiBase || "Resolving…"}
          </button>

          {editingEndpoint && (
            <form onSubmit={handleSaveEndpoint} style={{ marginTop: 8, display: "flex", flexDirection: "column", gap: 6 }}>
              <input
                type="text"
                value={draftUrl}
                onChange={(e) => setDraftUrl(e.target.value)}
                placeholder="https://... or http://ip:8080"
                style={{
                  width: "100%",
                  padding: "6px 8px",
                  borderRadius: 6,
                  border: "1px solid var(--border2)",
                  background: "var(--bg)",
                  color: "var(--text)",
                  fontSize: 11,
                  fontFamily: "'JetBrains Mono', monospace",
                }}
              />
              <div style={{ display: "flex", gap: 6 }}>
                <button
                  type="submit"
                  className="pill active"
                  style={{ flex: 1, padding: "4px 8px", fontSize: 11 }}
                >
                  Apply
                </button>
                <button
                  type="button"
                  className="pill"
                  style={{ padding: "4px 8px", fontSize: 11 }}
                  onClick={() => {
                    const def = resetApiBase();
                    setApiBaseState(def);
                    setDraftUrl(def);
                    setEditingEndpoint(false);
                  }}
                >
                  Reset
                </button>
              </div>
            </form>
          )}
        </div>
      </aside>

      <main className="main">{children}</main>

      <ConnectionErrorModal
        apiBase={apiBase}
        isOpen={showErrorModal}
        onRetry={() => {
          setShowErrorModal(false);
          setApiOk(null);
          checkHealth(getApiBase());
        }}
        onDismiss={() => setShowErrorModal(false)}
      />
    </div>
  );
}
