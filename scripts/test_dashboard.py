"""Run the compiled dashboard against four or six disposable services and synthetic accounts."""
import argparse
import os
from functools import partial

from test_evidence_load import OwnerEvidence
from test_geography import main, run


def dashboard(port, tokens, studies, provider_port, password, *, commercial=False):
    owner = OwnerEvidence(port, tokens[0], studies[0])
    owner.confirm(owner.prepare())
    owner.request('GET', '/evidence/items', 404, study=studies[1])
    run(['node', 'scripts/dashboard_services.cjs'], env={
        **os.environ, 'ACCOUNTS_PORT': str(port), 'PROVIDER_PORT': str(provider_port),
        'SYNTHETIC_PASSWORD': password, 'CHECK_COMMERCIAL': '1' if commercial else '0',
    })
    inbox = owner.request('GET', '/evidence/items', 200)
    assert [row['review'] for row in inbox['items']] == ['VERIFIED']


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--no-build', action='store_true')
    parser.add_argument('--commercial', action='store_true', help='Include MS-05 and MS-06 publication and comparison')
    args = parser.parse_args()
    owners = (('prices', 'products-prices'), ('suppliers', 'suppliers-quotes')) if args.commercial else ()
    main(build=not args.no_build, offline=True, dashboard_workload=partial(dashboard, commercial=args.commercial),
         owners=owners)
