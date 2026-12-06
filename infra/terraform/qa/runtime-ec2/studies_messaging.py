"""Opt-in EC2 launcher for MS-02 with Kafka and RabbitMQ delivery."""
import base64
import binascii
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

import partial_host_service as host


STORES = {
    'KAFKA_TLS_TRUSTSTORE': 'kafka-truststore.p12',
    'KAFKA_TLS_KEYSTORE': 'kafka-keystore.p12',
    'RABBITMQ_TLS_TRUSTSTORE': 'rabbitmq-truststore.p12',
    'RABBITMQ_TLS_KEYSTORE': 'rabbitmq-keystore.p12',
}
KAFKA = ','.join(f'kafka-{i}.messaging.qa.internal:9093' for i in range(3))
RABBIT = 'rabbitmq-0.messaging.qa.internal'


def prepare_bundle(bundle, config):
    host.require(config['owner'] == 'studies' and set(bundle) == {*host.FILES, 'broker'})
    host.require(len(json.dumps(bundle).encode('utf-8')) <= 65536)
    base = {name: bundle[name] for name in host.FILES}
    app = host.validate_bundle(base, config)
    broker = bundle['broker']
    host.require(set(broker) == {'rabbit_password', 'stores'} and set(broker['stores']) == set(STORES))
    rabbit_password = broker['rabbit_password']
    host.require(isinstance(rabbit_password, str) and bool(re.fullmatch(r'[A-Za-z0-9_-]{32,128}', rabbit_password)))
    app['uio']['qa-stage'] = 'full'
    app['uio']['delivery']['enabled'] = True
    app.update(MESSAGING_PROFILE='mtls', KAFKA_BOOTSTRAP_SERVERS=KAFKA, KAFKA_REPLICATION_FACTOR=3,
               KAFKA_MIN_INSYNC_REPLICAS=2, RABBITMQ_HOST=RABBIT, RABBITMQ_PORT=5671,
               RABBITMQ_USER='uio-qa-studies', RABBITMQ_PASSWORD=rabbit_password, RABBITMQ_VHOST='uio-qa')
    payloads = {}
    for name, filename in STORES.items():
        item = broker['stores'][name]
        host.require(set(item) == {'base64', 'password'} and isinstance(item['password'], str)
                     and bool(re.fullmatch(r'[A-Za-z0-9_-]{32,128}', item['password'])))
        raw = base64.b64decode(item['base64'], validate=True)
        host.require(0 < len(raw) <= 32768 and raw.startswith(b'\x30'))
        payloads[filename] = raw
        app[name] = host.TLS + filename
        app[name + '_PASSWORD'] = item['password']
    base['application'] = json.dumps(app)
    return base, payloads


def docker_command(config, folder):
    opt_in = {'UIO_QA_STAGE=partial': 'UIO_QA_STAGE=full',
              'UIO_DELIVERY_ENABLED=false': 'UIO_DELIVERY_ENABLED=true',
              'MESSAGING_PROFILE=qa-partial': 'MESSAGING_PROFILE=mtls'}
    return [opt_in.get(arg, arg) for arg in host.docker_command(config, folder)]


def main():
    config = json.loads(Path('/opt/uio-qa/config.json').read_text())
    host.require(config['owner'] == 'studies' and config['region'] == 'us-east-1')
    registry = config['image'].split('/', 1)[0]
    account = registry.split('.', 1)[0]
    host.require(bool(re.fullmatch(r'\d{12}\.dkr\.ecr\.us-east-1\.amazonaws\.com', registry))
                 and bool(re.fullmatch(re.escape(registry) + r'/uio/qa/studies@sha256:[0-9a-f]{64}', config['image']))
                 and config['secret_arn'].startswith(
                     f'arn:aws:secretsmanager:us-east-1:{account}:secret:uio/qa/studies-application-'))
    rule = ['DOCKER-USER', '-d', '169.254.169.254/32', '-j', 'REJECT']
    if subprocess.run(['iptables', '-C', *rule], capture_output=True).returncode:
        host.command(['iptables', '-I', *rule])
    reply = json.loads(host.aws(config, 'secretsmanager', 'get-secret-value', '--secret-id', config['secret_arn'],
                                '--version-id', config['secret_version'], '--output', 'json'))
    host.require(reply.get('ARN') == config['secret_arn'] and reply.get('VersionId') == config['secret_version'])
    base, stores = prepare_bundle(json.loads(reply['SecretString']), config)
    with tempfile.TemporaryDirectory(prefix='tls-', dir='/run/uio-qa') as directory:
        folder = Path(directory)
        host.materialize(base, folder)
        for filename, raw in stores.items():
            path = folder / filename
            path.write_bytes(raw)
            os.chown(path, 0, 10001)
            path.chmod(0o440)
        host.verify_certificates(folder, config)
        with tempfile.TemporaryDirectory(prefix='registry-', dir='/run/uio-qa') as docker_config:
            token = host.aws(config, 'ecr', 'get-login-password')
            host.command(['docker', '--config', docker_config, 'login', '--username', 'AWS', '--password-stdin',
                          registry], input=token)
            host.command(['docker', '--config', docker_config, 'pull', config['image']])
        host.supervise(docker_command(config, folder))


if __name__ == '__main__':
    try:
        main()
    except (ValueError, TypeError, KeyError, AttributeError, OSError, binascii.Error, subprocess.SubprocessError):
        raise SystemExit('MS-02 EC2 broker release failed; inspect the protected owner configuration.') from None
