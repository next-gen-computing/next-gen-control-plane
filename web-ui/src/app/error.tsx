"use client";

import Link from "next/link";
import { useEffect } from "react";

export default function GlobalRouteError({
  error,
  reset,
}: {
  error: Error & { digest?: string };
  reset: () => void;
}) {
  useEffect(() => {
    console.error("Dashboard route error:", error);
  }, [error]);

  return (
    <div
      style={{
        minHeight: "100vh",
        display: "flex",
        alignItems: "center",
        justifyContent: "center",
        padding: 24,
        background: "var(--bg)",
        color: "var(--text)",
      }}
    >
      <div
        className="card"
        style={{
          maxWidth: 520,
          width: "100%",
          padding: 28,
          marginBottom: 0,
        }}
      >
        <div
          style={{
            fontSize: 11,
            fontFamily: "'JetBrains Mono', monospace",
            color: "var(--red)",
            textTransform: "uppercase",
            letterSpacing: "0.08em",
            marginBottom: 8,
          }}
        >
          Runtime Error
        </div>
        <h1 className="page-title" style={{ fontSize: 22, marginBottom: 8 }}>
          Something went wrong
        </h1>
        <p style={{ fontSize: 13, color: "var(--text2)", marginBottom: 16 }}>
          {error.message || "An unexpected error occurred while rendering this view."}
        </p>
        {error.digest && (
          <div className="alert alert-error" style={{ marginBottom: 16 }}>
            <span className="mono">Digest: {error.digest}</span>
          </div>
        )}
        <div style={{ display: "flex", gap: 10, flexWrap: "wrap" }}>
          <button type="button" className="pill active" onClick={() => reset()}>
            Try Again
          </button>
          <Link href="/" className="btn-ghost" style={{ textDecoration: "none" }}>
            ← Back to Dashboard
          </Link>
        </div>
      </div>
    </div>
  );
}
