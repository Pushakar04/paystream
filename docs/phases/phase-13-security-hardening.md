# Phase 13: Security hardening (operator access, log masking, secrets, supply chain, threat model)

| | |
|---|---|
| **Status** | Design **approved** (P13-1..12, §11); **13a** merged (§12): operator tokens and audit on the management ports. **13b** merged (§13): log redaction + canaries, local-profile guard, secrets inventory, jar scan. **13c** merged (§14, PR #50): DB grants, audit, edge limits, SBOM + OSV scan. **Phase complete**, tagged `phase-13` |
| **Branch** | `phase/13-security-hardening` (design), `phase/13a-operator-access`, `phase/13b-masking-secrets` |
| **Blueprint sections** | §15 Security architecture (15.1 trust boundaries, 15.2 controls), §2.4 failure scenarios, FR-12 (admin/ops), §19.2 row 13 |
| **Exit criteria (blueprint §19.2)** | **Security checklist complete; no secrets in repo/images.** |
| **Deliverables** | `docs/security/threat-model.md` (STRIDE), `docs/security/checklist.md` (the exit criterion), code for the gaps they found |
| **Planned PRs** | **13a** operator access: authentication on the management ports, loopback binding locally, an audit line per operator action · **13b** log masking (a safety net) with canary tests, the local-profile guard, a secrets inventory, jars scanned for secrets in CI · **13c** dependency scan + SBOM, Actions pinned by SHA, append-only merchant audit log, webhook-change audit, gateway security headers and size limits; E2E `scripts/e2e/phase-13.sh`; learning doc |
| **Headline challenges** | (1) **The management ports are open**: `POST /actuator/projections` and `/actuator/reconciliation` run for anyone who can reach the port, and the port listens on every interface (§2.2). (2) **"Masking" is not a control you can lean on**: the control is not logging secrets; masking only catches mistakes (§2.4). (3) **"No secrets in images" while no image exists yet** (§2.6). (4) **Request signing adds little on top of TLS** (§2.8) |

---

## 1. Business problem

Phases 2–12 built security into each feature: hashed API keys, a gateway-signed passport, tenant checks, append-only ledgers, signed webhooks, an SSRF guard. Nobody has yet looked at the **whole** system from an attacker's side. Two questions are still open:

1. **What can someone do who isn't supposed to?** That includes a stranger on the same network, a leaked log file, a vulnerable library, and a teammate who runs the wrong profile.
2. **Can we show it?** "We hash keys" is a claim. A test that fails when it stops being true is evidence.

- **Paystream example.** At 14:00 a developer runs reporting-service on a laptop in a café. At 14:05 someone on the café Wi-Fi sends `POST http://<laptop>:8187/actuator/projections {"action":"rebuild"}`. Today that works: no credential is asked for, and the port is open on every interface.
- **In simple words.** We locked the front door (the gateway) carefully, and left the staff door (the management port) unlocked, trusting that only staff know where it is.
- **The concept.** **Defence in depth** and **trust boundaries.** Every place where data or commands cross from a less trusted zone to a more trusted one needs its own check. "It's on the private network" is one layer, not the only one.
- **Ohh, so this is that.** A threat model is the walk around the building that finds the staff door.

### 1.1 What Phase 13 delivers

- A **STRIDE threat model** of the system as built (`docs/security/threat-model.md`): assets, trust boundaries, threats per element. Each threat is mapped to the control that answers it and the test that proves it, or to a gap.
- A **security checklist** (`docs/security/checklist.md`): every control either done with evidence, moved to a named phase, or an accepted risk. This is the exit criterion.
- Code for the gaps (G1–G8 in the threat model §4), in three PRs.

Out of scope (and where it goes):
- TLS, encryption at rest, Kafka authentication and ACLs, WAF: **Phase 17**. They are properties of the AWS deployment, not of the code.
- Container hardening and image scanning: **Phase 16**, because no images exist yet.
- An admin API (`/admin/v1/...`: DLT replay, outbox stats, saga resolution, FR-12). §2.9 explains why the operator credential built here is the prerequisite, not the feature.
- PCI DSS: out of scope by design (blueprint §15.3: tokens only).

---

## 2. System design

### 2.1 How the review was done (the threat model in one page)

1. **Assets** (A1–A9): money movements, the ledger, credentials, signing keys, other merchants' data, personal data, operator actions, environment secrets, the supply chain.
2. **Trust boundaries** (TB0–TB4): internet → gateway → services → data, plus outbound (webhooks, acquirer) and the operator's way in.
3. **STRIDE per element that crosses a boundary.** For each element, check Spoofing, Tampering, Repudiation, Information disclosure, Denial of service and Elevation of privilege.
4. **For each threat:** a control plus a test that proves it (✅), or a gap (❌), a later phase (➡), or an accepted risk (⚪).

Result: of 34 threat rows, **16 are covered by tested controls**, **5 partly**, **8 have no control**, and **5 are moved to a later phase or accepted**. The partial and missing ones are grouped into **8 gaps (G1–G8)**. Details are in the threat model; the decisions below address the gaps.

- **Paystream example.** Take the passport (TB1 → TB2):
  - **S**poofing: could someone forge one? It is signed with ES256 and lives 60 s, and `PassportSecurityIT` proves a forged one is refused.
  - **E**levation: could an API key reach a dashboard-only action? `requireUser` refuses it, with an IT.
  - Both are covered.
  Now the management port: **S** and **E** have no control at all. That is G1.
- **In simple words.** STRIDE is a checklist of six ways to misbehave, asked of every door.
- **The concept.** STRIDE (Microsoft, 1999) maps each letter to the property it breaks: authenticity, integrity, non-repudiation, confidentiality, availability, authorization.
- **Ohh, so this is that.** The six questions an interviewer asks about any endpoint: who are you, can you change it, can you deny it, can you see too much, can you knock it over, can you do more than allowed.

### 2.2 Challenge: the management ports are an open door (G1, P13-2, P13-3)

What is there today:

| Service | Management port | Operator endpoints | Who can call them |
|---|---|---|---|
| reconciliation-service | 8186 | `GET`/`POST /actuator/reconciliation` (rescan, run) | **anyone who can reach the port** |
| reporting-service | 8187 | `GET`/`POST /actuator/projections` (verify, rebuild) | **anyone who can reach the port** |
| gateway, authorization, ledger, notification | 8180, 8183–8185 | health, info, prometheus (read-only) | anyone; read-only, no merchant data in labels |
| merchant, payment | none (actuator on the main port) | health, info, prometheus only | passport chain; those three are open GETs |

Why the passport check doesn't cover these: with `management.server.port` set, Spring Boot serves actuator from a **separate child web context**, and the service's `SecurityFilterChain` isn't applied to it. Evidence: `scripts/e2e/phase-12.sh` calls `POST :8187/actuator/projections` with plain `curl`, no credential, and it succeeds. Phases 9 and 12 recorded "operator authentication: Phase 13" (P9-12, phase-12 §14.2). This is that work.

> **Corrected in 13a (§12.1).** The table and the evidence above are right for reconciliation-service and **wrong for reporting-service**. Spring Boot *does* copy the service's `springSecurityFilterChain` into the management child context. reporting has had the security starter since 12b, so `/actuator/projections` answered **401** to every caller, and no operator could get the gateway passport it asked for: the endpoint was **unusable, not open**. reconciliation had no security starter at all, so its rescan really was open.

**Proposal (P13-2): named operator tokens, checked on the management port.**

- **Token format.** `pso_<operator>_<43 base64url>`, for example `pso_alice_…`. The 256-bit random secret makes hashing with plain SHA-256 enough. The same reasoning as API keys applies (blueprint §15.2): a slow hash protects guessable passwords, and a 256-bit token isn't guessable.
- **Configuration per service.** `paystream.ops.operators` holds `name → SHA-256(token)`, from a secret (env var locally; Secrets Manager in Phase 17). Removing a name revokes that operator at the next restart.
- **Enforcement.** A security filter registered **in the management context**:
  - `GET` health, info and prometheus stay open (scrapers and probes don't carry credentials);
  - every operator endpoint requires `Authorization: Bearer pso_…`;
  - anything else on the port is refused;
  - 401 without a valid token, with the same Problem+JSON as everywhere.
  - The comparison is constant-time, over the hash.
- **Who has which rights.** Every named operator may call every operator endpoint of the services that list them. There are no roles yet, because there are two endpoints and both are operational repairs.
- **Local credential.** A LOCAL-ONLY operator token for laptops (in `application-local.yml`, and printed in the README like the local `.env` values). The E2E scripts for Phases 9 and 12 send it.

Why not something else:

| Option | Why not (now) |
|---|---|
| Keep "private network only" | One misconfigured security group, or one laptop on public Wi-Fi, and the door is open. That is the gap itself |
| One shared password (HTTP Basic) | No identity: the audit line (P13-4) could only say "someone with the password". Rotation means telling everyone |
| An operator passport through the gateway (a `PLATFORM_ADMIN` user who logs in) | Needs an operator identity model: users outside any merchant, MFA, a login flow, routing management traffic through the public edge. That is the admin API's job (§2.9), and the wrong order: management traffic shouldn't cross the public edge at all |
| mTLS from a bastion | The right production answer, and it fits Phase 17 (certificates, a private CA). The tokens stay useful behind it as the "who" |

**Proposal (P13-3): bind management ports to loopback on laptops.** Set `management.server.address: 127.0.0.1` in every `application-local.yml`. Containers (Phase 16) keep `0.0.0.0` so Prometheus can scrape them, behind a security group that admits only the monitoring and bastion hosts (Phase 17). P13-2 still applies in both places; binding is the second layer, not the first.

- **Ohh, so this is that.** The staff door gets a lock (P13-2). On a laptop it also moves to the inside of the building (P13-3).

### 2.3 Operator actions leave a trace (G2, P13-4)

Each operator call writes one structured log event on a dedicated logger, `paystream.audit`:
- `audit.operator`, `audit.action` (for example `projections.rebuild`), `audit.outcome` (`ok` / `refused` / `failed`);
- the request id and the client address;
- never the token.

A counter `paystream.ops.actions{action,outcome}` records the same. Refused calls (401) are logged too, because a burst of 401s on a management port is itself a signal.

Why a log event and not a table: the two operator endpoints live in services whose databases are projections (reporting) or a work queue (reconciliation). An audit table in each would be a third and fourth audit table with no reader. In AWS (Phase 17) the log group gets a retention lock, which makes it write-once. **Limitation, documented:** locally, a log file can be edited. The merchant audit log (P13-10) stays a database table, because merchants read it through the API.

### 2.4 Challenge: masking is a safety net, not the control (G4, P13-5)

The control is **not logging secrets in the first place**. The review for this phase checked every `log.*` call in `services/` and `libs/`: none takes a key, token, password, secret or email. Masking exists for what a code review can't see:
- a library's exception message that quotes a header or a request line;
- a `toString()` that includes a field someone adds next year;
- a SQL error that echoes a value.

**Proposal.** One redaction function applied to every string value of every log event, including the message, the stack trace and MDC values. It hooks into Spring Boot's structured JSON logging, which the services already use: a `StructuredLoggingJsonMembersCustomizer` with a value processor. Rules, each written to keep enough to debug and remove the secret:

| What | Pattern (sketch) | Logged as |
|---|---|---|
| API key | `ps_(test\|live)_<12>_<49>` (the gitleaks rule) | `ps_test_01HX…_***` (prefix kept: it is public, and it's what support asks for) |
| Operator token | `pso_<name>_<43>` | `pso_alice_***` |
| Refresh token | `rt_<43>` | `rt_***` |
| Webhook secret | `whsec_…` | `whsec_***` |
| JWT (passport, access token) | `eyJ….eyJ….…` | `eyJ***` |
| `Authorization:`/`Bearer` values | header-shaped text | `Bearer ***` |
| Email | `local@domain` | `a***@example.com` (first character and domain kept) |
| A 13–19 digit run that passes Luhn | defence only: no card number should exist | `****1111` |

**Not masked:** public ids (`pay_…`, `mer_…`, `evt_…`), request ids, amounts. A redactor that removes too much makes incidents undebuggable, and that pushes people to turn it off. Tests assert those survive (F13-f).

**Proof (F13-e, the canary test).** ITs run real flows with known values: register, log in, create and rotate an API key, refresh, register and rotate a webhook endpoint, and an error path that throws with the secret in its message. They capture the logs and assert that **none of the values appears**, not even once. The test fails if anyone ever logs one, masked or not, outside a rule.

- **Paystream example.** A future change logs `"refresh failed for " + request`, and the request record's `toString()` includes `rt_9fK…`. Without masking, every refresh token in that log file is usable by whoever reads the log. With it, the line says `rt_***`, and the canary test still fails, so the bug is found before merge.
- **Ohh, so this is that.** A seatbelt (masking) plus a crash test (canary). Neither replaces careful driving (not logging secrets).

### 2.5 Secrets: where they live, and keeping laptop values on laptops (G3, P13-6)

**Inventory (written in 13b as `docs/security/secrets.md`).** Every secret gets a row:
- what it is;
- which service reads it;
- the env var;
- the local source (`.env` / `application-local.yml`, LOCAL-ONLY);
- the Phase 17 source (Secrets Manager or SSM);
- how it rotates (for example, the API-key pepper has versions; the webhook AES key has a key id; passport keys rotate through the JWKS).

A secret without a row is a bug.

**The gap: `application-local.yml` is inside every jar.** It holds the LOCAL-ONLY defaults: DB passwords, the pepper, the webhook AES key, and from 13a the local operator token. `SPRING_PROFILES_ACTIVE=local` on a real host would quietly use them.

**Proposal: the `local` profile refuses anything that isn't a laptop.** At startup, with `local` active, a guard checks every configured infrastructure address: the JDBC URL host, Redis, Kafka bootstrap servers, and the passport JWKS URI. If any host is not loopback (`localhost`, `127.0.0.1`, `::1`), startup fails with a message naming the property.

- **Paystream example.** Someone copies a laptop run configuration to a staging VM and points `DB_HOST` at RDS. The service refuses to start: "profile local is for this machine only: spring.datasource.url points to db.internal". The LOCAL-ONLY password never reaches a real database.
- Alternatives:
  - **Keep local defaults out of the jar.** This breaks `make run-*` (`java -jar`), and Phase 16 images would need a separate config anyway.
  - **Fingerprint the known local values.** Brittle: every new local secret must be remembered.

**Jars scanned in CI.** After `verify`, unpack every service jar and run gitleaks over the contents with the repository's rules. The allowlist stays narrow: `application-local.yml` only. This answers "no secrets in build artifacts" now; Phase 16 runs the same scan on images.

### 2.6 Challenge: the exit criterion says "images" (P13-12)

"No secrets in repo/images." There are no images until Phase 16. Saying the criterion is met because nothing exists to check would be a hollow claim. Proposal:
- **repo:** gitleaks on full history (exists);
- **build artifacts:** jars, as above (13b);
- **images:** the same scan becomes part of the Phase 16 image build, marked ➡ in the checklist (C27/C32).

That is a blueprint correction, recorded in §11.1 when approved.

### 2.7 Supply chain (G8, P13-9)

| Need | Proposal | Alternatives |
|---|---|---|
| Know what we ship | **CycloneDX SBOM** per service (Maven plugin), uploaded as a CI artifact | none (Maven's dependency tree isn't a standard format) |
| Known vulnerabilities | **OSV-Scanner** over the SBOMs, on every PR and weekly on `main`. Fail on any finding unless it is listed in `osv-scanner.toml` with a reason and an expiry date | OWASP dependency-check (needs an NVD API key; CPE matching is known for false positives; minutes per run); Snyk (an external account); Trivy (good, and it scans images too: a candidate for Phase 16) |
| Trusted CI actions | Pin every `uses:` to a **commit SHA** with the version in a comment; Dependabot already watches `github-actions` and updates both | major tags (`@v4`): a moved tag runs new code with `contents: read` and our build |

OSV.dev aggregates GitHub advisories, among others, and matches by package and version (no CPE guessing), so a finding names the exact artifact. **Limitation:** a scan finds only *known* vulnerabilities. The weekly run on `main` is there because the list changes while the code doesn't.

### 2.8 Challenge: request signing (blueprint "optional, high-value merchants") (P13-7)

The blueprint proposes `Paystream-Request-Signature: t=…,v1=HMAC(signing_secret, t.method.path.body)` with a nonce cache in Redis.

What it protects against, given what already exists:

| Threat | Already handled by |
|---|---|
| Tampering in transit | TLS (ALB, Phase 17) |
| Replay of a captured request | TLS (an attacker can't capture it); the `Idempotency-Key` makes a replayed `POST` return the original result, not a second payment |
| A stolen API key | Signing helps only if the signing secret is stored **separately** from the key. Merchants keep both in the same secret store, so whoever steals one has both |
| A TLS-terminating proxy at the merchant that changes the body | Real, but rare, and it is the merchant's own network |

The cost:
- a second secret per merchant (creation, rotation, an API for it);
- a Redis nonce lookup on every signed request, and a decision for when Redis is down;
- a clock-skew window;
- documentation and SDK work;
- support load from "invalid signature" because of body re-serialization.

**Proposal: don't build it in Phase 13.** Record it as an accepted risk (checklist C25, ⚪). The webhook signature (the other direction, where it matters because merchants can't authenticate us otherwise) exists. If you want it built anyway, it fits in 13c as an opt-in per merchant.

### 2.9 What Phase 13 deliberately doesn't build

| Item | Why not now | Where |
|---|---|---|
| Admin API (FR-12: DLT replay, outbox stats, saga resolution) | Each is a feature with its own design (what a safe DLT replay is, rate limits, dry runs). P13-2 gives them the operator credential they need. The runbooks stay until then | Backlog (proposed: Phase 14 picks the ones its failure tests need) |
| Access-token denylist after logout (P13-8) | ≤ 15 min window; refresh family already revoked; a Redis lookup on every dashboard request, and a fail-open/closed decision. There is no dashboard yet | ⚪, revisit with a dashboard |
| TLS, Kafka ACLs, encryption at rest, WAF | Deployment properties | Phase 17 |
| Image hardening and scanning | No images yet | Phase 16 |
| Per-merchant settings / suspension (backlog) | Business feature, not hardening | Backlog |

### 2.10 Smaller items (G5, G6, G7: P13-10, P13-11)

- **Merchant audit log append-only (G5).** MySQL privileges only add up, so a single table can't be revoked out of a schema-wide grant. The ledger's pattern is used instead (`02-ledger-grants.sql`, ADR-0014):
  - `merchant_app` keeps `SELECT, INSERT` on `merchant_db.*`;
  - it gets `UPDATE, DELETE` back table by table, on the tables that really change (merchants, users, API keys, refresh tokens, outbox, relay lease);
  - `audit_events` is not on that list.

  A grants IT proves the result. The V5 migration comment said this would come "with Phase 13". **Consequence:** a new mutable merchant table needs a grant line, and the ITs fail loudly if it's missing. Existing volumes: `make db-grants`.
- **Webhook endpoint changes audited (G6, Phase 10 P10-12).** notification-service gets its own `audit_events` table:
  - written in the same transaction as the change;
  - covers create, update, delete, secret rotation and redelivery;
  - records the actor from the passport;
  - append-only grants.
  Not exposed through the API in Phase 13 (merchants' `GET /v1/audit-events` is merchant-service's). Merging the two views is a reporting question for later.
- **Gateway headers and limits (G7).**
  - Headers on every `/v1` response, success and error alike:
    - `Cache-Control: no-store` (responses carry merchant data and, once, a new API key);
    - `X-Content-Type-Options: nosniff`;
    - `Referrer-Policy: no-referrer`.
  - Request headers ≤ 16 KB (431) and bodies ≤ 1 MB (413). The largest legitimate body today is well under 10 KB.
  - HSTS belongs where TLS terminates (the ALB, Phase 17).

---

## 3. Technology choices

| Need | Choice | Why |
|---|---|---|
| Operator auth on the management context | Spring Security filter chain registered in the management child context (servlet services), checked by an IT on the real port | Same framework as the passport chain; no new dependency. **Risk:** wiring a chain into the child context is the part to prove first in 13a (a spike test before the feature) |
| Log masking | Spring Boot `StructuredLoggingJsonMembersCustomizer` + `JsonWriter.ValueProcessor` (present in Boot 4.2, checked); the redaction function itself in `paystream-common` (no new dependency) | Hooks into the JSON logging every service already uses; one place for all services, gateway included |
| SBOM | `cyclonedx-maven-plugin` | Standard format, read by OSV-Scanner, Trivy, Dependency-Track |
| Vulnerability scan | `google/osv-scanner-action` (CI) | No account or API key; precise package/version matching |
| Artifact secret scan | gitleaks (already in CI) over unpacked jars | Same rules as the repository scan |

No new runtime dependency is added to any service.

---

## 4. Database design

| Change | Where | Migration / script |
|---|---|---|
| `audit_events` append-only for the app user | merchant_db | new `deploy/docker-compose/mysql/init/05-merchant-grants.sql`, added to `make db-grants`; no Flyway change |
| `audit_events` (new) | notification_db | Flyway `V5__audit_events.sql` (V1–V4 exist): `id BINARY(16)`, `merchant_id`, `actor_type`, `actor_id`, `action`, `target_id`, `details JSON`, `created_at`, `request_id`, `client_ip`; index `(merchant_id, created_at)`; append-only grants |

No change to applied migrations.

---

## 5. Contracts

### 5.1 Management port (13a)

```
GET  :81xx/actuator/health|info|prometheus      → open (unchanged)
GET  :8186/actuator/reconciliation              → Authorization: Bearer pso_<operator>_<secret>
POST :8186/actuator/reconciliation
GET  :8187/actuator/projections
POST :8187/actuator/projections {"action":…}
  no / malformed / unknown / wrong token        → 401 application/problem+json, code UNAUTHENTICATED
  anything else on the port                     → 401 (no token) or 403 (token, not an operator endpoint)
```

### 5.2 Configuration

```yaml
paystream:
  ops:
    operators: ${PAYSTREAM_OPERATORS}   # "alice:<sha256 hex>,bob:<sha256 hex>"; empty = no operator access
management:
  server:
    address: ${MANAGEMENT_ADDRESS:0.0.0.0}   # application-local.yml: 127.0.0.1
```

A script `scripts/ops/new-operator-token.sh <name>` prints a new token, and the line to add to the secret, once.

### 5.3 Log event (13a)

```json
{"logger_name":"paystream.audit","message":"operator action","audit.operator":"alice","audit.action":"projections.rebuild","audit.outcome":"ok","request_id":"req_…","client_ip":"10.0.3.7"}
```

### 5.4 Gateway responses (13c)

Added headers, as §2.10; new errors `413 PAYLOAD_TOO_LARGE` and `431 REQUEST_HEADERS_TOO_LARGE` in the existing Problem+JSON shape (codes added to the error catalogue).

---

## 6. Flows

### 6.1 An operator rebuilds a projection (13a)

```mermaid
sequenceDiagram
    participant O as Operator (bastion / laptop)
    participant M as reporting-service :8187 (management context)
    participant F as OperatorAuthFilter
    participant E as ProjectionsEndpoint
    O->>M: POST /actuator/projections {"action":"rebuild"} + Bearer pso_alice_…
    M->>F: SHA-256(token), constant-time compare with configured hashes
    alt no match
        F-->>O: 401 problem+json
        F->>F: audit line (operator unknown, outcome refused) + counter
    else alice
        F->>E: proceed as operator "alice"
        E-->>O: 200 {status: swapped, …}
        E->>E: audit line (alice, projections.rebuild, ok)
    end
```

### 6.2 A secret reaches a log line (13b)

App or library → `log.warn("… rt_9fK…")` → JSON encoder → value processor → `rt_***` on stdout. In tests, the canary assertion scans the captured output for the raw value and fails the build if it is there anywhere.

---

## 7. Code structure

```
libs/paystream-common/        …/log/SecretRedactor (pure), RedactingJsonMembersCustomizer   (13b)
libs/paystream-web-starter/   …/ops/OperatorAuthentication (management-context filter chain), OperatorTokens, OpsAudit   (13a)
services/*/application*.yml   paystream.ops.operators, management.server.address, logging.structured.json.customizer
services/api-gateway/         …/edge/SecurityHeaders, size limits   (13c)
services/notification-service …/audit/AuditLog, V?__audit_events.sql   (13c)
deploy/docker-compose/mysql/init/  merchant audit append-only grants   (13c)
scripts/ops/new-operator-token.sh  (13a);  scripts/e2e/phase-13.sh (13c)
.github/workflows/ci.yml      jar scan (13b); SBOM + OSV + pinned actions (13c)
docs/security/                threat-model.md, checklist.md (now); secrets.md (13b)
```

The servlet services with operator endpoints (reconciliation, reporting) use the web starter, so the filter lives there. The gateway is reactive and has no operator endpoints, so it doesn't need it.

---

## 8. Test plan

| # | Scenario | Expected | PR |
|---|---|---|---|
| F13-a | Operator endpoint without a token, with a malformed one, with a wrong one | 401 problem+json; endpoint not run (projection tables untouched) | 13a |
| F13-b | Valid token for `alice` | 200; one `paystream.audit` event naming alice and the action; the token absent from all logs | 13a |
| F13-c | Operator removed from config (restart) | Their token → 401 | 13a |
| F13-d | health, info, prometheus without a token | 200 (scrapers and probes unchanged) | 13a |
| F13-e | **Canary**: register, login, refresh, key create/rotate, webhook endpoint create/rotate, an exception carrying a secret | None of the known secret values (key, password, refresh token, access token, webhook secret, email) appears in captured logs | 13b |
| F13-f | Redactor unit + property tests | Every rule masks its secret; public ids, request ids, amounts unchanged; idempotent (masking twice = once) | 13b |
| F13-g | `local` profile with a non-loopback DB / Redis / Kafka / JWKS host | Startup fails, naming the property; loopback starts | 13b |
| F13-h | CI jar scan, with a planted secret in a test jar | Scan fails on the plant, passes on the real jars | 13b |
| F13-i | merchant app user `UPDATE`/`DELETE` on `audit_events` | Denied (grants IT) | 13c |
| F13-j | Webhook endpoint created / rotated / deleted; a change that rolls back | One audit row per change, actor from the passport; no row after rollback | 13c |
| F13-k | Gateway: success and error responses | Security headers present on both; 413 for a 2 MB body; 431 for a 32 KB header | 13c |
| F13-l | OSV-Scanner on the SBOMs | CI job green; a planted vulnerable dependency on a throwaway branch turns it red (recorded once as evidence) | 13c |

E2E `scripts/e2e/phase-13.sh` (13c, Compose):
- the management port refuses without a token and works with the local operator token;
- one masked line is produced on purpose and checked;
- the gateway headers and the 413;
- the local-profile guard refuses a non-loopback DB host.

The Phase 9 and 12 E2E scripts are updated in 13a to send the local operator token.

Mutation testing on the token check (compare, hash, open-path list), the redactor's rules and the loopback guard, as in earlier phases.

---

## 9. Failure scenarios and limits

| # | Scenario | Behaviour |
|---|---|---|
| F13-a..d | Operator access | §8 |
| — | `PAYSTREAM_OPERATORS` empty or missing | Service starts; every operator endpoint answers 401. Fail-closed, logged once at startup |
| — | Operator token leaks | Remove the name from the secret, restart (seconds with a rolling deploy). Tokens have no expiry: rotation is by replacement. **Limit**, documented |
| — | A new secret format is added and nobody adds a rule | The canary test (F13-e) catches it only if a test flow uses it. The secrets inventory review is the process control |
| — | Redactor over-matches (masks a payment id) | F13-f asserts public ids survive; a rule change that breaks that fails the build |
| — | OSV finds a vulnerability with no fixed version | Listed in `osv-scanner.toml` with reason and expiry; the expiry forces a second look |
| **Limits** | Audit of operator actions is a log event (editable locally; write-once in AWS); no per-endpoint operator roles; request signing not offered; access tokens live ≤ 15 min after logout; Kafka unauthenticated locally | documented in the checklist |

---

## 10. Learning topics (→ `docs/learning/phase-13-concepts.md`, with 13c)

STRIDE and trust boundaries · defence in depth · why API keys and tokens use a fast hash but passwords a slow one · constant-time comparison · masking vs not logging (and the canary test) · secrets lifecycle (inventory, rotation, scope) · fail-closed defaults · SBOM and known-vulnerability scanning (and what they can't find) · append-only audit · why request signing adds little on top of TLS.

---

## 11. Decisions (for approval)

| # | Decision | Alternatives considered |
|---|---|---|
| P13-1 | **Scope**: threat model + checklist + the gaps G1–G8 in three PRs; admin API, TLS/Kafka ACLs, images out (§1.1, §2.9) | build the FR-12 admin API now; do everything in the blueprint row, including request signing |
| P13-2 | **Named operator tokens `pso_<name>_<secret>`, SHA-256 at rest, checked by a filter in the management context**; health/info/prometheus stay open (§2.2) | network only; HTTP Basic with one password; operator passport via the gateway; mTLS (Phase 17) |
| P13-3 | **Management ports on loopback in `application-local.yml`**; `0.0.0.0` + security group in containers (§2.2) | loopback everywhere (breaks Prometheus in containers) |
| P13-4 | **Operator actions → `paystream.audit` log event + counter**, refused calls included (§2.3) | an audit table per service |
| P13-5 | **Log redaction on every string of every JSON log event + canary ITs**; public ids never masked (§2.4) | no masking (rely on review); Logback regex replace on the message only (misses stack traces and MDC) |
| P13-6 | **Secrets inventory; `local` profile refuses non-loopback infrastructure; jars scanned for secrets in CI** (§2.5) | local config outside the jar; fingerprinting known local values |
| P13-7 | **Request signing not built**; accepted risk with reasons (§2.8) | opt-in signing per merchant in 13c |
| P13-8 | **No access-token denylist**; accepted risk (≤ 15 min) until a dashboard exists (§2.9) | Redis `jti` denylist at the gateway |
| P13-9 | **CycloneDX SBOM + OSV-Scanner (PR + weekly), expiring ignores; Actions pinned by SHA** (§2.7) | OWASP dependency-check; Snyk; Trivy (kept for images, Phase 16) |
| P13-10 | **Merchant `audit_events` append-only; notification-service audits endpoint changes in its own table** (§2.10) | send notification's audit to merchant-service as events; no webhook audit |
| P13-11 | **Gateway: `no-store`, `nosniff`, `no-referrer`; 16 KB headers, 1 MB bodies**; HSTS at the ALB (§2.10) | headers per service; no limits |
| P13-12 | **Exit criterion read as repo + build artifacts now, images in Phase 16** (§2.6, blueprint correction) | wait for images; declare it met with nothing to check |

---

## 12. Implementation notes (PR 13a: operator access)

### 12.1 What the design got wrong, found while building

Before writing the filter I checked the design's claim that the passport chain doesn't reach the management port. A throwaway IT on reporting-service's real management port (deleted afterwards):

| Request on :8187 (12c code) | Design said | Measured |
|---|---|---|
| `GET /actuator/health`, `/actuator/prometheus` | 200 | 200 |
| `GET /actuator/projections`, no credential | 200 | **401** |
| `POST /actuator/projections {"action":"verify"}`, no credential | 200 | **401** |

Why: `ServletManagementChildContextConfiguration` (Spring Boot) registers the parent's `springSecurityFilterChain` in the management child context. So with the security starter on the classpath, the **passport** chain guards the management port, and it wants a gateway-signed passport that the gateway only mints for merchant users.

What this means:

- **reporting-service** (starter since 12b, commit `2715e57`): `/actuator/projections` was **unusable** since 12b. Not a security hole, but an availability one: no operator could verify or rebuild. `scripts/e2e/phase-12.sh` posts to it with plain `curl` and expects `"status":"ok"` / `"swapped"`. Run against the 12c code, those checks should **fail with 401**, so a fully green phase-12 run is worth re-checking (see the PR).
- **reconciliation-service** (no starter): `POST /actuator/reconciliation` ran for anyone who could reach 8186. **G1 was real here.**
- **authorization-service** and **api-gateway**: no ops endpoints (read-only actuator only); unchanged.
- The threat model's §3.3 row, G1 and the checklist are corrected to match.

- **Paystream example.** At t0 an operator runs `curl -X POST :8187/actuator/projections -d '{"action":"verify"}'`. At t1 the passport filter finds no `X-Paystream-Passport` and answers 401. At t2 the operator has no way to get one: the gateway signs passports only for merchant API keys and dashboard users.
- **In simple words.** We thought the staff door had no lock. On one building it had the *customers'* lock, which staff have no key for.
- **The concept.** A management port is a separate web server (a child application context). Which filters it inherits is framework behaviour, so you **measure it**, you don't assume it from the docs.
- **Ohh, so this is that.** "Verify the premise before fixing it": the fix (an operator chain) is the same, but the incident report changes from "open door" to "locked door with the wrong lock" for one of the two services.

### 12.2 What was built

| Piece | Where | Notes |
|---|---|---|
| `OperatorTokens` | starter `ops/` | Parses `paystream.ops.operators` (`name:sha256hex,…`); a malformed entry, an empty entry (trailing comma) or a name listed twice **fails startup** without echoing the value. `authenticate(token)`: format check, then SHA-256 compared with `MessageDigest.isEqual`; an unknown name is compared against 32 zero bytes, so the time taken doesn't reveal which names exist |
| `OperatorTokenFilter` | starter `ops/` | `Authorization: Bearer pso_…` (scheme case-insensitive) → authentication with authority `OPERATOR`. Anything else: no authentication, the chain decides |
| `OperatorAudit` | starter `ops/` | One event per call on logger `paystream.audit` (§12.4), plus counter `paystream.ops.actions{action,outcome}`. Open GETs aren't audited (Prometheus scrapes every 15 s) |
| `operatorSecurityFilterChain` | `PassportSecurityAutoConfiguration.OperatorSecurity` | **Order 1**, `securityMatcher(EndpointRequest.toAnyEndpoint())`. `GET` health/info/prometheus: `permitAll`. Everything else: `hasAuthority("OPERATOR")`. Stateless, no CSRF/basic/form/anonymous. Works on a separate management port **and** on the main port (merchant, payment), because `EndpointRequest` resolves the base path either way. Active only when actuator is on the classpath |
| `noApiSecurityFilterChain` | same class | New: `paystream.security.passport.enabled=false` (default `true`) for a service with **no API of its own**. Its application port refuses every request with **403** problem+json, and it needs no passport keys |
| reconciliation-service | `pom.xml`, `application.yml` | Gains the starter with `passport.enabled: false` |
| Config | `application.yml` of recon and reporting | `paystream.ops.operators: ${PAYSTREAM_OPERATORS:}`: empty means **no operator access**, logged at startup |
| LOCAL-ONLY token | `application-local.yml`, E2E scripts, README | `pso_local_LOCAL-ONLY_operator_token_never_use_outside`; only its hash is in the local profile |
| `scripts/ops/new-operator-token.sh <name>` | | 32 random bytes → 43 base64url characters; prints the token and `name:sha256` |
| gitleaks rule `paystream-operator-token` | `.gitleaks.toml` | A real `pso_` token in a commit fails the secret scan; the LOCAL-ONLY value is allowlisted by exact value |
| Prometheus targets | `observability/prometheus/prometheus.yml` | Added 8185, 8186, 8187: notification, reconciliation and reporting had never been scraped (drift since Phase 10) |

### 12.3 Deviations from the design

| Design | Built | Why |
|---|---|---|
| P13-3: `management.server.address: 127.0.0.1` in every `application-local.yml` | **Not set.** Documented as an option (`MANAGEMENT_SERVER_ADDRESS=127.0.0.1`, README "Operator access") | The Compose Prometheus scrapes the host services through `host.docker.internal`, which reaches the host's Docker-bridge address, not loopback. Loopback binding would break local Grafana for every service. The token (P13-2) is the control; binding was the second layer. **Needs your acceptance**; checklist C10 → ⚪ |
| §5.1: "anything else on the port → 401 or 403" | Management port: 401 without a valid token, whatever the path. App port of a no-API service: 403 | Spring Security answers `denyAll` with 403 when no authentication mechanism applies |
| §5.3 log event fields | `audit.operator`, `audit.action`, `audit.outcome`, `audit.status`, `audit.client_ip`; refused calls add `audit.request` (method and path, cut to 100 characters). No `request_id` | The management port has no request-id filter; the status and the timestamp identify the call. Refused calls have no operator and no trusted action, so the action tag is `none` (a caller-chosen path never becomes a metric tag) |
| Outcomes `ok` / `refused` / `failed` | Plus **`rejected`** for other 4xx | "You sent a bad argument" (400) is the operator's mistake, not a refusal and not a server failure |
| A filter "in the management context" | A `SecurityFilterChain` in the parent context | Boot copies the chain into the child context (§12.1), so one chain covers both layouts |

### 12.4 The audit event

Structured (production JSON logs) and plain text (local profile), the same facts in both:

```
WARN  paystream.audit : operator call refused: POST /projections (401)
      audit.operator=- audit.action=none audit.outcome=refused audit.status=401 audit.client_ip=… audit.request="POST /projections"
INFO  paystream.audit : operator action: alice projections.rebuild ok (200)
      audit.operator=alice audit.action=projections.rebuild audit.outcome=ok audit.status=200 audit.client_ip=…
```

The action is `<endpoint id>.<body "action" field>` when the body has one (`projections.verify`), else `<endpoint id>.<http method>` (`reconciliation.post`, `projections.get`). The body is read from a copy capped at 4 KB, after the endpoint has run. The token is never logged; the ITs assert that the captured console output doesn't contain any test token.

### 12.5 Tests

| Test | Covers |
|---|---|
| `OperatorTokensTest` (6) | Parsing, `sha256("abc")` vector, malformed / trailing comma / duplicate names, unknown name, wrong secret |
| `OperatorAuditTest` (9 cases) | Status → outcome mapping |
| `OperatorSecurityIT` (starter, separate management port) | F13-a/b: health/info open; 8 kinds of bad credential × GET/POST → 401 problem+json, 16 WARN refused events, endpoint never runs, tokens not in the output; F13-d: two operators, actions `chores.rebuild` / `chores.get`, INFO, metric; 400 → `rejected`; health not audited; app port still takes passports and refuses operator tokens |
| `OperatorSecuritySamePortIT` | The same chain with actuator on the main port (merchant, payment layout) |
| reconciliation `OperatorAccessIT` | The real service: rescan 401 without a token, 200 with one; app port 403 problem+json, even with a token |
| reporting `OperatorAccessIT` | The real service: 401 without a token **and with an OWNER passport**, 200 verify with a token; prometheus open and shows `paystream_ops_actions_total{action="projections.verify"}` and `outcome="refused"` |

Mutations (each applied alone, the named tests run; 10 of 10 caught, 3 of them only after tests were added in this PR):

| # | Mutation | Caught by |
|---|---|---|
| M1 | Hash not compared (`equal = true`) | `OperatorTokensTest.anythingElseIsNobody` |
| M2 | Unknown name accepted (`equal \|\| known`) | `OperatorTokensTest.anythingElseIsNobody` |
| M3 | Trailing comma accepted (`split(",")`) | `OperatorTokensTest.malformedConfigurationFailsWithoutEchoingIt` |
| M4 | Every method open on health/info/prometheus | `OperatorSecurityIT.healthAndInfoAreOpen` (**survived** at first; POST/DELETE → 401 added) |
| M5 | 403 counted as `rejected` | `OperatorAuditTest` (added: no IT can produce a 403 on the operator chain) |
| M6 | Action not read from the body | `OperatorSecurityIT.anOperatorRunsTheEndpointAndIsAudited` |
| M7 | 5xx counted as `rejected` | `OperatorAuditTest` (added) |
| M8 | Refused calls logged at INFO | `OperatorSecurityIT.operatorEndpointsRefuseEverythingButAnOperatorToken` (level assertions added) |
| M9 | `Bearer` scheme case-sensitive | `OperatorSecurityIT.anOperatorRunsTheEndpointAndIsAudited` |
| M10 | No-API chain permits everything | reconciliation `OperatorAccessIT.theApplicationPortServesNothing` |

### 12.6 Not done in 13a

- Loopback binding (§12.3).
- Roles between operators: every listed operator may call every ops endpoint of that service (P13-2, unchanged).
- Token rotation without restart: removing an entry needs a restart (P13-2, unchanged).
- The other gaps: 13b (log masking, local-profile guard, secrets inventory, jar scan), 13c.

---

## 13. Implementation notes (PR 13b: log masking and secrets)

### 13.1 What was built

| Piece | Where | Notes |
|---|---|---|
| `SecretRedactor` | `paystream-common` `log/` | Pure function, no Spring. Rules in §13.2. Idempotent. Each rule runs only when its marker (`ps_`, `eyJ`, `@`, …) is in the text, so most log lines pay one `contains` per rule |
| `RedactingJsonMembersCustomizer` | `paystream-common` `log/` + `META-INF/spring.factories` | A `StructuredLoggingJsonMembersCustomizer` with a value processor. Boot 4.2 loads customizers from `spring.factories`, so **every service gets it with no configuration**. Redacts every text value: message, stack trace, MDC, string key-values |
| `LocalProfileGuard` | `paystream-common` `config/` + `spring.factories` | `EnvironmentPostProcessor`, lowest precedence (sees the final values, env vars included). With `local` active, each configured address must be `localhost`, `127.0.0.0/8` or `::1`, else startup fails naming every offending property. Never echoes a URL's credentials |
| `LocalProfileCheck` | `paystream-test-support` | Starts a service with its real `application-local.yml` and stops it right after the guard. Used by a `LocalProfileGuardTest` in **every service** |
| `scripts/ci/scan-jars.sh` | CI `build` job, after `verify` | Unpacks each service jar and its nested `paystream-*` libraries, turns `.class` files into their strings, runs gitleaks with the repository's rules. Third-party libraries are out of scope. **Self-check first** (§13.4) |
| gitleaks in CI | `.github/workflows/ci.yml` | 8.28.0 from the GitHub release, SHA-256 checked against the published checksum |
| `docs/security/secrets.md` | | The inventory (§2.5): every secret, reader, env var, local and Phase 17 source, rotation |

### 13.2 Redaction rules as built

| What | Logged as | Notes |
|---|---|---|
| API key | `ps_test_01HXABCDEFGH_[redacted]` | Prefix kept (public; support asks for it). Loose on the secret part: a truncated key is still masked |
| Operator token | `pso_alice_[redacted]` | |
| Refresh token, webhook secret | `rt_[redacted]`, `whsec_[redacted]` | |
| JWT | `eyJ[redacted]` | |
| `Bearer …` (8+ chars), `Basic …` (base64-looking) | `Bearer [redacted]` | Length and shape conditions so prose ("basic validation failed", "the bearer of") is left alone. A value an earlier rule already masked is kept (`Bearer pso_alice_[redacted]`) |
| `password=…`, `"secret":"…"`, `X-Api-Key: …`, `client_secret`, … | `password=[redacted]` | **Added** (not in the §2.4 table): passwords have no shape, only a name next to them. `null` and Kafka's `[hidden]` are left alone |
| Email | `j[redacted]@example.com` | |
| Luhn-valid 13–19 digits starting 2–6 | `[redacted]1111` | **IIN 2–6 only**: epoch milliseconds start with 1 and one in ten passes Luhn (a test pins `1734567890127`) |

### 13.3 Deviations and findings

| Design | Built | Why |
|---|---|---|
| Mask `***` (§2.4 table) | **`[redacted]`** | The notification canary failed on Kafka's startup banner, a line of asterisks. `***` can't be told apart from ordinary text. `[redacted]` can, so the canary's "no mask anywhere" check works, and redactions can be counted later (an alert in Phase 18) |
| Value processor on "every string" | On text values only (`CharSequence`) | Boot also runs value processors on internal values: the unnamed member that writes the MDC pairs gets the log event itself. Turning it into a string produced **invalid JSON** (`"level_value":30000""`). Found by the merchant canary; it now asserts that every line parses. Limit: a non-text key-value object is written unredacted, so don't pass secret-carrying objects as key-values |
| "Every log event" | Every **JSON** log event | The `local` profile logs plain text to the console. Only laptops use it; masking it too would need a second mechanism (a Logback converter) for no real reader. Documented in the checklist |
| Guard: DB, Redis, Kafka, JWKS | Plus `spring.flyway.url`, `spring.data.redis.url`, the gateway's five downstream URLs, the acquirer URL | LOCAL-ONLY credentials are also sent there (the acquirer key; passports signed with the local key) |
| Canary flows | As designed, plus: wrong password, refresh-token reuse (family revoked), logout, a tampered API key, an unreadable body carrying a secret | Every error path that touches a secret |
| — | **Finding:** the webhook-secrets AES key **can't be rotated** | Each ciphertext stores its key id, but `SecretCipher` loads one key, so a new key makes every stored endpoint secret unreadable. Recorded in `secrets.md`; needs a second loaded key and a re-encryption job (Phase 17) |
| — | **Finding:** Kafka's own config dump prints `ssl.key.password = null` | The first version of the `password=` rule masked `null`. Harmless, but noise is how safety nets get turned off; now excluded and tested |

- **Paystream example.** At t0 a future change logs `"refresh failed for " + request`, and the request's `toString()` includes `rt_9fK…`. At t1 the JSON line says `refresh failed for {refresh_token=rt_[redacted]}`. At t2 the canary IT fails anyway ("no mask may appear"), so the bug is fixed before merge.
- **In simple words.** The redactor is a seatbelt; the canary is a crash test that fails if the seatbelt was ever needed.
- **The concept.** Defence in depth for confidentiality: *prevent* (don't log secrets), *detect* (canary tests in CI), *contain* (mask what slips through in production logs).
- **Ohh, so this is that.** A log line is data leaving your process to a system with different access rules (log storage, dashboards, vendors). Masking is DLP (data loss prevention) at the source.

### 13.4 The jar scan: making "no leaks found" mean something

Two traps, both found by trying:

1. **gitleaks skips binary files**, and a `.class` is binary. A token in a Java constant was invisible. Fix: replace each class with its printable strings (`strings -a -n 8`).
2. In a class file, a string constant is preceded by its length. For a 56-character token the length byte is `8`, a printable character glued to the token (`8pso_compiled_…`), so the rule's `\b` never matches. Fix: write each string twice, as found and without its first character. This also helps the built-in rules.

So the script **proves itself on every run**. It mints two tokens, plants one in a resource and one in a compiled class of a throwaway jar, and requires the scan to fail on each, separately. Only then does it scan the real jars. Removing either fix makes the self-check fail (exit 2); see the mutation table. One-off evidence: a copy of the real merchant jar with a planted `leak.properties` → `LEAK merchant-planted.jar`, exit 1.

### 13.5 Tests

| Test | Covers |
|---|---|
| `SecretRedactorTest` (35 cases) | F13-f: every rule masks its secret and keeps what it should; 16 ordinary texts survive (public ids, request ids, amounts, timestamps, UUIDs, prose, Kafka's `null`/`[hidden]`); every `IdPrefix` id survives |
| `SecretRedactorProperties` (3 properties, jqwik) | Idempotent on arbitrary and on secret-laden text; a generated secret (any of six kinds) is masked whatever surrounds it |
| `RedactingJsonMembersCustomizerTest` | Reaches top-level values, MDC pairs, nested maps and lists; numbers untouched |
| `LocalProfileGuardTest` (common, 26 cases) | F13-g: laptop config passes; 9 kinds of remote address refused, naming the property and never the URL's credentials; other profiles not checked; `local` plus another profile checked; unresolvable and unset skipped; every problem listed; loopback edge cases (`localhost.evil.com`, `127.0.0.1.nip.io`, `0.0.0.0`) |
| `LocalProfileGuardTest` × 8 services (21 tests) | Each service's real `application-local.yml` passes; a remote DB / Redis / Kafka / JWKS / downstream / acquirer address is refused |
| merchant `LogCanaryIT` (2) | F13-e: register, login, wrong password, refresh, reuse, logout, API key create/verify/rotate/tampered/revoke, unreadable body: no secret and no mask in the logs, every line valid JSON. A secret logged on purpose (message, argument, exception) is masked in the real JSON line |
| notification `LogCanaryIT` (1) | F13-e: endpoint create, rotate ×2, unreadable body, delete: no `whsec_` secret and no mask |
| `scan-jars.sh` self-check | F13-h, on every CI run |

Mutations: 18 applied, **18 caught**; one (R6) only after a test was added.

| # | Mutation | Caught by |
|---|---|---|
| R1 | API-key prefix dropped | `SecretRedactorTest.apiKeyKeepsItsPublicPrefix` |
| R2 | Bearer value of any length | `publicIdsAndOrdinaryTextSurvive` ("the bearer of this message") |
| R3 | Basic without the base64 check | `publicIdsAndOrdinaryTextSurvive` ("basic validation failed") |
| R4 | Email not masked | `eachRuleMasksItsSecret`, `RedactingJsonMembersCustomizerTest` |
| R5 | Luhn check skipped | `publicIdsAndOrdinaryTextSurvive` (an invalid card number) |
| R6 | Any first digit (not 2–6) | `publicIdsAndOrdinaryTextSurvive`: **survived** at first; Luhn-valid timestamp `1734567890127` added |
| R7 | `null` masked | `publicIdsAndOrdinaryTextSurvive` (Kafka config line) |
| R8 | Bearer re-masks an already masked value | `eachRuleMasksItsSecret` |
| G1 | `127.` prefix accepted | `LocalProfileGuardTest.notLoopback` (`127.0.0.1.nip.io`) |
| G2 | `localhost` prefix accepted | `notLoopback` (`localhost.evil.com`) |
| G3 | Every profile checked | `otherProfilesAreNotChecked` |
| G4 | URL credentials kept in the host | `aNonLoopbackHostStopsStartupNamingTheProperty` (message must not contain `pw@`) |
| G5 | Only the first Kafka host checked | `everyProblemIsListed`, `aNonLoopbackHost…` |
| X1 | Customizer stringifies non-text values (the bug found in §13.3) | merchant `LogCanaryIT.assertEveryLineIsJson` |
| X2 | Customizer not registered | merchant `LogCanaryIT.aSecretLoggedByMistakeIsMaskedInTheJsonLog` |
| X3 | Guard not registered | merchant `LocalProfileGuardTest` |
| J1 | Jar scan without the class → strings step | self-check: "a token planted in a class was not found" (exit 2) |
| J2 | Jar scan without the first-character copy | self-check, 5 runs out of 5 |

### 13.6 Not done in 13b

- Masking the plain-text `local` console (§13.3).
- Webhook-secrets key rotation (finding, Phase 17).
- Third-party libraries inside the jars aren't scanned for secrets; 13c's dependency scan (OSV) covers their known vulnerabilities, not secrets.
- 13c: SBOM + OSV, Actions pinned by SHA, append-only merchant audit, webhook-change audit, gateway headers and limits, E2E `phase-13.sh`, learning doc.

---

## 14. Implementation notes (PR 13c: supply chain, audit, gateway edge)

### 14.1 What was built

| Item | Where | Gap |
|---|---|---|
| Merchant `audit_events` append-only: `merchant_app` gets SELECT, INSERT schema-wide, UPDATE/DELETE table by table on the six tables that change | `deploy/docker-compose/mysql/init/05-merchant-grants.sql`, `make db-grants` | G5 |
| notification-service `audit_events` (V5): one row per endpoint create, update, delete, secret rotation and redelivery; `Propagation.MANDATORY`; actor, client IP from the passport; request id | `notification/audit/AuditLog`, `EndpointService`, `DeliveryLogService` | G6 |
| notification grants: UPDATE also table by table now (endpoints, deliveries); `audit_events`, `webhook_events`, `webhook_delivery_attempts` append-only | `03-notification-grants.sql` | G6 |
| Gateway: `no-store`, `nosniff`, `no-referrer` on every response; 413 over 1 MB (Content-Length or counted while streaming); 431 over 16 KB of headers; Netty's own limit at 64 KB | `gateway/edge/EdgeLimitsWebFilter`, `server.max-http-request-header-size` | G7 |
| New error code `REQUEST_HEADERS_TOO_LARGE` (431); `PAYLOAD_TOO_LARGE` already existed | `ErrorCode`, blueprint §7.4 table | G7 |
| CycloneDX SBOM per deployable (runtime scope) + OSV-Scanner, on every CI run and weekly on `main`; ignores need a reason and an expiry | parent `pom.xml`, `scripts/ci/osv-scan.sh`, `osv-scanner.toml`, `.github/workflows/supply-chain.yml` | G8 |
| Every action pinned by commit SHA, version in a comment; OSV-Scanner binary pinned by version + SHA-256 | `.github/workflows/*.yml` | G8 |
| E2E `scripts/e2e/phase-13.sh`; `docs/learning/phase-13-concepts.md` | | |

### 14.2 Findings and deviations

- **The first OSV scan found 48 known vulnerabilities**, all in two libraries `kafka-clients` brings for message compression: `at.yawk.lz4:lz4-java` 1.11.2 (3 advisories, fixed in 1.11.4) and `org.xerial.snappy:snappy-java` 1.1.10.7 (3 advisories, fixed in 1.1.10.9), in every service that uses Kafka (6 advisories × 8 SBOMs). Both are pinned in the parent `dependencyManagement` to the first fixed patch release of the same line, with the advisory ids in a comment. **Lesson:** Dependabot had been running since Phase 0 and never proposed either: it updates *direct* dependencies; these are transitive. That is exactly the gap a vulnerability scan over the resolved graph fills. The pins must be removed once Kafka itself brings fixed versions; nothing automatic says when, so it is a step in every Kafka upgrade.
- **Tightening UPDATE in notification** (not in the design): `audit_events` can only be append-only if UPDATE stops being schema-wide (MySQL privileges only add up, ADR-0014). Side effect, kept on purpose: the event bodies and the record of every attempt became append-only too. Nothing ever updated them; now nothing can.
- **Webhook URLs are recorded without their query string** (`?[query omitted]`). Merchants sometimes put a token in the URL; the audit log must not be a second place it is kept. Scheme, host, port and path are enough to see "someone pointed my webhooks somewhere else". Userinfo and fragments are already refused by `UrlPolicy`.
- **Auto-disable is not audited** (the system disables a failing endpoint, Phase 10). The audit table records changes made by a user or a key; the auto-disable already has a log line and a metric. Adding a `SYSTEM` actor is a small follow-up if merchants ask "who disabled it?".
- **431 in two layers.** A request has to reach the code to get a problem+json answer, so Netty's limit is set above ours (64 KB) and the filter answers from 16 KB. Past 64 KB Netty answers 431 itself, without a body. Both are tested.
- **`/.well-known/` keeps its cache headers**: public keys, meant to be cached. It still gets `nosniff` and `no-referrer`.
- **A service can't weaken caching**: the headers are set just before the response is committed, after the routed service's headers are copied, and `Cache-Control` is replaced, not added (mutation E4).
- **Why the SBOM step uses `-am`**: in CI the libraries are built but not installed, so `makeBom` on the services alone can't resolve them. Tested with the local copies moved aside.
- **What the scan can't do** (unchanged from §2.7): it finds *known* vulnerabilities in *declared* dependencies. Not zero-days, not code we wrote, not what is in the base image (Phase 16: Trivy on images).

### 14.3 Evidence for F13-l (recorded once)

| Run | Expected | Seen |
|---|---|---|
| First scan, before the pins | findings | 48 findings, exit 1 |
| After the pins | clean | "No issues found", exit 0 |
| snappy-java back to 1.1.10.7, its 3 advisories ignored until 2027-06-30 | passes | exit 0, no snappy rows |
| Same ignores, expiry 2026-01-01 (in the past) | fails again | exit 1, 24 snappy rows |
| An ignore without an expiry | refused | exit 2, "each ignore needs both" |
| Every run: planted `log4j-core` 2.14.1 | reported | "self-check ok" (otherwise exit 2) |

Run locally with the offline database (`OSV_OFFLINE=1`), because this container can't reach api.osv.dev; CI uses the online API.

### 14.4 Tests

| Test | What it proves |
|---|---|
| `MerchantGrantsIT` (5) | audit_events: INSERT and SELECT yes; UPDATE, DELETE, `FOR UPDATE` no; the six mutable tables can still be updated, deleted and locked; every table in the schema has a grant decision; no DDL; re-applying the script changes nothing |
| `NotificationGrantsIT` (+3, 9 in all) | audit_events, webhook_events, attempts append-only; the delivery claim can still lock (`FOR UPDATE SKIP LOCKED` needs UPDATE); `SYSTEM` actor refused by the CHECK; every table known |
| `EndpointAuditIT` (5) | create (API key), update and rotate (user), delete (API key): four rows, right actor ids, request id; query string and secrets absent; a refused request leaves no row; a rolled-back create leaves neither the endpoint nor its row; `record()` outside a transaction throws; client IP from the passport |
| `DeliveryLogIT` (changed) | a redelivery leaves one row naming the endpoint |
| `EdgeLimitsGatewayIT` (9) | headers on 200, 401, 404; a service's `Cache-Control: public` is replaced; `/.well-known/` cacheable; exactly 1 MB passes, 1 MB + 1 is 413; 2 MB is refused before the API key is verified; chunked 10 KB passes, chunked 2 MB is 413; 8 KB header passes, 32 KB is 431; twenty 1 KB headers count together; 80 KB refused by Netty |
| `ErrorCodeTest` (changed) | 413 and 431 map to their codes |

**Mutations (16 applied, 16 caught):**

| # | Mutation | Caught by |
|---|---|---|
| M1 | UPDATE granted on merchant audit_events | `MerchantGrantsIT` |
| M2 | refresh_tokens grant missing | `MerchantGrantsIT.everyTableIs…`, `theTablesThatChange…` |
| M3 | notification UPDATE schema-wide again | `NotificationGrantsIT` |
| M4 | rotation recorded as an update | `EndpointAuditIT` |
| M5 | `MANDATORY` → `REQUIRED` | `EndpointAuditIT.anAuditRowCannotBeWrittenOutsideATransaction` (the first attempt changed the Javadoc, not the annotation: re-run) |
| M6 | URL kept with its query | `EndpointAuditIT` |
| M7 | every actor recorded as USER | `EndpointAuditIT` |
| M8 | redelivery not audited | `DeliveryLogIT` |
| M9 | delete not audited | `EndpointAuditIT` |
| E1 | `>` → `>=` on the body limit | `EdgeLimitsGatewayIT.aBodyOfExactlyTheLimit…` |
| E2 | chunked bodies not counted | `aChunkedBodyIsCountedWhileItStreams` |
| E3 | no header check | `headersOver16KbAre431…`, `manySmallHeaders…` |
| E4 | `Cache-Control` only set when absent | `aServiceCannotWeakenTheCachingPolicy` |
| E5 | header size per value, not in total | `manySmallHeadersCountTogether` |
| E6 | `/.well-known/` gets no-store | `publicKeysMayBeCached…` |

**Full build:** 1,771 tests, 0 failures (`clean verify`, TZ=Asia/Kolkata).

**E2E on Compose** (cloud dev container, Linux; a MySQL volume from before 13c, so `make db-grants` was run first, as the README says): `phase-13.sh` 28/28 (twice in a row: the first re-run found the script reused one webhook URL across runs, fixed); and, because the grants changed under them, `phase-12.sh` 30/30, `phase-10.sh` 30/30 (webhook delivery, retries, DEAD, redelivery, rotation under the new notification grants), `phase-09.sh` 27/27. Register, login, refresh and key flows ran as `merchant_app` under the new grants.

### 14.5 Phase 13 exit criterion

Blueprint row 13: "security checklist completed; no secrets in repo or images". As corrected by P13-12: every checklist row is ✅ with its evidence, ⚪ accepted with a reason, or ➡ owned by a named later phase (TLS, Kafka ACLs, encryption at rest: Phase 17; images: Phase 16). No row is ⬜. Secrets: the repository (gitleaks on every push), the jars (scan with self-check, 13b) and the SBOM scan (13c) run in CI; images get the same in Phase 16.
