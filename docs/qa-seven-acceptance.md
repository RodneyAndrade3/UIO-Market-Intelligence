# Seven-service QA acceptance

The protected release gate calls `scripts/test_seven_qa.py` after validating the approved QA head, private hosts and running image digests for MS-01 through MS-07. The probe runs on the private MS-01 host over hostname-verified HTTPS. It only sends GET requests to application endpoints. It does not create data or require MS-08 through MS-10.

## Protected inputs

Prepare the following three JSON secrets in the protected QA environment. Use approved synthetic records and two distinct, confirmed study owners. Never commit fixture values or include them in evidence.

- `UIO_QA_ACCEPTANCE_FIXTURE` is the existing owner and study fixture validated by `qa_acceptance.checked_fixture`. The study must be visible on the first page and use `synthetic:quito-pilot` version 1, with a 500 m radius and cafeteria activity.
- `UIO_QA_FOUR_SERVICE_FIXTURE` is the existing four-service fixture for the same study and a different owner. Its shared validator requires `allow_synthetic_writes` to be true. The seven-service probe performs no writes.
- `UIO_QA_SEVEN_FIXTURE` contains exactly the fields below. Prepare these records separately before acceptance.

| Field | Required value |
| --- | --- |
| `environment` | The string `qa` |
| `study_id` | The same study as both existing fixtures |
| `study_version`, `control_epoch` | Positive JSON integers matching the current geographic revision |
| `item_id` | A verified evidence item in that study |
| `price_id`, `supplier_id` | A visible price and supplier on the respective first pages |
| `survey_id` | A survey readable by the study owner |

All five IDs must be distinct, nonzero, canonical lowercase UUIDs.

## Acceptance and evidence

The probe checks seven anonymous denials (401), the owner and outsider account bindings, their isolated study listings, and five cross-owner denials (404). A successful preflight starts 105 additional owner reads across the seven operations, 15 per operation at a target of five requests per second for 21 seconds with four workers. Each operation must have zero errors and p95 latency at most two seconds. The workload stops early on five unexpected results or a dispatch delay over two seconds.

The gate checks the approved commit again before reporting success. `seven-acceptance.json` contains status and stage, plus the approved commit and aggregate load measurements on success. It omits response bodies, fixture IDs and credentials.

Run the offline checks from the repository root with `python -m unittest discover -s scripts -p test_seven_qa_offline.py -v`. They use simulated responses and cannot grant QA acceptance.

To exercise the same probe against disposable local services, run `python scripts/test_seven_local.py` with Java 25 and Docker. Use `--offline` with cached Gradle dependencies, or `--no-build` immediately after building all seven service JARs from the same checkout. The local harness creates two synthetic owners and studies, publishes approved synthetic evidence, prices and supplier data, and creates a survey. The probe then runs its read-only checks through the local gateway. The resulting `local-seven.json` in the printed test directory is local evidence only. Use `--output .local/ci/seven/load.json` to save sanitized metrics at a fixed CI path.
