# Phase 2 — Merchant & Authentication

| | |
|---|---|
| **Status** | 🟨 IMPLEMENTED: 2a merchant-service merged (§12); **2b api-gateway implemented** (§13–§14), awaiting PR review |
| **Branch** | `phase/02-merchant-auth` |
| **Builds on** | Blueprint §6, §7, §10.1, §13.5, §15; [Phase 1](phase-01-foundation.md) |
| **Delivered as** | Two PRs: **2a** merchant-service, **2b** api-gateway (decision P2-3) |

---

## 1. Business problem

Before a merchant can take a single payment, Paystream must answer two questions on **every** request: **who is calling?** and **are they allowed to do this?**

| Caller | How they prove identity | Example |
|---|---|---|
| A merchant's **backend server** | **API key** (`ps_test_...`) | `POST /v1/payments` from their checkout server |
| A merchant **employee** in the dashboard | **Email + password → short-lived token** | Creating an API key, viewing payments |

Getting this wrong is catastrophic in a payment system. A leaked key that can't be revoked quickly means fraudulent payments. A cross-tenant bug means Merchant A sees Merchant B's customers. Weak password storage means one database leak compromises every account.

**What Phase 2 delivers**
1. Merchant registration (merchant + owner user in one step)
2. Dashboard login with access token + rotating refresh token, logout
3. Team users with roles: OWNER, ADMIN, DEVELOPER, VIEWER
4. API keys: create (secret shown once), list, rotate with grace period, revoke **within seconds**
5. The **API gateway**: single entry point, authenticates both kinds of callers, rate-limits, and forwards a verified identity to services
6. A security **audit log** of every sensitive action

**Out of scope (deliberately):** email verification and password-reset emails (no mail infrastructure yet; documented as a gap), MFA, SSO, live-mode activation by an admin (the flag exists, but activation comes with the admin APIs), restricted/scoped API keys.

---

## 2. System design

### 2.1 Components

```mermaid
flowchart LR
    MB["Merchant backend<br/>Bearer ps_test_..."] --> GW
    DB["Dashboard user<br/>Bearer access JWT"] --> GW
    ANON["Anonymous<br/>register, login"] --> GW

    subgraph GW["api-gateway (Spring Cloud Gateway, WebFlux)"]
        F1["1 strip spoofable headers<br/>(Authorization kept, X-Paystream-* removed)"]
        F2["2 authenticate<br/>API key or user JWT"]
        F3["3 rate limit<br/>Redis token bucket"]
        F4["4 mint passport<br/>internal JWT, 60 s"]
        F1 --> F2 --> F3 --> F4
    end

    GW -->|"Authorization: Bearer passport"| MER["merchant-service<br/>users, keys, tokens, audit"]
    GW -.->|"cache miss: verify key"| MER
    GW <-->|"key cache, rate buckets,<br/>revocation pub/sub"| R[("Redis")]
    MER --> MDB[("merchant_db")]
    MER -->|"on revoke: DEL + PUBLISH"| R
    GW -.->|"JWKS: user-token public keys"| MER
```

### 2.2 The central idea: authenticate once at the edge, then carry a "passport"

The gateway is the **only** component that sees raw credentials (API keys, user tokens). After verifying them, it **replaces** the `Authorization` header with a short-lived **internal token (the passport)** that it signs itself:

```json
{
  "iss": "paystream-gateway",
  "aud": "paystream-services",
  "sub": "key_01JF...",            // or usr_01JF...
  "typ": "API_KEY",                // or USER
  "mer": "mer_01JF...",
  "mode": "test",
  "roles": [],                     // USER only: ["OWNER"]
  "rid": "req_01JF...",            // request id
  "iat": 1734084931, "exp": 1734084991, "jti": "..."
}
```

Why this design:
- **Services never handle raw secrets.** A leaked downstream log can't contain an API key.
- **One identity format everywhere.** Every service validates exactly one token type with standard Spring Security (`oauth2-resource-server`).
- **Defence in depth.** Even if an attacker reaches a service directly, bypassing the gateway, there's no valid passport, so they get 401. Spoofed `X-Merchant-Id` headers mean nothing.
- **Short lifetime (60 s):** a captured passport is nearly worthless.

The simpler alternative (signed `X-Merchant-Id` headers) is compared in decision P2-1.

### 2.3 Keys and tokens in the system

| Secret | Format | Issued by | Stored as | Verified by | Lifetime |
|---|---|---|---|---|---|
| Password | Chosen by the user, 12–128 chars | User | **Argon2id** hash | merchant-service | Until changed |
| API key | `ps_{test\|live}_{prefix}_{secret}{checksum}` | merchant-service | `HMAC-SHA256(pepper, secret)` | merchant-service (gateway caches the verdict) | Until rotated/revoked |
| Access token (user) | JWT, ES256 | merchant-service | Not stored (stateless) | Gateway, via merchant-service JWKS | **15 min** |
| Refresh token (user) | 256-bit random, opaque | merchant-service | SHA-256 hash | merchant-service | 7 days, **single use** |
| Passport | JWT, ES256 | Gateway | Not stored | Every service, via gateway JWKS | **60 s** |

---

## 3. Technology choices

| Choice | Why | Alternative |
|---|---|---|
| **Spring Cloud Gateway (WebFlux)** | Non-blocking: a gateway mostly waits on I/O, so few threads handle many connections. First-class Redis rate limiter | Nginx + Lua (fast, but auth logic outside Java); Spring MVC gateway (simpler, thread-per-request) |
| **Spring Security + OAuth2 Resource Server** | Standard JWT validation, JWKS fetching, key rotation by `kid` | Hand-written JWT parsing: the classic source of auth bugs |
| **ES256 (ECDSA P-256) JWT signatures** | Asymmetric: only the issuer can sign, anyone can verify with the public key. Smaller and faster than RS256 | **HS256** (shared secret): every verifier could also *forge* tokens |
| **Argon2id for passwords** (via `DelegatingPasswordEncoder`) | OWASP's first recommendation: memory-hard, so it resists GPU cracking. The `{argon2}` prefix allows future algorithm upgrades without a migration | BCrypt cost 12: also acceptable (decision P2-2) |
| **HMAC-SHA256 + pepper for API keys** | Fast (every request), and safe because the keys are high-entropy. The pepper (a server secret, not in the DB) means a stolen DB alone can't even confirm a guessed key | BCrypt: slow, salted (no lookup by hash) |
| **Redis token bucket** (SCG `RedisRateLimiter`) | Atomic Lua script shared by all gateway instances; allows bursts | In-memory limiter: each instance has its own count, so N instances allow N× the limit |
| **Caffeine** (in-process cache) in the gateway | Microsecond lookups for hot keys; shields Redis | Redis only: a network hop per request |
| **Redis pub/sub** for revocation broadcast | Instant fan-out to every gateway instance, already in our stack | Kafka `api_key.revoked`: added in Phase 6 (outbox) for durability |

---

## 4. Database design (merchant_db)

```mermaid
erDiagram
    MERCHANTS ||--|{ MERCHANT_USERS : "employs"
    MERCHANTS ||--o{ API_KEYS : "owns"
    MERCHANT_USERS ||--o{ REFRESH_TOKENS : "holds"
    MERCHANTS ||--o{ AUDIT_EVENTS : "subject of"

    MERCHANTS {
        binary16 id PK
        varchar display_name
        varchar legal_name
        char2 country
        char3 default_currency
        varchar status
        boolean live_mode_enabled
        datetime6 created_at
        datetime6 updated_at
        int version
    }
    MERCHANT_USERS {
        binary16 id PK
        binary16 merchant_id FK
        varchar email UK
        varchar password_hash
        varchar role
        varchar status
        int failed_login_count
        datetime6 locked_until
        datetime6 last_login_at
        datetime6 created_at
        datetime6 updated_at
        int version
    }
    API_KEYS {
        binary16 id PK
        binary16 merchant_id FK
        varchar mode
        char12 key_prefix UK
        char64 secret_hash
        tinyint pepper_version
        varchar name
        varchar status
        datetime6 expires_at
        datetime6 last_used_at
        binary16 created_by
        binary16 replaced_by
        datetime6 created_at
        datetime6 revoked_at
        binary16 revoked_by
    }
    REFRESH_TOKENS {
        binary16 id PK
        binary16 user_id FK
        binary16 family_id
        char64 token_hash UK
        varchar status
        datetime6 expires_at
        datetime6 created_at
        datetime6 used_at
    }
    AUDIT_EVENTS {
        binary16 id PK
        binary16 merchant_id
        varchar actor_type
        binary16 actor_id
        varchar action
        varchar target_type
        binary16 target_id
        varchar ip_address
        varchar request_id
        json details
        datetime6 created_at
    }
```

**Key constraints and why**

| Constraint / index | Purpose |
|---|---|
| `merchant_users.email` UNIQUE, stored **trimmed + lower-cased** | Login is by email, so it must identify one user globally. Lower-casing makes behaviour explicit instead of relying on the collation alone (Phase 1 lesson 4) |
| `api_keys.key_prefix` UNIQUE | The lookup key for verification (the secret is never queried) |
| `api_keys (merchant_id, status)` | List a merchant's keys; enforce the max of 10 active keys per mode |
| `refresh_tokens.token_hash` UNIQUE | Look up a presented refresh token |
| `refresh_tokens (family_id)` | Revoke a whole token family on reuse detection or logout |
| `audit_events (merchant_id, id)` | Audit trail per merchant, newest first, with keyset (cursor) pagination. UUIDv7 ids are time-ordered, so `id` doubles as the sort key |
| `merchant_users.version`, `merchants.version` | Optimistic locking (e.g. two admins changing roles at once) |
| `CHECK (failed_login_count >= 0)`, status/role enums validated in code + `CHECK` | Second line of defence |

**Why `last_used_at` doesn't update on every request:** that would turn every API call into a database **write**. It's updated only when the gateway's cache misses (at most about once per 5 minutes per key), so it's accurate to within minutes, at almost no cost.

**Audit events are written in the same transaction** as the action they record. If the action commits, its audit record exists; no "we revoked it but forgot to log it". Making the table truly append-only at the database level (revoking UPDATE/DELETE) is part of Phase 13 hardening.

---

## 5. API contracts

All responses follow the Phase 1 conventions (snake_case JSON, prefixed IDs, problem+json errors, `X-Request-Id`).

### 5.1 Endpoint inventory

| Method | Path | Caller | Role required | Notes |
|---|---|---|---|---|
| POST | `/v1/merchants` | Anonymous | — | Registers merchant + OWNER user. IP rate-limited |
| POST | `/v1/auth/login` | Anonymous | — | IP + account throttling |
| POST | `/v1/auth/refresh` | Anonymous + refresh token | — | Rotates the refresh token |
| POST | `/v1/auth/logout` | Anonymous + refresh token | — | Revokes the refresh-token family. Holding the token is the authority (like RFC 7009); always `204` |
| GET | `/v1/merchants/me` | User **or** API key | any | |
| GET | `/v1/merchants/me/users` | User | OWNER, ADMIN | |
| POST | `/v1/merchants/me/users` | User | OWNER, ADMIN | Add a team member (ADMIN can't create OWNERs) |
| PATCH | `/v1/merchants/me/users/{id}` | User | OWNER, ADMIN | Change role / disable. Can't remove the last OWNER |
| POST | `/v1/api-keys` | User | OWNER, ADMIN, DEVELOPER¹ | Secret returned **once** |
| GET | `/v1/api-keys` | User | any | Prefix, mode, name, status, last used; never the secret |
| POST | `/v1/api-keys/{id}/rotate` | User | OWNER, ADMIN, DEVELOPER¹ | New key; old key expires after a grace period |
| DELETE | `/v1/api-keys/{id}` | User | OWNER, ADMIN, DEVELOPER¹ | Immediate revocation |
| GET | `/v1/audit-events` | User | OWNER, ADMIN | Cursor pagination |
| POST | `/internal/v1/api-keys/verify` | **Gateway only** (SERVICE passport) | — | Key in the JSON body, never in the URL (URLs land in logs). Never routed from outside |
| GET | `/.well-known/jwks.json` | Gateway | — | Public keys for user access tokens |

¹ DEVELOPER: **test-mode keys only**. Live keys need OWNER/ADMIN.

**API keys cannot manage API keys.** A leaked key can make payments but can't mint new keys or lock out the owner. Escalation is blocked by design.

### 5.2 Register

```http
POST /v1/merchants
Content-Type: application/json

{
  "display_name": "Acme Shoes",
  "legal_name": "Acme Shoes Private Limited",
  "country": "IN",
  "default_currency": "INR",
  "owner": { "email": "Owner@AcmeShoes.in", "password": "correct horse battery staple" }
}
```
```http
HTTP/1.1 201 Created
Location: /v1/merchants/me

{
  "merchant": { "id": "mer_01JF...", "display_name": "Acme Shoes", "status": "ACTIVE",
                "live_mode_enabled": false, "created_at": "2026-12-14T09:00:00.000Z" },
  "owner":    { "id": "usr_01JF...", "email": "owner@acmeshoes.in", "role": "OWNER" }
}
```
Validation: `display_name` 2–100 chars; `legal_name` ≤ 200; `country` ISO-3166 alpha-2 from an allow-list; `default_currency` ∈ {INR, USD}; email ≤ 254 chars and syntactically valid; password **12–128 chars** (length over complexity rules, per NIST 800-63B). Duplicate email → `409 EMAIL_ALREADY_REGISTERED`.

> **Known trade-off:** the 409 tells an attacker an email is registered (enumeration). Real platforms avoid it by always replying "check your email". That needs email infrastructure, so we accept and document the leak, and rate-limit the endpoint by IP.

### 5.3 Login and refresh

```http
POST /v1/auth/login
{ "email": "owner@acmeshoes.in", "password": "correct horse battery staple" }
```
```http
HTTP/1.1 200 OK
Cache-Control: no-store

{
  "access_token": "eyJhbGciOiJFUzI1NiIsImtpZCI6...",
  "token_type": "Bearer",
  "expires_in": 900,
  "refresh_token": "rt_8Qk3...",
  "refresh_expires_in": 604800
}
```
- Wrong email **or** wrong password → the **same** `401 AUTHENTICATION_FAILED`, with **the same timing**: for an unknown email we still run Argon2 against a dummy hash, so response time doesn't reveal whether the account exists.
- **Throttling:** 5 failures → account locked for 1 min, doubling each further lockout up to 15 min. The lockout is not revealed (same 401); the IP is also rate-limited at the gateway.

`POST /v1/auth/refresh` with `{ "refresh_token": "rt_..." }` returns a **new** pair, and the old refresh token becomes `USED`.

**Reuse detection:** if a `USED` token is ever presented again, someone has a stolen copy (either the thief or the real user is replaying it). We can't tell which, so we **revoke the whole family** and force a fresh login. This is the standard "refresh token rotation" pattern (OAuth 2.0 Security BCP).

### 5.4 API keys

```http
POST /v1/api-keys
Authorization: Bearer <access token>
{ "name": "checkout-server", "mode": "test" }
```
```http
HTTP/1.1 201 Created
Cache-Control: no-store

{
  "id": "key_01JF...",
  "name": "checkout-server",
  "mode": "test",
  "prefix": "ps_test_4K7QZ2M9XWAB",
  "secret": "ps_test_4K7QZ2M9XWAB_Zx8...43chars...Q1w9Kp",
  "status": "ACTIVE",
  "created_at": "2026-12-14T09:05:00.000Z",
  "warning": "Store this secret now. It will not be shown again."
}
```

**Key anatomy**

```
ps_test_4K7QZ2M9XWAB_Zx8fN...(43 chars)...Q1w9Kp
└┬┘└┬─┘└────┬──────┘ └────────┬────────┘└──┬─┘
 │  │       │                 │            └ 6-char CRC32 checksum (Base32)
 │  │       │                 └ secret: 32 random bytes, Base64url (256 bits)
 │  │       └ prefix: 12 random Base32 chars, the public lookup id (not secret)
 │  └ mode: test | live
 └ product marker: lets GitHub secret scanning and our own gitleaks rule recognise leaked keys
```
The **checksum** lets the gateway reject typos and random garbage *without* touching Redis or the database. That makes it a cheap first defence against credential-stuffing floods. The same idea is used in GitHub's `ghp_` tokens.

**Rotate:** `POST /v1/api-keys/{id}/rotate` with `{ "expire_previous_in_hours": 24 }` (0–168). Creates a new key (returned once). The old key becomes `EXPIRING` and keeps working until `expires_at`, so the merchant can deploy the new key without downtime.

**Revoke:** `DELETE /v1/api-keys/{id}` → `204`. Takes effect at the gateway within about 1 s (pub/sub), worst case 10 s (local TTL). See §6.4.

### 5.5 New error codes

| HTTP | `code` | When |
|---|---|---|
| 409 | `EMAIL_ALREADY_REGISTERED` | Registration / add-user with an existing email |
| 422 | `API_KEY_LIMIT_REACHED` | More than 10 active keys per mode |
| 403 | `LIVE_MODE_NOT_ENABLED` | Creating a live key before live mode is activated |
| 403 | `INSUFFICIENT_ROLE` | Role lacks permission (e.g. VIEWER creating a key) |
| 409 | `LAST_OWNER` | Demoting/disabling the only OWNER |
| 401 | `AUTHENTICATION_FAILED` | (existing) bad credentials, expired/revoked key or token. Deliberately vague |

---

## 6. Security flows

### 6.1 Registration

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant G as Gateway
    participant M as merchant-service
    participant DB as merchant_db
    C->>G: POST /v1/merchants
    G->>G: IP rate limit (5/min), no auth required
    G->>M: forward (anonymous passport)
    M->>M: validate, normalize email, Argon2id(password)
    M->>DB: TX insert merchant + owner user + audit MERCHANT_REGISTERED
    alt email already exists
        DB-->>M: duplicate key on email
        M-->>C: 409 EMAIL_ALREADY_REGISTERED
    else ok
        DB-->>M: commit
        M-->>C: 201 merchant + owner
    end
```
The duplicate check relies on the **database unique constraint**, not on a "SELECT then INSERT" (two simultaneous registrations would both pass the SELECT). Same principle as idempotency in Phase 4.

### 6.2 Login and refresh rotation

```mermaid
sequenceDiagram
    autonumber
    participant U as Dashboard user
    participant M as merchant-service
    participant DB as merchant_db
    U->>M: POST /v1/auth/login
    M->>DB: load user by email (or dummy hash if none)
    M->>M: Argon2id verify (~50 ms on purpose)
    M->>DB: TX reset failures, insert refresh token (family F, ACTIVE), audit LOGIN_SUCCEEDED
    M-->>U: access JWT (15 min) + refresh rt1
    Note over U: 15 minutes later the access token expires
    U->>M: POST /v1/auth/refresh (rt1)
    M->>DB: TX rt1 ACTIVE→USED, insert rt2 (family F)
    M-->>U: new access JWT + rt2
    Note over U,M: an attacker replays the stolen rt1
    U->>M: POST /v1/auth/refresh (rt1 again)
    M->>DB: rt1 is USED: reuse detected, revoke every token in family F, audit REFRESH_TOKEN_REUSE
    M-->>U: 401: both thief and user must log in again
```

### 6.3 API-key request through the gateway

```mermaid
sequenceDiagram
    autonumber
    participant MB as Merchant backend
    participant G as Gateway
    participant L as Local cache (Caffeine, 10 s)
    participant R as Redis (5 min)
    participant M as merchant-service
    participant S as Target service
    MB->>G: Authorization: Bearer ps_test_PREFIX_SECRET+CRC
    G->>G: format + checksum valid? (no I/O)
    G->>L: get(PREFIX)
    alt local hit
        L-->>G: entry
    else local miss
        G->>R: HGETALL apikey:PREFIX
        alt redis hit
            R-->>G: entry
        else redis miss
            G->>M: POST /internal/v1/api-keys/verify (full key in body)
            M->>M: HMAC(pepper, secret) == secret_hash? status, expiry, merchant active?
            M-->>G: merchant, mode, key id + verifier
            G->>R: cache entry (TTL 5 min)
        end
        G->>L: put(PREFIX, entry)
    end
    G->>G: constant-time compare SHA-256(presented key) with entry.verifier
    G->>R: rate limit token bucket rl:{merchant}
    G->>G: mint passport (typ API_KEY, mer, mode, 60 s)
    G->>S: request with Authorization: Bearer passport
```

**The cache stores a *verifier*, not a verdict.** The entry holds `SHA-256(full key)` as computed by the gateway on the first successful verification. Every later request re-checks the presented key against it in constant time. Someone who knows only a valid **prefix** (it's not secret: it appears in logs and the dashboard) still can't get through on a cache hit. Hashing the full key with plain SHA-256 is safe because it's high-entropy (lesson from Q1), and the gateway never needs the pepper: **only merchant-service can verify a key from scratch**.

### 6.4 Revocation in seconds (your Q2)

```mermaid
sequenceDiagram
    autonumber
    participant O as Owner
    participant M as merchant-service
    participant DB as merchant_db
    participant R as Redis
    participant G1 as Gateway 1
    participant G2 as Gateway 2
    O->>M: DELETE /v1/api-keys/key_X
    M->>DB: TX status REVOKED + audit API_KEY_REVOKED
    M->>R: DEL apikey:PREFIX
    M->>R: PUBLISH apikey-revocations PREFIX
    R-->>G1: message PREFIX
    R-->>G2: message PREFIX
    G1->>G1: evict local cache
    G2->>G2: evict local cache
    M-->>O: 204 No Content
    Note over G1,G2: next request misses both caches and goes to merchant-service, which says REVOKED: 401
```

| Path | Revocation delay |
|---|---|
| Normal (pub/sub delivered) | **≈ 1 s** |
| Pub/sub message missed (gateway reconnecting) | ≤ **10 s** (local cache TTL) |
| Redis DEL failed | merchant-service retries 3×, then answers `503` and logs an alert. The revoke is committed in the DB, so the merchant retries the call (idempotent) |
| Redis completely down | Gateways can't read Redis either, so every local miss goes to merchant-service (DB = truth): ≤ 10 s |

Phase 6 adds a durable Kafka `api_key.revoked` event on top, published through the outbox (pub/sub is fire-and-forget).

> **Superseded in Phase 6 (PR 6c).** The pub/sub path above (`ApiKeyCacheInvalidator`, `RevocationListener`, channel `apikey-revocations`) was **removed**. merchant-service writes `api_key.revoked` to its outbox in the revoke transaction; every gateway evicts L2 then L1 from Kafka, and a revoke no longer returns `503` when Redis is down. merchant-service no longer uses Redis. See `docs/phases/phase-06-outbox.md` §2.7, §2.11, §14.

### 6.5 Authorization matrix (enforced in the services, not only the gateway)

| Action | OWNER | ADMIN | DEVELOPER | VIEWER | API key |
|---|---|---|---|---|---|
| View merchant profile | ✅ | ✅ | ✅ | ✅ | ✅ |
| Manage users | ✅ | ✅ (not OWNERs) | ❌ | ❌ | ❌ |
| Create/rotate/revoke **test** keys | ✅ | ✅ | ✅ | ❌ | ❌ |
| Create/rotate/revoke **live** keys | ✅ | ✅ | ❌ | ❌ | ❌ |
| View audit log | ✅ | ✅ | ❌ | ❌ | ❌ |
| Payments API (Phase 3+) | ✅ (read) | ✅ (read) | ✅ (read) | ✅ (read) | ✅ (read + write) |

### 6.6 Rate limits (initial)

| Route class | Key | Sustained | Burst |
|---|---|---|---|
| Register, login, refresh | Client IP | 5 / min | 10 |
| Dashboard APIs | User id | 20 / s | 40 |
| Payment APIs (Phase 3+) | Merchant id | 100 / s | 200 |

On Redis failure the limiter **fails open** (requests allowed). That's an availability choice: an outage of a protective feature shouldn't stop payments. Phase 11 adds a per-instance local limiter as a fallback.

---

## 7. Code structure (merchant-service)

```
com.paystream.merchant
├── api/            controllers + request/response DTOs (no business logic)
├── application/    use cases: RegisterMerchant, Login, RefreshTokens, CreateApiKey, RotateApiKey, RevokeApiKey
├── domain/         Merchant, MerchantUser, ApiKey, RefreshToken, Role, AuditEvent (+ rules)
├── security/       ApiKeyFormat, ApiKeyHasher, PasswordPolicy, TokenIssuer, PassportAuthentication
└── infrastructure/ JPA repositories, Redis invalidation publisher, JWK key management
```

Gateway: `ApiKeyAuthenticationFilter`, `UserTokenAuthenticationFilter`, `ApiKeyCache` (Caffeine + Redis), `RevocationListener`, `PassportMinter`, `RateLimitKeyResolvers`, `HeaderSanitizingFilter`.

---

## 8. Test plan

| Area | Tests |
|---|---|
| Key format | Generate → parse round-trip; checksum rejects 1-char changes; prefix/secret lengths; mode parsing |
| Hashing | HMAC deterministic per pepper version; constant-time comparison used |
| Password policy | Length bounds; Unicode passwords accepted; Argon2 hash verifies; dummy-hash path taken for unknown emails |
| Registration (IT, MySQL) | Success; duplicate email **in different case** → 409 (the H2 trap from Phase 1); 50 concurrent registrations with the same email → exactly 1 succeeds |
| Login (IT) | Success; wrong password; unknown email (same response); lockout after 5 failures; lockout expiry |
| Refresh (IT) | Rotation; reuse of a used token revokes the family; expired token |
| RBAC (IT) | Every cell of the §6.5 matrix, including "API key can't create keys" |
| Tenant isolation (IT) | Merchant A can't see/rotate/revoke B's keys or users (404, not 403) |
| Audit (IT) | Each sensitive action writes exactly one event in the same transaction |
| Gateway (IT, Redis + stubbed merchant-service) | Valid key → passport forwarded and `Authorization` replaced; bad checksum → 401 with **no** backend call; valid prefix + wrong secret on a cache hit → 401; revocation reaches all instances in < 2 s; rate limit → 429; spoofed `X-Paystream-*` headers stripped; `/internal/**` returns 404 from outside |
| Services (IT) | Request without passport → 401; expired passport → 401; passport signed by an unknown key → 401 |

---

## 9. Failure scenarios

| Scenario | Behaviour | Why acceptable / mitigation |
|---|---|---|
| merchant-service down | Cached keys keep working (≤ 5 min); new/unknown keys → 503; login unavailable | Payments keep flowing for existing integrations. Blast radius limited |
| Redis down | Gateway: local cache + direct verification; rate limiting fails open | Correct but slower; abuse risk accepted, with a Phase 11 local fallback |
| Revocation broadcast lost | Local TTL bounds exposure to 10 s | Kafka durability via the outbox in Phase 6 |
| Clock skew between hosts | JWT validation allows 30 s skew | NTP on all hosts (AWS time sync) |
| Signing key compromised | Rotate: publish a new `kid` in the JWKS, then remove the old one | JWKS supports multiple keys at once |
| Pepper rotation | `pepper_version` on each key; verify with the matching pepper; re-hash on rotation | No forced key reissue |
| Brute-force login | IP limit + per-account lockout + slow Argon2 | Lockout can be abused to lock someone out; the short exponential lock limits that |
| Login flood exhausting memory | Argon2id needs 19 MiB per hash; at most 8 hashes run at once per instance, others wait ≤ 2 s, then `503` | Bounded memory (~150 MiB) instead of an OOM. Found during implementation (§12.2) |
| Redis down during revoke/rotate | DB change commits; invalidation retried 3×, then `503` asking the client to retry (the call is idempotent) | The key is already unusable for fresh verifications; cached copies expire within the TTL |
| Stolen access token | Valid ≤ 15 min (stateless trade-off) | Short lifetime; Phase 13 can add a Redis `jti` denylist for logout |

---

## 10. Learning topics this phase (→ `docs/learning/phase-02-concepts.md`)

Password vs key hashing (salt vs pepper, entropy) · JWT anatomy and why `alg: none` and HS256 confusion attacks exist · asymmetric signatures and JWKS · stateless vs stateful sessions · refresh-token rotation · timing attacks and constant-time comparison · user enumeration · token-bucket rate limiting · cache invalidation (events + TTL) · reactive vs servlet stacks · OWASP API Security Top 10 (API1: broken object-level authorization).

---

## 11. Open decisions (please review)

| ID | Decision | Options | Recommendation |
|---|---|---|---|
| **P2-1** | How services learn who is calling | (a) **Passport**: gateway-signed internal JWT; (b) HMAC-signed `X-Merchant-Id` headers | **(a)**: standard tooling, asymmetric (services can't forge identity), carries roles and mode |
| **P2-2** | Password hashing | (a) Argon2id; (b) BCrypt cost 12 | **(a)** via `DelegatingPasswordEncoder` (adds BouncyCastle) |
| **P2-3** | Delivery | (a) One big PR; (b) **2a** merchant-service, then **2b** gateway | **(b)**: two reviewable PRs, ~1,500 lines each |
| **P2-4** | Signature algorithm | ES256 vs RS256 | **ES256** |
| **P2-5** | Live mode | Flag only now (admin activation later) vs build admin activation now | **Flag only**: all payments are simulated anyway |
| **P2-6** | Team users | Include add/modify users (no email invites) vs owner-only for now | **Include**: needed to demonstrate RBAC |

---

## 12. Implementation notes (PR 2a: merchant-service)

### 12.1 What was built

| Layer | Contents |
|---|---|
| Migrations | `V2` merchants + merchant_users, `V3` api_keys, `V4` refresh_tokens, `V5` audit_events. Enums are `VARCHAR` + `CHECK` |
| `domain/` | `Merchant`, `MerchantUser` (lockout rules), `ApiKey` (state machine), `RefreshToken`, `AuditEvent`, `Role` + `Permission` (the §6.5 matrix as code). Entities implement `Persistable`, so the app-assigned UUIDv7 ids cause an `INSERT`, not `SELECT` + `INSERT` |
| `security/` | `ApiKeyFormat` (positional parse + CRC32 checksum), `ApiKeyHasher` (HMAC-SHA256 + versioned pepper), `PasswordHasher` (Argon2id, dummy hash, concurrency cap), `PasswordPolicy`, `SigningKeys` + `AccessTokenIssuer` (ES256), passport decoder + `PassportAuthenticationConverter` → `Caller`, problem+json 401/403 |
| `application/` | `RegistrationService`, `AuthService`, `ApiKeyService`, `UserService`, `MerchantQueryService`, `AuditLog` (`Propagation.MANDATORY`: an audit event can't be written outside its action's transaction) |
| `infrastructure/` | Spring Data repositories, `ApiKeyCacheInvalidator` (Redis `DEL apikey:<prefix>` + `PUBLISH apikey-revocations <prefix>`) |
| `api/` | Controllers + DTO records (entities are never serialized). `/.well-known/jwks.json` |

### 12.2 Changes from the design (and why)

| Design said | Implemented | Why |
|---|---|---|
| `GET /internal/v1/api-keys/{prefix}/verify` | `POST /internal/v1/api-keys/verify`, key in body | URLs are written to access logs, proxies and traces; bodies aren't |
| Logout requires a user passport | Logout needs only the refresh token | Possession of the token is enough authority to end its own session, and it works without the gateway |
| Audit index `(merchant_id, created_at)` | `(merchant_id, id)` | Keyset pagination on a unique, time-ordered key; `created_at` can tie |
| (not covered) | Argon2 concurrency cap (8 per instance, 2 s wait, then 503) | Argon2id is memory-hard by design: 100 concurrent logins ≈ 2 GB. Unbounded, it's a memory-exhaustion DoS |
| (not covered) | Merchant row locked (`SELECT … FOR UPDATE`) for "≤ 10 keys" and "≥ 1 owner" | Rules spanning several rows race under READ COMMITTED: two owners demoting each other concurrently would both see "2 owners" |
| (not covered) | Clock ticks in microseconds | `DATETIME(6)` stores µs: the `created_at` returned on create must equal what a later read returns |
| Signing key as PEM | Signing key as a JWK JSON (`ACCESS_TOKEN_SIGNING_JWK`) | Parsing EC PEM needs extra BouncyCastle modules; a JWK includes the `kid` too. `local`/`it` profiles generate an ephemeral key |
| Audit event ids `evt_` | `aud_` | `evt_` is reserved for Kafka domain events (Phase 5) |

**Known limitations, accepted for now**

- An admin sets a new member's initial password (no email invites until notifications exist).
- Access tokens stay valid up to 15 min after logout, role change or disable (stateless trade-off; §9).
- The audit `ip_address` is the TCP peer. Behind the gateway that's the gateway, until 2b forwards the client IP inside the passport.
- Until 2b, only the public endpoints (register, login, refresh, logout, JWKS) can be called by hand. Everything else needs a gateway passport, which the tests mint with `TestPassports`.

### 12.3 Evidence

| Check | Result |
|---|---|
| `./mvnw verify` (whole repo) | ✅ 96 tests: 17 common, 9 web-starter, 29 merchant unit, 41 merchant integration (MySQL 8.4.7 + Redis 7.4.7 Testcontainers) |
| Hibernate `ddl-auto: validate` vs Flyway schema | ✅ UUID ↔ `BINARY(16)`, `Instant` ↔ `DATETIME(6)`, enums ↔ `VARCHAR`, `JSON` |
| 20 concurrent registrations, same email | ✅ exactly one `201`, nineteen `409` |
| Refresh-token reuse | ✅ replaying a used token revokes the whole family, including the newest token |
| Revocation broadcast | ✅ `DEL` of the cache key and a pub/sub message received by a subscriber |
| Docker Compose run (`local` profile) | ✅ readiness UP; Flyway V1–V5 `installed_by = merchant_migrator`; register + login + JWKS work as `merchant_app`; Redis with password |

---

## 13. PR 2b design: api-gateway

Builds on §2–§6 (approved). This section fixed the remaining detail before code. Status: **approved** (P2b-1..6); implementation notes in §14.

### 13.1 Request pipeline

```mermaid
flowchart TB
    IN["Incoming request :8080"] --> RID["1 RequestIdFilter<br/>accept a valid X-Request-Id or create req_..."]
    RID --> SAN["2 HeaderSanitizer<br/>drop X-Paystream-*, X-Forwarded-*"]
    SAN --> ROUTE{"3 route match?"}
    ROUTE -->|"no route (incl. /internal/**, /actuator/**)"| NF["404 problem+json"]
    ROUTE -->|"public route"| ANON["4a identity = ANONYMOUS"]
    ROUTE -->|"protected route"| CRED{"4b Bearer token?"}
    CRED -->|"ps_test_ / ps_live_"| KEY["API key: format + checksum,<br/>L1 Caffeine, L2 Redis, else verify call"]
    CRED -->|"JWT"| JWT["user token: ES256 via merchant JWKS,<br/>iss/aud/exp"]
    CRED -->|"none / invalid"| U401["401 problem+json"]
    KEY --> RL
    JWT --> RL
    ANON --> RL["5 rate limit (Redis token bucket)<br/>key: IP, user or merchant"]
    RL -->|"bucket empty"| R429["429 problem+json + Retry-After"]
    RL --> PASS["6 mint passport (60 s, ES256)<br/>replaces Authorization"]
    PASS --> SVC["merchant-service (later: payment-service, ...)"]
```

Every forwarded request carries a passport, **including anonymous ones** (P2b-1). The passport is the only identity a service trusts, and its `cip` claim is the only client IP it trusts.

### 13.2 Routes

| Route | Methods | Identity | Rate-limit key | Limit |
|---|---|---|---|---|
| `/v1/merchants` | POST | anonymous | client IP | 5/min, burst 10 |
| `/v1/auth/**` | POST | anonymous | client IP | 5/min, burst 10 |
| `/v1/merchants/me/**`, `/v1/api-keys/**`, `/v1/audit-events/**` | any | user **or** API key | user id / merchant id | 20/s, burst 40 |
| `/.well-known/passport-jwks.json` | GET | served by the gateway itself | — | — |
| anything else (incl. `/internal/**`, `/actuator/**` of services) | — | — | — | **404** |

The gateway authenticates whichever credential it gets; it does **not** decide "API keys can't manage keys". That rule is enforced in merchant-service (§6.5), so a gateway misconfiguration can't open it up.

**How 5/min fits a token bucket that counts per second:** Spring Cloud Gateway's `RedisRateLimiter` refills a whole number of tokens per second. 5/min is 1 token every 12 s, which it can't express directly. So: refill 1 token/s, each request costs 12 tokens, bucket capacity 120. Sustained: 1 request per 12 s = 5/min. Burst: 120 / 12 = 10.

### 13.3 API-key cache entry

| Field | Source |
|---|---|
| `verifier` | `SHA-256(full presented key)`, computed by the gateway after merchant-service said "valid" |
| `key_id`, `merchant_id`, `mode`, `expires_at` | verify response |

- **L1** Caffeine `AsyncCache` keyed by prefix: TTL 10 s, max 100k entries. Concurrent misses for one prefix share **one** load (single-flight), so a cold start doesn't send 500 identical verify calls.
- **L2** Redis hash `apikey:<prefix>`: TTL = min(5 min, time until `expires_at`).
- Every hit re-checks: `MessageDigest.isEqual(SHA-256(presented), verifier)` and `expires_at > now`.
- **Negative cache** (P2b-4): Caffeine keyed by `SHA-256(full key)`, 30 s. A repeated bad key costs merchant-service one call, not one per request. Keyed by the full key, **not** the prefix: otherwise an attacker sending `<real prefix>_<garbage>` would get the real merchant's key blocked.
- Revocation listener: subscribes to `apikey-revocations` and evicts L1 for the prefix (L2 was already deleted by merchant-service).

### 13.4 Changes to merchant-service in 2b

| Change | Why |
|---|---|
| `ApiKeyFormat` and the key mode enum move to `paystream-common` (P2b-2) | The gateway checks the checksum too. One implementation, or the two could disagree about what a valid key looks like |
| Passport `typ: ANONYMOUS` accepted on public endpoints; `cip` claim feeds the audit `ip_address` (P2b-1) | Login failures are the audit events where the real client IP matters most |
| Ephemeral signing keys get a random `kid` | With a fixed `kid` ("ephemeral"), a restarted gateway signs with a new key under the old `kid`. merchant-service would keep using its cached old key and reject every passport for up to 5 min. A new `kid` makes it refetch the JWKS immediately |

### 13.5 Failure scenarios (gateway)

| Scenario | Behaviour |
|---|---|
| merchant-service down | Cached keys keep working (≤ 5 min). Uncached keys and login → `503`. User JWTs still verify while the JWKS is cached |
| Redis down | L1 + direct verification (correct, slower). Rate limiting **fails open**, counted in a metric `paystream_ratelimit_fail_open_total`. *Phase 11b: replaced by an in-memory limit per instance, `paystream.ratelimit.fallback` (P11-10)* |
| Gateway restart | L1 empty, L2 still warm: no verify storm |
| Flood of distinct, checksum-valid fake keys | Each costs one verify call (CRC32 is public, so the checksum doesn't stop a deliberate attacker). Accepted risk for now; Phase 11 adds per-IP throttling of failed authentications |
| Passport signing key leaked | Rotate: new `kid` in the gateway JWKS, then remove the old one |

### 13.6 Test plan

| Level | Tests |
|---|---|
| Unit | Rate-limit cost arithmetic; cache entry TTL capping; verifier compare; header sanitizer |
| Integration (Redis container + stub merchant-service built on the JDK `HttpServer`, P2b-5) | Valid key → downstream sees a passport, not the key; bad checksum → 401 with **zero** stub calls; valid prefix + wrong secret on a cache hit → 401; second request served from cache (one stub call); revocation message → next request re-verifies; user JWT → passport with roles; expired/foreign JWT → 401; spoofed `X-Paystream-*` stripped; `/internal/**` → 404; rate limit → 429 problem+json; merchant-service down → 503 for uncached keys |
| End-to-end (P2b-6) | `scripts/e2e/phase-02.sh` against Compose + both services: register → login → create key → call with key → revoke → 401 within 2 s. Run and recorded as evidence; automated in CI in Phase 14 |

### 13.7 Decisions (please review)

| ID | Decision | Recommendation |
|---|---|---|
| **P2b-1** | Anonymous requests also get a passport (`typ: ANONYMOUS`, `cip`) | **Yes**: one trust model; the client IP is signed, not a spoofable header |
| **P2b-2** | Move `ApiKeyFormat` to `paystream-common` | **Yes** |
| **P2b-3** | A small own rate-limit filter around `RedisRateLimiter` instead of the stock filter | **Yes**: the stock one returns an empty 429 body; ours returns problem+json, `Retry-After` and counts fail-open |
| **P2b-4** | Negative cache, 30 s, keyed by full-key hash | **Yes** |
| **P2b-5** | Stub merchant-service in tests with the JDK `HttpServer` (no WireMock) | **Yes**: no new dependency for ~40 lines of stub |
| **P2b-6** | End-to-end check as a script now, in CI in Phase 14 | **Yes** |

---

## 14. Implementation notes (PR 2b: api-gateway)

### 14.1 What was built

| Package | Contents |
|---|---|
| `config/` | `GatewayProperties`, `RoutesConfig` (3 routes, metadata `access` + `rate-limit`, no catch-all), `GatewayConfig` (wiring, passport JWKS endpoint) |
| `edge/` | `RequestIdWebFilter`, `HeaderSanitizingWebFilter`, `Problems` (problem+json writer), `ProblemJsonErrorHandler` (404, upstream down → 503, bugs → 500 without details) |
| `auth/` | `AuthenticationFilter` (-300), `ApiKeyAuthenticator` (L1/L2/verify), `UserTokenAuthenticator` (JWKS), `PassportMinter` + `PassportFilter` (-100), `RevocationListener` |
| `ratelimit/` | `TokenBucketRateLimiter` (Lua in Redis), `RateLimitFilter` (-200, fails open; Phase 11b: limits in memory instead) |
| merchant-service | Accepts `typ: ANONYMOUS` passports; audit IP from the `cip` claim; random `kid` for ephemeral keys; `ApiKeyFormat` + `ApiKeyMode` moved to `paystream-common` |
| Ops | Actuator on a separate management port **8180** (never public); Prometheus target; `make run-gateway`, `make e2e`; `scripts/e2e/phase-02.sh` |

### 14.2 Changes from the design (and why)

| Design said | Implemented | Why |
|---|---|---|
| Wrap Spring Cloud Gateway's `RedisRateLimiter`, 5/min as "1 token/s, cost 12, capacity 120" | Own 20-line Lua token bucket with a **fractional** refill rate (5/min = 0.0833 tokens/s) and Redis server time | Using `RedisRateLimiter` outside its own filter needs internal wiring; the stock script can't express rates below 1/s without the cost trick. Same algorithm, simpler config (`capacity`, `refill-tokens`, `refill-period`) |
| L1 keyed by prefix + a separate negative cache keyed by full-key hash | **One** L1 cache keyed by `SHA-256(full key)` holding valid and invalid entries, with per-entry expiry | Single-flight must group requests for the *same key*, not the same prefix: otherwise one request with a wrong secret would make the concurrent correct requests fail too. Revocation evicts by scanning for the prefix (rare, cheap) |
| L2 hit with a different verifier → ask merchant-service | → **rejected without a call** | The prefix is unique per key, so a different verifier can only mean a wrong secret. Stops "real prefix + garbage" floods at Redis |
| Revocation evicts L1 only | Evicts L1 **and** deletes L2 again | Closes the race where a verify that started before the revoke committed re-writes the old L2 entry after merchant-service's `DEL` |
| Actuator on the gateway port | Separate management port 8180 | `/actuator/**` must never be reachable through the public port, not even by mistake |

**Known limitations, accepted for now**

- A user token whose JWKS can't be fetched (merchant-service down *and* keys not cached yet) gets 401, not 503. Nimbus reports both cases as the same exception type.
- `cip` is the TCP peer. Correct for Compose and a single EC2 host; behind a load balancer, trusted forwarded headers are configured in Phase 17.
- Flood of distinct checksum-valid fake keys: one verify call each (§13.5). Phase 11.
- Revocation is a dual write (MySQL, then Redis) without a durable retry. If merchant-service can't reach Redis while Redis itself keeps its data (a network blip), the revoke commits, `DEL` fails three times, and the caller gets 503. Gateways may then accept the revoked key from the stale L2 entry for up to `shared-ttl` (5 min). Mitigation today: the 503 is honest and revoking again is idempotent and re-runs the invalidation. Fix: transactional outbox in Phase 6 (moved from Phase 5 by decision P5-10). Found while reviewing the Phase 2b self-check.

### 14.3 Evidence

| Check | Result |
|---|---|
| `./mvnw clean verify` (whole repo) | ✅ **121 tests**: common 29, web-starter 9, merchant-service 18 unit + 43 IT, api-gateway 6 unit + 16 IT |
| Bad checksum | ✅ 401, **zero** calls to merchant-service |
| 5 requests with one valid key | ✅ 1 verify call (cache) |
| Real prefix + forged secret (checksum-valid) | ✅ 401 from the L2 verifier, no verify call, real key unaffected |
| Revocation via pub/sub (IT) | ✅ rejected in < 2 s |
| merchant-service down | ✅ uncached key → 503; cached key keeps working; outage not cached as "invalid" |
| Rotated key with expiry | ✅ rejected at its expiry even while cached |
| Login burst | ✅ exactly 10 allowed, then 429 problem+json with `Retry-After` |
| E2E `scripts/e2e/phase-02.sh` on Compose, both services (`local` profile) | ✅ 13/13: register → login → dashboard → create key → call with key → key can't create keys → `/internal` 404 → revoke → **rejected after 38 ms** → audit shows revocation and client IP |
| Gateway restart (new ephemeral key) | ✅ merchant-service accepted new passports immediately (new `kid` → JWKS refetch) |
