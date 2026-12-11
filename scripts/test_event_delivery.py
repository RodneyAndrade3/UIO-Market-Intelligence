"""Exercise MS-02 delivery with disposable real PostgreSQL, Kafka and RabbitMQ."""
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
import uuid
import argparse
from study_tls import generate
from messaging_tls import generate as broker_pki
from ci_retry import run as retry_dependencies

ROOT = Path(__file__).resolve().parents[1]


def main(local_plaintext=False):
    scratch = ROOT / '.local'
    scratch.mkdir(exist_ok=True)
    folder = Path(tempfile.mkdtemp(prefix='delivery-', dir=scratch))
    tls = generate(folder / 'tls')
    suffix = uuid.uuid4().hex[:12]
    password = secrets.token_urlsafe(32)
    pki = broker_pki(folder / 'broker-pki', password)
    env = {**os.environ, 'POSTGRES_PASSWORD': password, 'RABBITMQ_DEFAULT_PASS': password,
           'TEST_DB_USER': 'test_owner', 'TEST_DB_PASSWORD': password,
           'DELIVERY_RABBIT_USER': 'test_owner', 'DELIVERY_RABBIT_PASSWORD': password,
           'DELIVERY_TLS_DIR': str(tls), 'DELIVERY_LOG_DIR': str(folder)}
    if not local_plaintext:
        env.update(MESSAGING_PROFILE='mtls', DELIVERY_MTLS='true',
                   KAFKA_TLS_TRUSTSTORE=str(pki / 'ca.p12'), KAFKA_TLS_TRUSTSTORE_PASSWORD=password,
                   KAFKA_TLS_KEYSTORE=str(pki / 'client.p12'), KAFKA_TLS_KEYSTORE_PASSWORD=password,
                   RABBITMQ_TLS_TRUSTSTORE=str(pki / 'ca.p12'), RABBITMQ_TLS_TRUSTSTORE_PASSWORD=password,
                   RABBITMQ_TLS_KEYSTORE=str(pki / 'client.p12'), RABBITMQ_TLS_KEYSTORE_PASSWORD=password,
                   DELIVERY_WRONG_TRUSTSTORE=str(pki / 'wrong-ca.p12'))
    else:
        env.update(MESSAGING_PROFILE='local-isolated', DELIVERY_MTLS='false')
    # One disposable node deliberately tests RF=1/min-ISR=1, never QA acceptance.
    env.update(KAFKA_REPLICATION_FACTOR='1', KAFKA_MIN_INSYNC_REPLICAS='1')
    started = []

    def run(command, **kwargs):
        return subprocess.run(command, env=env, check=True, **kwargs)

    def port():
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            return sock.getsockname()[1]

    def start(kind, arguments, image):
        name = f'uio-delivery-{kind}-{suffix}'
        run(['docker', 'run', '-d', '--name', name, *arguments, image], capture_output=True)
        started.append(name)
        return name

    def wait(name, command):
        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            try:
                if subprocess.run(['docker', 'exec', name, *command], capture_output=True, timeout=8).returncode == 0:
                    return
            except subprocess.TimeoutExpired:
                pass
            time.sleep(1)
        raise RuntimeError(f'Isolated {name} did not become ready')

    try:
        pg = start('postgres', ['-e', 'POSTGRES_PASSWORD', '-e', 'POSTGRES_USER=test_owner',
                               '-p', '127.0.0.1::5432'], 'postgres:17.7-alpine')
        kafka_port = port()
        protocol = 'PLAINTEXT' if local_plaintext else 'SSL'
        kafka_tls = [] if local_plaintext else ['-v', f'{pki}:/etc/test-pki:ro',
            '-e', 'KAFKA_SSL_KEYSTORE_LOCATION=/etc/test-pki/broker.p12',
            '-e', 'KAFKA_SSL_KEYSTORE_TYPE=PKCS12', '-e', 'KAFKA_SSL_KEYSTORE_PASSWORD',
            '-e', 'KAFKA_SSL_KEY_PASSWORD', '-e', 'KAFKA_SSL_TRUSTSTORE_LOCATION=/etc/test-pki/ca.p12',
            '-e', 'KAFKA_SSL_TRUSTSTORE_TYPE=PKCS12', '-e', 'KAFKA_SSL_TRUSTSTORE_PASSWORD',
            '-e', 'KAFKA_SSL_CLIENT_AUTH=required']
        env.update(KAFKA_SSL_KEYSTORE_PASSWORD=password, KAFKA_SSL_KEY_PASSWORD=password,
                   KAFKA_SSL_TRUSTSTORE_PASSWORD=password)
        kafka = start('kafka', [*kafka_tls, '-p', f'127.0.0.1:{kafka_port}:9092',
            '-e', 'KAFKA_NODE_ID=1', '-e', 'KAFKA_PROCESS_ROLES=broker,controller',
            '-e', 'KAFKA_LISTENERS=HOST://:9092,INTERNAL://:29092,CONTROLLER://:9093',
            '-e', f'KAFKA_ADVERTISED_LISTENERS=HOST://localhost:{kafka_port},INTERNAL://localhost:29092',
            '-e', f'KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=HOST:{protocol},INTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT',
            '-e', 'KAFKA_INTER_BROKER_LISTENER_NAME=INTERNAL', '-e', 'KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER',
            '-e', 'KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093',
            '-e', 'KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1', '-e', 'KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0',
            '-e', 'KAFKA_AUTO_CREATE_TOPICS_ENABLE=false', '-e', 'KAFKA_HEAP_OPTS=-Xms256m -Xmx512m'],
            'apache/kafka:4.1.2')
        rabbit_host_port = port()
        rabbit_tls = []
        rabbit_listener = 5672
        if not local_plaintext:
            rabbit_listener = 5671
            config = folder / 'rabbitmq.conf'
            config.write_text('listeners.tcp = none\nlisteners.ssl.default = 5671\n'
                              'ssl_options.cacertfile = /etc/test-pki/ca.crt\n'
                              'ssl_options.certfile = /etc/test-pki/broker.crt\n'
                              'ssl_options.keyfile = /etc/test-pki/broker.key\n'
                              'ssl_options.verify = verify_peer\nssl_options.fail_if_no_peer_cert = true\n', encoding='ascii')
            config.chmod(0o644)
            rabbit_tls = ['-v', f'{pki}:/etc/test-pki:ro', '-v', f'{config}:/etc/rabbitmq/rabbitmq.conf:ro']
        rabbit = start('rabbit', [*rabbit_tls, '--hostname', 'delivery-rabbit', '-p', f'127.0.0.1:{rabbit_host_port}:{rabbit_listener}',
            '-e', 'RABBITMQ_DEFAULT_USER=test_owner', '-e', 'RABBITMQ_DEFAULT_PASS',
            '-e', 'RABBITMQ_DEFAULT_VHOST=uio-test'], 'rabbitmq:4.2.1-management-alpine')
        wait(pg, ['pg_isready', '-h', '127.0.0.1', '-U', 'test_owner'])
        wait(kafka, ['/opt/kafka/bin/kafka-topics.sh', '--bootstrap-server', 'localhost:29092', '--list'])
        wait(rabbit, ['rabbitmq-diagnostics', '-q', 'ping'])
        pg_port = json.loads(run(['docker', 'inspect', pg], capture_output=True, text=True).stdout)[0][
            'NetworkSettings']['Ports']['5432/tcp'][0]['HostPort']
        rabbit_port = str(rabbit_host_port)
        database = 'uio_delivery_test_' + suffix
        run(['docker', 'exec', pg, 'createdb', '-U', 'test_owner', database], capture_output=True)
        env.update(DELIVERY_DB_URL=f'jdbc:postgresql://127.0.0.1:{pg_port}/{database}',
                   DELIVERY_KAFKA=f'localhost:{kafka_port}', DELIVERY_RABBIT_PORT=rabbit_port,
                   DELIVERY_KAFKA_CONTAINER=kafka, DELIVERY_RABBIT_CONTAINER=rabbit)
        executable = ROOT / 'services/studies' / ('gradlew.bat' if os.name == 'nt' else 'gradlew')
        retry_dependencies([str(executable), '--no-daemon', '--console=plain', '-PdeliveryIntegration', 'check', 'bootJar'],
                           cwd=ROOT / 'services/studies', env=env)
    finally:
        for name in reversed(started):
            with (folder / (name + '.log')).open('w', encoding='utf-8') as log:
                subprocess.run(['docker', 'logs', name], stdout=log, stderr=subprocess.STDOUT, check=False)
            subprocess.run(['docker', 'rm', '-f', '-v', name], capture_output=True, check=False)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--local-plaintext', action='store_true', help='Explicit isolated local transport regression')
    main(parser.parse_args().local_plaintext)
