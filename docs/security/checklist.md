# Security checklist (Phase 13 exit criterion)

The blueprint's exit criterion for Phase 13 is **"security checklist complete; no secrets in repo/images"**. "Complete" means every row below is in one of these states. A row that is only "designed" does not count.
- ✅ **done**, with the test or CI job that proves it;
- ➡ **moved**, to a named later phase, for a stated reason;
- ⚪ **accepted risk**, with a reason and a date to revisit.

Threats and gaps (G1–G8) are explained in `threat-model.md`; decisions (P13-x) in `docs/phases/phase-13-security-hardening.md`.

| # | Control | Status | Evidence / owner |
|---|---|---|---|
| **Identity and access** | | | |
| C1 | API keys: 256-bit secrets, peppered HMAC at rest, constant-time compare | ✅ | Phase 2; `ApiKeyIT`, `ApiKeyGatewayIT` |
| C2 | Key revocation reaches every gateway in seconds | ✅ | Phase 6; `RevocationConsumerIT` |
| C3 | Passwords: slow hash, policy, lockout after failures | ✅ | Phase 2; `AuthIT`, `MerchantUserTest` |
| C4 | Refresh tokens rotate; a reused one revokes the family | ✅ | Phase 2; `AuthIT` |
| C5 | Access token unusable after logout | ⚪ | ≤ 15 min (P13-8); revisit when a dashboard exists |
| C6 | Services accept only the gateway's signed passport; spoofable headers stripped | ✅ | `PassportSecurityIT`, `EdgeGatewayIT` |
| C7 | Tenant isolation: cross-merchant reads → 404 | ✅ | per-service ITs (payments, refunds, webhooks, list, summary) |
| C8 | RBAC in the application layer (VIEWER can't write; API keys can't manage users/keys) | ✅ | Phase 2/10 ITs |
| C9 | Operator endpoints need an operator credential (G1) | ✅ | 13a: `OperatorSecurityIT`, `OperatorSecuritySamePortIT`, `OperatorAccessIT` (reconciliation, reporting); gitleaks rule `paystream-operator-token` |
| C10 | Management ports bound to loopback locally (G1) | ⚪ | Not the default: the Compose Prometheus scrapes the host through `host.docker.internal` (phase-13 §12.3). Optional `MANAGEMENT_SERVER_ADDRESS=127.0.0.1`; C9 is the control. Revisit in Phase 16 (services in containers) |
| **Audit** | | | |
| C11 | Merchant security actions audited in the same transaction | ✅ | Phase 2; `AuthIT`, `ApiKeyIT` |
| C12 | Audit log append-only for the app user (G5) | ✅ | 13c: `05-merchant-grants.sql`, `MerchantGrantsIT` (also fails when a new table has no grant decision); notification's too: `NotificationGrantsIT`; live MySQL: `phase-13.sh` |
| C13 | Webhook endpoint changes audited (G6) | ✅ | 13c: notification `audit_events` (V5), same transaction, actor from the passport; `EndpointAuditIT` (incl. rollback), `DeliveryLogIT` (redelivery) |
| C14 | Operator actions recorded: who, what, outcome (G2) | ✅ | 13a: `OperatorSecurityIT` (`paystream.audit` events, refused calls at WARN, no token in output), `OperatorAuditTest`; metric in reporting `OperatorAccessIT` |
| **Data protection** | | | |
| C15 | No card numbers or CVVs anywhere (tokens only) | ✅ | blueprint §15.3; no PAN field exists in any schema or contract |
| C16 | No personal data in events | ✅ | `NoPersonalDataTest` |
| C17 | Webhook secrets encrypted at rest (AES-256-GCM, key outside the DB) | ✅ | `SecretCipherTest` |
| C18 | Secrets and emails masked in logs as a safety net (G4) | ✅ | 13b: `SecretRedactorTest`, `SecretRedactorProperties`, `RedactingJsonMembersCustomizerTest`; canary `LogCanaryIT` (merchant, notification). JSON logs only; the plain-text `local` console isn't masked |
| C19 | Error responses never carry internals | ✅ | `PaystreamWebAutoConfigurationTest` |
| C20 | API responses not cacheable, not sniffable; header and body size limits (G7) | ✅ | 13c: gateway `EdgeLimitsWebFilter`; `EdgeLimitsGatewayIT` (headers on 2xx/4xx, a service can't weaken `Cache-Control`, 413 incl. chunked, 431). HSTS: Phase 17 (ALB) |
| C21 | TLS at the edge and to managed data stores; encryption at rest | ➡ | Phase 17 (ALB + ACM, RDS/ElastiCache/MSK settings) |
| **Data stores and messaging** | | | |
| C22 | One DB user per service, least privilege; ledger and archive append-only | ✅ | ADR-0014; `LedgerGrantsIT`, `NotificationGrantsIT`, `ReportingGrantsIT` |
| C23 | Kafka authentication and per-service topic ACLs | ➡ | Phase 17 (managed broker); accepted locally (threat model §5) |
| **Outbound** | | | |
| C24 | Webhooks signed, with timestamp; SSRF guard at registration and send | ✅ | `SignerTest`, `UrlPolicyTest`, `EndpointApiIT` |
| C25 | Request signing for merchants | ⚪ | Not offered (P13-7) |
| **Secrets and supply chain** | | | |
| C26 | No secrets in Git (history scanned on every push/PR) | ✅ | CI `secrets` job (gitleaks, custom API-key and operator-token rules) |
| C27 | No secrets in build artifacts (jars); images | ✅ jars / ➡ Phase 16 images | 13b: CI `build` → `scripts/ci/scan-jars.sh` (self-check on planted tokens first); images don't exist until Phase 16 |
| C28 | LOCAL-ONLY defaults can't reach a real environment (G3) | ✅ | 13b: `LocalProfileGuard` + `LocalProfileGuardTest` in common and in every service |
| C29 | Secrets inventory: every secret, where it lives, how it rotates | ✅ | 13b: `docs/security/secrets.md`. Found: the webhook encryption key can't rotate yet (Phase 17) |
| C30 | Dependency vulnerability scan + SBOM (G8) | ✅ | 13c: CycloneDX per deployable + OSV-Scanner on every CI run and weekly on main (`scripts/ci/osv-scan.sh`, self-check on a planted log4j-core 2.14.1; expiring ignores in `osv-scanner.toml`). First scan: 48 findings in lz4-java and snappy-java, fixed by pins |
| C31 | GitHub Actions pinned by commit SHA | ✅ | 13c: every `uses:` in `ci.yml` and `supply-chain.yml`; tools (gitleaks, OSV-Scanner) by version + SHA-256 |
| C32 | Containers non-root, minimal base image, image scan | ➡ | Phase 16 |
| **Process** | | | |
| C33 | STRIDE threat model, reviewed when a boundary changes | ✅ | `threat-model.md` (this phase) |
