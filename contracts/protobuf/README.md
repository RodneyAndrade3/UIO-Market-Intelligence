# Internal gRPC contracts

`uio/studies/v1/studies.proto` defines CreateStudy and its verified actor envelope.
Both services generate Java stubs independently; source snapshots inside their
Docker contexts must match this canonical file (`scripts/check_study_contracts.py`).
The caller authenticates with mTLS and the exact MS-01 URI SAN, then forwards
verified identity context. MS-02 keeps database ownership and local authorization.
See [transport, errors and trust boundary](../../services/studies/README.md).
