"""Exercise the audit lookup in the compiled clients against loopback MS-01 and MS-10."""
from contextlib import ExitStack
import os
from pathlib import Path
import subprocess
import tempfile

from test_audit_lookup import ROOT, exercise


def browser(api_port, auth_port, event, password):
    subprocess.run(['node', 'scripts/audit_browser.cjs', '--services'], cwd=ROOT, check=True, env={
        **os.environ, 'ACCOUNTS_PORT': str(api_port), 'PROVIDER_PORT': str(auth_port),
        'AUDIT_EVENT': event, 'SYNTHETIC_PASSWORD': password,
    })


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('Assertions are required')
    with tempfile.TemporaryDirectory(prefix='uio-audit-browser-') as tmp, ExitStack() as cleanup:
        exercise(Path(tmp), cleanup, browser)
