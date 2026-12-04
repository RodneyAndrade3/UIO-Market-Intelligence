"""Real disposable Docker drill using the rendered broker configs and entrypoints.

Only randomly named resources created here are removed. No host port is published.
Keys, cookie and passwords are synthetic, expire in two days and stay ignored.
"""
import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import tempfile
import time
import uuid

import render
from cold_shutdown import stop_for_cold_copy

N8N = 'ghcr.io/n8n-io/n8n:2.49.8@sha256:9a83f64039070a846723cdf7d95b85db9ad1e6fadb38cad1ca12eceb04e04f33'


def verify():
    suffix = uuid.uuid4().hex[:12]
    network = 'uio-broker-test-'+suffix
    names = {f'{b}-{i}': f'uio-{b}-{i}-{suffix}' for b in render.IMAGES for i in range(3)}
    volumes, created = [], []
    password, cookie = secrets.token_urlsafe(24), secrets.token_hex(24)
    env = dict(os.environ, PKI_PASSWORD=password, PROBE_PASS=password)

    def docker(*args, check=True, **kwargs):
        result = subprocess.run(['docker', *args], env=env, text=True, capture_output=True, timeout=kwargs.pop('timeout',90), **kwargs)
        if check and result.returncode:
            # Never dump configs, TLS material or command-line input on failure.
            raise AssertionError('Docker fixture operation failed: '+args[0]+' '+result.stderr[-1200:])
        return result

    with tempfile.TemporaryDirectory(prefix='uio-broker-pki-') as tmp:
        folder = Path(tmp)
        openssl = shutil.which('openssl') or 'C:/Program Files/Git/usr/bin/openssl.exe'
        keytool = shutil.which('keytool') or str(Path(os.environ['JAVA_HOME'])/'bin/keytool.exe')

        def tool(executable, *args):
            subprocess.run([executable,*args], cwd=folder, env=env, capture_output=True, check=True, timeout=60)

        def write(path, data):
            path = folder/path
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(data, encoding='ascii', newline='\n')

        def certificate(name, cn, san, ca='ca', usage='serverAuth,clientAuth'):
            tool(openssl,'req','-newkey','rsa:2048','-nodes','-keyout',name+'.key','-out',name+'.csr','-subj','/CN='+cn)
            write(name+'.ext', 'basicConstraints=critical,CA:FALSE\nextendedKeyUsage='+usage+'\nsubjectAltName='+san+'\n')
            tool(openssl,'x509','-req','-in',name+'.csr','-CA',ca+'.crt','-CAkey',ca+'.key','-CAcreateserial',
                 '-out',name+'.crt','-days','2','-extfile',name+'.ext')

        try:
            empty = folder/'empty'
            empty.mkdir()
            for broker in render.IMAGES:
                invalid = docker('run','--rm','--network','none','--read-only','--tmpfs','/run/uio-broker',
                    '-v',str(empty)+':/run/uio-private:ro','-v',str(render.HERE)+':/etc/uio:ro','--entrypoint','/bin/'+('bash' if broker=='kafka' else 'sh'),
                    render.IMAGES[broker],'/etc/uio/'+('kafka-prepare.sh' if broker=='kafka' else 'rabbitmq-start.sh'),check=False)
                assert invalid.returncode!=0, 'Broker accepted missing private material'
            for ca in ('ca','peer-ca','wrong-ca'):
                tool(openssl,'req','-x509','-newkey','rsa:2048','-nodes','-keyout',ca+'.key','-out',ca+'.crt',
                     '-days','2','-subj','/CN=synthetic-'+ca,'-addext','basicConstraints=critical,CA:TRUE')
            tool(keytool,'-importcert','-noprompt','-alias','ca','-file','ca.crt','-keystore','trust.p12','-storetype','PKCS12','-storepass:env','PKI_PASSWORD')
            for owner in ('studies','n8n','intruder'):
                certificate(owner,'uio-qa-'+owner,'URI:spiffe://uio/'+owner,usage='clientAuth')
                tool(openssl,'pkcs12','-export','-in',owner+'.crt','-inkey',owner+'.key','-certfile','ca.crt','-out',owner+'.p12','-passout','env:PKI_PASSWORD')
            def client_props(owner, trust='/fixture/trust.p12', identity=True):
                return 'security.protocol=SSL\nssl.endpoint.identification.algorithm=https\nssl.truststore.type=PKCS12\n'+f'ssl.truststore.location={trust}\nssl.truststore.password={password}\n'+(
                    f'ssl.keystore.type=PKCS12\nssl.keystore.location=/fixture/{owner}.p12\nssl.keystore.password={password}\n' if identity else '')
            write('studies.properties',client_props('studies'))
            write('intruder.properties',client_props('intruder'))
            write('no-cert.properties',client_props('studies',identity=False))
            tool(keytool,'-importcert','-noprompt','-alias','ca','-file','wrong-ca.crt','-keystore','wrong.p12','-storetype','PKCS12','-storepass:env','PKI_PASSWORD')
            write('wrong-ca.properties',client_props('studies','/fixture/wrong.p12'))
            salt = secrets.token_bytes(4)
            users = dict(users=[dict(name='uio-qa-studies',password_hash=base64.b64encode(salt+hashlib.sha256(salt+password.encode()).digest()).decode(),
                hashing_algorithm='rabbit_password_hashing_sha256', tags=[]), dict(name='uio-qa-n8n',password_hash='',tags=[])], vhosts=[dict(name='uio-qa')])
            for broker in render.IMAGES:
                for i in range(3):
                    name = f'{broker}-{i}'
                    member = folder/name
                    member.mkdir()
                    write(name+'/start.sh',(render.HERE/(broker+'-start.sh')).read_text())
                    write(name+'/bootstrap.sh',(render.HERE/(broker+'-bootstrap.sh')).read_text())
                    if broker == 'kafka':
                        write(name+'/prepare.sh',(render.HERE/'kafka-prepare.sh').read_text())
                        certificate(name,'uio-qa-'+name,'DNS:'+render.host(broker,i))
                        tool(openssl,'pkcs12','-export','-in',name+'.crt','-inkey',name+'.key','-certfile','ca.crt','-out',name+'.p12','-passout','env:PKI_PASSWORD')
                        write(name+'/keystore.p12.b64',base64.b64encode((folder/(name+'.p12')).read_bytes()).decode())
                        write(name+'/truststore.p12.b64',base64.b64encode((folder/'trust.p12').read_bytes()).decode())
                        write(name+'/store.properties','password='+password+'\n')
                        write(name+'/client.properties',client_props(name))
                        write(name+'/server.properties',render.kafka_config(i))
                    else:
                        certificate(name,'synthetic-'+name,'DNS:'+render.host(broker,i)+',DNS:rabbitmq.qa.internal,DNS:rabbitmq.uio-qa-messaging.svc.cluster.local')
                        certificate(name+'-peer','synthetic-'+name,'DNS:'+render.host(broker,i),ca='peer-ca')
                        for src,dst in [('ca.crt','ca.crt'),(name+'.crt','tls.crt'),(name+'.key','tls.key'),
                                ('peer-ca.crt','peer-ca.crt'),(name+'-peer.crt','peer.crt'),(name+'-peer.key','peer.key')]:
                            shutil.copy2(folder/src, member/dst)
                        write(name+'/cookie',cookie)
                        write(name+'/users.json',json.dumps(users))
                        write(name+'/rabbitmq.conf',render.rabbit_config())
                        write(name+'/inter-node.config',render.peer_config())
                        write(name+'/enabled_plugins','[rabbitmq_auth_mechanism_ssl].\n')
            write('definitions.json',json.dumps(render.definitions()))
            shutil.copy2(render.HERE/'rabbit-probe.cjs',folder/'rabbit-probe.cjs')
            # Compile the actual Kafka client probe against the exact broker client jar.
            compiler = 'uio-compiler-'+suffix
            docker('create','--name',compiler,render.IMAGES['kafka'])
            created.append(compiler)
            docker('cp',compiler+':/opt/kafka/libs/kafka-clients-4.1.2.jar',str(folder/'kafka-clients.jar'))
            tool(shutil.which('javac'), '--release','17','-cp',str(folder/'kafka-clients.jar'),'-d',str(folder),str(render.HERE/'BrokerProbe.java'))
            for file in folder.rglob('*'):
                if file.is_file(): file.chmod(0o644)  # disposable synthetic fixture, never deployment material
                elif file.is_dir(): file.chmod(0o755)
            # mkdtemp's 0700 root otherwise hides /fixture and /etc/uio-bootstrap
            # from the broker UIDs on Linux, even when their files are 0644.
            folder.chmod(0o755)
            docker('network','create','--internal',network)
            for broker in render.IMAGES:
                for i in range(3):
                    name, member = f'{broker}-{i}', folder/f'{broker}-{i}'
                    volume = names[name]+'-data'
                    volumes.append(volume)
                    docker('volume','create',volume)
                    uid = '1000' if broker == 'kafka' else '100'
                    gid = '1000' if broker == 'kafka' else '101'
                    docker('run','--rm','--network','none','--user','0','-v',volume+':/data','--entrypoint','sh',render.IMAGES[broker],'-ec','chown '+uid+':'+gid+' /data')
                    args = ['run','-d','--name',names[name],'--hostname',render.host(broker,i),'--network',network,
                        '--network-alias',render.host(broker,i),'--user',uid+':'+gid,'--read-only','--cap-drop','ALL','--security-opt','no-new-privileges',
                        '--tmpfs','/tmp:rw,size=33554432,mode=1777','--tmpfs','/run/uio-broker:rw,size=8388608,uid='+uid,
                        '-v',str(folder)+':/fixture:ro','-v',str(folder)+':/etc/uio-bootstrap:ro','-v',str(member)+':/run/uio-private:ro','-v',str(member)+':/etc/uio:ro',
                        '-v',volume+(':/var/lib/kafka/data' if broker=='kafka' else ':/var/lib/rabbitmq')]
                    if broker=='kafka':
                        args += ['--network-alias','wrong.kafka.internal','-e','CLUSTER_ID=abcdefghijklmnopqrstuv','-e','NODE_ID='+str(i),'-e','KAFKA_HEAP_OPTS=-Xms256m -Xmx384m']
                    else:
                        args += ['--network-alias','rabbitmq.qa.internal','--network-alias','wrong.qa.internal']
                        ctl = '-proto_dist inet_tls -ssl_dist_optfile /etc/uio/inter-node.config'
                        for key,value in dict(RABBITMQ_NODENAME='rabbit@'+render.host(broker,i),RABBITMQ_USE_LONGNAME='true',
                            RABBITMQ_CONFIG_FILE='/etc/uio/rabbitmq.conf', RABBITMQ_ENABLED_PLUGINS_FILE='/etc/uio/enabled_plugins',
                            RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS=ctl+' +S 2:2',RABBITMQ_CTL_ERL_ARGS=ctl+' +S 2:2').items():
                            args += ['-e',key+'='+value]
                    args += ['--entrypoint','/bin/'+('bash' if broker=='kafka' else 'sh'), render.IMAGES[broker],'/etc/uio/start.sh']
                    docker(*args)
                    created.append(names[name])

            def rabbit_cli(*args, index=0, check=True):
                return docker('exec',names['rabbitmq-'+str(index)],'rabbitmqctl',*args,check=check,timeout=45)

            def kafka(mode, properties='studies.properties', endpoint=None, extra=(), check=True):
                return docker('exec','-e','CLASSPATH=/fixture',names['kafka-0'],'/opt/kafka/bin/kafka-run-class.sh','BrokerProbe',mode,
                    '/fixture/'+properties, endpoint or render.host('kafka',0)+':9093',*extra,check=check,timeout=75)

            def wait_rabbit():
                deadline = time.monotonic()+180
                while time.monotonic()<deadline:
                    if all(docker('exec',names['rabbitmq-'+str(i)],'rabbitmq-diagnostics','-q','check_running',check=False,timeout=25).returncode==0 for i in range(3)):
                        return
                    time.sleep(2)
                raise AssertionError('Three RabbitMQ members did not boot')
            wait_rabbit()
            rabbit_cli('await_online_nodes','3','--timeout','60')
            docker('exec',names['rabbitmq-0'],'sh','/etc/uio/bootstrap.sh')
            for queue in (render.QUEUE,render.QUEUE+'.failed'):
                status = docker('exec',names['rabbitmq-0'],'rabbitmq-queues','quorum_status','--vhost','uio-qa',queue)
                assert all(render.host('rabbitmq',i) in status.stdout for i in range(3)), 'Quorum membership mismatch'
            deadline = time.monotonic()+120
            while time.monotonic()<deadline:
                if kafka('bootstrap','kafka-0/client.properties',check=False).returncode==0: break
                time.sleep(2)
            else: raise AssertionError('Kafka quorum/ACL bootstrap failed')
            docker('exec',names['kafka-0'],'bash','/etc/uio/bootstrap.sh')
            print('BROKER_EVIDENCE: three Kafka voters, RF3/ISR3/minISR2 and two three-member quorum queues')
            for props, endpoint in [('wrong-ca.properties',None),('no-cert.properties',None),('studies.properties','wrong.kafka.internal:9093'),('intruder.properties',None)]:
                assert kafka('denied',props,endpoint,check=False).returncode!=0, 'Insecure Kafka connection accepted'

            def rabbit(mode, owner='studies', extra=(), flags=None, ok=True):
                local_env = dict(env,PROBE_OWNER=owner,**(flags or {}))
                keys = ['PROBE_OWNER','PROBE_PASS',*(flags or {})]
                args = ['run','--rm','--network',network,'--read-only','-v',str(folder)+':/fixture:ro','--entrypoint','node']
                for key in keys: args += ['-e',key]
                result = subprocess.run(['docker',*args,N8N,'/fixture/rabbit-probe.cjs',mode,*extra],env=local_env,text=True,capture_output=True,timeout=40)
                assert (result.returncode==0)==ok, 'RabbitMQ probe expectation failed: '+result.stderr[-500:]
                return result

            rabbit('connect','n8n')
            rabbit('peer')
            for flags in [dict(PROBE_WRONG_CA='1'),dict(PROBE_NO_CERT='1'),dict(PROBE_HOST='wrong.qa.internal')]:
                rabbit('peer',flags=flags,ok=False)
            for flags in [dict(PROBE_WRONG_CA='1'),dict(PROBE_NO_CERT='1'),dict(PROBE_HOST='wrong.qa.internal'),dict(PROBE_PASS='incorrect')]:
                rabbit('connect',flags=flags,ok=False)
            rabbit('denied','n8n',ok=False)
            print('BROKER_EVIDENCE: Kafka and RabbitMQ reject wrong CA, hostname, missing identity and unauthorized access')
            first, second = 'synthetic-command-001', 'synthetic-command-002'
            kafka('produce',extra=[first]); kafka('consume',extra=['1'])
            rabbit('publish',extra=[first]); rabbit('requeue','n8n',extra=[first])
            # Abruptly lose one member of each cluster; preserve its volume and identity.
            docker('kill',names['kafka-2']); docker('kill',names['rabbitmq-2'])
            kafka('produce',extra=[second]); rabbit('publish',extra=[second])
            docker('start',names['kafka-2']); docker('start',names['rabbitmq-2'])
            # docker start only means PID 1 started. Do not remove the surviving
            # majority until the recovered member is fully caught up and serving.
            wait_rabbit()
            rabbit_cli('await_online_nodes','3','--timeout','90')
            deadline = time.monotonic()+180
            while time.monotonic()<deadline:
                if kafka('bootstrap','kafka-0/client.properties',check=False).returncode==0: break
                time.sleep(2)
            else: raise AssertionError('Kafka ISR3 did not recover after member loss')
            kafka('consume',extra=['1'])
            rabbit('get','n8n',extra=[first]); rabbit('get','n8n',extra=[second]); rabbit('empty','n8n')
            print('BROKER_EVIDENCE: confirmed writes and original-ID consumption survive one-member loss; acknowledged queue has no duplicates')
            # Preserve pending records/messages and committed offsets across an isolated cold copy.
            kafka('produce',extra=['synthetic-command-003']); rabbit('publish',extra=['synthetic-command-003'])
            def snapshot():
                output = kafka('snapshot','kafka-0/client.properties').stdout
                return json.loads(next(line.removeprefix('SNAPSHOT:') for line in output.splitlines() if line.startswith('SNAPSHOT:')))
            before = snapshot()
            assert next(p for p in before['partitions'] if p[0]==0) == [0,2,3], 'Pending/committed offset fixture mismatch'
            inspections = stop_for_cold_copy(docker, names)
            print('BROKER_EVIDENCE: all six brokers stopped cleanly before any cold copy; exits='+
                  json.dumps({n: x['State']['ExitCode'] for n,x in inspections.items()},sort_keys=True))
            restored_volumes = {}
            for name in names:
                volume = names[name]+'-data'
                backup = volume+'-backup'; volumes.append(backup); docker('volume','create',backup)
                image = render.IMAGES['kafka' if name.startswith('kafka') else 'rabbitmq']
                if name.startswith('kafka'):
                    docker('run','--rm','--network','none','--user','0','-v',volume+':/source:ro','--entrypoint','sh',image,
                        '-ec','test -f /source/logs/.kafka_cleanshutdown')
                docker('run','--rm','--network','none','--user','0','-v',volume+':/source:ro','-v',backup+':/target','--entrypoint','sh',image,'-ec','cp -a /source/. /target/')
                # Restore into a NEW empty volume, then recreate the same node with identical configuration.
                restored = volume+'-restored'; volumes.append(restored); docker('volume','create',restored)
                docker('run','--rm','--network','none','--user','0','-v',backup+':/source:ro','-v',restored+':/target','--entrypoint','sh',image,'-ec','test -z "$(ls -A /target)"; cp -a /source/. /target/')
                # Compare every synthetic data file, including KRaft metadata and
                # Rabbit identity, before starting ANY restored member.
                docker('run','--rm','--network','none','--user','0','-v',volume+':/source:ro','-v',restored+':/target:ro','--entrypoint','sh',image,'-ec',
                    'for root in source target; do cd "/$root"; find . -type f > "/tmp/$root.files"; '
                    'LC_ALL=C sort "/tmp/$root.files" > "/tmp/$root.sorted"; '
                    'while IFS= read -r path; do sha256sum "$path"; done < "/tmp/$root.sorted" > "/tmp/$root.sha"; '
                    'done; cmp /tmp/source.sha /tmp/target.sha')
                restored_volumes[name] = restored
            # All snapshots/empty-target copies are complete and checked first.
            # Rabbit's last stopped node is recreated first; preserve every name.
            order = [f'rabbitmq-{i}' for i in (2,1,0)] + [f'kafka-{i}' for i in range(3)]
            for name in order:
                volume = names[name]+'-data'
                restored = restored_volumes[name]
                # Container configuration is recreated below from inspect, retaining its original node DNS.
                inspection = inspections[name]
                docker('rm','-v',names[name])
                config = inspection['Config']
                args = ['run','-d','--name',names[name],'--hostname',config['Hostname'],'--network',network,'--user',config['User'],'--read-only','--cap-drop','ALL',
                    '--security-opt','no-new-privileges','--tmpfs','/tmp:rw,size=33554432,mode=1777','--tmpfs','/run/uio-broker:rw,size=8388608,uid='+('1000' if name.startswith('kafka') else '100')]
                for alias in inspection['NetworkSettings']['Networks'][network]['Aliases'] or []:
                    if alias != names[name]: args += ['--network-alias',alias]
                for mount in inspection['Mounts']:
                    if mount['Type']=='tmpfs': continue
                    if mount['Type']=='volume' and mount['Name']!=volume: continue
                    source = restored if mount['Type']=='volume' else mount['Source']
                    args += ['-v',source+':'+mount['Destination']+('' if mount['RW'] else ':ro')]
                for value in config['Env']: args += ['-e',value]
                args += ['--entrypoint',config['Entrypoint'][0],config['Image'],*config['Cmd']]
                docker(*args)
            print('BROKER_EVIDENCE: all six cold copies restored into new empty volumes; waiting for recovered applications')
            wait_rabbit()
            rabbit_cli('await_online_nodes','3','--timeout','90')
            deadline = time.monotonic()+120
            while time.monotonic()<deadline:
                if kafka('bootstrap','kafka-0/client.properties',check=False).returncode==0: break
                time.sleep(2)
            else: raise AssertionError('Recovered Kafka quorum did not become ready')
            after = snapshot()
            assert before == after, 'Kafka cluster/topic identity, committed offsets or log ends changed'
            print('BROKER_EVIDENCE: exact Kafka snapshot before=after '+json.dumps(after,sort_keys=True))
            for queue in (render.QUEUE,render.QUEUE+'.failed'):
                status = docker('exec',names['rabbitmq-0'],'rabbitmq-queues','quorum_status','--vhost','uio-qa',queue)
                assert all(render.host('rabbitmq',i) in status.stdout for i in range(3)), 'Recovered quorum membership mismatch'
            result = kafka('consume',extra=['1'])
            assert 'synthetic-command-003' in result.stdout and 'synthetic-command-001' not in result.stdout, 'Kafka offsets/IDs lost'
            rabbit('get','n8n',extra=['synthetic-command-003']); rabbit('empty','n8n')
            kafka('consume',extra=['0'])
            print('BROKER_EVIDENCE: one-member loss, confirmed writes, requeue, cold restore of data/offsets/pending messages and original IDs passed')
        except Exception:
            for name in names.values():
                result = docker('logs','--tail','12',name,check=False)
                safe = (result.stdout + result.stderr).replace(password,'[redacted]').replace(cookie,'[redacted]')
                print(name, safe[-1800:])
            raise
        finally:
            for name in reversed(created): docker('rm','-f','-v',name,check=False)
            for volume in reversed(volumes): docker('volume','rm',volume,check=False)
            docker('network','rm',network,check=False)


if __name__ == '__main__':
    verify()
