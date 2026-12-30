"""Run the compiled dashboard against four disposable services and synthetic accounts."""
import os

from test_evidence_load import OwnerEvidence
from test_geography import main, run


def dashboard(port, tokens, studies, provider_port, password):
    owner = OwnerEvidence(port, tokens[0], studies[0])
    owner.confirm(owner.prepare())
    owner.request('GET', '/evidence/items', 404, study=studies[1])
    run(['node', 'scripts/dashboard_services.cjs'], env={
        **os.environ, 'ACCOUNTS_PORT': str(port), 'PROVIDER_PORT': str(provider_port),
        'SYNTHETIC_PASSWORD': password,
    })
    inbox = owner.request('GET', '/evidence/items', 200)
    assert [row['review'] for row in inbox['items']] == ['VERIFIED']


if __name__ == '__main__':
    main(build=True, offline=True, dashboard_workload=dashboard)
