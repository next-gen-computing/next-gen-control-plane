import { type ClassValue, clsx } from "clsx";

export const API_STORAGE_KEY = "nextgen_api_base";
export const API_CHANGE_EVENT = "nextgen:api-changed";

export function cn(...inputs: ClassValue[]) {
  return clsx(inputs);
}

export function formatBytes(bytes: number, decimals = 1): string {
  if (!bytes || bytes <= 0) return "0 B";
  const k = 1024;
  const sizes = ["B", "KB", "MB", "GB", "TB"];
  const i = Math.floor(Math.log(bytes) / Math.log(k));
  return `${parseFloat((bytes / Math.pow(k, i)).toFixed(decimals))} ${sizes[i]}`;
}

export function formatDuration(ms: number): string {
  if (!ms || ms < 0) return "0 ms";
  if (ms < 1000) return `${Math.round(ms)} ms`;
  if (ms < 60_000) return `${(ms / 1000).toFixed(2)} s`;
  const mins = Math.floor(ms / 60_000);
  const secs = Math.floor((ms % 60_000) / 1000);
  return `${mins}m ${secs}s`;
}

export function formatTime(ms: number): string {
  if (!ms) return "—";
  return new Date(ms).toLocaleTimeString([], { hour12: false });
}

export function formatDateTime(ms: number): string {
  if (!ms) return "—";
  return new Date(ms).toLocaleString();
}

export function usageColorClass(pct: number): string {
  if (pct >= 85) return "red";
  if (pct >= 65) return "amber";
  return "green";
}

export function usageColor(pct: number): string {
  if (pct >= 85) return "var(--red)";
  if (pct >= 65) return "var(--amber)";
  return "var(--green)";
}

export function stateBadge(state: string): string {
  const s = (state || "").toUpperCase();
  if (s === "COMPLETED" || s === "ALIVE" || s === "HEALTHY" || s === "ONLINE") return "badge-completed";
  if (s === "RUNNING" || s === "DISPATCHED") return "badge-running";
  if (s === "QUEUED") return "badge-queued";
  if (s === "MIGRATING" || s === "PARTIAL_FAILURE" || s === "AT_RISK") return "badge-risk";
  if (s === "FAILED" || s === "DEAD" || s === "CANCELLED") return "badge-failed";
  return "badge-pending";
}

export function nodeBadge(status: string): string {
  return stateBadge(status);
}

export function relativeTime(ms: number): string {
  if (ms == null || ms < 0) return "—";
  if (ms < 1000) return `${ms}ms ago`;
  const secs = Math.floor(ms / 1000);
  if (secs < 60) return `${secs}s ago`;
  const mins = Math.floor(secs / 60);
  if (mins < 60) return `${mins}m ago`;
  return `${Math.floor(mins / 60)}h ago`;
}

/**
 * Normalizes a user-provided Control Plane REST endpoint URL.
 * Accepts full URLs ("https://cp.example.com", "http://10.52.18.67:8080") or bare host[:port].
 */
export function normalizeApiUrl(raw: string): string {
  const trimmed = (raw || "").trim().replace(/\/+$/, "");
  if (!trimmed) return "";
  if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
    return trimmed;
  }
  const proto = trimmed.includes("localhost") || trimmed.startsWith("127.") || /^\d+\.\d+\.\d+\.\d+/.test(trimmed)
    ? "http://"
    : "https://";
  const withPort = trimmed.includes(":") ? trimmed : `${trimmed}:8080`;
  return `${proto}${withPort}`;
}

/**
 * Persists a custom Control Plane REST endpoint at runtime and notifies subscribed views.
 */
export function setApiBase(url: string): string {
  const normalized = normalizeApiUrl(url);
  if (typeof window !== "undefined") {
    try {
      if (normalized) {
        window.localStorage.setItem(API_STORAGE_KEY, normalized);
      } else {
        window.localStorage.removeItem(API_STORAGE_KEY);
      }
      window.dispatchEvent(new CustomEvent(API_CHANGE_EVENT, { detail: normalized || getApiBase() }));
    } catch {
      // Ignore storage access failures in strict private browsing modes
    }
  }
  return normalized || getApiBase();
}

export function resetApiBase(): string {
  return setApiBase("");
}

/**
 * Dynamically resolves the Control Plane REST API base URL.
 *
 * Resolution precedence in browser:
 *  1. `?api=<url>` query param (automatically persisted to localStorage)
 *  2. Runtime override stored in `localStorage` (`nextgen_api_base`)
 *  3. Build-time `NEXT_PUBLIC_API_BASE` environment variable
 *  4. Same hostname as the dashboard UI on port 8080 (for LAN/localhost HTTP deployments)
 */
export function getApiBase(): string {
  if (typeof window !== "undefined") {
    try {
      const params = new URLSearchParams(window.location.search);
      const queryApi = params.get("api");
      if (queryApi) {
        const clean = normalizeApiUrl(queryApi);
        if (clean) {
          window.localStorage.setItem(API_STORAGE_KEY, clean);
          return clean;
        }
      }
      const saved = window.localStorage.getItem(API_STORAGE_KEY);
      if (saved && saved.trim()) {
        return saved.trim().replace(/\/+$/, "");
      }
    } catch {
      // Ignore storage failures
    }
    const envBase = process.env.NEXT_PUBLIC_API_BASE;
    if (envBase && envBase.trim()) {
      return envBase.trim().replace(/\/+$/, "");
    }
    const host = window.location.hostname || "localhost";
    const port = window.location.port;
    if (window.location.protocol === "https:" && (!port || port === "443")) {
      // Deployed behind HTTPS reverse proxy or static CDN; default to env or origin
      return window.location.origin;
    }
    return `http://${host}:8080`;
  }
  return (process.env.NEXT_PUBLIC_API_BASE || "http://localhost:8080").replace(/\/+$/, "");
}

/**
 * Dynamically derives the WebSocket base URL from the active Control Plane endpoint.
 */
export function getWsBase(): string {
  const api = getApiBase();
  if (api.startsWith("https://")) {
    return "wss://" + api.slice("https://".length);
  }
  if (api.startsWith("http://")) {
    return "ws://" + api.slice("http://".length);
  }
  return process.env.NEXT_PUBLIC_WS_BASE || "ws://localhost:8080";
}
