# Phase 13: Concepts (security hardening: closing doors you didn't know were open)

Every lesson has the same shape, so you can connect the idea to its name:

1. **Paystream example**: something that actually happens in our system.
2. **In simple words**: the idea without jargon.
3. **The concept**: the technical name and how it works.
4. **Where in the code**: the file to open.
5. **"Ohh, so this is that"**: one line to remember it by.
6. **Interview answer**: how to say it in 30 seconds.

Design: [`docs/phases/phase-13-security-hardening.md`](../phases/phase-13-security-hardening.md) (decisions P13-1..12 in §11; what was built in §12–§14). Evidence: [`docs/security/threat-model.md`](../security/threat-model.md), [`checklist.md`](../security/checklist.md), [`secrets.md`](../security/secrets.md).

---

## 1. STRIDE and trust boundaries: a review you can repeat

**Paystream example.** Before writing any Phase 13 code we drew where data crosses from one level of trust to another: internet → gateway, gateway → services, services → MySQL/Kafka, operators → management ports, CI → artifacts. At each crossing we asked six questions. The review found 8 gaps. The worst (G1) was a management port where anyone on the network could start a reconciliation run.

**In simple words.** Walk around the house and check each door and window with the same list: can someone pretend to be me? Change things? Deny they did it? Read what they shouldn't? Break it? Get more power than they should?

**The concept.**
- **Trust boundary**: a place where data or a request moves from a less trusted side to a more trusted one. Controls belong there.
- **STRIDE**: Spoofing, Tampering, Repudiation, Information disclosure, Denial of service, Elevation of privilege. One question per letter, at every boundary.
- The output is a table: threat → control → status → *evidence* (a test name). A control without a test is a hope.

**Where in the code.** `docs/security/threat-model.md` (§3 the tables, §4 the gaps, §5 accepted risks).

**"Ohh, so this is that":** a checklist walk around every door, with the test that proves each lock.

**Interview answer.** "We threat-modelled with STRIDE at each trust boundary: edge, service-to-service, data stores, operator access, CI. Every row names its control and the test that proves it, so the model can't drift from the code. It found eight gaps, ranked by severity, and Phase 13 closed them in three PRs."

---

## 2. Defence in depth: no single lock carries the whole weight

**Paystream example.** A webhook secret is protected four times: it's shown once, stored AES-GCM encrypted, masked if it ever reaches a JSON log, and the CI scans the jars for anything shaped like one. No one of these is trusted alone.

**In simple words.** A bank has a door lock, a guard, cameras and a vault. A thief who beats one still meets the next.

**The concept.** Layers that fail independently. The question for each layer is "what if the one before it failed?" Masking (lesson 5) only exists because "we never log secrets" can fail. The 431 at Netty's limit only matters because our own filter might not run.

**Where in the code.** 13b's `SecretRedactor` behind the "never log it" rule; 13c's `EdgeLimitsWebFilter` with Netty's limit set behind it.

**"Ohh, so this is that":** assume each control fails once, and check what catches it.

**Interview answer.** "Defence in depth means independent layers. For secrets we have show-once, encryption at rest, log masking and an artifact scan. Each layer has its own test, and we test what happens when the layer before it is missing."

---

## 3. Fast hash for keys and tokens, slow hash for passwords

**Paystream example.** An API key (`ps_test_…`) is stored as HMAC-SHA256 with a pepper. Operator tokens (`pso_…`) and refresh tokens are SHA-256. Passwords use Argon2id, which is slow on purpose.

**In simple words.** A password is a short word a person picked, so an attacker with the hash can guess billions of them. A random 256-bit key can't be guessed, however fast the hash.

**The concept.**
- **Brute force cost = guesses × cost per guess.** Passwords have a small guess space, so we raise the cost per guess (Argon2id: memory-hard, tuned to tens of milliseconds).
- Random secrets have a 2²⁵⁶ space. A fast hash is safe, and it has to be fast because it runs on every API call.
- The pepper (a key outside the DB) means a stolen database alone can't even verify guesses.

**Where in the code.** `merchant/security/ApiKeyHasher`, `merchant/security/PasswordHasher` (Argon2id), `security-starter/ops/OperatorTokens` (13a).

**"Ohh, so this is that":** slow hashes protect weak secrets; strong secrets only need a fast one.

**Interview answer.** "Hash cost should match the secret's entropy. Passwords get Argon2id because people pick guessable ones. Machine-generated 256-bit keys get HMAC-SHA256 with a pepper, because guessing is hopeless and we verify them on every request."

---

## 4. Constant-time comparison

**Paystream example.** When an operator calls `/actuator/projections` with a `pso_` token, `OperatorTokens` hashes it and compares the hash with `MessageDigest.isEqual`, never `equals`.

**In simple words.** If a lock clicks sooner for a wrong first digit than for a wrong last digit, you can find the code one digit at a time by listening.

**The concept.** `String.equals` stops at the first differing byte, so the response time leaks how many bytes matched (a **timing side channel**). `MessageDigest.isEqual` always looks at every byte. Comparing *hashes* helps too: an attacker can't steer the hash byte by byte.

**Where in the code.** `libs/paystream-security-starter/.../ops/OperatorTokens.java`.

**"Ohh, so this is that":** compare secrets in a way that takes the same time whatever the answer.

**Interview answer.** "Secret comparisons use constant-time equality, so response time doesn't reveal how much of a guess was right. We compare hashes of the presented token with stored hashes, which also means the plaintext is never stored."

---

## 5. Masking vs not logging, and the canary test

**Paystream example.** No Paystream code logs a password, but a library might: a Kafka config dump, an exception message that quotes a request. 13b masks secret-shaped strings in every JSON log line. The **canary** ITs run real flows (register, login, rotate a key) with known secret values and search all captured logs for them. The Phase 13 E2E starts reporting-service with an e-mail address as a profile name and checks the startup line comes out `e[redacted]@example.com`.

**In simple words.** Rule one: don't write the PIN on the card. Rule two, just in case: the shredder by the door cuts anything that looks like a PIN.

**The concept.**
- **Not logging** is the control. **Masking** is a safety net: regexes for known shapes (`ps_live_…`, `whsec_…`, JWTs, `password=…`, e-mails, Luhn-valid card numbers).
- A net that's never tested is decoration. The **canary** plants known values and fails if any appears unmasked.
- Masking must not break the log format (13b found it turning numbers into strings, which is invalid JSON) and must not mask public ids.

**Where in the code.** `libs/paystream-common/.../log/SecretRedactor.java`, `RedactingJsonMembersCustomizer`; `merchant/.../LogCanaryIT`; `scripts/e2e/phase-13.sh` ("log masking").

**"Ohh, so this is that":** don't log secrets, and prove the net catches the one that slips through.

**Interview answer.** "We don't log secrets; that's the control. As a safety net, every JSON log value passes a redactor for known secret shapes. A canary test plants known secrets in real flows and fails if any appears in the logs. The net isn't trusted until a test has seen it catch something."

---

## 6. Secrets lifecycle: inventory, scope, rotation

**Paystream example.** `docs/security/secrets.md` lists every secret: where it lives, who reads it, how it rotates. Writing it found a real gap: the webhook encryption key has one id and can't rotate without re-encrypting every row (Phase 17). The `local` profile now refuses to start if any infrastructure address isn't loopback, so laptop passwords can't reach a real database.

**In simple words.** A key ring with a label on every key: which door, who has a copy, when it was last changed.

**The concept.** A secret has a lifecycle: **create → distribute → use → rotate → revoke**. For each one you need its *scope* (what it opens), its *blast radius* if leaked, and a rotation path that doesn't need downtime (two valid versions overlap: peppers `peppers.N`, webhook secrets with `expire_previous_in`).

**Where in the code.** `docs/security/secrets.md`; `common/config/LocalProfileGuard.java`; `scripts/ops/new-operator-token.sh`.

**"Ohh, so this is that":** if you can't list your secrets and how each rotates, you can't respond to a leak.

**Interview answer.** "We keep a secrets inventory: location, readers, rotation. Rotation overlaps two versions so it needs no downtime. Writing the inventory found that one key couldn't rotate, and that's now tracked. Local defaults are fenced by a startup guard that only accepts loopback addresses."

---

## 7. Fail closed

**Paystream example.** If `PAYSTREAM_OPERATORS` is empty, reporting-service still starts, and every operator endpoint answers 401. When `paystream.security.passport.enabled=false`, every API route answers 403. A request over the size limit is refused before authentication runs.

**In simple words.** When the badge reader breaks, the door stays locked, not open.

**The concept.** When a security decision can't be made (missing config, an error, an unknown case), the default is **deny**. The opposite, fail-open, turns every misconfiguration into a breach. The cost is availability, so fail-closed paths must be visible: logged once at startup, alerted on.

**Where in the code.** `PassportSecurityAutoConfiguration` (`noApiSecurityFilterChain`, operator chain), `OperatorProperties`.

**"Ohh, so this is that":** missing config means no access, never full access.

**Interview answer.** "Security defaults fail closed: no operator list means no operator access, a disabled passport means every API route is denied. We log it at startup so the outage is obvious, rather than quietly running open."

---

## 8. SBOM and known-vulnerability scanning (and what they can't find)

**Paystream example.** CI now builds a CycloneDX SBOM per service and checks it with OSV-Scanner. The very first scan found **48 known vulnerabilities**: lz4-java and snappy-java, which `kafka-clients` pulls in for compression. Dependabot had run for months and never mentioned them, because it updates the libraries *we* declare, not what *they* pull in. We pinned both to the first fixed version.

**In simple words.** An SBOM is the ingredient list printed on the box. The scanner checks it against the recall notices. The recall list changes every week, so we check every week, even when the recipe hasn't changed.

**The concept.**
- **SBOM** (Software Bill of Materials): every component, version and package URL (`pkg:maven/...`) in what ships. CycloneDX and SPDX are the standard formats.
- **OSV**: a vulnerability database matched by exact package + version range (no fuzzy CPE matching, fewer false positives).
- **Transitive dependencies** are most of the graph (126 components in merchant-service, a handful declared).
- **Ignores expire.** An accepted finding gets a reason and a date, after which the build fails again.
- **Limits:** only *known* vulnerabilities in *declared* packages. Not zero-days, not our own bugs, not the OS image (Phase 16).
- **Self-check:** the scan first must report a planted `log4j-core 2.14.1`; a scanner that silently loads no database would otherwise say "no issues".

**Where in the code.** `scripts/ci/osv-scan.sh`, `osv-scanner.toml`, `.github/workflows/supply-chain.yml`, the pins in the parent `pom.xml`.

**"Ohh, so this is that":** an ingredient list, checked against recalls every week, with every exception dated.

**Interview answer.** "We generate CycloneDX SBOMs and scan them with OSV-Scanner on every PR and weekly on main, because new advisories appear while code doesn't change. The first scan found 48 known issues in transitive compression libraries that version bots don't touch. We pinned fixed versions. Exceptions need a reason and an expiry, and the scan proves on every run that it can still find a planted vulnerable package."

---

## 9. Append-only audit, enforced by the database

**Paystream example.** `merchant_app` and `notification_app` can INSERT into `audit_events` and SELECT from it, but MySQL refuses their UPDATE and DELETE. A webhook endpoint change writes its audit row in the same transaction (`Propagation.MANDATORY`), so a rolled-back change leaves no row. Every row records who did it, from the gateway-signed passport.

**In simple words.** A guest book written in pen. You can add a line; you can't rub one out, even if you're the hotel.

**The concept.**
- **Append-only** is enforced where the attacker can't reach: grants, not application code. An attacker who takes over the app's DB user still can't erase what they did.
- MySQL grants **only add up**: a table can't be carved out of a schema-wide grant. So the schema-wide grant is cut to SELECT, INSERT, and UPDATE/DELETE are given back table by table (the ledger pattern, ADR-0014). An IT fails if a new table has no decision.
- **Same transaction**: the audit row and the change commit or roll back together. `MANDATORY` makes a call outside a transaction an error, not a quiet separate commit.
- **Actor from a trusted source** (the passport), never the request body.
- Don't let the audit log become a leak: webhook URLs are stored without their query string.

**Where in the code.** `deploy/docker-compose/mysql/init/05-merchant-grants.sql`, `03-notification-grants.sql`; `notification/audit/AuditLog.java`; `MerchantGrantsIT`, `EndpointAuditIT`.

**"Ohh, so this is that":** the database, not the code, decides that history can't be edited.

**Interview answer.** "Audit logs are append-only at the database level: the app user has INSERT and SELECT on the audit table and nothing else, so a compromised app can't rewrite history. The row is written in the same transaction as the change, so it exists exactly when the change does, and the actor comes from the signed identity, not from the request."

---

## 10. Why request signing adds little on top of TLS (for us)

**Paystream example.** The blueprint suggested optional request signing for large merchants. We didn't build it (P13-7). Our API keys travel over TLS (at the ALB in Phase 17), are 256-bit, revocable in seconds, and every request is idempotent by key. Signing would protect against TLS being broken or terminated by someone we don't trust, and against replay. TLS already prevents replay on the wire, and idempotency keys limit the damage of a replayed request.

**In simple words.** If you already send letters in a locked box only the bank can open, also signing each letter mostly helps when someone else holds the key to the box.

**The concept.**
- **Request signing** (like AWS SigV4): the client signs method + path + body + timestamp with a secret, and the secret never travels. It helps when the transport is untrusted (third-party proxies, TLS interception) or when bearer tokens leak from logs.
- Its costs: client SDK complexity, clock skew, canonicalisation bugs.
- We chose: TLS, masked logs (lesson 5), fast revocation, and **revisit it if** merchants call through intermediaries we don't control. An accepted risk, with its reason written down.

**Where in the code.** None, on purpose. Reasoning in the Phase 13 doc §2.8; accepted risk in the threat model §5.

**"Ohh, so this is that":** a second lock is worth it only if someone else might hold the first key.

**Interview answer.** "We evaluated HMAC request signing and deferred it. Over TLS with revocable 256-bit keys and idempotency, it mainly protects against TLS termination by a party we don't trust, which isn't our setup. We documented the trigger that would change the decision. Not building something can be a decision too, if it's written down with its reason."

---

## Self-check

1. Why does the audit row use `Propagation.MANDATORY` and not `REQUIRED`? What bug would `REQUIRED` allow?
2. MySQL grants only add up. How do you make one table append-only in a schema where the app needs UPDATE elsewhere?
3. Dependabot was on. Why didn't it tell us about snappy-java?
4. The OSV scan says "No issues found". Name two ways that could be false, and what we do about each.
5. Why is Netty's header limit (64 KB) set *higher* than ours (16 KB)?
6. A service answers with `Cache-Control: public, max-age=3600`. What does the client receive, and why does the order of operations matter?
7. Why is a webhook URL's query string left out of the audit log?
