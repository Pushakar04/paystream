# Secrets inventory (Phase 13, P13-6)

Every secret Paystream uses has a row here. **A secret without a row is a bug**: add the row in the same PR that adds the secret.

- **Local source.** `deploy/docker-compose/.env.example` and each service's `application-local.yml`. Every value there is **LOCAL-ONLY**: it protects nothing but a laptop. Since 13b the `local` profile refuses to start against a non-loopback host (`LocalProfileGuard`), so these values can't reach real infrastructure by accident.
- **Phase 17 source.** AWS Secrets Manager (SM) for secrets that rotate or that a person must never see; SSM Parameter Store (SecureString) for the rest. Both reach the task as environment variables (ECS `secrets:`).
- **Never in Git, never in a jar** (except the LOCAL-ONLY values above): checked by the gitleaks `secrets` CI job on every push, and by `scripts/ci/scan-jars.sh` on the built jars (13b).
- **Never in logs**: not logged by design. The canary ITs (`LogCanaryIT`, merchant and notification) prove it for the flows that handle secrets, and `SecretRedactor` masks what slips through in JSON logs (13b).

## 1. Configuration secrets (one per environment)

| Secret | Read by | Env var | Local source | Phase 17 source | Rotation |
|---|---|---|---|---|---|
| DB password, app user | every service with a database | `DB_APP_PASSWORD` | `.env.example` (`PAYSTREAM_DB_APP_PASSWORD`), `application-local.yml` | SM, one secret per service user | SM rotation (RDS): new password, then rolling restart. Locally one password for all service users; in AWS one per user (ADR-0014) |
| DB password, migrator user | the same services (Flyway) | `DB_MIGRATOR_PASSWORD` | as above | SM, one per service | As above; only used at startup |
| MySQL root password | Compose only | `MYSQL_ROOT_PASSWORD` | `.env.example` | none: RDS master password in SM, used by nobody at runtime | SM rotation |
| Redis password | api-gateway, payment-service | `REDIS_PASSWORD` | `.env.example`, `application-local.yml` | SM (ElastiCache AUTH token) | ElastiCache supports two tokens during rotation: add new, restart, remove old |
| API-key pepper | merchant-service | `API_KEY_PEPPER_V1` (`paystream.security.api-key.peppers.N`) | `application-local.yml` | SM | **Versioned**: add `peppers.2`, set `current-pepper-version: 2`. New keys use v2; existing keys keep verifying with the version stored next to their hash. Remove v1 only when no key uses it |
| Access-token signing key (EC P-256 JWK) | merchant-service | `ACCESS_TOKEN_SIGNING_JWK` | ephemeral key per start (`allow-ephemeral-key` in local) | SM | Replace and restart. Verifiers (the gateway) refetch the JWKS on an unknown `kid`. Tokens signed with the old key fail: users refresh (≤ 15 min tokens) |
| Passport signing key (EC P-256 JWK) | api-gateway | `PASSPORT_SIGNING_JWK` | ephemeral key per start (local) | SM | Replace and restart. Services refetch the passport JWKS on an unknown `kid`. Passports live 60 s and are minted per request, so only requests in flight during the switch can fail |
| Webhook-secrets encryption key (AES-256) | notification-service | `WEBHOOK_SECRETS_KEY`, `WEBHOOK_SECRETS_KEY_ID` | `application-local.yml` | SM | **Not rotatable yet.** Each ciphertext stores its key id, but only one key can be loaded, so a new key makes existing endpoint secrets unreadable. Rotation needs a second loaded key plus a re-encryption job: **gap, scheduled for Phase 17** |
| Acquirer API key | authorization-service (client), acquirer-simulator (server) | `ACQUIRER_API_KEY` | `application-local.yml` of both | SM (a real acquirer issues it) | Acquirer-specific; in the simulator, set the same new value on both and restart |
| Operator tokens (hashes) | reconciliation-service, reporting-service | `PAYSTREAM_OPERATORS` (`name:sha256,…`) | `application-local.yml` (LOCAL-ONLY token) | SM | Per operator: `scripts/ops/new-operator-token.sh <name>`, replace that operator's entry, restart. Removing an entry revokes it. The services hold hashes only |
| Grafana admin password | Compose only | `GRAFANA_ADMIN_PASSWORD` | `.env.example` | Managed Grafana uses SSO | n/a |
| Kafka credentials | none locally | — | Kafka is unauthenticated on a laptop (threat model §5) | MSK IAM: no secret, the task role | n/a |

`KAFKA_CLUSTER_ID` in `.env.example` is an identifier, not a secret.

## 2. Secrets that are data (per merchant, per user)

These are created at runtime. The rule is the same for all of them: **shown once, stored as something that can't be turned back into the secret** (or, for webhook secrets, which must be used again, encrypted under a key that isn't in the database).

| Secret | Created by | Stored as | Shown to |
|---|---|---|---|
| Merchant user password | the user | Argon2id hash (`PasswordHasher`) | nobody |
| API key `ps_<mode>_<prefix>_<secret>` | `POST /v1/api-keys`, `/rotate` | HMAC-SHA-256 with the pepper; the prefix is public | the creator, once |
| Refresh token `rt_…` | login, refresh | SHA-256 (256-bit random: no slow hash needed) | the client, once per rotation |
| Access token / passport (JWT) | merchant-service / gateway | not stored | the client / the receiving service |
| Webhook signing secret `whsec_…` | `POST /v1/webhook-endpoints`, `/rotate-secret` | AES-256-GCM, key outside the DB, endpoint id as associated data | the creator, once |
| Operator token `pso_<name>_…` | `scripts/ops/new-operator-token.sh` | SHA-256 in `PAYSTREAM_OPERATORS` | the operator, once |

## 3. Checks that keep this true

| Check | Where |
|---|---|
| No secret committed | CI `secrets` job (gitleaks with `.gitleaks.toml`: default rules + API-key and operator-token rules) |
| No secret in a built jar | CI `build` job → `scripts/ci/scan-jars.sh` (self-check on a planted token first) |
| No secret in logs | `LogCanaryIT` (merchant, notification); `SecretRedactor` + `RedactingJsonMembersCustomizer` on every JSON log line |
| LOCAL-ONLY values stay on laptops | `LocalProfileGuard`; `LocalProfileGuardTest` in every service |
| Secrets not returned twice | per-API ITs (`ApiKeyIT`, `EndpointApiIT`: list/get never include the secret) |
