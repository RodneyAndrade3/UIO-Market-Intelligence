# Ten-service acceptance for SCRUM-77

## Offline verification

Run `python -m unittest discover -s scripts -p test_ten_qa_offline.py -v` from the repository root. The tests inject synthetic responses, skip the scheduler delay and check that corrupted, incomplete or private measurements cannot produce a passing report. These checks do not measure capacity.

For the full local journey use JDK 25, Docker, OpenSSL, Python with the gRPC packages pinned in the ten-service checks workflow, and the service Gradle wrappers. Run `python scripts/test_ten_local.py` from the repository root. Add `--offline` with cached Gradle dependencies. Use `--no-build` only with verified jars and the audit distribution from the same sources. The harness binds disposable databases and a synthetic identity provider to loopback. It starts ten services, inserts local grants and events, exercises HTTP and gRPC over mutual TLS between services, then revokes the event grant. Keep its working directory private. Only the aggregate `local-ten.json` is suitable for sharing.

## Authenticated QA verification

The protected release process must validate the account, branch, image digests, private hosts, stage and inventory before calling `verify`. The public load balancer and the browser are outside this check. Supabase authenticates three preapproved synthetic accounts. The existing encrypted SSM mechanism sends short-lived sessions to the private gateway. Its HTTPS client verifies the pinned trust root and internal hostname. The probe only issues GET requests through the gateway and does not create data or grant privileges.

Use the protected QA environment exclusively. Never paste values into tickets, source files, workflow inputs or reports.

- `UIO_QA_ACCEPTANCE_FIXTURE` is the existing MS-01/MS-02 synthetic owner fixture for the approved study.
- `UIO_QA_FOUR_SERVICE_FIXTURE` is the existing same-study fixture with a distinct second owner. The legacy schema requires its synthetic-write flag. The ten-service probe performs no writes.
- `UIO_QA_TEN_FIXTURE` is a JSON object containing exactly the fields below. Supply it only after the synthetic scenario and separate auditor permission have been prepared and authorized.

| Field | Expected value |
| --- | --- |
| `environment` | `qa` |
| `auditor` | Object with email, password, subject and account_id. Separate verified ADMIN with a current explicit read grant for this event and study. |
| `study_id` | Same synthetic Quito pilot study on the first page of the first account. The second account must have no access. |
| `item_id`, `price_id`, `supplier_id` | Verified evidence item and visible first-page commercial records. |
| `survey_id`, `report_id` | Accessible questionnaire and latest reviewed report. |
| `event_id` | QA audit event with resource kind STUDY and the same study ID. Both ordinary users must be denied. |
| `study_version`, `control_epoch`, `evidence_version`, `report_version` | Current integer versions, using the exact assessed evidence snapshot. Only evidence_version permits zero. |

All IDs must be distinct canonical UUIDs. Check the real scopes and issuer with the owner before authorizing a run. An expired grant, changed revision, missing fixture or unexpected response stops acceptance. Never provision a journal in response to a failed lookup.

The ten operations run 10 times each, five requests per second for 20 seconds with up to four workers. Each operation must have p95 at most two seconds, with all 100 requests completed and zero unexpected errors. Authentication, initial checks, isolation checks and grant checks are outside the 100 measured reads. Each passing release writes the version-bound `ten-acceptance.json` with aggregate results. A healthy bootstrap alone does not qualify.

See [release controls](../infra/terraform/qa/TEN_SERVICE_RELEASE.md) after integrating SCRUM-75.
