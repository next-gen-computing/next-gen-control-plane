<div align="center">

# Next-Gen Control Plane — Web Dashboard

**Browser Operator Console built with Next.js 16.5, React 19.3, TypeScript 5 & Tailwind CSS v4**

[![Next.js](https://img.shields.io/badge/Next.js-16.5.1-0f172a?style=for-the-badge&logo=nextdotjs&logoColor=white)](package.json)
[![React](https://img.shields.io/badge/React-19.3.0-0ea5e9?style=for-the-badge&logo=react&logoColor=white)](package.json)
[![TypeScript](https://img.shields.io/badge/TypeScript-5-3178c6?style=for-the-badge&logo=typescript&logoColor=white)](package.json)
[![Tailwind CSS](https://img.shields.io/badge/Tailwind_CSS-v4-06b6d4?style=for-the-badge&logo=tailwindcss&logoColor=white)](package.json)
[![Security Audit](https://img.shields.io/badge/npm_audit-0_vulnerabilities-22c55e?style=for-the-badge)](../SECURITY.md)

</div>

---

## 🌟 Overview

The `web-ui` module delivers the browser-based operator control panel for **Next-Gen Control Plane**. It polls the Spring Boot `3.5.16` REST API (`:8080` via `/api/v1/*`) using browser `fetch()` calls, rendering live node health telemetry, distributed job slicing, proactive failure migration monitoring, and cluster security audit events.

## 🚀 Active Routes & Features

| Route | View | Live Telemetry / Capability |
|---|---|---|
| `/` | [`app/page.tsx`](src/app/page.tsx) | Real-time cluster KPIs, custom SVG CPU & Memory utilization sparklines (`/api/v1/cluster/stats`), and node cards (`/api/v1/nodes`) |
| `/nodes` | [`app/nodes/`](src/app/nodes/) | Hardware specs, stale telemetry indicators (`cpuStale` / `memoryStale`), heartbeat age, and health status |
| `/jobs` | [`app/jobs/`](src/app/jobs/) | Distributed compute job submissions, capacity-weighted task slicing, and completion tracking |
| `/submit` | [`app/submit/`](src/app/submit/) | Folder/script workload runner and one-click **Prime Number Demo** (`PRIME_COUNT_RANGE` with presets) |
| `/tasks` | [`app/tasks/`](src/app/tasks/) | Sub-task execution state transitions, node assignments, and migration telemetry |
| `/audit` | [`app/audit/`](src/app/audit/) | Enrollment, certificate issuance/revocation, and cluster audit event stream |

## 🛠️ Stack & Supply-Chain Hardening

- **Framework & Runtime:** Next.js `16.5.1` (App Router), React `19.3.0`, TypeScript `5`, ESLint `9`
- **Styling & UI Primitives:** Tailwind CSS `v4`, Radix UI primitives, Lucide React icons
- **State & Visualization:** Zustand `5.0.16`, TanStack React Query `5.104.5`, Recharts `3.10.1` + inline SVG telemetry sparklines
- **Security Hardening:** Remediated all npm Dependabot alerts (`next 16.5.1`, `websocket-driver ^0.8.3`, `cross-spawn ^7.1.2`, `minimatch ^11.0.12` via [`package.json`](package.json) `overrides`; **0 known vulnerabilities** in `npm audit`)

> [!NOTE]
> While `@stomp/stompjs` and `sockjs-client` are present in `package.json`, the active UI pages currently retrieve cluster state via REST `fetch()` polling against `NEXT_PUBLIC_API_BASE`. Keep Spring Boot REST `:8080` restricted behind private networks or an authenticating reverse proxy (see [SECURITY.md](../SECURITY.md)).

## 📦 Getting Started

### Local Development

1. Start the Java Control Plane Server exposing Spring REST on port `8080` (`ROLE=server`, see [DEPLOYMENT.md](../DEPLOYMENT.md)).
2. Install dependencies and start dev mode:
   ```bash
   cd web-ui
   npm install
   npm run dev
   ```
   **What these commands do:** Enters `web-ui/`, installs the locked npm dependencies declared in `package-lock.json` (`npm install`), and launches the Next.js development server with hot reload on `http://localhost:3000` (`npm run dev`). Use `npm.cmd` on Windows PowerShell if `npm.ps1` is blocked.
3. Configure custom backend URL if needed (`NEXT_PUBLIC_API_BASE`, default resolves via `src/lib/utils.ts` against port `8080`), then visit [`http://localhost:3000`](http://localhost:3000).

### Production & Full-Stack Compose

```bash
# Build & launch PostgreSQL 16 + Spring Boot 3.5.16 + Next.js 16.5.1 + Prometheus
docker compose -f ../docker-compose.full-stack.yml up -d --build
```

**What this command does:** Points Docker Compose at the repository root's full-stack file (`-f ../docker-compose.full-stack.yml`), rebuilds the service images (`--build`), and starts PostgreSQL 16, the Java Control Plane, and the Next.js production Web UI detached in the background (`up -d`).
