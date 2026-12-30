# Commit policy, branch cleanup and workflow ownership

Independent service CI and Learner Lab QA release workflows belong to SCRUM-25.
SCRUM-37 owns only commit and PR metadata validation and its focused tests.
Local application verification remains in `docs/local-development.md` and
`docs/local-verification.md`.
SCRUM-38 owns verified task-branch cleanup; it does not deploy or promote releases.

## Independent foundation CI (SCRUM-25)

`service-ci.yml` starts for every PR into `dev`, `qa` and `main`, and pushes to
these branches. Its `changes` job uses `scripts/ci_scope.py` to select affected
jobs on `dev`; PRs targeting `qa`/`main` and pushes to either release branch
always run the full suite. PR runs validate GitHub's merge candidate; image
artifacts record the exact checked-out SHA. They do not certify a deployed target.

The selector compares the complete Git history (three-dot PR diff; before/after
push diff), including deletions and both sides of renames, without a 300-file
API limit. Missing comparison history, shared contracts, workflow/selector changes
and unmapped paths select everything. Known documentation changes run only the
selector, unconditional tooling/security/policy checks and the final `CI result`.

| Changed component on dev | Selected checks in addition to unconditional tooling |
| --- | --- |
| MS-01 | Its Java/image matrix entries, REST/gRPC integration and notification callback |
| MS-02 | Its Java/image matrix entries, REST/gRPC, Kafka/Rabbit delivery and notification callback |
| Frontend | Web lint, build, tests and web image; no backend builds or full-stack workload |
| n8n/adapter | Notification callback and infrastructure contracts |
| Terraform/infra | Infrastructure validation; broker files also run the real broker cold-recovery drill |
| Shared contracts, CI configuration, unknown paths | Full validation |

On dev, SCRUM-63 narrows these defaults for exact paths in `scripts/ci_scope.py`.
A change limited to a listed unit test runs the owning Java suite. The MS-01
notification callback keeps n8n. Its evidence controller keeps four-service load.
Its geography controller keeps geography and four-service load because evidence
reads geography scope. All three controller cases build and test the MS-01 image.
For pull requests, the Geography and Evidence workflows apply their trigger
filters first, then run the selector on the whole diff. Documentation alongside
an isolated change does not expand its scope. On pushes to dev, changes to the
MS-01 geography or evidence controller require Service CI to build all four JARs
and pass the four-service integration and load job. Docker still builds only the
affected images. Unknown paths retain the usual checks. Changes to shared security
retain integration coverage. QA and main keep all triggered suites. The selector
summary reports eligibility for each workflow, and the Actions jobs show which
suites actually ran.

Integration tests still build the services they exercise. Frontend-only changes
use its own lint/build/tests/image gates without starting the backend or brokers.
The authenticated API and load job runs for all qa/main validations,
shared contracts/CI changes, changes to its own harness/dependencies, and combined
web plus backend/automation changes. Frontend-only dev CI does not claim end-to-end
acceptance; complete acceptance remains mandatory before promotion to qa/main.
The always-running `CI result` rejects failed/cancelled checks, missing selection
outputs and selected checks that were skipped; unrelated skipped jobs are allowed.
The QA deploy job depends on this aggregate and still runs only for a trusted
push to `qa`, after complete validation and fresh images for both owners.
This change does not edit repository rules or deploy anything by itself.

The stable check names are:

| Check | Gate and independent outputs |
| --- | --- |
| `Java CI / MS-01 Accounts and Access` | Strict Gradle locks, Checkstyle, compiler warnings as errors, available JUnit tests, `accounts-access.jar` |
| `Java CI / MS-02 Studies` | Same gates in its own Gradle project, `studies.jar` |
| `Study Kafka RabbitMQ delivery integration` | Isolated real PostgreSQL/Kafka/RabbitMQ, recovery and failure tests with JUnit |
| `Foundation API integration and 500 requests` | Authenticated REST through real services and brokers to n8n, signed result, recovery and 500 measured requests over 100 seconds |
| `Web CI` | `npm ci`, ESLint React/hooks rules, Vite build, available web test hook, `web-dist` |
| `Workflow and infrastructure lint` | Always: actionlint with ShellCheck, redacted Gitleaks scan, policy/evidence and CI-routing/retry regression tests |
| `Infrastructure validation` | Affected infra or release branches: Terraform formatting/schema/mock plans, controller render, recovery contracts and Compose configuration |
| `Broker cold recovery integration` | Affected broker files or release branches: synthetic Docker TLS/ACL/quorum, six clean shutdowns, cold restore and original pending IDs/offsets |
| `CI result` | Always: successful selected checks and fail-closed aggregation |
| `Docker build / accounts-access` | Independent Docker context and compressed image artifact |
| `Docker build / studies` | Independent Docker context and compressed image artifact |
| `Docker build / web` | Independent Docker context and compressed image artifact |

Java 25, Boot 4.2.0, Gradle 9.2.1 and the original application locks are preserved.
Checkstyle 12.1.2 has separately locked dependencies in each service. The small
ruleset checks unused/star imports, empty statements and equals/hashCode pairing;
it does not impose a repository-wide formatting migration. ESLint tooling is
exactly pinned in the existing npm lock, retaining original package versions and
integrity hashes. Actions use full commit SHAs. actionlint 1.7.11 and Gitleaks
8.30.0 archives have fixed SHA-256 checksums in `scripts/ci_tools.py`.

All new jobs have only `contents: read`, ephemeral hosted runners, no persisted
checkout credentials and no cloud/registry credentials. Java jobs reuse Gradle
dependency/wrapper caches through the existing SHA-pinned `setup-java` action,
keyed by Gradle configuration, wrapper version and strict lockfiles. Test results
are not reused as acceptance evidence; integration tasks still force execution.
PR code runs only on `pull_request`, never in a privileged target workflow.
Titles and branch names are not interpolated into commands; shell parameters
come from fixed matrices and are quoted. No AWS publication, deployment or
permission/protection change occurs. The existing `Commit policy` and previews
remain separate, and SCRUM-38 cleanup remains disabled.

Artifacts retain Java/web/tooling results for seven days and separate Docker
images for three days. Image artifacts contain `image.tar.gz`, its SHA-256,
`docker image inspect` and the source SHA. Java images also record `jar-sha256.txt`,
verified against both this run's tested JAR and `/app/service.jar` in the image.
These are local image IDs/archive
checksums, **not registry manifest digests**. Base images still use the existing
tags, so rebuilding is not a promise of identical image bytes. Later deployments
must record registry digests and promote QA-accepted digests through normal PRs.
Only synthetic data belongs in test output; never print tokens or participant
data. Gitleaks is redacted and does not scan ignored local credentials.

### Load reports and Actions links

The Service CI run summary links its job logs and available test artifacts.
Geography CI and Sources and Evidence CI link their JSON and JUnit reports
from the jobs that run the bounded synthetic workloads against disposable
PostgreSQL/PostGIS stores.

```sh
python scripts/test_geography.py --load-output-dir .local/ci/ms03-load
python scripts/test_evidence_load.py --seconds 30 --output .local/ci/ms04-load
```

### Reproduce and extend the checks

From the repository root (on Windows, use each service's `gradlew.bat`):

```sh
bash services/accounts-access/gradlew -p services/accounts-access --no-daemon --console=plain clean check bootJar
bash services/studies/gradlew -p services/studies --no-daemon --console=plain clean check bootJar
npm --prefix clients/web ci --no-audit --no-fund
npm --prefix clients/web run lint
npm --prefix clients/web run build
python scripts/ci_tests.py java services/accounts-access
python scripts/ci_tests.py java services/studies
python scripts/ci_tests.py web clients/web
node --test .github/scripts/commit-policy.test.cjs .github/scripts/branch-cleanup.test.cjs
python -m unittest discover -s scripts -p ci_tests_test.py -v
python -m unittest discover -s scripts -p 'ci_*_test.py' -v
python scripts/ci_tools.py
.local/tools/actionlint
python scripts/setup_local.py
docker compose config --quiet
docker build -t uio/accounts-access:ci services/accounts-access
docker build -t uio/studies:ci services/studies
docker build -t uio/web:ci clients/web
git diff --check
```

Use the workflow's `git archive HEAD` snapshot command for the Gitleaks scan;
this scans all tracked source without ignored `.env`, tools or dependency trees.
`setup_local.py` generates ignored local credentials and refuses to overwrite an
existing environment. No containers or paid external API requests are needed for
ordinary build/unit/lint CI. Infrastructure lint also checks Terraform formatting,
initializes both QA roots with the remote backend disabled and the provider lock
read-only, validates their schemas and runs plan-only tests with a mock AWS provider.
The [QA runbook](../../infra/terraform/README.md) covers placement and recovery.
The infrastructure job renders five checksum-locked controller charts locally with
Kubernetes 1.35 and a synthetic VPC. It also tests recovery fences, database
target guards, partial backup rejection and pending-work ledger coverage.
Backup/encryption command tests use mocks; the empty-target guard also runs
against a disposable PostgreSQL 17 container with no network access. The tests
reject non-table objects and missing, changed or unreconciled recovery ledgers.
Live restore, broker transport and deployed network-policy acceptance remain pending.

### Maven rate-limit handling

The failed dev run [47236929857](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/actions/runs/47236929857)
failed its Studies image and REST/gRPC gate during dependency resolution: Maven
Central returned HTTP 429 before any integration tests ran. Missing JUnit output
was a consequence of that build failure, not evidence of a product assertion failure.

`scripts/ci_retry.py` streams Gradle/Docker output and permits at most two retries
(30 and 60 seconds apart) only for Maven/Gradle dependency resolution with an
explicit HTTP 429. Test, compiler, Checkstyle and other errors fail immediately;
exhausted retries retain the original failing exit code. Integration runners use
the same helper for Gradle commands, not for HTTP requests or whole scenarios.
Protobuf dependency-extraction tasks such as `extractIncludeProto` may be marked
FAILED when a dependency download returns 429; these specific preparation tasks
can use the same bounded retries. Failed compiler/test/lint or unknown tasks still
stop immediately, including when their log also contains a rate-limit message.
Docker builds run one matrix entry at a time to reduce simultaneous downloads.
The image jobs download `jar-<owner>` only from their own successful Java job in
the same workflow run. `scripts/ci_image.py` selects the Dockerfile's `ci-runtime`
target and verifies the embedded JAR hash, eliminating a second cold Maven build.
Missing, empty, crossed-owner or mismatched artifacts fail; there is no fallback
to untested source builds or another run's artifacts. Frontend-only changes still
build their web image when the unrelated Java matrix is skipped. Failed Java gates
block Java image publication. Both release branches keep full Java tests and image
checks. Default Docker builds continue compiling from source; both image targets
inherit the same non-root runtime, port and entrypoint.
Selective jobs and dependency caching reduce traffic; retrying does not guarantee
recovery from a persistent shared-runner rate limit. Dependencies, repositories,
TLS verification and lockfiles remain unchanged. See
[Sonatype's rate-limit guidance](https://central.sonatype.org/faq/429-error/).

The real broker drill makes only its disposable synthetic fixture directories
traversable by the non-root container UIDs. Linux creates temporary roots as 0700,
which previously hid the decoded stores and Rabbit bootstrap definitions despite
readable files. These generated two-day test keys are never deployment material;
production TLS mounts and permissions, broker UIDs and recovery assertions remain
unchanged. The real drill still rejects invalid/missing stores and unclean backups.
Pinned broker/client images are prepared in a separate CI step before probe
deadlines start (180 seconds per missing image). Fixture containers use
`--pull=never`; a slow cold registry download cannot consume a client's 40-second
execution budget. The Node probe retains its 20-second internal deadline. Clients
have unique owned names and are explicitly removed on success, rejection or
timeout; only a client exit with `PROBE_REJECTED` proves a negative TLS/ACL case.
Docker failures or timeout exits remain failures, including for negative probes.

`test NO-SOURCE` and a missing web runner are recorded as `unavailable` with zero
executed tests in job summaries and `test-status.json`; they are not test passes.
MS-01 authentication/authorization tests execute through Gradle `check`/JUnit
Platform. MS-02 now has unit tests and a separate real PostgreSQL/mTLS integration gate.
JUnit XML and HTML reports are uploaded even after a failing build. A declared
suite without executed JUnit cases, malformed XML, assertion errors or test
process failures fails the reporting gate. The six Python evidence tests verify
these distinctions; they are tooling tests, not product feature tests.

The frontend `test:ci` hook runs the existing Vitest suites once, exits nonzero
on failures, and writes `vitest.xml` directly under the `CI_JUNIT_DIR` supplied
by `scripts/ci_tests.py`. A `test` script or test source
without this hook fails instead of silently skipping the new suite. Add actual
test dependencies and lock them in that feature increment. Additional Gradle
functional/integration tasks must be attached to `check` and emit JUnit results;
deployed E2E suites need their own bounded, explicitly authorized environment job.

### Pending feature and release gates

| Gate | Status and owner/dependency |
| --- | --- |
| MS-01 sign-in, authorization and rejection tests | Integrated SCRUM-21 regressions preserved; real provider and institutional acceptance remain separately pending |
| MS-02 authenticated Draft creation, ownership, idempotency, REST/gRPC/outbox | SCRUM-22 adds unit and PostgreSQL/mTLS checks; SCRUM-23 adds real broker delivery/recovery checks |
| Web sign-in/study unit, functional and E2E tests | Pending the corresponding SCRUM-21/SCRUM-22 client increments and real test runner |
| Bounded notification/load suite (RNF-026) | Pending SCRUM-26 executable suite; no existing load suite is removed or represented as passing |
| Geographic contracts, questionnaire/model schemas, evidence references, numerical checks | Later service increments own real schemas/fixtures; add isolated jobs, without paid geographic/model requests in foundation CI |
| Desktop/mobile builds and packaging | Pending implemented native clients; web lint does not certify them |
| Required status rules | Maintainer activation pending observed reliable checks and plan/administration support; this change does not edit rulesets, permissions or `main` |
| ECR publication, QA deployment, production promotion | Deployment portion of SCRUM-25 pending SCRUM-20 access and explicit authorization; no credentials or resources configured here |

For both QA and production, web, desktop and mobile each need their own release
verification record: immutable artifact/image digest and source/integration SHA,
build/unit/lint evidence, target-specific functional/E2E results and an explicit
accepted/pending platform status. QA/production are environments, not test types.
The release maintainer must run production verification with approved synthetic
identities/data and bounded traffic. Until those environments and platforms
exist, all deployed verification remains pending; a green foundation build does
not establish a QA or production release or completion of SCRUM-25.

## Policy v1

The versioned source is `.github/commit-policy.json`; both workflows use
`.github/scripts/commit-policy.cjs`.

- Commit subjects and PR titles use `type(SCRUM-N): concise English subject`,
  with a positive Jira number without leading zeroes and an optional `!` immediately
  before `:`. Headers contain at most 100 Unicode characters, one space after `:`,
  a nonempty subject containing a letter, and no trailing whitespace or control/format characters.
- Approved types: `feat`, `fix`, `docs`, `style`, `refactor`, `perf`, `test`,
  `build`, `ci`, `chore`, `revert`. Bodies may contain motivation and breaking-change details.
- Task branches use `type/SCRUM-N-lowercase-hyphenated-description`, target `dev`,
  and have linear history. Their title and every new commit use the branch's Jira key.
  Existing commits already reachable from the target branch are outside the range.
- Squash task PRs using the validated title. The final merge dialog is still subject
  to review; a future, manually edited squash message cannot be checked by a PR event.
- Outside the reserved QA baseline below, direct promotions are same-repository `dev` -> `qa` and `qa` -> `main`. Their exact
  title form is `chore(SCRUM-N): promote dev to qa` or
  `chore(SCRUM-N): promote qa to main`. The key identifies the coordinating Jira task;
  promoted commits retain their own task keys. Use a GitHub merge commit, without
  editing its default message. Squashing/rebasing promotions loses shared ancestry.
- A historical two-parent merge is accepted only inside a promotion and only when
  its full default message, both parent SHAs, same-repository promotion refs,
  validated historical PR title and merge SHA match an actually merged PR. It must
  have a valid GitHub signature and the GitHub `web-flow` committer. An arbitrary
  `Merge ...` subject or a Conventional subject on a merge is insufficient.
  PR #35 used a custom merge message before this rule was applied to its history.
  The policy pins its repository, SHA, PR, refs, title, and full message. The same
  signature and parent checks still apply.
- The signed GitHub squash of #104 at `b361f60e5fa2e4b3f6da7a56ad843ea7d0bff14d` carries a 95-character
  title followed by the GitHub suffix ` (#104)`. For that exact commit in a promotion, verify the
  merged PR, its original title and the signature before checking the title without the suffix.
  All new subjects retain the 100-character limit.
- Reverts use `revert(SCRUM-N): subject`. Rewrite the automatic `Revert "..."`
  subject (for example, use `git revert --no-commit` followed by a Conventional
  commit). The generated body may be retained. There is no blanket revert exemption.

The policy checks syntax and key consistency, not Jira existence, English grammar,
semantic quality, merge strategy selection, issue relevance or application correctness.
Those remain review responsibilities. Old nonconforming history newly introduced
by a promotion fails unless it satisfies the exact historical checks above.

## One task per QA pull request (SCRUM-85)

Keep MS-08 through MS-10 and their clients on dev. For each PR, branch from the
current QA tip, make one linear commit with the exact PR title, and include one
line `Dev source: <full SHA>` identifying the latest green Service CI push on dev.
Review each PR separately. Never advance QA before its checks and human approval.

1. At QA `fc83c7a`, copy only the four configured policy files from dev. Use
   the branch and title in `qaTasks`.
2. In `release/SCRUM-80-qa-deployment-opt-in`, use
   `chore(SCRUM-80): require opt-in for QA deployment`. Replace only the
   deploy-qa condition with the reviewed opt-in condition from #138.
3. Replay the original dev PRs in order from #68 through #104, one Jira task per
   QA review. Use `release/SCRUM-40-qa-pr-68` and `chore(SCRUM-40): promote PR 68 to qa`
   for the login, then substitute the corresponding issue key and PR number.
   Combine consecutive changes for a single issue only in these reviewed groups.

   | Task | Original PRs | QA files |
   | --- | --- | ---: |
   | SCRUM-45 MS-05 | #84 through #89 | 82 |
   | SCRUM-46 MS-06 | #90 through #95 | 68 |
   | SCRUM-30 MS-07 | #96 through #100 | 59 |

   Use the branch suffix -qa-pr-84-89 and title "chore(SCRUM-45): promote PRs 84-89 to qa"
   for the first group. The preview checks each original key, number and parent
   and compares both complete trees against the pinned dev history.
   Preserve the four policy files and deployment guard, including when replaying
   #80. The configured workflow blob pairs apply that same guard before and
   after #80. Any missing, extra or edited path or mode fails validation.

## QA tooling after the application review (SCRUM-87)

Start from the reviewed QA commit `679851c`. Follow the ordered `qaTooling.steps`
in `.github/commit-policy.json`. Each entry gives the only accepted source branch,
PR title and set of changed files for that step. Keep the full `Dev source`
line, the current QA parent and a single matching commit as above.

The policy reconstructs both complete trees from the application snapshot.
The first step installs the reviewed policy files and these instructions.
A file marked `dev` must match the exact blob on the current green dev commit.
Each `gitBlob` field pins the Git object for the seven-service version of a shared file.
This preserves the deployment guard during the coverage change and the
standalone release scripts during the infrastructure changes. Review the
actual diffs and Actions results before merging each step.

Run the regression tests, then introduce JaCoCo and SonarQube separately.
Review the lab configuration, local acceptance checks and manual delivery
workflow before adding the private web origin. No step requires a live lab.
Later tooling outside this reviewed history needs a separate policy review.
The preview does not grant merge permissions, enable deployments or create tags.

## Trusted gate and proposed-policy preview

`commit-policy.yml` handles `pull_request_target` on `opened`, `synchronize`,
`reopened`, `edited` (including title/base edits) and `ready_for_review` for all
three target branches, including drafts. It has no changed-file filters, conditional
success/skip path or commit-message skip exception. GitHub skip directives do not
skip this event. Workflow code is taken from the default branch and checkout is
pinned to the trusted `github.sha`, never a PR ref. It executes no PR code and
downloads no PR artifacts or dependencies. Actions are pinned to full commit SHAs.

The job has only `contents: read`, `pull-requests: read`, and `checks: write`.
The last permission publishes the stable check **`Commit policy` on the actual
PR head SHA**, rather than relying on the target workflow's default-branch SHA.
Checkout never persists credentials. No application secrets, repository writes,
PR writes, deployment permissions or Jira credentials are used. Titles, messages
and refs are parsed as data; no untrusted value is interpolated into shell code.

Each run fetches current PR metadata and compares immutable base/head SHAs through
the paginated REST comparison endpoint (`per_page=100`), verifies the total and
that the range reaches the head, and checks every returned commit. It does not use
the capped PR-commits endpoint or local Git history, so a shallow checkout cannot
hide commits. API errors, incomplete history and invalid syntax fail closed.
The check is created in progress and completed with success/failure, with actionable
errors identifying invalid commits. Workflow setup/API outages cannot produce a
successful check. An interrupted publisher can leave an in-progress check; retry
the workflow instead of bypassing it.

Runs are serialized per PR without cancelling the active publisher. Each run
re-reads title, refs and SHAs before success; a change during validation fails that
snapshot and the next event checks current metadata. GitHub concurrency can replace
an older pending run with the newest one. Only a successful current-head check
should satisfy branch protection. As with any asynchronous PR check, an edit has
an event-to-run delay; review the latest run after editing the title.

`commit-policy-preview.yml` uses read-only permissions. QA PRs read the policy from dev.
Main batches read it from QA. Other PRs use the proposed policy from their head.
It reports **`Commit policy preview`**, runs on the
same PR activities, and never publishes the authoritative check. It permits
review of policy changes before trusting them. GitHub may skip this ordinary
`pull_request` preview for skip directives or merge conflicts; it is not the
required gate and cannot substitute for it.

## Focused verification

From the repository root with Node.js 22 or newer (no npm install):

```sh
node --test .github/scripts/commit-policy.test.cjs
git diff --check
```

The suite covers approved types and `!`, absent type/key, malformed and invisible
characters, long headers, key mismatch, automatic and Conventional reverts,
an invalid earlier commit followed by a valid head, 301-commit pagination,
truncated histories, valid promotions, forged merges, metadata races and API
failures. It also checks publication failure/success on the same SHA after a title
correction and executes the validator in a subprocess to prove invalid history
exits with status 1 while corrected history exits with status 0.

For the installation PR, observe a `Commit policy preview` failure after editing
its title to a malformed Conventional header, then restore the compliant English
title and observe success on the same latest head. Preserve links to both runs
in the PR description. This proves the preview triggers and exits correctly; it
does not claim that the trusted gate has been installed or required.

## Activation without blocking installation

At SCRUM-37 implementation time, the active `SCRUM-18 integration and release
branches` ruleset (28114473) targets `dev`, `qa` and `main`, requires a PR and
resolved conversations, blocks deletions and force pushes, and has no bypass actors.
Its approval count is zero and it has no required status checks. Preserve all these
rules. The connected GitHub app can read the ruleset, but its classic branch-protection
endpoint returns HTTP 403 because the integration lacks that administration access;
that response does not establish whether an additional classic rule exists.

**Implemented is not activated:** the installation PR supplies the workflows and
preview; `Commit policy` is not yet a mandatory rule. GitHub currently resolves
`pull_request_target` from the default branch (`main`), so adding the required check
before the workflow reaches that branch would block installation and promotions.

1. Review and integrate the installation PR into `dev` with the existing protections.
   Do not require `Commit policy preview` or add a missing `Commit policy` gate.
2. After inviting the designated release maintainer, have that maintainer review
   the `dev` -> `qa` and `qa` -> `main` promotions. Do not bypass protections, change
   the default branch or push the workflow directly to `main`. SCRUM-37 implementation
   does not authorize its agent to perform those merges/promotions.
3. Once the trusted workflow exists on default `main`, edit/reopen a compliant PR
   and verify a real **`Commit policy`** check on its current head. Demonstrate
   invalid title -> failure -> corrected title -> success on that same SHA, and
   verify new commits trigger it. Test promotions through their normal reviews.
4. Using an administrator session, inspect **all** current rulesets and classic
   branch protections first. In the existing ruleset, add only a required status
   check named **`Commit policy`**, selecting **GitHub Actions** as its expected
   source (derive the integration ID from the real check run's `app.id`, not a
   guessed constant). Apply it to `dev`, `qa` and `main` only after reliable runs
   exist. Preserve other required checks, PR/conversation rules, deletion and
   force-push blocks, review counts, bypass actors and all unrelated settings.
5. Read the saved rule back and verify a malformed PR is blocked by the exact
   required check. Record the rule URL and failure/success run URLs in the PR.
   If plan/permissions prevent saving, report that concrete blocker and leave
   activation pending. Do not claim enforcement from a green workflow alone.

An administrator with ruleset access can add the check in repository Settings ->
Rules -> Rulesets -> the existing integration/release ruleset -> Require status
checks to pass. Keep automatic branch deletion disabled; no branch deletion or
repository merge-setting change is needed for this policy.

References: [event behavior](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#pull_request_target),
[skip directives](https://docs.github.com/en/actions/how-tos/manage-workflow-runs/skip-workflow-runs),
[paginated comparisons](https://docs.github.com/en/rest/commits/commits#compare-two-commits),
[required status rules](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-rulesets/available-rules-for-rulesets#require-status-checks-to-pass-before-merging).

## Verified task-branch cleanup (SCRUM-38)

Keep repository **Automatically delete head branches** disabled. A task squash
into `dev`, or a delivery into `qa`, never authorizes deletion. SCRUM-38 was based
on SCRUM-37's reviewed integration `f7fbb999ceaefe09e6e29bd61c82fcd51589ff24` in `dev`.

`branch-cleanup.yml` runs a read-only dry-run after a push to `main` or a manual
dispatch on `main`. Manual dispatch always performs dry-run only, even when apply
is enabled; only a `push` to `main` can start apply. The CLI independently rejects
manual `--apply` before any API or Git operation. It checks out only the trusted event SHA, with credentials
disabled, and refuses stale events when current `main` has moved. No task code,
PR artifacts, dependencies or candidate checkout is executed. Full-SHA action pins,
Node.js 22 and the SCRUM-37 PR/title grammar are reused. The proposed-code preview
only runs synthetic tests with `contents: read`; it has no cleanup credentials.

The report includes every extant branch, related PR URLs, current and delivered
head SHAs, each verified integration SHA, actual integration parent, merge base,
merge method and an explicit eligibility/retention reason. `eligible` in a dry-run
means a candidate would pass the evidence checks; it never means a ref was deleted.
JSON lines appear in the log and as indented code in the Actions job summary.
No report is used as a future deletion instruction.

Eligibility requires all of the following:

- A same-repository task branch matching the policy grammar, with exactly one
  historical PR, confirmed merged into `dev`. Forks and names with no unique PR
  are retained. Multiple PRs retain a reused branch even if every PR was closed.
- The current ref equals the task PR's recorded delivered head. `main`, `dev`,
  `qa`, the repository default and every protected branch are always retained.
  Missing protection metadata also retains the branch. GitHub's branches API
  reports protection from both classic protections and rulesets, without needing
  administration permissions; this workflow never changes either.
- No open repository PR uses the branch as head/base or references the branch,
  Jira key, task PR number or full PR URL. References from the task PR to an open
  prerequisite PR also block cleanup. Record PR dependencies in titles/bodies
  using `Depends on #N` or a full same-repository PR URL. This conservative scan
  may retain incidental references. Dependencies recorded only in comments,
  external repositories or Jira are outside this API's visibility: surface them
  in the repository PR metadata before enabling cleanup. Unknown dependencies
  must be reviewed; cleanup does not certify Jira completion.
- A unique merged `qa -> main` PR integrates at the **current** main SHA. Its
  merger must match an explicitly configured designated maintainer's numeric
  GitHub account ID. An empty allowlist retains all potential candidates.
- The task's integrated commit is included in a merged `dev -> qa` PR's recorded
  source history, and that QA integration is included in the main PR's recorded
  source history. The latest qualifying QA record is chosen; tied timestamps,
  invalid chronology or missing/invalid records retain the branch.
- At each of the three steps, the recorded integrated commit is a verified
  GitHub-generated commit. Two-parent merges must have the recorded source head
  as their second parent. One-parent integrations support squash: compare the
  complete tree delta from the merge base to the delivered head against the
  delta from the actual integration parent to the integrated commit. Paths,
  file modes, object types and before/after object IDs must match exactly.
  Truncated trees, API errors, conflict resolutions and differing/rebased deltas
  retain the branch. A one-parent integration is reported as
  `squash-or-single-commit`; the API does not prove that UI strategy uniquely.
- The task's delivered file states must still match current main. Subsequent
  edits or reverts to those paths conservatively retain the task for review.
  This deliberately favors retention over guessing semantic equivalence.

Original task-head ancestry in main is **not** required: the task's squash SHA
bridges the first integration, and promotion records plus identical tree deltas
bridge any subsequent squash. Promotion squashes are recognized defensively;
SCRUM-37's documented release convention still requires merge commits. This
implementation does not authorize a change to that convention. SCRUM-25 should
preserve immutable PR heads/integration SHAs and attach its artifact/image digest
evidence to these same promotion PRs; CI/deployment evidence remains its concern.

### Concurrency, deletion and recovery

All cleanup runs share one concurrency group with cancellation disabled. Apply
would rebuild the entire inventory and evidence for each branch, re-read PR and
dependency metadata and repository settings, then re-read the candidate's current
SHA/protection immediately before deletion. It never accepts a saved report.
Only the apply job would have `contents: write` plus `pull-requests: read`.

Deletion uses a single explicit
`git push --force-with-lease=refs/heads/BRANCH:DELIVERED_SHA URL :refs/heads/BRANCH`
via argument arrays, with hooks and stored credentials disabled. The token is
passed through process environment, not command arguments or a credential file.
Unlike an unconditional REST ref deletion, Git's explicit lease rejects a moved
ref at the server. A failure is reported as retention; no unconditional retry is
allowed. Repeated runs skip absent branches and do not recreate them.

The lease protects the branch SHA, not a multi-resource transaction. A new PR,
protection change, default-branch change or main update can still occur after its
last API read; runs are serialized only against other cleanup runs. A ref moved
away and back to the same SHA is also indistinguishable. Repository protections
remain enforced by GitHub; coordinate activation with the maintainer's release
window and do not claim that these metadata race windows are eliminated.

Before sending each deletion, log `delete-requested` with the full delivered
SHA, integrated SHAs and PR links. Retain this recovery evidence according to the
repository's Actions log retention. If restoration is necessary, the maintainer
can inspect the linked PR commits, verify the logged SHA, and recreate exactly
`refs/heads/BRANCH` at that delivered SHA through GitHub's create-reference API.
Never restore a different SHA without reviewing post-delivery work.

### Verification and pending activation

Run from the repository root without installing dependencies:

```sh
node --test .github/scripts/branch-cleanup.test.cjs .github/scripts/commit-policy.test.cjs
actionlint .github/workflows/branch-cleanup.yml .github/workflows/branch-cleanup-preview.yml
git diff --check
```

Tests use synthetic API/commit/tree data, including all eight combinations of
task/QA/main squash and merge delivery, dev-only/qa-only retention, incomplete
proof, protections, moved/reused branches, open PRs and dependencies, outages,
concurrent changes and reruns. A transport test creates only an isolated temporary
bare repository with synthetic commits to verify real Git rejects a stale lease.
It never contacts GitHub or deletes a real repository branch.

Production apply remains disabled in `.github/branch-cleanup.json`
(`applyEnabled: false`, `releaseMaintainerIds: []`). The write job is gated by
the trusted configuration output and a `push` to `main`; the CLI independently
rejects apply while disabled or on manual dispatch. There is no manual apply input.
Regression tests simulate enabled configuration without modifying the delivered
settings, verify the workflow event gate, and prove manual runs never invoke the
deletion transport. Development tests invoke the evidence
engine with a mock deletion transport only.

After review, the designated maintainer must promote the workflow normally
through `dev -> qa -> main`. It cannot operate before installation on main.
First inspect its real read-only reports. Separately review the authenticated
designated maintainer account ID, dependency metadata, recovery/log retention and
remaining metadata race constraints. A later reviewed configuration change,
promoted through the same release path, can populate `releaseMaintainerIds` and
enable apply. Keep generic head-branch deletion disabled throughout. This delivery
does not invite maintainers, change permissions/protections, perform release
promotions, delete repository branches, or mark SCRUM-38 complete.

References: [merged PR SHA semantics](https://docs.github.com/en/rest/pulls/pulls#get-a-pull-request),
[branch protection metadata](https://docs.github.com/en/rest/branches/branches#list-branches),
[explicit expected-ref leases](https://git-scm.com/docs/git-push#Documentation/git-push.txt---force-with-leaseltrefnamegtltexpectgt).

## SCRUM-22 study integration gate

`Study REST gRPC PostgreSQL integration` runs `scripts/test_studies.py` on every
service-CI event without path filtering. It creates its own disposable PostgreSQL
container, separate databases, random credentials and temporary mTLS certificates.
It preserves all existing jobs and adds canonical contract snapshot checks,
real migration/rollback/concurrency cases, production JWT and approval regressions,
REST to authenticated gRPC storage, service identity rejection and durable replay
after restarting the packaged MS-02 process. JUnit XML and check reports are retained
for seven days; secrets, private TLS material and session tokens are not artifacts.
Integration tasks are attached to `check` with `-PstudyIntegration` in the runner;
ordinary isolated image/unit checks continue without a database dependency.
No real Supabase/MS-03 integration, institutional acceptance, Kafka publication,
QA/AWS deployment or task completion is established by this gate.

## SCRUM-24 real workflow gate

`Real n8n notification and signed callback integration` adds an independent gate
without removing existing lint, service, web, policy or SCRUM-21/22/23 checks.
`scripts/test_notifications.py` imports and publishes the sanitized workflow in
the pinned n8n image, delivers real AMQP commands with confirms, records the
controlled local destination and forwards a signed callback through MS-01 and
mTLS to MS-02's owned PostgreSQL database. Synthetic fault injection tests lost
HTTP responses, destination/callback failures, concurrency and runtime restarts.
The direct adapter protocol case is explicitly distinguished from real n8n
executions. The job publishes JUnit, sanitized logs, visible HTML and correlated
command/outcome/execution evidence, excluding credentials and n8n/TLS databases.
This gate does not certify an external notification provider or QA/cloud release.

`Study Kafka RabbitMQ delivery integration` independently runs
`scripts/test_event_delivery.py` with `-PdeliveryIntegration check`, attaching
`deliveryTest` to the MS-02 check task. It creates its own synthetic PostgreSQL,
Kafka and RabbitMQ containers and removes only those containers. Real JUnit XML,
HTML reports and broker/process logs are retained for seven days. It verifies
rollback visibility, duplicate/concurrent projection, lost confirmations, leases,
bounded retries/quarantine, mandatory returns, RabbitMQ redelivery/dead-lettering,
broker outages and persistence, and packaged MS-02 process recovery. The n8n
workflow/callback, controlled notification destination and deployment acceptance
remain outside this gate. All existing policy, lint, application and image checks
remain active; branch cleanup stays in its existing disabled apply state.

## SCRUM-26 integrated foundation gate

The foundation job runs `python3 scripts/test_foundation.py --api-only --load-duration 100`.
It authenticates against the synthetic provider and creates the first study over REST.
Browser login and sign-out remain available manually by omitting `--api-only`.
The automatic job does not install Playwright or Chromium. The workload uses 20
synthetic owners at 5 requests/s, up to 20 workers and 500 measured requests,
with unchanged RNF-001 p95/error targets. It fails on truncated workload,
unexpected errors, latency violations or inconsistent logical pipeline totals.
This 100-second profile reports short local evidence. The optional 900-second local
profile remains available for sustained evidence.
This is an isolated runner workload, including on qa/main events; it is not a
deployment or a production traffic generator.

The artifact allowlist contains load and integration JUnit reports,
the controlled destination response, sanitized linked identifiers,
route samples, real n8n execution records and executed JAR/image identities. It
excludes private TLS, provider passwords/tokens, n8n credentials and SQLite files.
PR artifacts identify the merge-candidate SHA; local dirty runs say so explicitly.
See [workload, recovery and acceptance boundaries](../../docs/local-development.md#foundation-acceptance).
Real provider/institutional acceptance stays with SCRUM-21. SCRUM-25 deployment,
QA saturation/ramp and approved production load remain pending, along with
desktop/mobile and complete product acceptance. No permissions, branch cleanup,
cloud credentials or release environments are changed by this gate.

### Authenticated verification after a QA deployment

A successful trusted push deployment on `qa` can run the authenticated API and
bounded load job against the accepted MS-01 and MS-02 images. It uses private
HTTPS via SSM, the approved QA test account and its existing synthetic study.
The runner confirms the previous durable receipt with the approved local
PostgreSQL probe image before replaying the request.

The protected `qa` environment can provide `UIO_QA_ACCEPTANCE_FIXTURE` for the
dedicated test identity and the prior synthetic request. Keep this fixture out
of source and runner artifacts. An absent fixture is reported as skipped in the
job summary. If configured, the job publishes sanitized JSON and JUnit and links
them in the summary. The current public HTTP frontend is outside this test.

## Main environment in Learner Lab

The [main runbook](../../docs/demo-learner-lab.md) covers the isolated second
account, the measured workloads and the approved promotion path. Infrastructure
validation runs Terraform formatting, schema validation and mocked plans with
the backend disabled. The four-owner PostGIS job in Service CI supplies the
synthetic acceptance evidence for promotions. `Main release` verifies artifacts
from the successful Service CI push for the exact QA parent of the approved
`qa → main` merge. It publishes the four image archives, web ZIP, checksums and
provenance in a GitHub Release tagged with the main merge SHA. The verification
job uses read-only permissions. The publish job has repository contents write
access and runs only for a verified push to `main`. Manual dispatch runs the
read-only verification.


### Reviewing main in batches

The first batch installs the trusted commit-policy workflow on main from a
QA revision that already contains this verifier. Start by promoting the policy
through the normal dev and QA review process. Wait for Service CI on the new QA
tip before using it as the batch source.

Use a same-repository branch named `chore/SCRUM-N-release-01-subject`, with one
chore commit based on the current main tip. Include one line with
`QA source:` followed by the full verified QA commit SHA in the PR body. The
policy checks the current refs, the successful Service CI push on that QA SHA,
and equality of every changed path's Git object and mode. A batch may change
up to 180 paths. Open one batch at a time and refresh its checks after main
advances. Keep the existing main ruleset in force across the series.

Main batch CI checks each service already present in the proposed tree and runs
the web suite once the client is present. The complete Service CI runs on the
last batch, which installs the full workflow. Both direct QA promotions and
verified batches can complete a release. The merged main tree must equal the
tested QA tree before the release workflow publishes artifacts.
