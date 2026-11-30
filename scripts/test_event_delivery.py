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
from study_tls import generate

ROOT = Path(__file__).resolve().parents[1]


def main():
    scratch = ROOT / '.local'
    scratch.mkdir(exist_ok=True)
    folder = Path(tempfile.mkdtemp(prefix='delivery-', dir=scratch))
    tls = generate(folder / 'tls')
    suffix = uuid.uuid4().hex[:12]
    password = secrets.token_urlsafe(32)
    env = {**os.environ, 'POSTGRES_PASSWORD': password, 'RABBITMQ_DEFAULT_PASS': password,
           'TEST_DB_USER': 'test_owner', 'TEST_DB_PASSWORD': password,
           'DELIVERY_RABBIT_USER': 'test_owner', 'DELIVERY_RABBIT_PASSWORD': password,
           'DELIVERY_TLS_DIR': str(tls), 'DELIVERY_LOG_DIR': str(folder)}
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
        kafka = start('kafka', ['-p', f'127.0.0.1:{kafka_port}:9092',
            '-e', 'KAFKA_NODE_ID=1', '-e', 'KAFKA_PROCESS_ROLES=broker,controller',
            '-e', 'KAFKA_LISTENERS=HOST://:9092,INTERNAL://:29092,CONTROLLER://:9093',
            '-e', f'KAFKA_ADVERTISED_LISTENERS=HOST://127.0.0.1:{kafka_port},INTERNAL://localhost:29092',
            '-e', 'KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=HOST:PLAINTEXT,INTERNAL:PLAINTEXT,CONTROLLER:PLAINTEXT',
            '-e', 'KAFKA_INTER_BROKER_LISTENER_NAME=INTERNAL', '-e', 'KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER',
            '-e', 'KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093',
            '-e', 'KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1', '-e', 'KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0',
            '-e', 'KAFKA_AUTO_CREATE_TOPICS_ENABLE=false', '-e', 'KAFKA_HEAP_OPTS=-Xms256m -Xmx512m'],
            'apache/kafka:4.1.2')
        rabbit_host_port = port()
        rabbit = start('rabbit', ['--hostname', 'delivery-rabbit', '-p', f'127.0.0.1:{rabbit_host_port}:5672',
            '-e', 'RABBITMQ_DEFAULT_USER=test_owner', '-e', 'RABBITMQ_DEFAULT_PASS',
            '-e', 'RABBITMQ_DEFAULT_VHOST=uio-test'], 'rabbitmq:4.2.1-management-alpine')
        wait(pg, ['pg_isready', '-h', '127.0.0.1', '-U', 'test_owner'])
        wait(kafka, ['/opt/kafka/bin/kafka-topics.sh', '--bootstrap-server', 'localhost:29092', '--list'])
        wait(rabbit, ['rabbitmq-diagnostics', '-q', 'ping'])
        pg_port = json.loads(run(['docker', 'inspect', pg], capture_output=True, text=True).stdout)[0][
            'NetworkSettings']['Ports']['5432/tcp'][0]['HostPort']
        rabbit_port = json.loads(run(['docker', 'inspect', rabbit], capture_output=True, text=True).stdout)[0][
            'NetworkSettings']['Ports']['5672/tcp'][0]['HostPort']
        database = 'uio_delivery_test_' + suffix
        run(['docker', 'exec', pg, 'createdb', '-U', 'test_owner', database], capture_output=True)
        env.update(DELIVERY_DB_URL=f'jdbc:postgresql://127.0.0.1:{pg_port}/{database}',
                   DELIVERY_KAFKA=f'127.0.0.1:{kafka_port}', DELIVERY_RABBIT_PORT=rabbit_port,
                   DELIVERY_KAFKA_CONTAINER=kafka, DELIVERY_RABBIT_CONTAINER=rabbit)
        executable = ROOT / 'services/studies' / ('gradlew.bat' if os.name == 'nt' else 'gradlew')
        run([str(executable), '--no-daemon', '--console=plain', '-PdeliveryIntegration', 'check', 'bootJar'],
            cwd=ROOT / 'services/studies')
    finally:
        for name in reversed(started):
            with (folder / (name + '.log')).open('w', encoding='utf-8') as log:
                subprocess.run(['docker', 'logs', name], stdout=log, stderr=subprocess.STDOUT, check=False)
            subprocess.run(['docker', 'rm', '-f', '-v', name], capture_output=True, check=False)


if __name__ == '__main__':
    main()
