"""Disposable verified-TLS PostgreSQL owners for the partial QA acceptance runner."""
import json
import os
from pathlib import Path
import secrets
import shutil
import subprocess
import time
import uuid
from urllib.parse import quote


class PartialDatabases:
    def __init__(self, folder):
        self.folder = Path(folder).resolve()
        self.folder.mkdir()
        self.members = {}
        self.started = []

    def start(self):
        openssl = shutil.which('openssl') or 'C:/Program Files/Git/usr/bin/openssl.exe'
        def pki(*args):
            subprocess.run([openssl,*args], cwd=self.folder, check=True, capture_output=True)
        for ca in ('ca','wrong-ca'):
            pki('req','-x509','-newkey','rsa:2048','-nodes','-keyout',ca+'.key','-out',ca+'.crt',
                '-days','2','-subj','/CN=synthetic-partial-'+ca,'-addext','basicConstraints=critical,CA:TRUE')
        try:
            for owner in ('accounts','studies'):
                pki('req','-newkey','rsa:2048','-nodes','-keyout',owner+'.key','-out',owner+'.csr','-subj','/CN=synthetic-'+owner)
                ext = self.folder/(owner+'.ext')
                ext.write_text('basicConstraints=critical,CA:FALSE\nextendedKeyUsage=serverAuth\nsubjectAltName=DNS:localhost\n')
                pki('x509','-req','-in',owner+'.csr','-CA','ca.crt','-CAkey','ca.key','-CAcreateserial',
                    '-out',owner+'.crt','-days','2','-extfile',ext.name)
            (self.folder/'ca.key').unlink()
            (self.folder/'wrong-ca.key').unlink()
            (self.folder/'pg_hba.conf').write_text('local all all trust\nhostssl all all 0.0.0.0/0 scram-sha-256\n'
                'hostnossl all all 0.0.0.0/0 reject\nhostssl all all ::/0 scram-sha-256\nhostnossl all all ::/0 reject\n')
            for owner in ('accounts','studies'):
                name = 'uio-partial-'+owner+'-'+uuid.uuid4().hex[:10]
                password = secrets.token_urlsafe(32)
                admin_password = secrets.token_urlsafe(32)
                database = 'uio_'+owner+'_test_'+uuid.uuid4().hex
                user = 'partial_'+owner
                env = dict(os.environ, POSTGRES_PASSWORD=admin_password)
                command = ['docker','run','-d','--rm','--name',name,'-e','POSTGRES_PASSWORD','-e','POSTGRES_USER=fixture_admin',
                    '-e','POSTGRES_DB='+database,'-p','127.0.0.1::5432','-v',str(self.folder)+':/pki:ro','--entrypoint','sh','postgres:17.7-alpine',
                    '-ec',f'cp /pki/{owner}.key /tmp/server.key; chown postgres:postgres /tmp/server.key; chmod 0600 /tmp/server.key; '
                    f'exec docker-entrypoint.sh postgres -c ssl=on -c ssl_cert_file=/pki/{owner}.crt -c ssl_key_file=/tmp/server.key -c hba_file=/pki/pg_hba.conf']
                subprocess.run(command, env=env, check=True, capture_output=True)
                self.started.append(name)
                port = json.loads(subprocess.run(['docker','inspect',name],check=True,capture_output=True,text=True).stdout)[0]['NetworkSettings']['Ports']['5432/tcp'][0]['HostPort']
                self.members[owner] = dict(name=name,password=password,database=database,user=user,port=port)
                admin = dict(PGUSER='fixture_admin', PGPASSWORD=admin_password)
                deadline = time.monotonic()+90
                while time.monotonic()<deadline:
                    result = self.sql(owner,'SELECT ssl FROM pg_stat_ssl WHERE pid=pg_backend_pid()',admin,check=False)
                    if result.returncode==0 and result.stdout.strip()=='t': break
                    time.sleep(1)
                else: raise RuntimeError('Synthetic verified-TLS PostgreSQL did not start')
                self.sql(owner, f"CREATE ROLE {user} LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD '{password}'; "
                    f"ALTER DATABASE {database} OWNER TO {user}; REVOKE ALL ON DATABASE {database} FROM PUBLIC;", admin)
                assert self.sql(owner,'SELECT rolsuper OR rolcreatedb OR rolcreaterole FROM pg_roles WHERE rolname=current_user').stdout.strip()=='f'
            for owner in self.members:
                for changes in (dict(PGSSLMODE='disable'),dict(PGSSLROOTCERT='/pki/wrong-ca.crt'),dict(PGHOST='127.0.0.1'),
                        dict(PGPASSWORD=self.members['studies' if owner=='accounts' else 'accounts']['password'])):
                    if self.sql(owner,'SELECT 1',changes,check=False).returncode==0:
                        raise AssertionError('PostgreSQL accepted an insecure or foreign-owner connection')
            return self
        except BaseException:
            self.close()
            raise

    def sql(self, owner, sql, changes=None, check=True):
        m = self.members[owner]
        settings = dict(PGPASSWORD=m['password'], PGHOST='localhost', PGUSER=m['user'], PGDATABASE=m['database'],
                        PGSSLMODE='verify-full', PGSSLROOTCERT='/pki/ca.crt')
        settings.update(changes or {})
        command = ['docker','exec','-i']
        for key in settings: command += ['-e',key]
        result = subprocess.run([*command,m['name'],'psql','-XAt','--set=ON_ERROR_STOP=1','--file','-'], input=sql,
            env=dict(os.environ,**settings), capture_output=True,text=True,timeout=10)
        if check and result.returncode:
            raise AssertionError('Private synthetic SQL check failed; no values are logged')
        return result

    def environment(self):
        result = dict(UIO_ENVIRONMENT='qa')
        for owner,prefix in [('accounts','TEST'),('studies','STUDIES_TEST')]:
            m = self.members[owner]
            result[prefix+'_DB_URL'] = f"jdbc:postgresql://localhost:{m['port']}/{m['database']}?sslmode=verify-full&sslrootcert="+quote((self.folder/'ca.crt').as_posix(),safe='/:')
            result[prefix+'_DB_USER'] = m['user']
            result[prefix+'_DB_PASSWORD'] = m['password']
        return result

    def pending(self):
        result = self.sql('studies', """SELECT coalesce(json_agg(row_to_json(p) ORDER BY event_id),'[]'::json) FROM (
            SELECT event_id,aggregate_id,correlation_id,payload,delivery_state,attempts,published_at,lease_token,lease_until
            FROM studies.outbox WHERE environment='qa') p""")
        events = json.loads(result.stdout)
        if not events or any(e['delivery_state']!='PENDING' or e['attempts']!=0 or e['published_at'] is not None
                or e['lease_token'] is not None or e['lease_until'] is not None for e in events):
            raise AssertionError('QA events were lost, claimed or falsely marked delivered')
        for table in ('event_inbox','event_receipt','notification_command','notification_outcome','notification_outcome_conflict'):
            # Notification outcomes are a separate migration-owned table; no fake success is accepted.
            if self.sql('studies',f'SELECT count(*) FROM studies.{table}').stdout.strip()!='0':
                raise AssertionError('Partial QA created messaging work or notification results')
        return events

    def close(self):
        for name in reversed(self.started):
            subprocess.run(['docker','stop','--time','10',name],capture_output=True,check=False)
