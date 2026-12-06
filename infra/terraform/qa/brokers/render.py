"""Render review-only QA broker objects offline from nonsecret references."""
import argparse
import ipaddress
import json
from pathlib import Path
import re

HERE = Path(__file__).resolve().parent
NS = 'uio-qa-messaging'
IMAGES = {
    'kafka': 'apache/kafka:4.1.2@sha256:5cc2a2fd93fa2687b44015eee04fb2c3edd9e526bd64bf8bec5ff1e268772e0e',
    'rabbitmq': 'rabbitmq:4.2.1-management-alpine@sha256:f1f1ec0bb9b5cb55335a433c00e2f4804bdf90f513e53260ce47b82d2165de24',
}
TOPIC = 'uio.qa.studies.StudyCreated.v1'
GROUP = 'uio.qa.study-registration.v1'
QUEUE = 'uio.qa.n8n.study-registration.v1'
EXCHANGE = 'uio.qa.work.v1'
KAFKA_FILES = {'keystoreBase64': 'keystore.p12.b64', 'truststoreBase64': 'truststore.p12.b64',
               'storeProperties': 'store.properties', 'clientProperties': 'client.properties'}
RABBIT_FILES = {'caCert': 'ca.crt', 'tlsCert': 'tls.crt', 'tlsKey': 'tls.key', 'peerCa': 'peer-ca.crt',
                'peerCert': 'peer.crt', 'peerKey': 'peer.key', 'cookie': 'cookie', 'users': 'users.json'}


def obj(kind, name, spec=None, **extra):
    versions = {'StatefulSet': 'apps/v1', 'PodDisruptionBudget': 'policy/v1',
                'NetworkPolicy': 'networking.k8s.io/v1', 'SecretProviderClass': 'secrets-store.csi.x-k8s.io/v1'}
    result = dict(apiVersion=versions.get(kind, 'v1'), kind=kind, metadata=dict(name=name, namespace=NS))
    if spec is not None:
        result['spec'] = spec
    return dict(result, **extra)


def host(broker, index):
    service = 'kafka' if broker == 'kafka' else 'rabbitmq-members'
    return f'{broker}-{index}-0.{service}.{NS}.svc.cluster.local'


def validate(c):
    if set(c) != {'account', 'network_cidr', 'cluster_id', 'members', 'automation_host', 'automation_cidrs', 'nlb_security_group', 'subnets'}:
        raise ValueError('Unexpected or missing broker reference fields')
    if not re.fullmatch(r'\d{12}', c['account']) or not re.fullmatch(r'[A-Za-z0-9_-]{22}', c['cluster_id']):
        raise ValueError('Invalid account or stable KRaft cluster ID')
    if not re.fullmatch(r'[a-z0-9-]+[a-z0-9.-]*\.qa\.internal', c['automation_host']):
        raise ValueError('Require the approved ECS-resolvable private hostname')
    if len(c['subnets']) != 3 or len(set(c['subnets'])) != 3 or not all(re.fullmatch(r'subnet-[a-f0-9]+', x) for x in c['subnets']):
        raise ValueError('Require three distinct private subnet IDs')
    if not re.fullmatch(r'sg-[a-f0-9]+', c['nlb_security_group']):
        raise ValueError('Require a reviewed NLB frontend security group')
    if len(c['automation_cidrs']) != 3 or len(set(c['automation_cidrs'])) != 3:
        raise ValueError('Require three automation subnet CIDRs')
    if not re.fullmatch(r'10\.[0-9]+\.0\.0/16', c['network_cidr']):
        raise ValueError('Require the reviewed QA private network')
    subnets = list(ipaddress.ip_network(c['network_cidr']).subnets(new_prefix=20))
    if set(c['automation_cidrs']) != {str(x) for x in subnets[12:15]}:
        raise ValueError('Automation source ranges must exclude EKS worker/pod subnets')
    for cidr in c['automation_cidrs']:
        net = ipaddress.ip_network(cidr)
        if net.version != 4 or not net.is_private or net.prefixlen < 20:
            raise ValueError('Require bounded private subnet CIDRs')
    expected = {f'{b}-{i}' for b in IMAGES for i in range(3)}
    if set(c['members']) != expected:
        raise ValueError('Require exactly three members per broker')
    for name, member in c['members'].items():
        if set(member) != {'zone', 'secret_arn', 'role_arn'} or not re.fullmatch('us-east-1[a-c]', member['zone']):
            raise ValueError('Member inputs are references in the three planned QA zones')
        prefix = f"arn:aws:secretsmanager:us-east-1:{c['account']}:secret:uio/qa/{name}-"
        if not re.fullmatch(re.escape(prefix) + r'[A-Za-z0-9-]+', member['secret_arn']):
            raise ValueError('Crossed broker owner secret reference')
        if not re.fullmatch(f"arn:aws:iam::{c['account']}:role/[A-Za-z0-9/+=,.@_-]+", member['role_arn']):
            raise ValueError('Invalid broker role reference')
    if len({m['role_arn'] for m in c['members'].values()}) != 6:
        raise ValueError('Each member requires a distinct scoped role')
    for b in IMAGES:
        if len({c['members'][f'{b}-{i}']['zone'] for i in range(3)}) != 3:
            raise ValueError('Broker members must occupy three zones')


def kafka_config(index, hostname=host):
    principals = ';'.join(f'User:uio-qa-kafka-{i}' for i in range(3))
    return f'''process.roles=broker,controller
node.id={index}
controller.quorum.voters={','.join(f'{i}@{hostname("kafka", i)}:9095' for i in range(3))}
listeners=CLIENT://:9093,BROKER://:9094,CONTROLLER://:9095
advertised.listeners=CLIENT://{hostname('kafka', index)}:9093,BROKER://{hostname('kafka', index)}:9094
listener.security.protocol.map=CLIENT:SSL,BROKER:SSL,CONTROLLER:SSL
inter.broker.listener.name=BROKER
controller.listener.names=CONTROLLER
ssl.client.auth=required
ssl.endpoint.identification.algorithm=https
ssl.enabled.protocols=TLSv1.2,TLSv1.3
ssl.keystore.type=PKCS12
ssl.truststore.type=PKCS12
ssl.keystore.location=/run/uio-broker/keystore.p12
ssl.truststore.location=/run/uio-broker/truststore.p12
config.providers=file
config.providers.file.class=org.apache.kafka.common.config.provider.FileConfigProvider
ssl.keystore.password=${{file:/run/uio-private/store.properties:password}}
ssl.key.password=${{file:/run/uio-private/store.properties:password}}
ssl.truststore.password=${{file:/run/uio-private/store.properties:password}}
ssl.principal.mapping.rules=RULE:^CN=(uio-qa-[a-z0-9-]+)$/$1/,DEFAULT
authorizer.class.name=org.apache.kafka.metadata.authorizer.StandardAuthorizer
super.users={principals}
allow.everyone.if.no.acl.found=false
auto.create.topics.enable=false
num.partitions=3
default.replication.factor=3
min.insync.replicas=2
offsets.topic.replication.factor=3
transaction.state.log.replication.factor=3
transaction.state.log.min.isr=2
unclean.leader.election.enable=false
log.dirs=/var/lib/kafka/data/logs
'''


def rabbit_config(hostname=host):
    return '''listeners.tcp = none
listeners.ssl.default = 5671
ssl_options.cacertfile = /run/uio-private/ca.crt
ssl_options.certfile = /run/uio-private/tls.crt
ssl_options.keyfile = /run/uio-private/tls.key
ssl_options.verify = verify_peer
ssl_options.fail_if_no_peer_cert = true
ssl_options.versions.1 = tlsv1.3
ssl_options.versions.2 = tlsv1.2
auth_mechanisms.1 = PLAIN
auth_mechanisms.2 = EXTERNAL
ssl_cert_login_from = common_name
cluster_formation.peer_discovery_backend = classic_config
''' + ''.join(f'cluster_formation.classic_config.nodes.{i+1} = rabbit@{hostname("rabbitmq", i)}\n' for i in range(3)) + '''cluster_partition_handling = pause_minority
quorum_queue.initial_cluster_size = 3
queue_leader_locator = balanced
vm_memory_high_watermark.absolute = 384MiB
disk_free_limit.absolute = 1GB
distribution.listener.port_range.min = 25672
distribution.listener.port_range.max = 25672
definitions.import_backend = local_filesystem
definitions.local.path = /run/uio-private/users.json
'''


def peer_config():
    options = '{cacertfile,"/run/uio-private/peer-ca.crt"},{certfile,"/run/uio-private/peer.crt"},{keyfile,"/run/uio-private/peer.key"},{verify,verify_peer}'
    # fail_if_no_peer_cert is a server-only SSL option; clients still verify peers.
    return '[{server,[' + options + ',{fail_if_no_peer_cert,true}]},{client,[' + options + ']}].\n'


def definitions():
    exact = r'^uio\.qa\.(work\.v1(\.failed)?|n8n\.study-registration\.v1(\.failed)?)$'
    return dict(vhosts=[dict(name='uio-qa')], permissions=[
        dict(user='uio-qa-studies', vhost='uio-qa', configure=exact, write=exact, read=exact),
        dict(user='uio-qa-n8n', vhost='uio-qa', configure='^$', write='^$', read=r'^uio\.qa\.n8n\.study-registration\.v1$')],
        exchanges=[dict(name=EXCHANGE+s, vhost='uio-qa', type='direct', durable=True, auto_delete=False, internal=False, arguments={}) for s in ('', '.failed')],
        queues=[dict(name=QUEUE+s, vhost='uio-qa', durable=True, auto_delete=False, arguments=(
            {'x-queue-type': 'quorum'} if s else {'x-queue-type': 'quorum', 'x-delivery-limit': 5,
                'x-dead-letter-exchange': EXCHANGE+'.failed', 'x-dead-letter-routing-key': 'study-registration.failed',
                'x-dead-letter-strategy': 'at-least-once', 'x-overflow': 'reject-publish'})) for s in ('', '.failed')],
        bindings=[dict(source=EXCHANGE+s, vhost='uio-qa', destination=QUEUE+s, destination_type='queue',
            routing_key='study-registration.failed' if s else 'n8n.study-registration.v1', arguments={}) for s in ('', '.failed')])


def render(c):
    validate(c)
    ns = obj('Namespace', NS)
    ns['metadata'] = dict(name=NS, labels={'pod-security.kubernetes.io/enforce': 'restricted'})
    out = [ns, dict(apiVersion='storage.k8s.io/v1', kind='StorageClass', metadata=dict(name='uio-qa-broker'),
        provisioner='ebs.csi.aws.com', volumeBindingMode='WaitForFirstConsumer', reclaimPolicy='Retain', parameters=dict(type='gp3', encrypted='true')),
        obj('ConfigMap', 'rabbitmq-bootstrap', data={'definitions.json': json.dumps(definitions())})]
    for broker, image in IMAGES.items():
        ports = [9093, 9094, 9095] if broker == 'kafka' else [5671, 4369, 25672]
        service = broker if broker == 'kafka' else 'rabbitmq-members'
        out.append(obj('Service', service, dict(clusterIP='None', publishNotReadyAddresses=True,
            selector=dict(app=broker), ports=[dict(name='p'+str(p), port=p, targetPort=p) for p in ports])))
        out.append(obj('PodDisruptionBudget', broker, dict(minAvailable=2, selector=dict(matchLabels=dict(app=broker)))))
        for i in range(3):
            name, member = f'{broker}-{i}', c['members'][f'{broker}-{i}']
            files = KAFKA_FILES if broker == 'kafka' else RABBIT_FILES
            out.append(obj('ServiceAccount', name, automountServiceAccountToken=False))
            out.append(obj('SecretProviderClass', name, dict(provider='aws', parameters=dict(region='us-east-1', usePodIdentity='true',
                objects=json.dumps([dict(objectName=member['secret_arn'], objectType='secretsmanager',
                    jmesPath=[dict(path=k, objectAlias=v, filePermission='0440') for k, v in files.items()])])))))
            data = {'start.sh': (HERE / f'{broker}-start.sh').read_text(), 'bootstrap.sh': (HERE / f'{broker}-bootstrap.sh').read_text()}
            if broker == 'kafka':
                data['prepare.sh'] = (HERE / 'kafka-prepare.sh').read_text()
                data['server.properties'] = kafka_config(i)
                env = [dict(name='CLUSTER_ID', value=c['cluster_id']), dict(name='NODE_ID', value=str(i)), dict(name='KAFKA_HEAP_OPTS', value='-Xms256m -Xmx384m')]
                command, uid, mount = ['/bin/bash', '/etc/uio/start.sh'], 1000, '/var/lib/kafka/data'
                probe = ['/bin/bash', '-ec', f'/opt/kafka/bin/kafka-broker-api-versions.sh --bootstrap-server {host(broker,i)}:9093 --command-config /run/uio-private/client.properties >/dev/null 2>&1']
            else:
                data.update({'rabbitmq.conf': rabbit_config(), 'inter-node.config': peer_config(), 'enabled_plugins': '[rabbitmq_auth_mechanism_ssl].\n'})
                args = '-proto_dist inet_tls -ssl_dist_optfile /etc/uio/inter-node.config'
                env = [dict(name=k, value=v) for k, v in {
                    'RABBITMQ_NODENAME': 'rabbit@'+host(broker,i), 'RABBITMQ_USE_LONGNAME': 'true',
                    'RABBITMQ_CONFIG_FILE': '/etc/uio/rabbitmq.conf', 'RABBITMQ_ENABLED_PLUGINS_FILE': '/etc/uio/enabled_plugins',
                    'RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS': args+' +S 2:2', 'RABBITMQ_CTL_ERL_ARGS': args}.items()]
                command, uid, mount = ['/bin/sh', '/etc/uio/start.sh'], 100, '/var/lib/rabbitmq'
                probe = ['rabbitmq-diagnostics', '-q', 'check_running']
            out.append(obj('ConfigMap', name, data=data))
            out.append(obj('PersistentVolumeClaim', name, dict(storageClassName='uio-qa-broker', accessModes=['ReadWriteOnce'], resources=dict(requests=dict(storage='20Gi')))))
            labels = dict(app=broker, member=name)
            container = dict(name=broker, image=image, command=command, env=env,
                securityContext=dict(allowPrivilegeEscalation=False, readOnlyRootFilesystem=True, capabilities=dict(drop=['ALL'])),
                resources=dict(requests=dict(cpu='250m', memory='512Mi' if broker == 'kafka' else '640Mi'), limits=dict(memory='768Mi')),
                ports=[dict(containerPort=p) for p in ports],
                readinessProbe=dict(exec=dict(command=probe), initialDelaySeconds=20, periodSeconds=15, timeoutSeconds=12, failureThreshold=4),
                volumeMounts=[dict(name='config', mountPath='/etc/uio', readOnly=True), dict(name='private', mountPath='/run/uio-private', readOnly=True),
                    dict(name='runtime', mountPath='/run/uio-broker'), dict(name='tmp', mountPath='/tmp'), dict(name='data', mountPath=mount)])
            if broker == 'rabbitmq':
                container['volumeMounts'].append(dict(name='bootstrap', mountPath='/etc/uio-bootstrap', readOnly=True))
            volumes = [dict(name='config', configMap=dict(name=name)), dict(name='private', csi=dict(driver='secrets-store.csi.k8s.io', readOnly=True, volumeAttributes=dict(secretProviderClass=name))),
                dict(name='data', persistentVolumeClaim=dict(claimName=name)), dict(name='runtime', emptyDir=dict(medium='Memory', sizeLimit='8Mi')),
                dict(name='tmp', emptyDir=dict(medium='Memory', sizeLimit='32Mi'))]
            if broker == 'rabbitmq':
                volumes.append(dict(name='bootstrap', configMap=dict(name='rabbitmq-bootstrap')))
            out.append(obj('StatefulSet', name, dict(replicas=1, serviceName=service, podManagementPolicy='Parallel', updateStrategy=dict(type='OnDelete'), selector=dict(matchLabels=labels),
                template=dict(metadata=dict(labels=labels), spec=dict(serviceAccountName=name, automountServiceAccountToken=False,
                    securityContext=dict(runAsNonRoot=True, runAsUser=uid, runAsGroup=101 if broker == 'rabbitmq' else uid, fsGroup=101 if broker == 'rabbitmq' else uid, seccompProfile=dict(type='RuntimeDefault')),
                    nodeSelector={'uio.example/service': 'platform', 'topology.kubernetes.io/zone': member['zone']}, terminationGracePeriodSeconds=180, containers=[container],
                    volumes=volumes)))))
    out.append(obj('Service', 'rabbitmq', dict(selector=dict(app='rabbitmq'), ports=[dict(name='amqps', port=5671, targetPort=5671)])))
    nlb = obj('Service', 'rabbitmq-ecs', dict(type='LoadBalancer', loadBalancerClass='service.k8s.aws/nlb', allocateLoadBalancerNodePorts=False,
        selector=dict(app='rabbitmq'), ports=[dict(name='amqps', port=5671, targetPort=5671, protocol='TCP')]))
    nlb['metadata']['annotations'] = {'service.beta.kubernetes.io/aws-load-balancer-'+k: v for k, v in {
        'scheme': 'internal', 'nlb-target-type': 'ip', 'subnets': ','.join(c['subnets']), 'security-groups': c['nlb_security_group'],
        'manage-backend-security-group-rules': 'false', 'target-group-attributes': 'preserve_client_ip.enabled=true',
        'attributes': 'load_balancing.cross_zone.enabled=true', 'healthcheck-protocol': 'TCP', 'healthcheck-port': '5671'}.items()}
    out.append(nlb)
    dns = dict(to=[dict(namespaceSelector={'matchLabels': {'kubernetes.io/metadata.name': 'kube-system'}}, podSelector={'matchLabels': {'k8s-app': 'kube-dns'}})], ports=[dict(protocol=p, port=53) for p in ('UDP','TCP')])
    out.append(obj('NetworkPolicy', 'default-deny', dict(podSelector={}, policyTypes=['Ingress','Egress'])))
    for broker, ports in [('kafka',[9093,9094,9095]),('rabbitmq',[5671,4369,25672])]:
        peers = dict(podSelector=dict(matchLabels=dict(app=broker)))
        studies = dict(namespaceSelector={'matchLabels': {'kubernetes.io/metadata.name': 'uio-qa'}}, podSelector=dict(matchLabels=dict(app='studies')))
        ingress = [{'from':[peers], 'ports':[dict(protocol='TCP',port=p) for p in ports]}, {'from':[studies], 'ports':[dict(protocol='TCP',port=ports[0])]}]
        if broker == 'rabbitmq':
            ingress.append({'from':[dict(ipBlock=dict(cidr=x)) for x in c['automation_cidrs']], 'ports':[dict(protocol='TCP',port=5671)]})
        out.append(obj('NetworkPolicy', broker, dict(podSelector=dict(matchLabels=dict(app=broker)), policyTypes=['Ingress','Egress'], ingress=ingress,
            egress=[dns, dict(to=[peers], ports=[dict(protocol='TCP',port=p) for p in ports])])) )
    return dict(apiVersion='v1', kind='List', items=out)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--references', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    result = render(json.loads(args.references.read_text()))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, indent=2)+'\n')
    print(f'Rendered {len(result["items"])} nonsecret objects; no cluster contacted')


if __name__ == '__main__':
    main()
