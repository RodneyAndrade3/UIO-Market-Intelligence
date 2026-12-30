"""Run the built survey clients with synthetic identities, MS-01 through MS-04 and MS-07."""
import argparse
import os

from test_geography import main, run


def check_surveys(port, _tokens, _studies, provider_port, password):
    run(['node', 'scripts/dashboard_surveys.cjs'], env={
        **os.environ, 'ACCOUNTS_PORT': str(port), 'PROVIDER_PORT': str(provider_port),
        'SYNTHETIC_PASSWORD': password,
    })


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--no-build', action='store_true')
    args = parser.parse_args()
    main(build=not args.no_build, offline=True, dashboard_workload=check_surveys, owners=(('surveys', 'surveys'),))
