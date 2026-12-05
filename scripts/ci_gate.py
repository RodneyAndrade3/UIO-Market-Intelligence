"""Reject a failed/cancelled job or a selected job that did not execute."""
import json
import os
from ci_scope import JOBS


def verify(needs, selection):
    if any(selection.get(job) not in ('true', 'false') for job in JOBS):
        raise ValueError('CI blocked: incomplete job selection')
    if set(JOBS) - needs.keys():
        raise ValueError('CI blocked: missing job results')
    required = {'changes', 'tooling'} | {job for job in JOBS if selection.get(job) == 'true'}
    for job in required:
        if needs.get(job, {}).get('result') != 'success':
            raise ValueError(f'CI blocked: required job {job} did not succeed')
    for job, outcome in needs.items():
        if outcome.get('result') not in ('success', 'skipped'):
            raise ValueError(f'CI blocked: {job} {outcome.get("result")}')


if __name__ == '__main__':
    verify(json.loads(os.environ['CI_NEEDS']), json.loads(os.environ['CI_SELECTION']))
    print('All selected CI checks passed; unaffected jobs may be skipped.')
