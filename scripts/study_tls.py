"""Generate ephemeral synthetic mTLS identities. Never use these as deployment PKI."""
import argparse
import os
from pathlib import Path
import shutil
import subprocess


def generate(folder, openssl=None):
    folder = Path(folder).resolve()
    if folder.exists() and any(folder.iterdir()):
        raise ValueError('Refusing to overwrite existing TLS material')
    folder.mkdir(parents=True, exist_ok=True)
    executable = openssl or shutil.which('openssl')
    if not executable and os.name == 'nt':
        executable = 'C:/Program Files/Git/usr/bin/openssl.exe'

    def run(*args):
        subprocess.run([str(executable), *args], cwd=folder, check=True, capture_output=True)

    run('req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', 'ca.key', '-out', 'ca.crt',
        '-days', '2', '-subj', '/CN=UIO synthetic local test CA', '-addext', 'basicConstraints=critical,CA:TRUE')
    for name, san, usage in (
        ('studies', 'DNS:studies,DNS:localhost,IP:127.0.0.1', 'serverAuth'),
        ('accounts', 'URI:spiffe://uio/ms-01', 'clientAuth'),
        ('geography', 'DNS:geography-competition,DNS:localhost,IP:127.0.0.1,URI:spiffe://uio/ms-03', 'serverAuth,clientAuth'),
        ('evidence', 'DNS:sources-evidence,DNS:localhost,IP:127.0.0.1,URI:spiffe://uio/ms-04', 'serverAuth,clientAuth'),
        ('prices', 'DNS:products-prices,DNS:localhost,IP:127.0.0.1,URI:spiffe://uio/ms-05', 'serverAuth,clientAuth'),
        ('suppliers', 'DNS:suppliers-quotes,DNS:localhost,IP:127.0.0.1,URI:spiffe://uio/ms-06', 'serverAuth,clientAuth'),
        ('surveys', 'DNS:surveys,DNS:localhost,IP:127.0.0.1,URI:spiffe://uio/ms-07', 'serverAuth,clientAuth'),
        ('analysis', 'DNS:analysis,DNS:localhost,IP:127.0.0.1,URI:spiffe://uio/ms-08', 'serverAuth,clientAuth'),
        ('reports', 'DNS:reports,DNS:localhost,IP:127.0.0.1,URI:spiffe://uio/ms-09', 'serverAuth,clientAuth'),
        ('audit', 'DNS:audit-retention,DNS:localhost,IP:127.0.0.1,URI:spiffe://uio/ms-10', 'serverAuth,clientAuth'),
        ('other', 'URI:spiffe://uio/ms-99', 'clientAuth'),
    ):
        run('req', '-newkey', 'rsa:2048', '-nodes', '-keyout', name + '.key', '-out', name + '.csr',
            '-subj', '/CN=synthetic-' + name)
        (folder / (name + '.ext')).write_text(
            f'basicConstraints=critical,CA:FALSE\nsubjectAltName={san}\nextendedKeyUsage={usage}\n', encoding='ascii')
        run('x509', '-req', '-in', name + '.csr', '-CA', 'ca.crt', '-CAkey', 'ca.key', '-CAcreateserial',
            '-out', name + '.crt', '-days', '2', '-extfile', name + '.ext')
    run('req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', 'untrusted.key', '-out', 'untrusted.crt',
        '-days', '2', '-subj', '/CN=synthetic-untrusted', '-addext', 'subjectAltName=URI:spiffe://uio/ms-01',
        '-addext', 'extendedKeyUsage=clientAuth')
    # CA signing key is not needed by running services.
    (folder / 'ca.key').unlink()
    return folder


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, default=Path('.local/study-tls'))
    parser.add_argument('--openssl')
    args = parser.parse_args()
    generate(args.output, args.openssl)
    print('Created synthetic TLS material; expires in two days. Keep it ignored.')
