"""Ephemeral broker PKI for isolated tests; never deployment certificates."""
import os
from pathlib import Path
import shutil
import subprocess


def generate(folder, password):
    folder = Path(folder).resolve()
    folder.mkdir(parents=True, exist_ok=False)
    openssl = shutil.which('openssl') or 'C:/Program Files/Git/usr/bin/openssl.exe'
    keytool = shutil.which('keytool') or str(Path(os.environ['JAVA_HOME']) / 'bin/keytool.exe')
    env = {**os.environ, 'PKI_PASSWORD': password}

    def run(executable, *args):
        subprocess.run([executable, *args], cwd=folder, env=env, check=True, capture_output=True)

    for ca in ('ca', 'wrong-ca'):
        run(openssl, 'req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', ca + '.key',
            '-out', ca + '.crt', '-days', '2', '-subj', '/CN=synthetic-' + ca,
            '-addext', 'basicConstraints=critical,CA:TRUE')
        run(keytool, '-importcert', '-noprompt', '-alias', ca, '-file', ca + '.crt',
            '-keystore', ca + '.p12', '-storetype', 'PKCS12', '-storepass:env', 'PKI_PASSWORD')
    for name, usage, san in (('broker', 'serverAuth', 'DNS:localhost'),
                             ('client', 'clientAuth', 'URI:spiffe://uio/ms-02')):
        run(openssl, 'req', '-newkey', 'rsa:2048', '-nodes', '-keyout', name + '.key',
            '-out', name + '.csr', '-subj', '/CN=synthetic-' + name)
        (folder / (name + '.ext')).write_text(
            f'basicConstraints=critical,CA:FALSE\nextendedKeyUsage={usage}\nsubjectAltName={san}\n', encoding='ascii')
        run(openssl, 'x509', '-req', '-in', name + '.csr', '-CA', 'ca.crt', '-CAkey', 'ca.key',
            '-CAcreateserial', '-out', name + '.crt', '-days', '2', '-extfile', name + '.ext')
        run(openssl, 'pkcs12', '-export', '-in', name + '.crt', '-inkey', name + '.key',
            '-certfile', 'ca.crt', '-name', name, '-out', name + '.p12', '-passout', 'env:PKI_PASSWORD')
    for ca in ('ca', 'wrong-ca'):
        (folder / (ca + '.key')).unlink()
    # Disposable container users need access to these synthetic, short-lived fixtures.
    for path in folder.iterdir():
        path.chmod(0o644)
    return folder
