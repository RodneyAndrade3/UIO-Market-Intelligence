"""Check standalone service proto snapshots against the canonical SCRUM-28 contracts."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CONTRACTS = {
    'studies/v1/studies.proto': ('geography-competition',),
    'studies/v1/study_authorization.proto': ('studies', 'accounts-access', 'geography-competition'),
    'geography/v1/geography.proto': ('accounts-access', 'geography-competition'),
    'geography/v1/establishment_publication.proto': ('geography-competition',),
    'geography/v1/establishment_lookup.proto': ('geography-competition',),
}

for contract, services in CONTRACTS.items():
    definition = ROOT / 'contracts/protobuf/uio' / contract
    for service in services:
        snapshot = ROOT / 'services' / service / 'src/main/proto' / definition.name
        if snapshot.read_bytes() != definition.read_bytes():
            raise SystemExit(f'Stale protobuf snapshot: {snapshot.relative_to(ROOT)}')
print('Geography contract snapshots match canonical definitions.')
