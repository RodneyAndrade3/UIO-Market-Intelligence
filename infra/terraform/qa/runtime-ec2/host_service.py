"""Launch one owner image from a pinned private bundle. Never log private values."""
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time
from urllib.parse import parse_qs, urlsplit

FILES = {'application': 'application.yaml', 'tlsCert': 'tls.crt', 'tlsKey': 'tls.key',
         'caCert': 'ca.crt', 'rdsCa': 'rds-ca.crt'}
TLS = '/run/uio-tls/'


def require(condition):
    if not condition:
        raise ValueError('Private EC2 QA bundle does not match its approved owner contract.')


def command(args, **kwargs):
    return subprocess.run(args, check=True, capture_output=True, **kwargs).stdout


def aws(config, *args):
    # Only the host uses its owner instance role; credentials never reach the container.
    return command(['aws', *args, '--region', config['region'], '--no-cli-pager',
                    '--cli-connect-timeout', '6', '--cli-read-timeout', '15'])


def validate_bundle(bundle, config):
    require(config['owner'] in ('accounts-access', 'studies'))
    require(set(bundle) == set(FILES) and len(json.dumps(bundle).encode()) <= 65536)
    require(all(isinstance(v, str) and bool(v.strip()) for v in bundle.values()))
    app = json.loads(bundle['application'])
    require(isinstance(app, dict))
    require(set(app) == {'spring', 'server', 'uio', 'MESSAGING_PROFILE'})
    uio = app.get('uio', {})
    require(set(uio) == {'environment', 'qa-stage', 'delivery',
                        *(['auth', 'studies'] if config['owner'] == 'accounts-access' else ['grpc'])})
    require(uio.get('environment') == 'qa' and uio.get('qa-stage') == 'partial')
    require(uio.get('delivery') == {'enabled': False})
    require(app.get('MESSAGING_PROFILE') == 'qa-partial')
    require(not any(k.startswith(('KAFKA_', 'RABBITMQ_', 'UIO_N8N_')) for k in app))
    require(not app.get('UIO_NOTIFICATION_CALLBACK_SECRET'))
    require(not any(k.startswith(('spring.config.', 'spring.profiles.')) for k in app))
    spring = app.get('spring', {})
    require(set(spring) == {'application', 'datasource'})
    require(set(spring.get('application', {})) == {'name'})
    require('config' not in spring and 'profiles' not in spring)
    require(spring.get('application', {}).get('name') == config['owner'])
    db = spring.get('datasource', {})
    require(set(db) == {'url', 'username', 'password'})
    require(isinstance(db.get('url'), str) and db['url'].startswith('jdbc:postgresql://'))
    # The one named placeholder lets the owner approve a bundle before RDS has a DNS name.
    # Spring resolves this nonsecret host from the explicitly supplied container environment.
    url = urlsplit(db['url'].replace('${UIO_DB_HOST}', config['db_host'])[5:])
    query = parse_qs(url.query)
    db_name = 'accounts_db' if config['owner'] == 'accounts-access' else 'studies_db'
    require(url.hostname == config['db_host'] and url.port in (None, 5432)
            and url.path == '/' + db_name and not url.username and not url.password and not url.fragment)
    require(query == {'sslmode': ['verify-full'], 'sslrootcert': [TLS + 'rds-ca.crt']})
    require(isinstance(db.get('username'), str) and bool(db['username'].strip())
            and db['username'].lower() not in ('uio_admin', 'postgres', 'rdsadmin'))
    require(isinstance(db.get('password'), str) and bool(db['password'].strip()))
    require(app.get('server', {}).get('port', 8080) == 8080)
    require(set(app['server']) <= {'port', 'ssl'})
    # Do not accept a second representation that can override the validated properties.
    require(not any('.' in k or k.isupper() for k in app if k != 'MESSAGING_PROFILE'))
    grpc = uio.get('studies' if config['owner'] == 'accounts-access' else 'grpc', {})
    require(set(grpc) == {'certificate', 'private-key', 'trust-certificate', 'port',
                         *(['host'] if config['owner'] == 'accounts-access' else [])})
    require(grpc.get('certificate') == TLS + 'tls.crt'
            and grpc.get('private-key') == TLS + 'tls.key'
            and grpc.get('trust-certificate') == TLS + 'ca.crt')
    require(grpc.get('port') == 9091)
    if config['owner'] == 'accounts-access':
        require(grpc.get('host') == config['studies_hostname'])
        ssl = app.get('server', {}).get('ssl', {})
        require(set(ssl) == {'enabled', 'certificate', 'certificate-private-key'})
        require(ssl.get('enabled') is True and ssl.get('certificate') == TLS + 'tls.crt'
                and ssl.get('certificate-private-key') == TLS + 'tls.key')
        auth = uio.get('auth', {})
        require(set(auth) == {'issuer', 'jwks-uri', 'audience', 'user-uri', 'publishable-key'})
        require(all(auth.get(k.replace('_', '-')) == v for k, v in config['auth'].items()))
        require(isinstance(auth.get('publishable-key'), str) and bool(auth['publishable-key'].strip()))
    else:
        require('ssl' not in app['server'] or app['server']['ssl'] == {'enabled': False})
    return app


def materialize(bundle, folder):
    # /run is volatile; the private document and PEM keys never touch the root disk.
    os.chown(folder, 0, 10001)
    os.chmod(folder, 0o750)
    for field, filename in FILES.items():
        path = folder / filename
        path.write_text(bundle[field], encoding='utf-8')
        os.chown(path, 0, 10001)
        os.chmod(path, 0o440)


def verify_certificates(folder, config):
    cert, key, ca = [str(folder / name) for name in ('tls.crt', 'tls.key', 'ca.crt')]
    command(['openssl', 'verify', '-CAfile', ca, '-verify_hostname', config['hostname'],
             '-purpose', 'sslserver', cert])
    command(['openssl', 'x509', '-in', cert, '-noout', '-checkend', '3600'])
    certificate_key = command(['openssl', 'x509', '-in', cert, '-pubkey', '-noout'])
    require(certificate_key == command(['openssl', 'pkey', '-in', key, '-pubout']))
    if config['owner'] == 'accounts-access':
        command(['openssl', 'verify', '-CAfile', ca, '-purpose', 'sslclient', cert])
        names = command(['openssl', 'x509', '-in', cert, '-noout', '-ext', 'subjectAltName']).decode()
        require(bool(re.search(r'URI:spiffe://uio/ms-01(?:\s|,|$)', names)))


def docker_command(config, folder):
    args = ['docker', 'run', '--name', 'uio-qa', '--pull=never', '--read-only', '--user', '10001:10001',
            '--cap-drop=ALL', '--security-opt=no-new-privileges', '--memory=1536m', '--cpus=1.5',
            # Netty/JVM native libraries may be extracted and loaded from /tmp.
            '--pids-limit=256', '--tmpfs', '/tmp:rw,nosuid,nodev,size=256m,uid=10001,gid=10001',
            '--mount', f'type=bind,src={folder},dst=/run/uio-tls,readonly',
            '--log-driver=awslogs', '--log-opt', 'awslogs-region=' + config['region'],
            '--log-opt', 'awslogs-group=' + config['log_group'],
            '--log-opt', 'awslogs-stream=' + os.uname().nodename,
            '--log-opt', 'awslogs-create-group=false', '--log-opt', 'mode=non-blocking',
            '--log-opt', 'max-buffer-size=4m',
            '--health-interval=15s', '--health-timeout=5s', '--health-retries=3', '--health-start-period=180s']
    environment = dict(UIO_ENVIRONMENT='qa', UIO_QA_STAGE='partial', UIO_DELIVERY_ENABLED='false',
                       MESSAGING_PROFILE='qa-partial', AWS_EC2_METADATA_DISABLED='true',
                       UIO_DB_HOST=config['db_host'],
                       SPRING_CONFIG_ADDITIONAL_LOCATION='file:' + TLS + 'application.yaml',
                       SERVICE_CERTIFICATE=TLS + 'tls.crt', SERVICE_PRIVATE_KEY=TLS + 'tls.key',
                       SERVICE_TRUST_CERTIFICATE=TLS + 'ca.crt')
    for key, value in environment.items():
        args.extend(['--env', key + '=' + value])
    if config['owner'] == 'accounts-access':
        args.extend(['--publish', '8080:8080'])
        health = (f'curl --fail --silent --cacert {TLS}ca.crt --resolve '
                  f'{config["hostname"]}:8080:127.0.0.1 https://{config["hostname"]}:8080/actuator/health/liveness')
    else:
        args.extend(['--publish', '9091:9091', '--publish', '127.0.0.1:8080:8080'])
        health = 'curl --fail --silent http://127.0.0.1:8080/actuator/health/liveness'
    args.extend(['--health-cmd', health, config['image']])
    return args


def supervise(args):
    # Docker marks unhealthy containers but does not restart them for that reason.
    # Exit on failed liveness so systemd restarts from the pinned bundle/image.
    process = subprocess.Popen(args, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        while process.poll() is None:
            time.sleep(10)
            if process.poll() is not None:
                break
            status = command(['docker', 'inspect', '--format', '{{.State.Health.Status}}', 'uio-qa']).strip()
            if status == b'unhealthy':
                command(['docker', 'stop', '--time', '30', 'uio-qa'])
                raise ValueError('Application liveness failed.')
        require(process.returncode == 0)
    finally:
        if process.poll() is None:
            process.terminate()
            process.wait(timeout=40)


def main():
    config = json.loads(Path('/opt/uio-qa/config.json').read_text())
    # IMDSv2/hop-limit=1 plus an explicit container-network block isolate the host role.
    rule = ['DOCKER-USER', '-d', '169.254.169.254/32', '-j', 'REJECT']
    if subprocess.run(['iptables', '-C', *rule], capture_output=True).returncode:
        command(['iptables', '-I', *rule])
    reply = json.loads(aws(config, 'secretsmanager', 'get-secret-value', '--secret-id', config['secret_arn'],
                           '--version-id', config['secret_version'], '--output', 'json'))
    require(reply.get('ARN') == config['secret_arn'] and reply.get('VersionId') == config['secret_version'])
    bundle = json.loads(reply['SecretString'])
    validate_bundle(bundle, config)
    with tempfile.TemporaryDirectory(prefix='tls-', dir='/run/uio-qa') as directory:
        folder = Path(directory)
        materialize(bundle, folder)
        verify_certificates(folder, config)
        with tempfile.TemporaryDirectory(prefix='registry-', dir='/run/uio-qa') as registry:
            token = aws(config, 'ecr', 'get-login-password')
            command(['docker', '--config', registry, 'login', '--username', 'AWS', '--password-stdin',
                     config['image'].split('/')[0]], input=token)
            command(['docker', '--config', registry, 'pull', config['image']])
        supervise(docker_command(config, folder))


if __name__ == '__main__':
    try:
        main()
    except (ValueError, TypeError, KeyError, AttributeError, OSError, subprocess.SubprocessError):
        raise SystemExit('EC2 QA application startup/liveness failed; review the protected owner configuration.') from None
