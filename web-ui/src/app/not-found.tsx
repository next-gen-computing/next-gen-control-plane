import Link from "next/link";

export default function NotFound() {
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
          maxWidth: 480,
          width: "100%",
          padding: 32,
          textAlign: "center",
          marginBottom: 0,
        }}
      >
        <div
          style={{
            fontSize: 48,
            fontWeight: 800,
            fontFamily: "'JetBrains Mono', monospace",
            color: "var(--primary2)",
            lineHeight: 1,
            marginBottom: 10,
          }}
        >
          404
        </div>
        <h1 className="page-title" style={{ fontSize: 22, marginBottom: 8 }}>
          Page Not Found
        </h1>
        <p style={{ fontSize: 13, color: "var(--text2)", marginBottom: 20 }}>
          The requested control plane route does not exist or has moved.
        </p>
        <div style={{ display: "flex", gap: 10, justifyContent: "center", flexWrap: "wrap" }}>
          <Link href="/" className="pill active" style={{ textDecoration: "none" }}>
            Dashboard
          </Link>
          <Link href="/submit" className="btn-ghost" style={{ textDecoration: "none" }}>
            Run Workload
          </Link>
        </div>
      </div>
    </div>
  );
}
