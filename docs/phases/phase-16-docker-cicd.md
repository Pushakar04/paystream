# Phase 16: Docker images & CI/CD (one immutable artifact, built once, tested, shipped)

| | |
|---|---|
| **Status** | Design (this PR). Decisions P16-1..13 (§11) taken with the recommended option under the standing instruction to continue autonomously; each can be overruled |
| **Branch** | `phase/16-docker-cicd` (design), then `phase/16a-images`, `phase/16b-pipeline` |
| **Blueprint sections** | §17.2 Approach A (Compose on one EC2, images from ECR), §17.4 CI/CD, health, rollback, §17.5 free-tier limits (8 GB, lite profile, arm64-capable instance types), §19 row 16 |
| **Exit criterion (blueprint §19)** | "Push to main → images in ECR". **Made precise (§2.9):** a merge to `main` builds every service image once for amd64 and arm64, scans it, smoke-tests it end to end, and pushes it tagged with the commit SHA. **The ECR half needs an AWS account, which only the owner can create** (blueprint §17.5: "don't create the AWS account until Phase 16"). Until then the same pipeline pushes to GHCR and the ECR job shows as *skipped*, not green |
| **Planned PRs** | **16a** images: one hardened multi-stage Dockerfile for every service and the simulator, `compose.apps.yml` running the whole system from images, an image smoke test, image size and start time recorded · **16b** pipeline: PR job (build, Trivy scan, smoke), main job (multi-arch build, SBOM and provenance attestations, push by SHA to GHCR, ECR when configured), Terraform bootstrap for ECR and the GitHub OIDC role, owner's runbook for the AWS steps |
| **Headline challenges** | (1) **Today nothing is deployable**: services run as `java -jar` on a developer machine (§1). (2) **The `local` profile refuses non-loopback hosts** (Phase 13, F13-g), and containers talk over a network (§2.4). (3) **Multi-arch done naively builds Maven under QEMU**, ~10× slower (§2.3). (4) **"Test the artifact you ship"** without rewriting the whole Phase 14 harness for containers (§2.7). (5) **ECR is behind an account that doesn't exist yet** (§2.8) |

---

## 1. Business problem

Paystream is correct (Phase 14) and has a measured T1 baseline (Phase 15). But it only runs one way: a developer checks out the repo, builds with Maven, and starts nine `java -jar` processes next to a Compose file that holds only MySQL, Kafka and Redis. There's nothing to **deploy**.

- **Paystream example.** Phase 17 puts Paystream on an EC2 instance for a public demo. What does that instance run? Copying jars and a JDK onto it by hand means the thing running in AWS is not the thing CI tested, and rolling back means remembering which jar was there before.
- **What the business needs:** one **immutable artifact** per service per commit, built once by CI, scanned, tested, and stored in a registry under the commit's SHA. Deploying is "pull SHA X"; rolling back is "pull the previous SHA" (blueprint §17.4).

### 1.1 What Phase 16 delivers

- A hardened image for each of the 8 services and the acquirer simulator (9 images), from **one** shared Dockerfile.
- `deploy/docker-compose/compose.apps.yml`: the whole system from images, with health checks, start order, memory limits and a locked-down runtime. This is what Phase 17 runs on EC2.
- An image smoke test: one payment end to end through the containers.
- A GitHub Actions pipeline: PRs build, scan and smoke-test the images; `main` builds amd64 + arm64 and pushes them by SHA.
- Everything up to the AWS boundary for ECR: Terraform for the repositories and a GitHub OIDC role, plus a runbook for the owner's one-time steps.

Not in Phase 16: deploying anywhere (Phase 17), HTTPS, backups, rollback drills (Phase 17), dashboards and alerts (Phase 18).

---

## 2. System design

### 2.1 From commit to image

```mermaid
flowchart LR
    PR["Pull request"] --> CI["ci (existing): verify, tests, gitleaks, SBOM + OSV"]
    PR --> IMG["images (new): build amd64,<br/>Trivy scan, smoke test"]
    MAIN["Merge to main"] --> BUILD["build once: amd64 + arm64<br/>SBOM + provenance attestations"]
    BUILD --> GHCR[("GHCR<br/>paystream/&lt;service&gt;:&lt;sha&gt;")]
    BUILD -->|"only when AWS is configured (P16-9)"| ECR[("ECR<br/>paystream/&lt;service&gt;:&lt;sha&gt;")]
    GHCR -.->|"Phase 17"| EC2["EC2: compose.apps.yml<br/>pull SHA, up -d"]
    ECR -.->|"Phase 17"| EC2
```

### 2.2 One Dockerfile for every service (P16-1, P16-2)

Nine services share a build: same JDK, same Spring Boot layout, same runtime rules. One parameterized Dockerfile (`deploy/docker/Dockerfile`, `ARG MODULE=services/payment-service`) keeps them identical; nine copies would drift.

```
stage 1 "extract" (FROM temurin JRE, --platform=$BUILDPLATFORM)
  COPY the module's already-built jar
  java -Djarmode=tools -jar app.jar extract --layers --launcher
      → dependencies / spring-boot-loader / snapshot-dependencies / application
stage 2 "runtime" (FROM eclipse-temurin:21-jre-noble@sha256:..., per target platform)
  non-root user 10001, no login shell for it, WORKDIR /app
  COPY the four layers, least-changing first
  ENV JAVA_TOOL_OPTIONS / JDK_JAVA_OPTIONS (P16-4)
  HEALTHCHECK via /app/healthcheck.sh (P16-5)
  USER 10001; EXPOSE the service and management ports
  ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]  (exec form: java is PID 1 and gets SIGTERM)
```

- **Layers.** Dependencies change rarely and the application layer changes every commit. Copying them in that order means a new commit ships only a few MB of new layer, and a pull on EC2 is fast.
- **The jar is built by Maven before Docker runs**, in the same CI job that tested it, and the image copies that exact jar. The image never compiles anything, so what was tested is what ships, and no build tools are in the image.
- **Base image: `eclipse-temurin:21-jre-noble`, pinned by digest** (P16-2). JRE only, no JDK. It's multi-arch (amd64 and arm64), Ubuntu 24.04 gets security updates, and Trivy scans it (§2.6). Distroless was considered: smaller and no shell, but its only health check option is starting a second JVM every interval. That would cost ~9 extra JVM starts every 10 s on a 2-vCPU instance. Recorded as the alternative.

### 2.3 Multi-arch without emulating Maven (P16-3)

The blueprint wants amd64 + arm64: Graviton (`t4g`) is cheaper, and the free-tier list includes both (§17.5).

- **Naive:** `docker buildx build --platform linux/amd64,linux/arm64` with Maven inside the Dockerfile runs the whole Maven build under QEMU for arm64. That's typically 5–10× slower: tens of minutes per service.
- **Ours:** a jar is architecture-independent bytecode. Maven runs once, natively. The extract stage runs on `$BUILDPLATFORM` (natively), and only the final `COPY` into the arm64 base image is per-platform. No instruction in that stage *executes* anything, so QEMU is barely used. Multi-arch costs about one more base-image pull.

### 2.4 Running in containers: configuration and the `local` profile

- Every environment-specific value is already a `${PLACEHOLDER}` (Phases 1–13): `DB_HOST`, `DB_APP_PASSWORD`, `KAFKA_BOOTSTRAP_SERVERS`, `REDIS_PASSWORD` and so on.
- **Containers run with no Spring profile** (P16-6). The `local` profile exists for a developer's loopback-only machine, and since Phase 13 it **refuses** non-loopback hosts (F13-g). A container reaching `mysql:3306` over a Docker network is exactly what that guard blocks, and it is right to block it. We don't weaken the guard; the containers don't use that profile.
- **Secrets are never in an image** (P16-7). Not in a layer, not in an `ENV`, not in a build arg. They come from `.env` (not committed) in Compose and from SSM Parameter Store in Phase 17. The passport signing JWK and acquirer keys are mounted or passed at run time. The image scan includes Trivy's secret scanner (§2.6) as a second line behind the Phase 13 jar scan.

### 2.5 Health checks, start order, shutdown (P16-5)

- **`HEALTHCHECK`** calls the service's own `/actuator/health/readiness` on its management port, on loopback inside the container. It's open for GET (Phase 13 kept health/info/prometheus public) and reports DOWN until DB, Kafka and the relay are ready.
- **How, without curl:** the base image has bash and no curl or wget. `/app/healthcheck.sh` opens `/dev/tcp/127.0.0.1/$MGMT_PORT`, sends a one-line `GET`, and checks for `"UP"`. No extra package, no second JVM. It's a few lines, and it gets its own test.
- **Start order** in `compose.apps.yml` uses `depends_on: condition: service_healthy`: MySQL, Kafka and Redis first, then merchant, payment and the others, then the gateway.
- **Shutdown.** Exec-form `ENTRYPOINT` makes java PID 1, so `docker stop` delivers SIGTERM to the JVM, not to a shell that drops it. Phase 11's order then runs: readiness DOWN, 5 s drain, schedulers stopped, relay lease released, graceful web shutdown (20 s per phase). `stop_grace_period: 40s` leaves room for all of that. Docker's default of 10 s would SIGKILL mid-drain.

### 2.6 Hardening the runtime (P16-8)

| Control | How | Why |
|---|---|---|
| Not root | `USER 10001` in the image | a container escape starts unprivileged |
| Read-only root filesystem | `read_only: true` + `tmpfs: /tmp` in Compose | nothing can be written into the image at run time; Tomcat and Netty temp files go to tmpfs |
| No capabilities | `cap_drop: [ALL]`, `security_opt: [no-new-privileges:true]` | a JVM serving HTTP on ports > 1024 needs none |
| Bounded memory | `mem_limit` per service; the JVM sized from it (`-XX:MaxRAMPercentage`, P16-4) | Phase 15 §12.5: a process at its limit thrashes; limits are set with headroom, not at the edge |
| Known contents | base pinned by digest; Trivy scan (OS packages + jars + secrets) fails the PR on fixable HIGH/CRITICAL | Phase 13's OSV scan covers Maven dependencies, not the OS layer the image adds |
| Traceable | OCI labels (`org.opencontainers.image.revision` = SHA, `.source`), SBOM and provenance attestations on push | "which commit is running?" has one answer |

### 2.7 Testing the artifact you ship (P16-10)

The Phase 14 suite (F1–F12, 12 scenarios with `kill -9`, second instances and timers) drives **jars**. Porting all of it to containers is a large rewrite with little new coverage: the code is the same bytecode either way. What images can break is **packaging**:
- a missing layer or wrong launcher;
- a config property the `local` profile used to supply;
- a health check that never turns UP;
- a non-root user that can't write somewhere;
- a read-only filesystem the app tries to write to;
- the SIGTERM path.

So images get their **own smoke test**, which runs on every PR:
1. `compose.apps.yml` up from the just-built images (amd64), with every container healthy within a deadline.
2. One merchant signs up, one payment is created, confirmed and captured, and a refund made, through the gateway container.
3. The ledger books it, the read model has it, and the webhook receiver gets a signed delivery.
4. The invariants that apply to a single payment pass (I1–I4, I6, I9).
5. `docker stop` of payment-service exits 0 within the grace period (graceful, not killed), and no container restarted during the test.

The full Phase 14 suite keeps running on jars (`full-stack` job) as today.

### 2.8 Registry: GHCR now, ECR when the account exists (P16-9)

| | GHCR (`ghcr.io/<owner>/paystream-<service>`) | ECR |
|---|---|---|
| Needs | nothing: the workflow's own `GITHUB_TOKEN` with `packages: write` | an AWS account, ECR repositories, a GitHub OIDC provider and an IAM role (no long-lived keys, blueprint §17.5) |
| Available | now | after the owner creates the account and applies the bootstrap Terraform |
| Visibility | private package by default (owner can change) | private |

The pipeline pushes to GHCR on every merge. The ECR push is a second job that runs **only if** repository variables `AWS_ROLE_ARN` and `AWS_REGION` are set. Otherwise it is *skipped* and visibly so, never faked green. 16b ships the Terraform (`deploy/terraform/bootstrap/`) and a runbook. When the owner runs it, the ECR job starts working with no code change, and the blueprint's exit criterion is met literally.

### 2.9 Tags and what "done" means (P16-11)

- **Tag = full commit SHA**, immutable. GHCR is configured not to overwrite; ECR repositories use `image_tag_mutability = IMMUTABLE`.
- `main` also gets a moving `main` tag for convenience. Deployments (Phase 17) always pin the SHA.
- **Exit check for 16b**, on the merge commit of 16b itself:
  - nine images exist in GHCR under that SHA, each a multi-arch index with linux/amd64 and linux/arm64, with SBOM and provenance attached;
  - the PR that produced it had a green image smoke test and a green Trivy scan;
  - the ECR job is skipped with its reason in the summary.

  The ECR half is ticked when the owner has done the AWS steps and a later merge shows the same images in ECR.

### 2.10 What Phase 16 deliberately doesn't do

- **No Kubernetes, no Helm.** Approach A is Compose on one EC2 (§17.5); ECS (Approach B) is Phase 17's optional brief stand-up. Adding K8s here would be technology for its own sake.
- **No image signing (cosign) yet.** Provenance attestations already tie each image to the workflow run that built it. Signing plus verification at deploy time is worth it when something verifies; recorded as a follow-up for Phase 17.
- **No GraalVM native images.** Faster start-up, but a different runtime from the one tested in Phases 1–15, and slow builds. Not justified by any measured problem.
- **No deploy job.** Phase 17.

---

## 3. Technology choices

| Need | Choice | Alternatives considered |
|---|---|---|
| Image build | **Dockerfile, multi-stage, Spring Boot `jarmode=tools` layers**, Buildx | Jib (daemonless, good layering, but hides the image definition and the hardening this phase is meant to teach; fine later); Cloud Native Buildpacks (heavy builder images, less control over user, health check, filesystem) |
| Base image | **`eclipse-temurin:21-jre-noble`**, pinned by digest | distroless Java 21 (no shell, so no cheap health check, §2.2); Alpine/musl (a different libc from what was tested; Temurin's musl builds lag) |
| Multi-arch | **Buildx + QEMU, with the build stage on `$BUILDPLATFORM`** (§2.3) | separate native arm64 runners (more moving parts; GitHub's arm runners vary by plan) |
| Image scan | **Trivy** (pinned release, checksum verified), OS + libraries + secrets | Grype (similar); Docker Scout (needs a Docker account) |
| Registry | **GHCR now, ECR when configured** (§2.8) | ECR only (blocks the phase on the account); Docker Hub (rate limits, a third account) |
| AWS auth from CI | **GitHub OIDC → IAM role** (blueprint §17.5) | access keys in secrets (forbidden by the blueprint's guardrails) |
| AWS bootstrap | **Terraform**, local state, nothing committed but `.tf` | console clicks (not reproducible) |

---

## 4. Database design

No schema change. Flyway still runs at service start-up (blueprint §17.4, portfolio mode) with the per-service migrator user. In containers that user's password comes from the environment like any other secret. Expand → migrate → contract stays the rule, so a rollback to the previous image never needs a schema rollback.

---

## 5. Contracts

**Image contract** (what every image promises; tested in 16a):

| Item | Value |
|---|---|
| Name | `paystream-<module>`, e.g. `paystream-payment-service`, `paystream-acquirer-simulator` |
| Tag | full git SHA (immutable); `main` moving tag on main only |
| Platforms | linux/amd64, linux/arm64 |
| User | UID 10001, non-root; works with a read-only root filesystem and a tmpfs `/tmp` |
| Ports | the service port and the management port, as in each `application.yml` |
| Health | Docker `HEALTHCHECK` on `/actuator/health/readiness` (management port) |
| Signals | SIGTERM → graceful shutdown (Phase 11 order); exit 0 within 40 s |
| Configuration | environment variables only (the existing `${...}` placeholders); no profile; no secret in the image |
| Labels | `org.opencontainers.image.revision`, `.source`, `.title`, `.created` |

**Environment contract:** `compose.apps.yml` documents every variable each service needs, with no defaults for secrets. `deploy/docker-compose/.env.example` lists them with placeholder values only (LOCAL-ONLY), as today.

---

## 6. Test specifications

| ID | Test | Expected |
|---|---|---|
| T16-a | every image runs as UID 10001 and starts with a read-only root filesystem | `docker inspect` user is 10001; container healthy with `read_only: true` |
| T16-b | health check turns healthy, and unhealthy when the app is not ready | healthy within the deadline; a container pointed at a stopped MySQL stays `unhealthy` |
| T16-c | healthcheck script | `"UP"` → 0; `"DOWN"`, connection refused, or a hung port (timeout) → non-zero |
| T16-d | graceful stop | `docker stop` of payment-service: exit code 0, log shows the Phase 11 shutdown order, under 40 s |
| T16-e | image smoke (§2.7) | one payment created, confirmed, captured, refunded; booked, projected, webhook delivered and verified; I1–I4, I6, I9 pass |
| T16-f | no secrets in images | Trivy secret scan clean on all nine images; a planted fake key in a test image is found (self-check, like Phase 13's jar scan) |
| T16-g | vulnerability gate | Trivy fails the job on a fixable HIGH/CRITICAL; the gate is proven by scanning a deliberately old base image once (self-check) |
| T16-h | multi-arch | the pushed index contains linux/amd64 and linux/arm64; the arm64 image starts under QEMU and reports healthy (smoke of start-up only) |
| T16-i | tag immutability | pushing an existing SHA tag again is refused (ECR) or skipped by the workflow (GHCR) |
| T16-j | image size and start time | recorded per image in the doc (measured, not targeted) |

---

## 7. Code structure

```
deploy/docker/Dockerfile                 one multi-stage Dockerfile, ARG MODULE (P16-1)
deploy/docker/healthcheck.sh             bash /dev/tcp readiness probe (P16-5)
deploy/docker/.dockerignore
deploy/docker-compose/compose.apps.yml   the nine services from images (P16-8)
deploy/docker-compose/.env.example       + the application variables (placeholders only)
scripts/images/build.sh                  build all images locally (amd64), tag with the SHA
scripts/images/smoke.sh                  T16-e; also used by CI
scripts/images/selftest.sh               T16-c, T16-f, T16-g self-checks
.github/workflows/images.yml             PR: build, scan, smoke · main: multi-arch push (16b)
deploy/terraform/bootstrap/              ECR repos (immutable tags, scan on push, lifecycle) + GitHub OIDC provider + push role (16b)
docs/runbooks/aws-bootstrap.md           the owner's one-time AWS steps (16b)
```

---

## 8. Test plan for the pipeline itself

A pipeline that can't fail proves nothing (Phase 14 lesson 5). So each gate is shown failing once:
- the Trivy vulnerability gate on an old base image;
- the secret scan on a planted test key;
- the smoke test on an image whose health check can never pass;
- the stop test on a shell-form entrypoint that swallows SIGTERM.

Each failure is recorded in §12 with its run.

---

## 9. Failure scenarios and limits

| Scenario | Behaviour |
|---|---|
| A dependency container is not healthy yet | dependants wait (`service_healthy`); Spring's own connection retries cover a later blip |
| A service never becomes ready | its health check stays unhealthy; Compose doesn't start what depends on it; the smoke test fails with the container's last log lines |
| `docker stop` during a payment | Phase 11 graceful order; in-flight requests finish within the drain; anything not committed is retried from the outbox or inbox, as tested in Phase 14 |
| Registry unavailable on main | push job fails and is retried by re-running; nothing is deployed from a half-pushed set (Phase 17 deploys by SHA only after all nine exist) |
| A base image CVE is published after merge | the weekly supply-chain job (Phase 13) is extended to scan the `main` images; a fix is a rebuild on a new digest |
| arm64 image broken but amd64 fine | T16-h starts the arm64 image under QEMU on every main build |
| Out of memory in a container | `-XX:+ExitOnOutOfMemoryError` exits instead of limping; Compose `restart: unless-stopped` restarts it, and the restart count is visible |

---

## 10. Learning topics (→ `docs/learning/phase-16-concepts.md`, with 16b)

1. Images vs containers; layers and the build cache (why dependencies go in first).
2. Multi-stage builds: build tools never ship.
3. Multi-arch images and manifest indexes; why bytecode makes this cheap.
4. PID 1 and signals: exec form vs shell form, and how a container gets killed mid-drain.
5. Least privilege at run time: non-root, read-only filesystem, no capabilities.
6. Supply chain: digests vs tags, SBOM, provenance, image scanning.
7. Immutable artifacts and "build once, deploy many"; rollback as redeploying a SHA.
8. OIDC federation from CI to a cloud: no stored keys.

---

## 11. Decisions

| # | Decision | Rejected |
|---|---|---|
| P16-1 | **One parameterized multi-stage Dockerfile for all nine images**, Spring Boot layered extraction, the CI-tested jar copied in (§2.2) | nine Dockerfiles (drift); Maven inside the Dockerfile (rebuilds what CI tested; slow multi-arch) |
| P16-2 | **`eclipse-temurin:21-jre-noble` pinned by digest** (§2.2) | distroless (health check would start a JVM every interval); Alpine (different libc) |
| P16-3 | **Multi-arch via Buildx with the extract stage on `$BUILDPLATFORM`**, so nothing heavy runs under QEMU (§2.3) | full emulated builds; amd64 only (excludes Graviton) |
| P16-4 | **JVM sized from the container**: `-XX:MaxRAMPercentage=70`, `-XX:+ExitOnOutOfMemoryError`, G1; `mem_limit` per service in Compose (lite profile budgets, blueprint §17.5) | fixed `-Xmx` per image (wrong on every other host) |
| P16-5 | **Health check: bash `/dev/tcp` probe of `/actuator/health/readiness`**; `depends_on: service_healthy`; `stop_grace_period: 40s` (§2.5) | curl added to the image (more packages); a JVM-based probe (CPU) |
| P16-6 | **No Spring profile in containers; the `local` loopback guard stays** (§2.4) | a `docker` profile that relaxes the guard |
| P16-7 | **No secret in any image**; Trivy secret scan as a second line (§2.4) | build-arg secrets |
| P16-8 | **Runtime hardening**: UID 10001, read-only root, tmpfs `/tmp`, `cap_drop: ALL`, `no-new-privileges` (§2.6) | default root containers |
| P16-9 | **GHCR now, ECR job gated on `AWS_ROLE_ARN`, skipped (not faked) until the owner bootstraps AWS** (§2.8) | wait for AWS before building the pipeline; long-lived AWS keys |
| P16-10 | **Images get their own smoke test on every PR; Phase 14's suite stays on jars** (§2.7) | port F1–F12 to containers now (rewrite, same bytecode); no image test |
| P16-11 | **Tags are the full SHA, immutable; deploys pin SHAs** (§2.9) | `latest` |
| P16-12 | **Trivy gate on fixable HIGH/CRITICAL**, with expiring ignores like Phase 13's OSV policy | report-only scanning |
| P16-13 | **Not in Phase 16:** Kubernetes, cosign signing, native images, deploy jobs (§2.10) | |

---

## 12. Built

(Filled in by 16a and 16b.)
