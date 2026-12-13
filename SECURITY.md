<div align="center">

<img src="docs/assets/security-3d-architecture.svg" alt="Next-Gen Control Plane 3D Zero-Trust Security Architecture" width="100%"/>

# Security Architecture & Vulnerability Policy

[![TLS](https://img.shields.io/badge/Transport-TLS_1.3_mTLS-10b981?style=for-the-badge)](java-control-plane/src/main/java/com/nextgen/security/TlsConfig.java)
[![PKI](https://img.shields.io/badge/Identity-EC_P--256_SPIFFE-0ea5e9?style=for-the-badge)](java-control-plane/src/main/java/com/nextgen/security/CertificateAuthority.java)
[![At-Rest](https://img.shields.io/badge/Secrets-AES--256--GCM-8b5cf6?style=for-the-badge)](java-control-plane/src/main/java/com/nextgen/controlplane/task/SecretStore.java)
[![Passwords](https://img.shields.io/badge/Auth-PBKDF2_120k_SHA256-f59e0b?style=for-the-badge)](desktop-ui/src/main/java/com/nextgen/desktop/ui/account/PasswordHasher.java)
[![Dependabot](https://img.shields.io/badge/Dependabot-25%2F25_Resolved-22c55e?style=for-the-badge)](#4-dependency-supply-chain--resolved-vulnerabilities)

*Defense-in-depth security architecture, cryptographic trust chain, per-RPC authorization invariants, supply-chain hardening, and vulnerability disclosure policy for **Next-Gen Control Plane**.*

</div>

---

## Table of Contents

1. [Supported Versions & Vulnerability Disclosure](#1-supported-versions--vulnerability-disclosure)
2. [Zero-Trust Network & mTLS Lifecycle](#2-zero-trust-network--mtls-lifecycle)
3. [Defense-in-Depth Control Catalog](#3-defense-in-depth-control-catalog)
   - [3.1 Embedded EC P-256 Certificate Authority & Token Binding](#31-embedded-ec-p-256-certificate-authority--token-binding)
   - [3.2 Transport TLS Provider & Anti-TOFU Posture](#32-transport-tls-provider--anti-tofu-posture)
   - [3.3 Per-RPC Policy & Immediate Serial Revocation](#33-per-rpc-policy--immediate-serial-revocation)
   - [3.4 Dual-Tier Enrollment Rate Limiting & Memory Bounds](#34-dual-tier-enrollment-rate-limiting--memory-bounds)
   - [3.5 Quarantine Admission Gate (`NodeAdmissionGate`)](#35-quarantine-admission-gate-nodeadmissiongate)
   - [3.6 Task Ownership Fencing & Telemetry Integrity](#36-task-ownership-fencing--telemetry-integrity)
   - [3.7 Cryptographic Storage, Key Permissions & Password Hashing](#37-cryptographic-storage-key-permissions--password-hashing)
   - [3.8 Build Context Verification & L4 Port Relay Boundaries](#38-build-context-verification--l4-port-relay-boundaries)
4. [Dependency Supply Chain & Resolved Vulnerabilities](#4-dependency-supply-chain--resolved-vulnerabilities)
5. [Known Security Boundaries & Honest Scope Limits](#5-known-security-boundaries--honest-scope-limits)
6. [Production Hardening Checklist](#6-production-hardening-checklist)

---

## 1. Supported Versions & Vulnerability Disclosure

| Component / Branch | Version | Security Support | Notes |
|---|---|---|---|
| **Java Control Plane & Agent** (`java-control-plane/`) | `1.0-SNAPSHOT` (`main`) | Active | Spring Boot `3.5.16`, Tomcat `10.1.63`, Jackson `2.23.0`, pgjdbc `42.7.15`, gRPC `1.83.1` |
| **Desktop Operator App & `nx` CLI** (`desktop-ui/`, `cli/`) | `1.0-SNAPSHOT` (`main`) | Active | JavaFX `21.0.2`, PBKDF2-HMAC-SHA256 local account security |
| **Web Operator Dashboard** (`web-ui/`) | `0.1.0` (`main`) | Active | Next.js `16.5.1`, React `19.3.0`, `0` npm audit vulnerabilities |
| **Python ML Predictor** (`python-predictor/`) | `main` | Active | gRPC `1.68.0`, Protobuf `5.29.6`, XGBoost `3.2.0`, PyTorch `2.13.0` |

### Reporting a Vulnerability

> [!IMPORTANT]
> Please do **not** open public GitHub issues for unpatched cryptographic flaws, authentication bypasses, remote code execution vectors, or exposed private keys.

1. Use **GitHub Private Vulnerability Reporting** on the repository's **Security** tab (`Security → Advisories → Report a vulnerability`), or contact the repository maintainers directly via private channel.
2. Include the affected module/class path, reproduction steps or Proof of Concept (PoC), `TLS_ENABLED` / `RAFT_ENABLED` configuration flags, and potential security impact.
3. Maintainers target initial acknowledgment within **48 hours** and coordinated remediation timelines matched to CVSS severity.

> [!NOTE]
> Reports relying on default local development convenience settings (`TLS_ENABLED=false`, `SECURITY_ENFORCE_ADMISSION=false`, or H2 in-memory dev mode) are outside the production vulnerability scope unless they represent a bypass when production controls are enabled.

---

## 2. Zero-Trust Network & mTLS Lifecycle

Next-Gen Control Plane enforces a strict **hub-and-spoke outbound-only invariant**: worker nodes (`NodeAgent`, `ROLE=agent`) always initiate persistent outbound HTTP/2 gRPC connections to the Control Plane (`port 50051`). Workers **never open inbound listening ports**, allowing full participation from residential CGNAT networks, university campus firewalls, and dynamic Wi-Fi hotspots without UPnP, port forwarding, or VPN meshes.

```mermaid
sequenceDiagram
    autonumber
    actor Operator
    participant CP as Control Plane (:50051)<br/>RateLimit -> PeerIdentity -> MtlsPolicy -> RaftRedirect
    participant Raft as Raft Quorum (Optional)<br/>TokenReplicationSink
    participant Agent as Worker NodeAgent<br/>(Behind CGNAT / Zero Inbound Ports)

    Operator->>CP: Provide authorized nodeIds (ENROLLMENT_TOKENS)
    CP->>CP: Mint 256-bit secret, print once, persist SHA-256 hash only
    opt RAFT_ENABLED=true
        CP->>Raft: Propose & commit MintEnrollmentTokenCommand (SHA-256 hash)
    end

    Note over Agent: Ships out-of-band public CA cert (NEXTGEN_CA_CERT); TOFU is rejected
    Agent->>Agent: Generate local EC P-256 key pair + self-signed PKCS#10 CSR<br/>(private key NEVER leaves worker)
    Agent->>CP: NodeEnrollment/Enroll over TLS ClientAuth.OPTIONAL<br/>Header: x-nextgen-enrollment-token
    CP->>CP: 1. RateLimitInterceptor (per-IP /64 bucket, then global bucket)<br/>2. EnrollmentTokenInterceptor extracts header token into Context<br/>3. Verify CSR Proof-of-Possession & consume token atomically<br/>4. DISCARD CSR subject -> Bind cert CN to token's nodeId + SPIFFE URI
    CP-->>Agent: Return 30-day EC P-256 Client Certificate

    Note over Agent: gRPC/Netty lacks TLS 1.3 post-handshake auth:<br/>enrollment channel MUST close & rebuild
    Agent->>Agent: Shutdown enrollment channel; build mTLS channel with issued key+cert
    Agent->>CP: Operational RPCs (RegisterNode, Heartbeat, TaskChannel, TunnelPort)
    CP->>CP: MtlsPolicyInterceptor checks PeerIdentity != anonymous,<br/>NotExpired, and !CertificateDenylist.isRevoked(serial) per RPC

    Note over Agent,CP: Automated Background Renewal
    Agent->>CP: NodeEnrollment/RenewCertificate over live mTLS channel (at <= 7d remaining)
    CP->>CP: Issue new cert, atomically add old serial to CertificateDenylist
    CP-->>Agent: Return renewed EC P-256 Certificate
    Agent->>Agent: ControlPlaneConnection.invalidateCurrentChannel() & reconnect
```

---

## 3. Defense-in-Depth Control Catalog

Every inbound gRPC call traverses an explicit ordered interceptor chain configured in [`ControlPlaneServer.buildGrpcServer`](java-control-plane/src/main/java/com/nextgen/controlplane/ControlPlaneServer.java#L537-L596):

| Layer | gRPC Registration Order | Actual Execution Order | Responsibility | Source File |
|---|---|---|---|---|
| **0. Transport** | `NettyServerBuilder.sslContext` | First (TLS Handshake) | JDK TLS provider (`ClientAuth.OPTIONAL`), server EC P-256 cert + CA truststore | [`TlsConfig.java`](java-control-plane/src/main/java/com/nextgen/security/TlsConfig.java) |
| **1. Rate Limit** | Listed last (`NodeEnrollment` only) | Runs 1st on Enrollment | Two-tier token bucket protecting enrollment without throttling 2s heartbeats | [`RateLimitInterceptor.java`](java-control-plane/src/main/java/com/nextgen/security/RateLimitInterceptor.java) |
| **2. Token Extract** | Listed 4th (`NodeEnrollment` only) | Runs 2nd on Enrollment | Extracts `x-nextgen-enrollment-token` metadata header into gRPC `Context` | [`EnrollmentTokenInterceptor.java`](java-control-plane/src/main/java/com/nextgen/security/EnrollmentTokenInterceptor.java) |
| **3. Peer Identity** | Listed 3rd (all services) | Runs after RateLimit/Token | Parses client X.509 certificate via `LdapName` CN extraction + serial capture | [`PeerIdentityInterceptor.java`](java-control-plane/src/main/java/com/nextgen/security/PeerIdentityInterceptor.java) |
| **4. mTLS Policy** | Listed 2nd (all services) | Runs after PeerIdentity | Enforces non-anonymous cert (except `Enroll`), expiry, and live serial denylist | [`MtlsPolicyInterceptor.java`](java-control-plane/src/main/java/com/nextgen/security/MtlsPolicyInterceptor.java) |
| **5. Raft Redirect** | Listed 1st when `RAFT_ENABLED=true` | Runs last (post-auth) | Redirects non-leader callers with `UNAVAILABLE` + `x-nextgen-raft-leader` trailer | [`RaftLeaderRedirectInterceptor.java`](java-control-plane/src/main/java/com/nextgen/controlplane/raft/RaftLeaderRedirectInterceptor.java) |

> [!TIP]
> **Interceptor Ordering Rationale:** Because gRPC `ServerInterceptors.intercept(...)` applies wrappers from right to left, placing `raftRedirect` leftmost guarantees `MtlsPolicyInterceptor` and `PeerIdentityInterceptor` **authenticate every caller before Raft leader checks execute**, preventing unauthenticated probing of follower consensus metadata.

---

### 3.1 Embedded EC P-256 Certificate Authority & Token Binding

Implemented in [`CertificateAuthority.java`](java-control-plane/src/main/java/com/nextgen/security/CertificateAuthority.java), [`EnrollmentTokenStore.java`](java-control-plane/src/main/java/com/nextgen/security/EnrollmentTokenStore.java), and [`NodeEnrollmentServiceImpl.java`](java-control-plane/src/main/java/com/nextgen/controlplane/NodeEnrollmentServiceImpl.java):

- **Curve & Signature Algorithm:** Uses NIST P-256 Elliptic Curve (`secp256r1`) with `SHA256withECDSA` via standard JCA providers (BouncyCastle is used purely as an X.509/PKCS#10 certificate/CSR builder library so no global JCA security provider mutation occurs).
- **Certificate Lifetimes:**
  - Root CA: **3,650 days** (`BasicConstraints(0)` — strict `pathLen=0`, cannot authorize intermediate CAs).
  - Control Plane Server Certificate: **365 days**, bound to configured `TLS_SAN_HOSTS`.
  - Worker Client Certificate: **30 days**, auto-renewed asynchronously by `NodeAgent.CertificateRenewalLoop` within `CERT_RENEW_WINDOW_MINUTES` (default **7 days** remaining).
- **Private Key Custody:** Each `NodeAgent` generates its EC P-256 key pair locally and transmits only a PKCS#10 CSR. Worker private keys **never cross the wire**.
- **Anti-Impersonation CSR Subject Overwrite:** `CertificateAuthority` validates CSR Proof-of-Possession (self-signature over the advertised public key) and then **completely discards the client-supplied CSR subject**, binding the certificate `CN` and `spiffe://nextgen/node/<nodeId>` URI SAN strictly to the `nodeId` associated with the server-minted enrollment token.
- **Zero-Plaintext Token Storage:** [`EnrollmentTokenStore`](java-control-plane/src/main/java/com/nextgen/security/EnrollmentTokenStore.java) mints 256-bit `SecureRandom` tokens encoded in URL-safe Base64, prints plaintext once at bootstrap/minting, persists only the **SHA-256 digest** in memory (`ConcurrentHashMap`), atomically consumes tokens via `ConcurrentHashMap.remove(...)`, and replicates token mint/consume hashes across Raft replicas via `TokenReplicationSink`.
- **Anti-Log-Leak Header Transport:** Tokens travel exclusively in the gRPC metadata header `x-nextgen-enrollment-token`, never inside serialized Protobuf request bodies that might be dumped by `toString()` loggers.

---

### 3.2 Transport TLS Provider & Anti-TOFU Posture

Implemented in [`TlsConfig.java`](java-control-plane/src/main/java/com/nextgen/security/TlsConfig.java) and [`SecurityPolicy.java`](java-control-plane/src/main/java/com/nextgen/security/SecurityPolicy.java):

- **JDK TLS Stack Default:** Defaults to `SslProvider.JDK` (Java 21 ALPN + TLS 1.3). Explicitly avoids bundled BoringSSL/OpenSSL native transport by default after empirical verification showed BoringSSL aborts `ClientAuth.OPTIONAL` + EC P-256 handshakes with `TLSV1_ALERT_INTERNAL_ERROR`. Operators may opt in with `TLS_SSL_PROVIDER=OPENSSL` only after platform verification.
- **No Trust-On-First-Use (TOFU):** TOFU is intentionally rejected because trusting a first-seen server key exposes the initial single-use enrollment token to active MiTM interception. Instead, operators distribute the public `ca.crt` out-of-band via `NEXTGEN_CA_CERT` (~1 KB public artifact).
- **Non-Upgradeable Enrollment Channels:** Because gRPC/Netty does not expose TLS 1.3 post-handshake client certificate renegotiation, a channel used for unauthenticated `NodeEnrollment/Enroll` **cannot be upgraded in place**. `NodeAgent` explicitly tears down the enrollment channel and constructs a fresh mTLS channel carrying the issued certificate.
- **Permissive Rollout Telemetry (`TLS_ENABLED=false`):** Rather than disabling policy checks completely in development/migration clusters, `MtlsPolicyInterceptor` runs in audit mode, counting violations in Prometheus metric `controlplane_mtls_would_deny_total{reason}` so operators can verify certificate readiness before flipping `TLS_ENABLED=true`.

---

### 3.3 Per-RPC Policy & Immediate Serial Revocation

Implemented in [`MtlsPolicyInterceptor.java`](java-control-plane/src/main/java/com/nextgen/security/MtlsPolicyInterceptor.java), [`PeerIdentityInterceptor.java`](java-control-plane/src/main/java/com/nextgen/security/PeerIdentityInterceptor.java), and [`CertificateDenylist.java`](java-control-plane/src/main/java/com/nextgen/security/CertificateDenylist.java):

- **Method-Level Gate:** Only `nextgen.v1.NodeEnrollment/Enroll` is reachable without a client certificate (and only while `ENROLLMENT_ENABLED=true`, allowing operators to seal enrollment post-provisioning without opening or closing firewall ports).
- **Safe DN Parsing:** [`PeerIdentityInterceptor`](java-control-plane/src/main/java/com/nextgen/security/PeerIdentityInterceptor.java) extracts `CN` via `javax.naming.ldap.LdapName`, avoiding naive comma-splitting bugs on escaped DN strings.
- **Per-RPC Instant Revocation (Not Handshake-Only CRL):** Long-lived gRPC HTTP/2 streams bypass TLS handshake-time CRL checks once connected. `CertificateDenylist` maintains an O(1) concurrent set of revoked certificate serial numbers synced immediately on revocation to `revoked.txt` (with `StandardOpenOption.SYNC` and 5-second mtime background reload). Every single incoming RPC checks `denylist.isRevoked(identity.serial())`, terminating compromised or superseded streams immediately on the very next RPC with `UNAUTHENTICATED` (`reason="certificate_revoked"`).
- **One Live Cert Per Node:** Re-enrollment and `RenewCertificate` automatically revoke the node's previous certificate serial number on the server, bounding credential sprawl.

---

### 3.4 Dual-Tier Enrollment Rate Limiting & Memory Bounds

Implemented in [`RateLimitInterceptor.java`](java-control-plane/src/main/java/com/nextgen/security/RateLimitInterceptor.java) and [`RateLimitPolicy.java`](java-control-plane/src/main/java/com/nextgen/security/RateLimitPolicy.java):

- **Scoped to Enrollment Only:** Attached strictly to `NodeEnrollmentServiceImpl` so legitimate operational 2-second heartbeats on `ControlPlaneServiceImpl` are never throttled.
- **Ordering Prevents Self-DoS:** The **per-source IP bucket** is checked **before** the **global bucket**. A single abusive client exhausting its per-IP quota cannot consume global tokens and lock out legitimate workers.
- **Anti-Bypass Protections:**
  - **IPv6 `/64` Prefix Keying:** Keys IPv6 callers by the leading 8 bytes (`v6:<16 hex chars>`) rather than full 128-bit address, closing trivial IPv6 address-rotation bypasses within a single host `/64` allocation and stripping `%scope` identifiers.
  - **Ignores Spoofable `X-Forwarded-For`:** Uses the kernel socket peer attribute (`Grpc.TRANSPORT_ATTR_REMOTE_ADDR`), never trusting attacker-controlled HTTP headers.
  - **Bounded Memory Table:** Caps distinct source buckets at `ENROLL_RATE_MAX_KEYS` (`10,000`), falling back to global rate limiting and incrementing `controlplane_enrollment_ratelimit_table_full_total` rather than allowing unbounded heap growth under spoofed-IP floods.

| Parameter | Environment Variable | Default | Description |
|---|---|---|---|
| Per-IP Burst | `ENROLL_RATE_PER_IP_BURST` | `5` | Burst enrollment calls allowed per source IPv4 or IPv6 `/64` |
| Per-IP Refill | `ENROLL_RATE_PER_IP_REFILL` | `1` | Tokens replenished per refill period per source |
| Global Burst | `ENROLL_RATE_GLOBAL_BURST` | `50` | Cluster-wide burst allowance |
| Global Refill | `ENROLL_RATE_GLOBAL_REFILL` | `10` | Cluster-wide tokens replenished per period |
| Refill Period | `ENROLL_RATE_PERIOD_SECONDS` | `60` | Token bucket replenishment window in seconds |
| Max Key Table | `ENROLL_RATE_MAX_KEYS` | `10000` | Maximum concurrent per-IP buckets held in heap |

---

### 3.5 Quarantine Admission Gate (`NodeAdmissionGate`)

Implemented in [`NodeAdmissionGate.java`](java-control-plane/src/main/java/com/nextgen/security/NodeAdmissionGate.java):

- When enabled via `SECURITY_ENFORCE_ADMISSION=true` (default `false` for compatibility with headless/auto tests), unknown inbound nodes are placed into `PENDING_APPROVAL` quarantine until explicitly approved (`approveNode` -> mints `ADMIT-<sha256-prefix>` ticket) or blacklisted (`rejectNode`).
- Loopback identities (`localhost`, `127.0.0.1`, `::1`, `127.*`, `test-node`) are auto-admitted only for local in-process orchestrators and tests.

---

### 3.6 Task Ownership Fencing & Telemetry Integrity

Implemented in [`ControlPlaneServiceImpl.java`](java-control-plane/src/main/java/com/nextgen/controlplane/ControlPlaneServiceImpl.java) and [`TaskRegistry.java`](java-control-plane/src/main/java/com/nextgen/controlplane/task/TaskRegistry.java):

- **Server-Side Identity Stamping:** When tasks are proactively migrated away from a degraded worker onto a healthy replacement, `markRunning`, `markCompleted`, and `markFailed` bind ownership check against the task's current `assignedNodeId` using server-verified stream/peer identity — never blindly trusting payload node fields.
- **Zombie Suppression:** Delayed or replayed status completions from previously evicted/partitioned workers are atomically rejected and counted under Prometheus metric `controlplane_stale_task_reports_total`.

---

### 3.7 Cryptographic Storage, Key Permissions & Password Hashing

| Mechanism | Class | Cryptographic Primitive & Hardening |
|---|---|---|
| **Secrets at Rest** | [`SecretStore.java`](java-control-plane/src/main/java/com/nextgen/controlplane/task/SecretStore.java) | `AES/GCM/NoPadding` (256-bit key in `<dataDir>/secrets/secret.key`), fresh 12-byte `SecureRandom` IV per write, 128-bit GCM authentication tag, fresh decrypt per `.get()` (no plaintext cache), filename sanitization (`<name>.enc`) blocking path traversal. |
| **PKI & Key File ACLs** | [`PkiPaths.java`](java-control-plane/src/main/java/com/nextgen/security/PkiPaths.java) | Stores PKI artifacts under `${NEXTGEN_PKI_DIR}` (`~/.nextgen/pki` default). Atomically enforces POSIX `0600`/`0700` at creation time (closing TOCTOU windows between create and `chmod`) or Windows owner-only ACLs, exporting `controlplane_pki_permissions_enforced` Prometheus gauge. |
| **Desktop Accounts** | [`PasswordHasher.java`](desktop-ui/src/main/java/com/nextgen/desktop/ui/account/PasswordHasher.java) | `PBKDF2WithHmacSHA256`, **120,000 iterations**, **16-byte** `SecureRandom` per-account salt, **256-bit** derived key, fixed-time bitwise XOR comparison (`constantTimeEquals`), explicit `PBEKeySpec.clearPassword()` wipe in `finally`. |
| **Raft Election & WAL** | [`RaftLog.java`](java-control-plane/src/main/java/com/nextgen/controlplane/raft/RaftLog.java) | `state.meta` (`currentTerm`, `votedFor`) atomically **fsynced** before sending RPC replies; append-only `log.wal` protects every entry with a **CRC32 checksum**, truncating any torn tail lines during crash recovery. |

---

### 3.8 Build Context Verification & L4 Port Relay Boundaries

- **Build Context Verification (`BuildContextStore`, `DockerComposeServiceExecutor`):** Source build contexts uploaded via `UploadBuildContext` compute SHA-256 server-side, return the digest for immediate client verification, stream tarballs down the node's authenticated `TaskChannel`, and re-verify the SHA-256 digest before invoking `tar` + `docker build`. Corrupted payloads fail immediately (`"build context integrity check failed"`).
- **L4 Port Relay (`PortRelayManager`):** Cross-node service links dial through the control plane's outbound `TunnelPort` streams protected by the node-to-server mTLS channel rather than opening direct worker-to-worker ports.
- **Custom Workload Execution Guardrails (`CustomWorkloadExecutor`):** User-uploaded files for `TASK_KIND_CUSTOM_WORKLOAD` undergo strict path-traversal rejection (`resolveSafePath` rejects `..`/absolute paths outside isolated per-task temporary directories deleted in `finally`), bounded output capture (`256 KB` per stream), configurable subprocess tree termination on timeout (`CUSTOM_TASK_TIMEOUT_SECONDS`, default `120s`, max `3600s`) or cancellation, and a node opt-out kill-switch (`CUSTOM_TASK_EXEC_ENABLED=false`).

---

## 4. Dependency Supply Chain & Resolved Vulnerabilities

All transitive and direct vulnerabilities reported by GitHub Dependabot (25 alerts total) and OSV advisories in the Java Maven and Next.js Web UI ecosystems have been remediated and verified (`0` npm audit vulnerabilities across 553 dependencies; all Python dependencies verified `0` CVEs on OSV):

| Ecosystem | Package / Artifact | Prior Vulnerable Version | Remediated Version | Dependabot Alert(s) / CVEs Addressed |
|---|---|---|---|---|
| **Maven** | `org.postgresql:postgresql` | `42.7.4` | **`42.7.15`** | **#15, #16, #17** — Channel-binding authentication fallback/downgrade & SCRAM PBKDF2 DoS |
| **Maven** | `com.fasterxml.jackson:jackson-bom` (`jackson-databind`) | `2.22.1` | **`2.23.0`** | **#10, #13, #14** — Duration/XMLGregorianCalendar DoS, quadratic forward-ref completion, unknown raw type ID retention |
| **Maven** | `org.springframework.boot:spring-boot-starter-*` | `3.3.5` | **`3.5.16`** | Framework security maintenance baseline (`spring-webmvc 6.2.19`) |
| **Maven** | `org.apache.tomcat.embed:tomcat-embed-{core,el,websocket}` | `10.1.31` | **`10.1.63`** | Embedded servlet container security fixes |
| **npm (`web-ui`)** | `next` & `eslint-config-next` | `16.4.3` | **`16.5.1`** | **#20, #21, #22, #27, #28, #29, #30, #31, #32** — SVG bypass in image optimization, self-hosted response/cache disclosure |
| **npm (`web-ui`)** | `websocket-driver` (via `overrides`) | `0.7.5` | **`0.8.3`** | **#33, #34, #35, #36, #37, #39, #41, #42** — Crafted client message DoS, server crash, close-frame memory exhaustion |
| **npm (`web-ui`)** | `cross-spawn` (via `overrides`) | `7.0.6` | **`7.1.2`** | **#38** — Windows argument injection via backslash-quote sequences |
| **npm (`web-ui`)** | `minimatch` (via `overrides`) | `3.1.5` / `10.2.6` | **`11.0.12`** | **#18** — ReDoS / globparts amplification DoS |
| **Python** | `grpcio`, `protobuf`, `xgboost`, `torch`, `numpy`, `pandas`, `prometheus-client` | Pinned in `requirements.txt` | **Verified Clean** | **0 known CVEs** on OSV (`grpcio==1.68.0`, `protobuf==5.29.6`, `xgboost==3.2.0`, `torch==2.13.0`, etc.) |

> [!NOTE]
> Upgrading `spring-boot-starter-*` beyond `3.5.x` to `4.x` requires breaking Flyway package migrations; `3.5.16` paired with an explicit `tomcat-embed-*` pin at `10.1.63` and `jackson-bom` `2.23.0` delivers the maximum compatible Spring Boot 3 security baseline.

---

## 5. Known Security Boundaries & Honest Scope Limits

In keeping with this repository's practice of documenting real behavior rather than glossing over constraints:

1. **Development-Friendly Defaults:** `TLS_ENABLED`, `SECURITY_ENFORCE_ADMISSION`, and `RAFT_ENABLED` all default to `false` so single-laptop development and automated tests launch cleanly without pre-provisioned PKI volumes. **Operators must opt into `TLS_ENABLED=true` before exposing port `50051` to untrusted networks.**
2. **REST API CORS & Legacy JSON Port (`:8080` / `:8085`):** [`WebMvcConfig.java`](java-control-plane/src/main/java/com/nextgen/controlplane/spring/WebMvcConfig.java) permits `allowedOriginPatterns("*")` with `allowCredentials=false`, and port `8085` exposes unauthenticated cluster status JSON for local operator convenience. Treat `:8080` and `:8085` as **internal management interfaces**; never expose them directly to the public internet without an authenticating reverse proxy (TLS termination + SSO/Basic/mTLS). Remember also that `TASK_KIND_CUSTOM_WORKLOAD` runs subprocesses inside isolated temporary directories (without container/seccomp OS sandboxing), so never expose unauthenticated `:8080` custom-task submission endpoints on untrusted networks (or disable via `CUSTOM_TASK_EXEC_ENABLED=false`).
3. **Single-Trusted-Operator `PortRelayManager` Scope:** L4 TCP tunnels via `PortRelayManager` ride over node-to-control-plane mTLS channels, but relay port access from consumer containers is routed by reserved `tunnel_id` / port rather than per-project mutual authentication tokens.
4. **Shared Filesystem PKI Volume in Raft Mode:** 3-replica Raft clusters synchronize `serial.txt`/`index.txt` safely because `RaftLeaderRedirectInterceptor` serializes all `CertificateAuthority` issuance through the single Raft leader (`ROLE=pki-init` bootstraps shared PKI prior to startup). However, replicas still rely on a shared PKI volume rather than independent HSMs/distributed CA shards.
5. **Actuator Hardening Baseline:** [`application.properties`](java-control-plane/src/main/resources/application.properties) restricts Spring Actuator web exposure strictly to `health,info` with `management.endpoint.health.show-details=never`.

---

## 6. Production Security Hardening Checklist

Before deploying Next-Gen Control Plane on a public VPS or across WAN nodes:

- [ ] **Enable mTLS Enforcement:** Set `TLS_ENABLED=true` on the control plane and every worker node, and pass exact public DNS names/IPs in `TLS_SAN_HOSTS`.
- [ ] **Persist CA Volume:** Mount a persistent volume at `${NEXTGEN_PKI_DIR}` (default `~/.nextgen/pki`); if ephemeral storage is used, control-plane restarts mint a new root CA and invalidate every worker certificate.
- [ ] **Ship Root CA Out-of-Band:** Distribute only the public `ca.crt` (`NEXTGEN_CA_CERT`) to workers — **never** `ca.key`.
- [ ] **Bootstrap via Ephemeral Tokens & Seal Enrollment:** Provide distinct authorized node IDs in `ENROLLMENT_TOKENS`, distribute the server-printed `NEXTGEN_ENROLLMENT_TOKEN` values securely, verify all workers via `controlplane_mtls_would_deny_total` == `0` prior to rollout, and set `ENROLLMENT_ENABLED=false` once fleet provisioning completes.
- [ ] **Optional Quarantine Gate:** Set `SECURITY_ENFORCE_ADMISSION=true` when operator UI approval is desired before remote hosts execute tasks.
- [ ] **Lock Down Management & DB Ports:** Expose only gRPC `:50051` publicly; restrict Spring REST `:8080`, Node JSON `:8085`, Prometheus `:9090`/`:9091`, PostgreSQL `:5432`, Raft peer ports, and Python Predictor `:50052` to private VPC/loopback interfaces or an authenticating reverse proxy.
- [ ] **Protect `secret.key`:** Back up `<dataDir>/secrets/secret.key` securely under owner-only permissions (`0600` / Windows owner ACL).
