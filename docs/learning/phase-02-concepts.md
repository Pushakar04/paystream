# Phase 2 — Concepts: authentication, secrets, gateways, caching, rate limits

Every lesson has the same shape, so you can connect the idea to the name:

1. **Paystream example**: something that actually happens in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Lessons build on each other, so read them in order.

---

## 1. Authentication vs authorization

**Paystream example.** Priya, a DEVELOPER at Acme Shoes, logs in and tries to create a **live** API key. The gateway lets the request through, but merchant-service answers `403 INSUFFICIENT_ROLE`.

**In simple words.** A hotel has two checks. At the front desk you show your ID: *are you really Priya?* At your room door, your key card is checked: *may Priya enter room 512?* Passing the first check doesn't mean you pass the second.

**The concept.**
- **Authentication (authN)** proves *who* you are: a password, API key or token. Failing it gives **401 Unauthorized**, which really means "unauthenticated".
- **Authorization (authZ)** decides *what* you may do: roles and permissions. Failing it gives **403 Forbidden**.

In Paystream the **gateway authenticates** (it turns a key or token into an identity) and the **service authorizes** (`Role.can(Permission)`). The service re-checks permissions even though the gateway exists. This is **defence in depth**: one misconfigured layer doesn't open everything.

**Where in the code.** `api-gateway/.../auth/AuthenticationFilter.java` (who), `merchant-service/.../domain/Role.java` and `security/Caller.java` (what).

**"Ohh, so this is that":** 401 = "I don't know you", 403 = "I know you, and no".

**Interview answer.** "Authentication establishes identity, authorization checks permissions for that identity. We authenticate once at the edge and authorize in each service, so a gateway mistake can't grant permissions."

---

## 2. Why passwords need a *slow* hash (salt, Argon2id)

**Paystream example.** Suppose an attacker steals a copy of `merchant_users`. They see `{argon2}$argon2id$v=19$m=19456,t=2,p=1$...` instead of passwords.

**In simple words.** We never store the password, only a "fingerprint" of it. At login we fingerprint what you typed and compare. The fingerprint machine is deliberately **slow and memory-hungry**, so a thief who tries billions of guesses gets very few per second.

**The concept.**
- **Hash function:** a one-way function. Easy to compute `hash(password)`, impossible to reverse.
- **Problem:** people choose weak passwords. With a *fast* hash like SHA-256, a GPU tries about 10 billion guesses per second, so `Summer2024!` falls in milliseconds.
- **Salt:** random bytes stored next to each hash and mixed in. Two users with the same password get different hashes, so one precomputed table ("rainbow table") can't crack everyone.
- **Slow, memory-hard hash (Argon2id):** each guess costs about 70 ms and 19 MiB of RAM. GPUs have little memory per core, so they lose their advantage.

**Where in the code.** `merchant-service/.../security/PasswordHasher.java`.

**"Ohh, so this is that":** the slowness *is* the security feature.

**Interview answer.** "Passwords are low-entropy, so we use a salted, deliberately slow, memory-hard hash (Argon2id) to make offline guessing expensive. The `{argon2}` prefix lets us raise the cost later without a migration."

---

## 3. Why API keys use a *fast* hash (entropy, HMAC, pepper)

**Paystream example.** Every payment request carries an API key. If checking it took 70 ms like a password, every payment would be 70 ms slower.

**In simple words.** A password is a word a human picked, so it's guessable. An API key is 32 bytes from a random generator, so it's unguessable: there are more possible keys than atoms in the universe. Slowing down guesses protects nothing when guessing is already hopeless. So a fast fingerprint is safe.

**The concept.**
- **Entropy** measures unpredictability in bits. Our key secret has **256 bits**, while a typical password has about 30–40.
- **HMAC-SHA256(pepper, secret):** a fast keyed hash. The **pepper** is a server-side secret that is **not** in the database. A stolen database alone can't even confirm a guess.
- **No salt:** we look a key up by its public **prefix**, then compare. A salted slow hash would make "find the row for this key" impossible without scanning every row.
- **`pepper_version`** column: lets us rotate the pepper without reissuing every key.

**Where in the code.** `merchant-service/.../security/ApiKeyHasher.java`, `paystream-common/.../apikey/ApiKeyFormat.java`.

**"Ohh, so this is that":** slow hashing is for *guessable* secrets; random secrets just need a fast keyed hash.

**Interview answer.** "Slow hashes defend low-entropy secrets. API keys have 256 bits of entropy, so we use HMAC with a server-side pepper: fast enough for every request, and useless to someone who only steals the database."

---

## 4. Timing attacks, constant-time comparison and user enumeration

**Paystream example 1.** An attacker tries to log in as `ceo@bigshop.com`. If "no such user" came back in 2 ms and "wrong password" in 70 ms, they'd learn the email is registered.

**Paystream example 2.** The gateway compares the hash of the presented key with the cached verifier.

**In simple words.** An attacker can learn things from **how long** an answer takes, not just from the answer. So we make every "no" take the same time.

**The concept.**
- **User enumeration:** finding out which accounts exist. We return the **same 401 body** for both cases and **run Argon2 against a dummy hash** when the email doesn't exist, so the timing matches too.
- **Timing attack on comparison:** `String.equals` stops at the first different character. Measured over millions of tries, that difference can reveal how many leading characters were right. `MessageDigest.isEqual` always compares every byte: a **constant-time comparison**.

**Where in the code.** `PasswordHasher.matchesDummy`, `AuthService.login`, `ApiKeyHasher.matches`, `ApiKeyAuthenticator.constantTimeEquals`.

**"Ohh, so this is that":** the stopwatch is a side channel.

**Interview answer.** "We equalize both the response and its timing: the same 401 for unknown users and wrong passwords, a dummy hash for unknown emails, and constant-time comparison for secrets."

---

## 5. JWT: what's inside a token, and why ES256

**Paystream example.** After login you receive `eyJraWQiOi...`. The gateway trusts it without asking the database.

**In simple words.** A JWT is a note that says "this is Priya, OWNER of Acme, valid until 10:15", signed with merchant-service's private pen. Anyone with the matching public "signature checker" can confirm the note is genuine and untouched. Only merchant-service can write new notes.

**The concept.**
- **JWT = `header.payload.signature`**, each part base64url-encoded. The payload is **readable by anyone**, so never put secrets in it. The signature makes it **tamper-proof**, not secret.
- **Claims:** `iss` (who issued it), `aud` (who it's for), `sub` (who it's about), `exp` (expiry), plus ours: `mer`, `roles`, `typ`.
- **HS256** uses a shared secret: everyone who can *verify* can also *forge*. **ES256** uses a key pair: the private key signs, the public key verifies. The gateway and services get only public keys.
- **Classic attacks:** `alg: none` (an unsigned token accepted) and algorithm confusion. Our decoders accept **only ES256**.
- **`aud` matters:** a user access token (`aud: paystream-dashboard`) is rejected where a passport (`aud: paystream-services`) is expected, even though both are valid JWTs.

**Where in the code.** `merchant-service/.../security/AccessTokenIssuer.java`, `api-gateway/.../auth/UserTokenAuthenticator.java`. Test: `AuthIT.accessTokenIsNotAcceptedAsAPassport`.

**"Ohh, so this is that":** a JWT is a signed note. Signed means trustworthy, not secret.

**Interview answer.** "A JWT carries signed claims so services can verify identity without a database call. We use ES256 so verifiers can't mint tokens, pin the algorithm, and validate issuer, audience and expiry."

---

## 6. JWKS and `kid`: how keys are found, rotated, and our restart bug

**Paystream example.** The gateway restarted locally and generated a new signing key. Without the fix, merchant-service would have rejected every request for up to 5 minutes.

**In simple words.** Each signed note has a label: "signed with pen #42". Verifiers keep a cached list of public checkers, labelled by number. When they see an unknown number, they fetch the list again. If you change the pen but keep the label "#42", verifiers keep using the old checker and every signature looks forged.

**The concept.**
- **JWKS** (JSON Web Key Set) is a public URL listing the public keys: `/.well-known/jwks.json` (merchant-service) and `/.well-known/passport-jwks.json` (gateway).
- **`kid`** (key ID) in the JWT header says which key signed it. Verifiers cache the JWKS and **refetch on an unknown `kid`**.
- **Key rotation:** publish the new key, start signing with it, and remove the old one after all old tokens have expired.
- **Our bug:** ephemeral (local) keys always had `kid: "ephemeral"`. After a restart: same `kid`, different key, so the cached key was used and every check failed. **Fix: a random `kid` per start.** Evidence: after a gateway restart, the E2E check passed immediately.

**Where in the code.** `SigningKeys.java`, `PassportMinter.loadKey`.

**"Ohh, so this is that":** `kid` is the label that tells a verifier when to refresh.

**Interview answer.** "Issuers publish public keys as a JWKS. Verifiers cache it and select keys by `kid`, refetching when an unknown `kid` appears. That's what makes key rotation zero-downtime. A new key must always get a new `kid`."

---

## 7. Access token + refresh token, rotation and reuse detection

**Paystream example.** Priya stays logged in all week, but her access token lives only 15 minutes. If someone copies her refresh token and uses it, both of them are logged out.

**In simple words.** The **access token** is a day pass: short-lived, checked quickly, impossible to cancel. The **refresh token** is the voucher you trade for a new day pass. Each voucher works **once**: you get a new voucher with every trade. If an already-used voucher shows up again, someone copied it. We can't tell who the thief is, so we cancel the whole chain.

**The concept.**
- **Stateless access token:** verified without a database, so it can't be revoked before expiry. That's why it's short: 15 minutes.
- **Stateful refresh token:** opaque, random, stored as a SHA-256 hash, 7 days.
- **Rotation:** each use marks the token `USED` and issues a new one in the same **family**.
- **Reuse detection:** presenting a `USED` token revokes the **whole family**. The revocation must be **committed before** returning 401 (lesson 13).

**Where in the code.** `AuthService.refresh`. Test: `AuthIT.refreshRotatesAndReuseRevokesTheWholeFamily`.

**"Ohh, so this is that":** a single-use voucher chain; a reused voucher burns the chain.

**Interview answer.** "Short stateless access tokens plus rotating single-use refresh tokens. A reused refresh token means it leaked, so we revoke the token family and force re-login: the OAuth 2.0 Security BCP pattern."

---

## 8. The API gateway and the passport (token exchange)

**Paystream example.** A merchant's server sends `Authorization: Bearer ps_test_4K7Q...`. merchant-service never sees that key. It receives `Authorization: Bearer eyJ...` (a passport) saying "API key `key_01J...` of merchant `mer_01J...`, test mode, from IP 203.0.113.7".

**In simple words.** At an airport, security checks your passport once at the entrance and gives you a boarding pass. Every gate after that checks only the boarding pass. Your passport never leaves your pocket again. The boarding pass expires quickly and only works inside the airport.

**The concept.**
- **API gateway:** the single entry point that does the cross-cutting work: routing, authentication, rate limiting, header hygiene.
- **Token exchange / internal token:** the external credential is swapped for an **internally signed, short-lived (60 s)** token. Raw secrets stop at the edge, so services can't log what they never receive.
- **Header spoofing:** a client could send `X-Forwarded-For: 10.0.0.1` or `X-Paystream-Merchant-Id: victim`. The gateway **strips** these. The only identity and IP services trust are the **signed** passport claims (`mer`, `cip`).
- **Anonymous passports:** even login requests get a passport, so the audit log records the client IP signed by the gateway.
- **No catch-all route:** `/internal/**` and `/actuator/**` simply don't exist from outside, giving **404**.

**Where in the code.** `api-gateway/.../auth/PassportFilter.java`, `edge/HeaderSanitizingWebFilter.java`, `config/RoutesConfig.java`. E2E: "internal endpoint is not reachable through the gateway (404)".

**"Ohh, so this is that":** passport at the door, boarding pass inside.

**Interview answer.** "The gateway authenticates external credentials once and forwards a short-lived signed internal token. Services verify only that token, never raw secrets, and ignore client-supplied identity headers."

---

## 9. Two-level caching, single-flight and negative caching

**Paystream example.** A merchant sends 200 payments per second with one key. Only the first request reaches merchant-service. The next ones are answered from memory in microseconds.

**In simple words.** Like keeping the phone numbers you use most in your head (L1), the rest in your phone (L2), and only calling directory enquiries (merchant-service) when neither has it. If 50 people ask you the same unknown number at once, you make **one** call and tell all 50. If a number turned out not to exist, you remember that for a little while so you don't keep calling about it.

**The concept.**
- **L1** is an in-process cache (Caffeine): about 1 µs, but each gateway instance has its own copy. TTL 10 s.
- **L2** is Redis, shared by all instances: about 1 ms. TTL 5 minutes, capped at the key's expiry.
- **Source of truth:** merchant-service plus its database.
- **Single-flight (request coalescing):** concurrent misses for the same key share **one** load. This prevents a **cache stampede** after a restart.
  - Subtle point: the cache is keyed by `SHA-256(full key)`, not by prefix. If it were keyed by prefix, one request with a wrong secret could share a load with correct requests and fail them all.
- **Negative caching:** rejected keys are remembered for 30 s, so a repeated bad key costs one backend call, not thousands.
- **Verifier, not verdict:** the cache stores `SHA-256(key)` and re-checks it on every hit. Knowing a (public) prefix isn't enough.

**Where in the code.** `api-gateway/.../auth/ApiKeyAuthenticator.java`, `CachedKey.java`. Tests: `secondRequestIsServedFromCache` (5 requests, 1 call), `rejectedKeysAreRememberedBriefly`.

**"Ohh, so this is that":** memory, then phone, then directory enquiries, and one call for many askers.

**Interview answer.** "L1 in-process for latency, L2 Redis shared across instances, and the service as the source of truth. We coalesce concurrent misses to avoid stampedes, negative-cache failures, and bound staleness with TTLs."

---

## 10. Cache invalidation: why a revoked key stops in 38 ms (and the 10 s backstop)

**Paystream example.** The E2E script revoked a key and the very next attempt, **38 ms** later, got 401.

**In simple words.** When a key is cancelled, merchant-service shouts "forget key 4K7Q!" into a room where every gateway is listening. They all cross it off immediately. If a gateway was out of the room at that moment (reconnecting), it still forgets within 10 seconds, because it never trusts its memory longer than that.

**The concept.**
- **The hard problem:** "There are only two hard things in computer science: cache invalidation and naming things." A cache that's never invalidated serves stale data until its TTL runs out.
- **Event-driven invalidation:** after the database **commit**, merchant-service runs `DEL apikey:<prefix>` (L2) and `PUBLISH apikey-revocations <prefix>` (every gateway's L1).
- **Order matters:** clear the cache **after** the commit. Before the commit, a concurrent read could re-cache the old "valid" state (your answer to the earlier Q3).
- **Pub/sub is fire-and-forget:** a disconnected subscriber misses the message forever. The **TTL is the safety net**. That's why we combine events with TTL.

**Answer to 2b question 2 (missed message timeline).** The key was cached in this gateway's L1 at time `t0`, with expiry at `t0 + 10 s`, at the latest. The revocation happens at time R; this instance misses the message. Until `t0 + 10 s`, requests on this instance still succeed (L1 hit). At the first request after expiry, L1 misses and L2 was deleted, so it calls merchant-service, which answers "revoked": **401**. The worst case is 10 s after R; other instances reject within about a second.

**Where in the code (Phase 2).** `merchant-service/.../infrastructure/ApiKeyCacheInvalidator.java`, `api-gateway/.../auth/RevocationListener.java`. Test: `revocationBroadcastTakesEffectWithinTwoSeconds`. *Both were replaced in Phase 6 by the Kafka path: see `docs/learning/phase-06-concepts.md`, "Work queue vs broadcast".*

**"Ohh, so this is that":** events for speed, TTL for safety.

**Interview answer.** "Invalidate after commit with a pub/sub broadcast for speed, and keep short TTLs as the bound for lost messages. Phase 6 adds a durable Kafka event through the outbox."

---

## 11. Rate limiting with a token bucket (and the 2b question 1 answer)

**Paystream example.** Someone hammers `/v1/auth/login` from one IP. The first 10 attempts go through, then `429 Too Many Requests` with `Retry-After: 12`.

**In simple words.** Every client has a bucket of tokens. Each request takes one token. Tokens drip back in at a steady rate. A full bucket allows a short **burst**; the drip rate is the **sustained** limit. Empty bucket: wait.

**The concept.**
- **Token bucket:** `capacity` = burst, `refill rate` = sustained throughput. "5/min, burst 10" means capacity 10, refill 5 per 60 s.
- **Shared and atomic:** the bucket lives in **Redis** so all gateway instances share one count. With N in-memory buckets, a client would get N × the limit. Read, refill and take happen in **one Lua script**, which Redis runs atomically. Two gateways can't both see "1 left" and both allow a request: no **race condition**.
- **Redis clock:** the script uses Redis `TIME`, so instances with slightly different clocks agree.
- **Answer to 2b question 1.** Spring Cloud Gateway's stock limiter refills a **whole number of tokens per second**, and 5/min is 0.083 per second. The trick: refill 1 per second, make each request cost 12, with capacity 120.
  - Sustained: 1 token/s ÷ 12 per request = 1 request every 12 s = **5/min**.
  - Burst: 120 ÷ 12 = **10 requests**.
  - We wrote our own 20-line script that accepts fractional rates, so our config simply says `refill-tokens: 5, refill-period: 1m`.
- **Fail open vs fail closed:** if Redis is down, we **allow** requests (and count them in `paystream_ratelimit_fail_open_total`). A broken protective feature shouldn't stop payments. Authentication itself fails **closed** (503), because letting unverified requests through would be a breach.

**Where in the code.** `api-gateway/.../ratelimit/TokenBucketRateLimiter.java`, `RateLimitFilter.java`. Test: `loginIsRateLimitedPerIpWithProblemJson`.

**"Ohh, so this is that":** burst = bucket size, sustained = drip speed.

**Interview answer.** "A distributed token bucket in Redis with an atomic Lua script: capacity for bursts, refill rate for sustained load, keyed per IP, user or merchant. It fails open on Redis errors because it's a protection, not a correctness, mechanism."

---

## 12. Write skew and locking (your earlier Q1)

**Paystream example.** Acme has two OWNERs, Alice and Bob. At the same moment Alice demotes Bob and Bob demotes Alice. Without a lock, both succeed and Acme has **zero owners**.

**In simple words.** Two doctors are on call; the rule is that at least one must stay. Each checks the board, sees "2 on call", and goes home. Each decision was fine alone; together they broke the rule. They needed to queue at one shared desk.

**The concept.**
- **Write skew:** two transactions read the same data, check a rule, then write **different rows**. Neither overwrote the other, so `@Version` (optimistic locking, which detects two writes to the *same* row) sees nothing wrong.
- READ COMMITTED and REPEATABLE READ both allow it. SERIALIZABLE would prevent it, at a cost.
- **Fix:** both transactions first lock one shared row (`SELECT … FOR UPDATE` on the merchant), so they run one after another and the second one sees the first one's result.
- **Related:** "≤ 10 active keys" uses the same lock. Duplicate emails don't need one: the **UNIQUE constraint** is the arbiter (20 concurrent sign-ups gave exactly one 201).

**Where in the code.** `UserService.update`, `ApiKeyService.create`, `MerchantRepository.lockById`.

**"Ohh, so this is that":** optimistic locking guards one row; a rule across rows needs a shared lock point.

**Interview answer.** "This is write skew: each transaction is valid alone, but together they violate a multi-row invariant. Row versions don't catch it. We serialize on a shared row with SELECT FOR UPDATE, or use SERIALIZABLE or a database constraint."

---

## 13. Failures that must still be recorded (your earlier Q2)

**Paystream example.** Five wrong passwords must lock the account. If each failure's counter increment were rolled back, the account would never lock, and guessing could continue forever.

**In simple words.** If you write "failed attempt #3" in the logbook and then tear the page out because the attempt failed, the logbook never fills up.

**The concept.**
- Throwing an exception inside a Spring transaction **rolls back** everything written in it.
- Some writes exist *because* of the failure: the failed-login counter, the lock time, the audit event, a revoked token family.
- **Pattern:** the transactional block returns an outcome, the transaction commits, and only **then** is the error thrown.

**Where in the code.** `AuthService.login` and `refresh` (`tx.execute(...)` returns `null` → commit → throw 401).

**"Ohh, so this is that":** record the failure, commit, *then* say no.

**Interview answer.** "Exceptions roll back the transaction, so security bookkeeping for a failure must be committed before we signal the failure."

---

## 14. Tenant isolation: 404, not 403 (OWASP API1)

**Paystream example.** Merchant B tries `DELETE /v1/api-keys/key_<A's key>` and gets **404 Not Found**, not 403.

**In simple words.** If you knock on a neighbour's flat and the doorman says "you're not allowed in", you've learned someone lives there. "No such flat" reveals nothing.

**The concept.**
- **BOLA / IDOR** (Broken Object Level Authorization) is #1 in the OWASP API Security Top 10: an API that checks *that* you're logged in but not *whose* object you're touching.
- **Defence:** every query is **scoped by tenant**: `WHERE id = ? AND merchant_id = :caller`. Another tenant's object is then simply "not found".

**Where in the code.** `ApiKeyRepository.lockByIdAndMerchantId`, `MerchantUserRepository.findByIdAndMerchantId`. Test: `otherTenantsKeysAreNotFound`.

**"Ohh, so this is that":** scope every query by tenant, and don't confirm that something exists.

**Interview answer.** "Every object lookup includes the tenant from the authenticated identity, never from the request. Foreign objects return 404 to avoid an existence oracle."

---

## 15. Reactive (WebFlux) vs servlet: why the gateway is different

**Paystream example.** merchant-service uses Spring MVC (one thread per request). The gateway uses WebFlux (a few threads for thousands of requests).

**In simple words.**
- **Servlet:** a restaurant where each waiter takes your order, walks to the kitchen and **stands there waiting** until the food is ready. Many guests need many waiters.
- **Reactive:** the waiter drops the order at the kitchen and serves other tables. A bell rings when the food is ready. Few waiters, many guests.

**The concept.**
- **Blocking I/O** holds a thread for the whole wait. **Non-blocking I/O** (Netty, Reactor `Mono`/`Flux`) frees the thread and continues the work when data arrives.
- A gateway is almost *only* waiting (on Redis, merchant-service, the target service), so non-blocking fits.
- **Cost:** a different programming model. You compose `Mono`s instead of writing straight-line code, and **you must never block** on an event-loop thread.
  - A subtle trap we hit: `chain.filter()` completes *empty*, so `switchIfEmpty` placed after it would fire on success too. That's why `AuthenticationFilter` maps to `Optional` first.
- Since Java 21, **virtual threads** make the servlet model cheap too. For business services with JPA (blocking JDBC), servlet stays simpler.

**Where in the code.** `api-gateway/.../auth/AuthenticationFilter.java` (the `Optional` comment).

**"Ohh, so this is that":** reactive = don't make the waiter stand at the kitchen.

**Interview answer.** "The gateway is I/O-bound, so we use non-blocking WebFlux to serve many connections with few threads. Business services stay on servlet + JPA because JDBC is blocking and the code is simpler to reason about."

---

## Self-check

Answer in your own words, then check the lesson.

1. An attacker steals a database dump containing `password_hash` and `secret_hash` columns. Which of the two can they try to crack offline, and why is the other one hopeless for them? (Lessons 2–3)
2. Why does the gateway reject a token signed with the right algorithm and the right key, but with `aud: paystream-services`, when it arrives as a *user* token? (5)
3. A colleague proposes caching API keys in L1 by prefix "because revocation messages contain the prefix". What breaks? (9)
4. Redis goes down for 2 minutes. What happens to (a) rate limiting, (b) API keys already in L1, (c) API keys not in any cache? Which of these fail open and which fail closed? (9–11)
5. Why is "logout" an incomplete revocation for the dashboard, and what's the maximum exposure? (7)
6. Design question: payments arrive in Phase 3. Should the `payments` rate limit be keyed by API key or by merchant? Defend your choice. (11)
