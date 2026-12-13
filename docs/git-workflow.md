# Git & GitHub Workflow for Paystream

How code moves from your laptop to GitHub: **when** to commit, **when** to push, **what** never to push, and how each phase becomes a reviewable, tagged milestone.

---

## 1. One-time setup

1. **Create the GitHub repository**: name `paystream`, **Public**, and **do not** add a README, .gitignore or license (we already have them; GitHub-generated ones cause a merge conflict on first push).
2. **Protect `main`** (Settings → Branches → Add rule for `main`):
   - ☑ Require a pull request before merging
   - ☑ Require status checks to pass → select `Build, format check, unit + integration tests`, `Validate Docker Compose files`, `Secret scan` (they appear after the first CI run)
   - ☑ Do not allow bypassing (yes, even for you: it builds the habit and shows it on your profile)
3. **Enable security features** (Settings → Code security): Dependabot alerts, Dependabot security updates, secret scanning, push protection.
4. **Add a license** before making the repo widely visible (MIT is common for portfolio projects).
5. Set your identity once on your laptop:

```bash
git config --global user.name "Your Name"
```
```bash
git config --global user.email "your-github-noreply-address@users.noreply.github.com"
```
Using GitHub's *noreply* email (Settings → Emails) keeps your personal address out of public commit history.

## 2. Branching model: one branch per phase

```mermaid
gitGraph
    commit id: "docs: blueprint v1.0"
    branch phase/01-foundation
    checkout phase/01-foundation
    commit id: "build: parent pom"
    commit id: "feat(common): ids"
    commit id: "feat(web): problem+json"
    commit id: "chore(infra): compose"
    commit id: "ci: github actions"
    commit id: "docs: phase 1"
    checkout main
    merge phase/01-foundation tag: "phase-01"
    branch phase/02-merchant-auth
    checkout phase/02-merchant-auth
    commit id: "feat(merchant): schema"
    commit id: "..."
    checkout main
    merge phase/02-merchant-auth tag: "phase-02"
```

| Branch | Purpose | Lifetime |
|---|---|---|
| `main` | Always green, always runnable from the README. Only changes via PR | Forever |
| `phase/NN-short-name` | All work for one roadmap phase | Until its PR merges |
| `fix/short-name` | A bug found later in an already-merged phase | Hours to days |
| `docs/short-name` | Docs-only changes between phases | Hours |

Larger phases can be split into several PRs (`phase/06-saga-part1`, `-part2`). Keep a PR reviewable: roughly under 1,500 changed lines excluding generated files.

## 3. Commits: when and how

**Commit whenever you reach a small, coherent, compiling state**, typically several times a day. Each commit should answer "what single thing changed?"

Use **Conventional Commits**: `type(scope): summary` in the imperative mood, ≤ 72 chars.

| Type | Use for | Example |
|---|---|---|
| `feat` | New capability | `feat(payment): add payment state machine` |
| `fix` | Bug fix | `fix(web): clear MDC after request` |
| `test` | Tests only | `test(ledger): property test for balanced entries` |
| `refactor` | Behaviour-preserving change | `refactor(outbox): extract relay batching` |
| `docs` | Documentation, ADRs, diagrams | `docs(adr): ADR-0015 outbox polling relay` |
| `build` | Maven, dependencies | `build: bump spring boot to 4.2.1` |
| `ci` | GitHub Actions | `ci: cache maven repository` |
| `chore` | Infra/config with no production code | `chore(compose): add kafka ui profile` |
| `perf` | Measured performance change | `perf(payment): batch outbox inserts (p99 -38%)` |

Add a body when the *why* isn't obvious:

```
fix(payment): retry optimistic-lock conflicts on refund creation

Two concurrent partial refunds raced on payments.version and one failed with
500. Now retried up to 3 times. Over-refund was never possible (CHECK constraint
held). This fixes availability, not correctness.
```

**Before every commit:**

```bash
./mvnw spotless:apply
```
```bash
git status
```
Read `git status` every time. It's your last chance to notice a `.env` or a stray file.

## 4. Push: when

| Moment | Why |
|---|---|
| **At the end of every work session** (even mid-phase, even with failing tests on your branch) | Your laptop is not a backup. Branch pushes cost nothing and don't touch `main` |
| As soon as you want CI feedback | CI runs on `phase/**` branches too |
| When phase exit criteria pass → **open the PR** | The PR is the milestone record |

```bash
git push -u origin phase/02-merchant-auth
```
(`-u` the first time only; afterwards plain `git push`.)

Never `git push --force` to `main`. On your own phase branch, `git push --force-with-lease` after a rebase is fine.

## 5. Finishing a phase (the release ritual)

1. All exit criteria in the phase doc pass locally: `./mvnw spotless:check verify`.
2. Docs synchronized **in the same PR**: phase doc, blueprint changes, new ADRs, `PROGRESS.md`, diagrams.
3. Push and open a PR `phase/NN-... → main` using the PR template; fill in every section.
4. Wait for CI to be green. Read your own diff on GitHub as if reviewing a colleague's work (you'll catch things).
5. **Squash-merge or merge-commit?** Use a **merge commit** for phase PRs: the individual commits tell the story of how you built it, which interviewers do read. Use squash for small `fix/` and `docs/` PRs.
6. Tag the milestone on `main`:

```bash
git checkout main
```
```bash
git pull
```
```bash
git tag -a phase-02 -m "Phase 2: merchant & authentication"
```
```bash
git push origin phase-02
```
7. Optionally create a GitHub Release from the tag with a short summary and screenshots: a nice "changelog" for visitors.

## 6. What NEVER goes into Git

| Never commit | Why | Protection |
|---|---|---|
| `.env`, real passwords, API keys, AWS credentials, `*.pem`, `terraform.tfvars`, `*.tfstate` | Public repo: bots scrape GitHub for secrets within minutes. Deleting the commit later does NOT help (forks, caches) | `.gitignore`, gitleaks in CI, GitHub push protection |
| `target/`, `.idea/`, `*.iml` | Generated, machine-specific | `.gitignore` |
| Database dumps, k6 raw result files | Large, possibly sensitive | `.gitignore`. Commit **summaries** (markdown + charts) only |
| Demo video files | Large binaries bloat clone size forever | Upload to YouTube (unlisted) and link it from the README |
| Real personal data | Privacy | Use generated test data only |

**If you leak a secret:** 1) **revoke/rotate it immediately** (this is the actual fix), 2) then remove it from history (`git filter-repo`) and force-push, 3) assume it was copied.

The local placeholder passwords in `.env.example` and `application-local.yml` are intentionally committed: they protect only containers on your laptop, are allow-listed in `.gitleaks.toml`, and are never used in any deployed environment.

## 7. What SHOULD go into Git

Source code, tests, `pom.xml`/`mvnw`/`.mvn/`, Flyway migrations, Compose files, `.env.example`, Grafana dashboards (JSON), Prometheus config, k6 scripts, Terraform code (without state), GitHub workflows, all docs and diagrams, small screenshots (`docs/images/`, keep each < 1 MB).

## 8. Phase-by-phase push plan

| Phase | Branch | Notable things to commit | Tag |
|---|---|---|---|
| 0 | `docs/blueprint` (or directly as the first commit on `main`) | Blueprint, PROGRESS, README | `phase-00` |
| 1 | `phase/01-foundation` | Parent POM, libs, merchant skeleton, Compose, observability, CI, docs | `phase-01` |
| 2–13 | `phase/NN-...` | Code + tests + migrations + ADRs + phase doc | `phase-NN` |
| 14 | `phase/14-failure-testing` | Chaos/fault-injection suites, flow docs for all 10 scenarios | `phase-14` |
| 15 | `phase/15-load-testing` | k6 scripts, result **summaries**, before/after analysis, dashboard JSON | `phase-15` |
| 16 | `phase/16-cicd` | Dockerfiles, image build + ECR push workflows (AWS creds via **GitHub OIDC**, never stored keys) | `phase-16` |
| 17 | `phase/17-aws` | Terraform (no state, no tfvars), deploy/rollback runbooks | `phase-17` |
| 18 | `phase/18-final` | Final README, screenshots, video link | `v1.0.0` |
