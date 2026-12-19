# Paystream threat model (STRIDE)

| | |
|---|---|
| **Status** | Draft with the Phase 13 design (`docs/phases/phase-13-security-hardening.md`); updated by every Phase 13 PR |
| **Scope** | The system as built through Phase 12: api-gateway, 7 services, MySQL, Redis, Kafka, the acquirer simulator, merchants' webhook endpoints, the local Compose stack and CI. The AWS deployment (Phase 17) is in scope as a design only: its controls are listed, not tested |
| **Method** | Data-flow diagram → trust boundaries → STRIDE per element that crosses a boundary → existing control (with the test that proves it) or gap → decision |
| **Companion** | `docs/security/checklist.md` (the exit criterion's checklist) |

**Ground rules.** A control counts as "in place" only if a test or a CI job proves it. A control that exists only in the design is "planned", with its phase. Nothing here claims PCI DSS compliance: Paystream stays out of scope by never handling card numbers (blueprint §15.3).

---

## 1. What we protect

| Asset | Where | Why it matters | Worst case |
|---|---|---|---|
| A1 Money movements (payments, captures, refunds) | payment_db, Kafka, acquirer | Money | A refund or capture nobody asked for |
| A2 The ledger | ledger_db | The books; balances and fees are derived from it | Entries changed after the fact |
| A3 API keys, dashboard passwords, refresh tokens | merchant_db (hashed), clients | Whoever holds them acts as the merchant | Key theft → payments and refunds in the merchant's name |
| A4 Signing keys: passport (gateway), access tokens (merchant-service), webhook secrets (notification, encrypted) | memory / config / notification_db | Forge any identity; forge webhooks | Full impersonation of any merchant to every service |
| A5 Merchant data across tenants | every `*_db`, reporting archive | Confidentiality between merchants | Merchant A sees B's payments |
| A6 Personal data (dashboard users' emails) | merchant_db | Privacy law | Leak through logs or responses |
| A7 Operator actions (rebuild projections, reconciliation rescan) | management ports | Can change what merchants see | A stranger rebuilds or rescans at will |
| A8 Secrets of the environment (DB passwords, peppers, AES key) | `.env`, env vars, Secrets Manager (Phase 17) | Unlock everything above | Credentials in Git, a jar or a log |
| A9 The supply chain (dependencies, CI) | Maven Central, GitHub Actions | Code we run but didn't write | A known-vulnerable library in production |

Not an asset here: card numbers and CVVs. Instruments are simulated tokens (`tok_visa`); there is no field that could hold a PAN.

---

## 2. Data flow and trust boundaries

```mermaid
flowchart LR
    subgraph TB0["TB0 Internet (untrusted)"]
        M["Merchant server<br/>(API key)"]
        U["Dashboard user<br/>(password → JWT)"]
        WH["Merchant webhook endpoint"]
        ATK["Anyone"]
    end
    subgraph TB1["TB1 Edge"]
        GW["api-gateway :8080<br/>authN, rate limit, passport minting"]
    end
    subgraph TB2["TB2 Service network (private)"]
        MS["merchant-service"]
        PS["payment-service"]
        AS["authorization-service"]
        LS["ledger-service"]
        NS["notification-service"]
        RS["reconciliation-service"]
        RP["reporting-service"]
        MGMT["management ports 81xx<br/>health, prometheus, ops endpoints"]
    end
    subgraph TB3["TB3 Data (private)"]
        DB[("MySQL: one schema + user per service")]
        RD[("Redis")]
        K[["Kafka"]]
    end
    subgraph TB4["TB4 Third party"]
        ACQ["Acquirer (simulator)"]
    end
    OP["Operator"]
    M -->|HTTPS, API key| GW
    U -->|HTTPS, password / JWT| GW
    ATK -.-> GW
    GW -->|"passport JWT (ES256, 60 s)"| MS & PS & LS & NS & RP
    PS & LS & NS & RS & RP & MS --> DB
    GW --> RD
    PS & AS & LS & NS & RS & RP & MS <--> K
    AS -->|HTTPS, acquirer key| ACQ
    NS -->|"HTTPS, signed, SSRF-guarded"| WH
    OP -->|"today: no authentication"| MGMT
```

| Boundary | Crossed by | What may cross |
|---|---|---|
| TB0 → TB1 | every client request | Only `/v1/**` and the gateway's JWKS; everything else 404 at the gateway |
| TB1 → TB2 | gateway → services | A request carrying a gateway-signed **passport** (60 s); services accept nothing else (raw API keys and user JWTs are refused) |
| TB2 → TB3 | services → data | One database user per service with least privilege (ADR-0014); Redis password; Kafka **without authentication today** |
| TB2 → TB0 | webhooks | HTTPS to merchant URLs, SSRF-checked at registration and at send time, signed |
| TB2 → TB4 | authorization-service → acquirer | API key header; breakers and bulkheads (Phase 11) |
| Operator → TB2 | management ports | Operator token (13a; was gap G1, §4) |

---

## 3. STRIDE per element

Legend: ✅ in place, with its evidence · 🟡 partial · ❌ gap (→ decision in the Phase 13 doc) · ➡ planned in a later phase · ⚪ accepted risk.

### 3.1 api-gateway (TB0 → TB1)

| STRIDE | Threat | Control | Status |
|---|---|---|---|
| S | Stolen or guessed API key | 256-bit secrets, HMAC-SHA256 with a pepper, constant-time compare, revocation in seconds over Kafka (Phase 2, 6) | ✅ `ApiKeyGatewayIT`, `RevocationConsumerIT` |
| S | Password guessing on login | Per-user lockout with a counter under a row lock; gateway rate limit per route | ✅ `AuthIT`, `MerchantUserTest` (lockout); `EdgeGatewayIT` (login rate limit per IP) |
| S | Stolen access token after logout | Logout revokes the refresh-token family; the access token stays valid ≤ 15 min | ⚪ (P13-8) |
| T | Request changed in transit | TLS (ALB in AWS); locally plain HTTP | ➡ Phase 17 (TLS); request signing: P13-7 |
| T | Client forges identity headers (`X-Merchant-Id`) | Gateway strips them; services trust only the signed passport | ✅ `EdgeGatewayIT.spoofableHeadersAreStripped` |
| R | Merchant denies an action | Request ids on every response; audit events for key and user actions; webhook endpoint changes audited (13c) | ✅ `AuthIT`, `ApiKeyIT`, `EndpointAuditIT` |
| I | Error bodies leak internals | Problem+JSON with a code and a safe message; stack traces only in logs | ✅ `PaystreamWebAutoConfigurationTest` |
| I | Responses cached by an intermediary; content sniffed | **13c:** the gateway sets `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer` on every response | ✅ `EdgeLimitsGatewayIT` |
| D | Request floods | Per-route token buckets in Redis, local fallback, per-backend breakers (Phase 11) | ✅ `GatewayFaultIT` |
| D | Huge headers or bodies | **13c:** headers ≤ 16 KB (431), bodies ≤ 1 MB (413, also for chunked bodies), checked before authentication | ✅ `EdgeLimitsGatewayIT` |
| E | Reaching internal paths (`/internal/**`, `/actuator/**`) through the gateway | Only declared routes exist; everything else 404 | ✅ `EdgeGatewayIT.internalAndUnknownPathsAreNotRouted` |

### 3.2 Services behind the gateway (TB1 → TB2)

| STRIDE | Threat | Control | Status |
|---|---|---|---|
| S | Calling a service directly with no or forged passport | ES256 signature, issuer, audience, 60 s lifetime; `anyRequest` needs an identified caller | ✅ `PassportSecurityAutoConfigurationIT`, `PassportSecurityIT` |
| E | Merchant A reads B's resources | Every query scoped by the passport's merchant; cross-tenant → 404 | ✅ per-service ITs (Phase 3, 9, 10, 12) |
| E | API key does a dashboard-only action, or a VIEWER writes | `requireUser`, role → permission map, checked in the application layer | ✅ Phase 2/10 ITs |
| I | Secrets in logs (keys, tokens, emails, webhook secrets) | Code never logs them (reviewed in this phase). **13b:** canary ITs fail if a flow logs one, masked or not; `SecretRedactor` masks every text value of every JSON log line as a safety net | ✅ `LogCanaryIT`, `SecretRedactorTest` |
| I | Personal data in events (kept forever by the reporting archive) | P5-6: no free text or personal data in events; contract test on field names | ✅ `NoPersonalDataTest` |

### 3.3 Management ports and operator actions (Operator → TB2)

| STRIDE | Threat | Control | Status |
|---|---|---|---|
| S / E | Anyone who can reach `:8186`/`:8187` runs `POST /actuator/reconciliation` or `/actuator/projections` | **13a:** named operator tokens on every actuator endpoint except `GET` health/info/prometheus (P13-2). *Before 13a:* reconciliation was open to anyone; reporting answered 401 to everyone, because Boot copies the passport chain into the management context (phase-13 §12.1). Ports still listen on all interfaces locally (§12.3) | ✅ `OperatorSecurityIT`, `OperatorAccessIT` (recon, reporting) |
| R | Who ran a rebuild? | **13a:** `paystream.audit` event per call (operator, action, outcome), refused calls included; `paystream.ops.actions` counter (P13-4). Locally a log file can be edited (P13-4 limitation) | ✅ `OperatorSecurityIT` |
| I | `/actuator/prometheus` readable by anyone on the network | Metrics carry no merchant ids or personal data (checked in this phase: no metric is tagged with a merchant) | ⚪ private network; read-only |
| D | Repeated rebuilds hold consumers back (phase-12 §14.2) | One run at a time (named lock); only named operators can start one (13a) | ✅ `RebuildIT`, `OperatorAccessIT` |

### 3.4 Data stores (TB2 → TB3)

| STRIDE | Threat | Control | Status |
|---|---|---|---|
| T | A service changes another service's data | One schema and user per service, no cross-grants (ADR-0014) | ✅ `LedgerGrantsIT`, `NotificationGrantsIT`, `ReportingGrantsIT` |
| T | The ledger or the reporting archive is edited | No UPDATE/DELETE grants for the app users | ✅ `LedgerGrantsIT`, `ReportingGrantsIT` |
| T / R | The merchant **audit log** is edited or deleted by the app | **13c:** SELECT and INSERT only on `audit_events` (merchant and notification) | ✅ `MerchantGrantsIT`, `NotificationGrantsIT` |
| I | Webhook signing secrets read from the database | AES-256-GCM with a key outside the database (Phase 10) | ✅ `SecretCipherTest` |
| I | Data at rest / in transit to MySQL, Redis | Local: none. AWS: RDS/ElastiCache encryption and TLS | ➡ Phase 17 |
| S / T | Any process on the network produces to Kafka (e.g. a fake `payment.captured` that the ledger books) | **None locally.** Consumers trust every record on their topics | ➡ Phase 17 (MSK with IAM or SASL/SCRAM + per-service ACLs: each service may write only its own topics). ⚪ until then (private network) |

### 3.5 Outbound: webhooks and the acquirer

| STRIDE | Threat | Control | Status |
|---|---|---|---|
| S | Someone forges a Paystream webhook to a merchant | HMAC-SHA256 signature with timestamp; README shows verification | ✅ `SignerTest`, `DeliveryIT` |
| E | SSRF: a webhook URL pointing at metadata or internal hosts | HTTPS only, private/link-local/metadata IPs refused at registration and at send time, no redirects | ✅ `UrlPolicyTest`, `EndpointApiIT` |
| I | The acquirer key leaks | Env var; never logged; `X-Api-Key: …` masked in JSON logs (13b) | ✅ `SecretRedactorTest` |

### 3.6 Secrets, build and supply chain

| STRIDE | Threat | Control | Status |
|---|---|---|---|
| I | Secrets committed to Git | gitleaks in CI on every push and PR; `.env` git-ignored; `application.yml` has placeholders only | ✅ CI `secrets` job |
| I | LOCAL-ONLY defaults used in a real environment | They live in `application-local.yml`, packaged into every jar. **13b:** with `local` active, startup fails unless every infrastructure address is loopback | ✅ `LocalProfileGuardTest` (every service) |
| I | Secrets inside build artifacts (jars; images from Phase 16) | **13b:** CI scans every service jar (own classes, resources, paystream libs) with the repo's gitleaks rules; images in Phase 16 | ✅ jars (`scan-jars.sh`) |
| T | A dependency with a known vulnerability | **13c:** CycloneDX SBOMs + OSV-Scanner on every CI run and weekly; expiring ignores. Finds only *known* vulnerabilities | ✅ `scripts/ci/osv-scan.sh` |
| T | A compromised GitHub Action | Actions pinned to commit SHAs (13c), `permissions: contents: read`; downloaded tools checksum-verified | ✅ |

---

## 4. Gaps found (input to the Phase 13 decisions)

| # | Gap | Severity | Decision |
|---|---|---|---|
| G1 | Management ports: unauthenticated writes, all interfaces | **High** for reconciliation (anyone on the network could trigger a run). For reporting the measured state was different: 401 for everyone, so the ops endpoint was unusable (phase-13 §12.1) | P13-2 ✅ 13a; P13-3 not built (§12.3) |
| G2 | Operator actions leave no trace | Medium | P13-4 ✅ 13a |
| G3 | LOCAL-ONLY defaults usable outside a laptop; artifacts not scanned | Medium | P13-6 ✅ 13b |
| G4 | No safety net if a secret or an email reaches a log | Medium | P13-5 ✅ 13b (JSON logs) |
| G5 | Merchant audit log editable by the app | Medium | P13-10 ✅ 13c |
| G6 | Webhook endpoint changes not audited (Phase 10 P10-12 deferral) | Low | P13-10 ✅ 13c |
| G7 | No API security headers; request size limits not set | Low | P13-11 ✅ 13c |
| G8 | No dependency vulnerability scan, no SBOM | Medium | P13-9 ✅ 13c (first scan: 48 known vulnerabilities, fixed) |

## 5. Accepted risks (reviewed again in Phase 17)

| Risk | Why accepted now | Revisit |
|---|---|---|
| Access token valid ≤ 15 min after logout | Short life; refresh family revoked; a denylist adds a Redis lookup to every dashboard request (P13-8) | When a dashboard exists |
| Kafka without authentication locally | Private network on a laptop; the fix is the managed broker's IAM/ACLs | Phase 17 |
| No TLS inside Compose | Laptop only; ALB + managed services in AWS | Phase 17 |
| Request signing not offered (P13-7) | TLS already protects integrity in transit; signing helps only against a party that can read TLS traffic but not steal the key | If a merchant needs it |
