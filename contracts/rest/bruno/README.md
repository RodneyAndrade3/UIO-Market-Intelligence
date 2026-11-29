# Reproduce creation

Open this collection in Bruno. Set runtime variables `baseUrl` (local default
`http://localhost:8080`), `accessToken` (an approved STUDY_OWNER session) and
`idempotencyKey` (for example `synthetic-study-001`). Keep tokens in Bruno's
secret/runtime storage; do not export or commit them.

Send `create-study` once for 201, then unchanged for 200 with the same study ID.
Change the objective while retaining the key for 409. Choose another key for a
new study. A different approved owner using the same key creates their own study.
Unknown references or versions return explicit 400 codes. All sample business,
audience and geographic data are synthetic. This does not test a real MS-03
integration or institutional sign-in acceptance.

The canonical OpenAPI document is `../studies-v1.openapi.yaml`; MS-01 also serves
an authenticated copy at `/openapi.yaml`, suitable for Swagger Editor/import.
