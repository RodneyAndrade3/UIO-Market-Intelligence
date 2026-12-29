# Java coverage in Actions

The Java jobs publish an independent `jacoco-<service>` artifact for each selected service. Open the workflow summary for counts, or download the artifact and open `html/index.html` for source-level detail. The archive includes `jacoco.xml` for tooling.

## Pull request rule

Each service must cover at least **80% of changed executable lines** and **70% of branches on those lines**. The comparison uses the pull request base SHA and the checked-out merge result. A covered line has at least one executed instruction. A branch counts only when that outcome was exercised. For example, four out of five lines and seven out of ten outcomes pass. Six out of ten outcomes fail even when every line ran.

Only applicable denominators count. An unchanged service, comments or a change with no branches can show N/A. A missing base, missing coverage file or invalid evidence fails the job. Overall service coverage stays visible for both pull requests and pushes. Existing uncovered code does not block unrelated changes. No service can offset a failure in another service.

## What the numbers measure

| Services | Job collecting coverage |
| --- | --- |
| MS-01 and MS-02 | Service CI Java matrix, one entry per selected service |
| MS-03 and MS-04 | Geography CI and Sources and Evidence CI include their database tests on PRs. Service CI reports unit coverage on pushes. |
| MS-05 and MS-06 | Products and Prices CI and Suppliers and Quotes CI |
| MS-07 | Surveys CI |
| MS-08 to MS-10 | Analysis CI, Reports CI and Audit and Retention CI |

The job attaches the JaCoCo agent to that service's existing Gradle Test tasks, including PostgreSQL suites when run in the same job. Reports combine execution files from that job. Separate E2E processes, browser tests, load clients, other jobs and live environments do not contribute coverage. Existing functional checks remain independent. Generated Protobuf and gRPC classes under `ec/uio/contracts` are excluded. Handwritten service and migration classes remain in scope.

The prepared Gradle init script targets one service directory and is removed at report time. The CLI and agent use pinned SHA-256 checksums. Service dependency locks, runtime images and production startup commands stay unchanged. The report step runs after a failed test as well, when setup completed, so available evidence can still be inspected. Download artifacts within seven days.

Run `python3 -m unittest discover -s scripts -p 'ci_jacoco*_test.py'` for offline checks of the threshold logic and runner safeguards.
