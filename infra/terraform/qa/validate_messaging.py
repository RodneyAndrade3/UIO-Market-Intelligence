"""Validate private MS-02 QA bundle serialization/references offline; never print values."""
import argparse
import base64
import binascii
import json
from pathlib import Path
import re
from urllib.parse import parse_qs, urlsplit

FILES = json.loads((Path(__file__).parents[1] / 'modules/application-placement/messaging-files.json').read_text())


def require(condition, field):
    if not condition:
        raise ValueError('Invalid QA messaging field: ' + field)


def validate(bundle, contract=None):
    require(len(json.dumps(bundle).encode('utf-8')) <= 65536, 'owner bundle size')
    # JSON is a strict YAML subset accepted by Spring's application.yaml loader.
    # Requiring this representation avoids evaluating YAML tags or interpolating secrets.
    application = bundle.get('application')
    require(isinstance(application, str), 'application')
    try:
        config = json.loads(application)
    except (ValueError, TypeError):
        raise ValueError('Invalid QA messaging field: application JSON/YAML subset') from None
    require(isinstance(config, dict), 'application')
    uio = config.get('uio', {})
    require(isinstance(uio, dict) and uio.get('environment') == 'qa', 'uio.environment')
    stage = uio.get('qa-stage', 'full')
    require(stage in ('partial', 'full'), 'uio.qa-stage')
    if contract is not None:
        require(contract.get('qa_stage', 'full') == stage, 'rendered QA stage')
    if stage == 'partial':
        require(uio.get('delivery', {}).get('enabled') is False, 'uio.delivery.enabled')
        require(config.get('MESSAGING_PROFILE') == 'qa-partial', 'MESSAGING_PROFILE')
        require(not any(key.startswith(('KAFKA_', 'RABBITMQ_')) for key in config), 'unexpected broker settings')
        require(set(bundle) == {'application', 'tlsCert', 'tlsKey', 'caCert', 'rdsCa'}, 'owner bundle fields')
        for field in ('tlsCert', 'tlsKey', 'caCert', 'rdsCa'):
            require(isinstance(bundle.get(field), str) and bool(bundle[field].strip()), field)
        database = config.get('spring', {}).get('datasource', {})
        url = database.get('url', '')
        require(url.startswith('jdbc:postgresql://'), 'PostgreSQL URL')
        query = parse_qs(urlsplit(url[5:]).query)
        require(query.get('sslmode') == ['verify-full'] and query.get('sslrootcert') == ['/run/uio-tls/rds-ca.crt']
                and not any(key in query for key in ('ssl', 'sslfactory', 'sslhostnameverifier')), 'PostgreSQL verified TLS')
        for field in ('username', 'password'):
            require(isinstance(database.get(field), str) and bool(database[field].strip()), 'PostgreSQL '+field)
        if contract is not None:
            require(contract.get('studies_environment') == {'UIO_QA_STAGE': 'partial', 'UIO_DELIVERY_ENABLED': 'false',
                    'MESSAGING_PROFILE': 'qa-partial'}, 'partial rendered references')
        return {'owner': 'studies', 'stage': 'partial', 'stores': 0, 'delivery': 'deferred'}
    require(uio.get('delivery', {}).get('enabled') is True, 'uio.delivery.enabled')
    require(config.get('MESSAGING_PROFILE') == 'mtls', 'MESSAGING_PROFILE')
    require(config.get('KAFKA_REPLICATION_FACTOR') == 3, 'KAFKA_REPLICATION_FACTOR')
    require(config.get('KAFKA_MIN_INSYNC_REPLICAS') == 2, 'KAFKA_MIN_INSYNC_REPLICAS')
    endpoints = config.get('KAFKA_BOOTSTRAP_SERVERS', '').split(',')
    require(len(endpoints) == 3 and len(set(endpoints)) == 3 and all(re.fullmatch(
        r'[a-z0-9-]+\.[a-z0-9.-]+\.uio-qa-messaging\.svc\.cluster\.local:9093', value) for value in endpoints),
        'KAFKA_BOOTSTRAP_SERVERS')
    require(bool(re.fullmatch(r'[a-z0-9-]+\.uio-qa-messaging\.svc\.cluster\.local',
                             config.get('RABBITMQ_HOST', ''))), 'RABBITMQ_HOST')
    require(str(config.get('RABBITMQ_PORT')) == '5671', 'RABBITMQ_PORT')
    require(config.get('RABBITMQ_VHOST') == 'uio-qa', 'RABBITMQ_VHOST')
    require(config.get('RABBITMQ_USER') == 'uio-qa-studies', 'RABBITMQ_USER')
    for field in ['RABBITMQ_PASSWORD', *(entry['password'] for entry in FILES.values())]:
        require(isinstance(config.get(field), str) and bool(config[field].strip()), field)
    for field in ('tlsCert', 'tlsKey', 'caCert', 'rdsCa'):
        require(isinstance(bundle.get(field), str) and bool(bundle[field].strip()), field)
    for field, entry in FILES.items():
        require(config.get(entry['property']) == '/run/uio-messaging/' + entry['file'], entry['property'])
        require(isinstance(bundle.get(field), str), field)
        try:
            value = base64.b64decode(bundle[field], validate=True)
        except (ValueError, binascii.Error):
            raise ValueError('Invalid QA messaging field: ' + field) from None
        require(0 < len(value) <= 65536 and value[:1] == b'\x30', field)
    # Do not silently accept values for another owner or an unmounted alternate identity.
    require(set(bundle) == {'application', 'tlsCert', 'tlsKey', 'caCert', 'rdsCa', *FILES}, 'owner bundle fields')
    if contract is not None:
        expected = contract.get('studies_environment', {})
        require(bool(expected), 'rendered studies_environment')
        for field, value in expected.items():
            actual = (str(uio['delivery']['enabled']).lower() if field == 'UIO_DELIVERY_ENABLED' else
                      stage if field == 'UIO_QA_STAGE' else str(config.get(field, '')))
            require(actual == value, 'rendered reference ' + field)
    return {'owner': 'studies', 'stores': len(FILES), 'replication': 3, 'minIsr': 2}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('bundle', type=Path, help='Private owner JSON bundle; never a Terraform variable')
    parser.add_argument('--contract', type=Path, required=True, help='Private messaging_contract JSON exported from the reviewed configuration')
    args = parser.parse_args()
    try:
        validate(json.loads(args.bundle.read_text(encoding='utf-8')), json.loads(args.contract.read_text(encoding='utf-8')))
    except (OSError, ValueError, TypeError, AttributeError):
        raise SystemExit('QA messaging bundle validation failed; inspect the private contract locally.') from None
    print('QA MS-02 messaging bundle serialization and references validated; live TLS remains a release gate.')


if __name__ == '__main__':
    main()
