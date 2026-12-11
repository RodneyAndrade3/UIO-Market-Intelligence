# UIO Market Intelligence

Market study platform for small and medium-sized commercial businesses in Quito.

## Purpose

Help a study owner understand nearby competition, organize commercial evidence,
identify missing information and collect real survey responses. AI assists with
information-gap recommendations, editable questionnaires and interpretation of
computed results. Reports require human review.

## Academic pilot

The pilot covers one business activity and a bounded Quito area.

1. Define the business idea, study objective and geographic area.
2. Discover nearby similar establishments and contextual places through an authorized geographic source.
3. Enter or import product, price and supplier evidence with source references and permissions.
4. Review information gaps and decide which evidence or survey responses to collect.
5. Edit and approve a questionnaire before publication; the owner distributes its link.
6. Collect actual responses and calculate reproducible statistics.
7. Review the interpretation and market study report.

Suggested audiences are hypotheses requiring validation. Geographic context alone
does not establish demand, demographics or profitability. Automatic internet-wide
product, price and supplier crawling is outside mandatory pilot acceptance.
Mock data and synthetic geographic fixtures must be clearly identified.

SCRUM-28 adds the [local geographic discovery and review flow](services/geography-competition/README.md) with synthetic source data and PostGIS.

## Architecture

The product uses ten independently deployable Java Spring Boot microservices.
Each service owns its database, build artifact and release.

| Service | Responsibility |
| --- | --- |
| MS-01 Accounts and Access | Authentication, authorization and public REST facade |
| MS-02 Studies | Study objectives, ownership and lifecycle |
| MS-03 Geography and Competition | Authorized geographic discovery and nearby competitors |
| MS-04 Sources and Evidence | Evidence entry/import, permissions, review and typed publication |
| MS-05 Products and Prices | Product and price records |
| MS-06 Suppliers and Quotes | Supplier and quotation records |
| MS-07 Surveys | Editable questionnaires, approval and actual responses |
| MS-08 Analysis | Information gaps, collection guidance, questionnaire generation and interpretation |
| MS-09 Reports | Report composition and human review workflow |
| MS-10 Audit and Retention | Audit, retention and operational status |

Ten owned PostgreSQL databases and Valkey provide eleven logical stores.
Backend services use hexagonal architecture and versioned contracts; clients use MVVM.

- gRPC: typed internal calls.
- Kafka: committed domain facts.
- RabbitMQ: addressed background work.
- MQTT: isolated MS-10 operational telemetry for the documented n8n integration.
- WebSocket: conditional on a justified need for live updates.

## First implementation increment

The first increment delivers MS-01, MS-02 and a minimal React web client:
invited-account sign-in, authenticated Draft study creation through REST/gRPC,
a committed StudyCreated event and an internal n8n notification.

Geographic integration, commercial evidence, surveys, analysis and reports are
subsequent increments. Their design does not imply they are already implemented.

## Repository layout

| Path | Purpose |
| --- | --- |
| clients/web/ | React web client |
| services/ | Independent Spring Boot services |
| contracts/ | gRPC and versioned event/work schemas |
| infra/terraform/ | Environment-specific infrastructure |
| workflows/n8n/ | Sanitized workflow definitions |
| docs/ | Repository development instructions and design links |
| .github/workflows/ | CI and release checks |

## Local development

SCRUM-19 supplies the executable two-service foundation: independent Gradle builds
with Java 25 and Spring Boot 4.2.0, Flyway migrations, owned PostgreSQL instances,
a minimal React/MVVM welcome shell, Kafka, RabbitMQ and n8n. SCRUM-22 adds
Draft creation through authenticated REST/mTLS gRPC and an atomic pending outbox.
SCRUM-23 adds the Kafka relay, durable inbox projection and confirmed RabbitMQ
notification command delivery. SCRUM-24 adds the
[real n8n workflow, controlled local destination and signed callback](workflows/n8n/README.md)
with durable receipts and idempotent outcomes through MS-01/MS-02.

SCRUM-26 supplies [integrated foundation acceptance](docs/local-development.md#foundation-acceptance):
existing browser login, REST study creation, real Kafka/RabbitMQ/n8n delivery,
visible local notification and signed persisted result, plus bounded load and recovery.
Its provider and geography are synthetic; local/CI evidence does not certify a deployed environment.

SCRUM-21 adds configurable Supabase sign-in, the authenticated MS-01 account
route and tested [study authorization contracts](contracts/authorization/v1/README.md).
The React client has invited-account sign-in, configurable Google/Microsoft OAuth
with PKCE, sign-out and an initial protected study view. Provider identity changes
require explicit MS-01 approval, including identities automatically linked by Supabase.
See [MS-01 configuration and provider acceptance](services/accounts-access/README.md)
and [client configuration](clients/web/README.md). Study creation is described in
the [MS-02 contract](services/studies/README.md).
`scripts/setup_local.py` leaves provider access empty; configure an existing approved
project before starting MS-01. Missing provider configuration fails startup safely.

With Docker Desktop/Engine (Linux containers), Compose v2 and Python 3.10+:

```sh
python scripts/setup_local.py
python scripts/study_tls.py
docker compose up --build -d --wait --wait-timeout 240
python scripts/smoke_local.py
```

Open the web shell at http://localhost:3000. The setup script creates ignored
`.env` credentials from the placeholder-only `.env.example`; never overwrite
credentials belonging to initialized volumes.

For the study contract, Bruno request and isolated integration checks, see
[MS-02 Studies](services/studies/README.md). Local synthetic certificates expire
after two days; deployment certificate issuance/rotation remains external.

See [local setup, ports, migrations and troubleshooting](docs/local-development.md),
[ten-service boundaries and module plan](docs/module-plan.md),
[dependency/reference decisions](docs/dependency-decisions.md) and
[local verification evidence](docs/local-verification.md).

Never commit credentials, laboratory session tokens, private evidence or participant data.

## Deployment dependencies

AWS Academy / Learner Lab roles, region, supported services and credits must be
verified before cloud deployment. Geographic source rights, attribution, retention,
quotas and costs, Bedrock model access and institutional authentication/SAML access
require separate verification. Local success does not certify QA or production deployment.

## Branches, commits and promotion

| Branch | Purpose | Incoming pull request |
| --- | --- | --- |
| `dev` | Integrate a coherent task | Task branch created from current `dev` |
| `qa` | Validate a selected integration candidate | `dev` → `qa` |
| `main` | Hold accepted release history; repository default | `qa` → `main` |

Create a task branch when work starts, rather than pre-creating branches for the
whole backlog. Examples: `chore/SCRUM-18-branch-workflow`,
`feat/SCRUM-21-sign-in` and `fix/SCRUM-22-study-validation`.
Keep independent changes in separate branches and pull requests.

Write commit subjects in English using Conventional Commits:
`type(SCRUM-123): imperative description`.
Use `feat` for behavior, `fix` for defects, `docs` for documentation,
`test` for tests, `refactor` for behavior-preserving code changes,
`ci` for pipelines and `chore` for maintenance. Policy v1 also accepts `style`,
`perf`, `build` and `revert`, with an optional breaking-change marker:
`feat(SCRUM-21)!: change the sign-in contract`. Headers have a 100-character limit.

Examples:

- `docs(SCRUM-18): document branch promotion workflow`
- `feat(SCRUM-21): validate invited account sign-in`
- `fix(SCRUM-22): reject conflicting idempotency keys`

Explain non-obvious motivation in the commit body. Keep commits focused and include
the Jira key in the branch, commit and PR title so the integration can associate them.
Every new commit in a task PR must use the same Jira key as its branch and title.
Keep task history linear by rebasing on current `dev`. Automatic
`Revert "..."` subjects must be rewritten as `revert(SCRUM-123): subject`.
Syntax checks do not verify Jira issue existence, English quality or relevance.

### Review and release flow

1. Open a task PR into `dev`, with the problem, final behavior and validation evidence.
2. Inspect the diff, resolve review conversations and run checks appropriate to the change.
3. Squash a task PR using its validated PR title as the final commit subject.
   The reviewer must check the merge dialog: GitHub permits editing the squash
   message after validation, and this PR metadata gate cannot inspect that future commit.
4. Promote `dev` to `qa` through a PR. Identify changed services and validation results.
5. After QA acceptance, promote `qa` to `main` through a PR. Use titles such as
   `chore(SCRUM-37): promote dev to qa` and `chore(SCRUM-37): promote qa to main`,
   referencing the Jira task coordinating that promotion. Only these same-repository
   promotion paths are accepted. Use GitHub's default merge commit message for
   promotions to preserve ancestry; do not squash or rebase a promotion.
6. Build and version service artifacts independently. SCRUM-25 supplies foundation
   CI builds; cloud publication and deployment remain pending. When available,
   promote the same accepted image digests instead of rebuilding for each environment.

### Enforced rules and pending gates

The active `SCRUM-18 integration and release branches` ruleset targets
`main`, `dev` and `qa`. It requires a PR and resolution of review conversations,
blocks force pushes and branch deletion, and has no bypass actors.

The approval count is initially zero; an independent approving review is not
technically enforced. Add an eligible independent reviewer before requiring
approvals; an author cannot approve their own PR.

SCRUM-37 implements policy v1 and the stable `Commit policy` check for all new
commits and PR titles targeting `dev`, `qa` and `main`. The implementation PR can
run `Commit policy preview`; that read-only preview is separate from the trusted
gate and is not a required status check. **The authoritative gate and its required
status rule are pending installation and verification on the default branch.**
The designated release maintainer must first be invited, review the work and
promote the workflow through `dev` and `qa` to `main`. Do not require a check that
cannot yet run, bypass the existing rules, or change the default branch to bootstrap it.
See [policy, tests and staged activation](.github/workflows/README.md).

SCRUM-25 owns application CI and deployment checks and must preserve the stable
policy check when adding its gates. Passing the commit policy does not certify
application tests, QA deployment or production release.

[Ruleset configuration](https://github.com/RodneyAndrade3/UIO-Market-Intelligence/settings/rules/28114473)

## Project documentation

- [Objective and scope](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/11829249)
- [Requirements specification](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5799937)
- [Architecture and design](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/6062082)
- [Deployment and operations](https://uce-team-hxef3te0.atlassian.net/wiki/spaces/SCRUM/pages/5701640)
- [Repository foundation task](https://uce-team-hxef3te0.atlassian.net/browse/SCRUM-17)
