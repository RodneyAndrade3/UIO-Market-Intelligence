"""Verify independent build-context snapshots match the canonical contracts."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
canonical = ROOT / 'contracts/protobuf/uio/studies/v1/studies.proto'
for service in ('accounts-access', 'studies'):
    snapshot = ROOT / 'services' / service / 'src/main/proto/studies.proto'
    if snapshot.read_bytes() != canonical.read_bytes():
        raise SystemExit(f'Stale protobuf snapshot: {snapshot.relative_to(ROOT)}')
fixture = ROOT / 'contracts/fixtures/geography/study-scope-v1.json'
snapshot = ROOT / 'services/studies/src/main/resources/contracts/study-scope-v1.json'
if fixture.read_bytes() != snapshot.read_bytes():
    raise SystemExit('Stale geographic contract fixture snapshot')
print('Study contract snapshots match canonical definitions.')
if (ROOT / 'contracts/rest/studies-v1.openapi.yaml').read_bytes() != (
    ROOT / 'services/accounts-access/src/main/resources/static/openapi.yaml'
).read_bytes():
    raise SystemExit('Stale served OpenAPI snapshot')
