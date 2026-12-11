"""Prepare private first-release TLS/configuration on the existing QA infrastructure."""
import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import urllib.request

from review_plan import read_aws, verify_target

ROOT = Path(__file__).resolve().parent
OWNERS = ('accounts-access', 'studies')


def load_runner():
    spec = importlib.util.spec_from_file_location('qa_host_runner', ROOT/'runtime-ec2/host_service.py')
    module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module)
    return module


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder', type=Path, help='Existing ACL-protected ignored QA bootstrap directory')
    args = parser.parse_args(); folder = args.folder.resolve(strict=True)
    if not folder.is_relative_to(ROOT.parents[2]/'.local'): parser.error('Use the existing protected private QA directory.')
    os.environ.update(AWS_IGNORE_CONFIGURED_ENDPOINT_URLS='true', AWS_EC2_METADATA_DISABLED='true')
    variables = json.loads((folder/'runtime-infrastructure.tfvars.json').read_text())
    bootstrap = json.loads((folder/'bootstrap-academy.tfvars.json').read_text())
    verify_target(variables['expected_account_id'], bootstrap['existing_state_bucket'])
    key = json.loads((folder/'qa-publishable-key.json').read_text())['key']
    if not re.fullmatch('sb_publishable_[A-Za-z0-9_-]+', key): raise ValueError('Use the enabled modern QA publishable key, never a server secret.')
    release = folder/'service-release'; release.mkdir(exist_ok=True)
    manifest_path = release/'material-review.json'
    if manifest_path.exists():
        manifest = json.loads(manifest_path.read_text())
        for name, digest in manifest['private_file_sha256'].items():
            if hashlib.sha256((release/name).read_bytes()).hexdigest() != digest:
                raise ValueError('Existing private material changed; do not regenerate credentials for initialized databases.')
        print(json.dumps({'private_material':'already-prepared-and-unchanged','owners':list(OWNERS)})); return
    if any(release.iterdir()): raise ValueError('Partial private material exists; review it instead of overwriting keys or credentials.')
    openssl = shutil.which('openssl') or 'C:/Program Files/Git/usr/bin/openssl.exe'
    def pki(*args): subprocess.run([openssl,*args], cwd=release, capture_output=True, check=True)
    pki('req','-x509','-newkey','rsa:3072','-nodes','-keyout','ca.key','-out','ca.crt','-days','365',
        '-subj','/CN=UIO partial QA workload CA','-addext','basicConstraints=critical,CA:TRUE',
        '-addext','keyUsage=critical,keyCertSign,cRLSign')
    with urllib.request.urlopen('https://truststore.pki.rds.amazonaws.com/us-east-1/us-east-1-bundle.pem', timeout=20) as response:
        rds_ca = response.read().decode('ascii')
    if '-----BEGIN CERTIFICATE-----' not in rds_ca: raise ValueError('The official regional RDS trust bundle is unavailable.')
    (release/'rds-ca.crt').write_text(rds_ca)
    runner = load_runner(); configurations = {}; secret_refs = {}
    for owner in OWNERS:
        secret = read_aws('secretsmanager','describe-secret','--secret-id','uio/qa/'+owner+'-application')
        if secret.get('VersionIdsToStages'): raise ValueError('An owner bundle already has versions; first-release generation may not rotate it.')
        db = read_aws('rds','describe-db-instances','--db-instance-identifier','uio-qa-'+owner)['DBInstances'][0]
        hostname = owner+'.'+variables['private_domain']; name = 'accounts_db' if owner == 'accounts-access' else 'studies_db'
        if db['DBInstanceStatus'] != 'available' or db['DBName'] != name or not db['StorageEncrypted'] or not db['MultiAZ'] or db['PubliclyAccessible']:
            raise ValueError('The existing private owner database must be healthy and match the reviewed first seed.')
        pki('req','-newkey','rsa:3072','-nodes','-keyout',owner+'.key','-out',owner+'.csr','-subj','/CN='+hostname)
        san = 'DNS:'+hostname + (',URI:spiffe://uio/ms-01' if owner == 'accounts-access' else '')
        (release/(owner+'.ext')).write_text('basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth'+(',clientAuth' if owner == 'accounts-access' else '')+'\nsubjectAltName='+san+'\n')
        pki('x509','-req','-in',owner+'.csr','-CA','ca.crt','-CAkey','ca.key','-CAcreateserial','-out',owner+'.crt','-days','30','-extfile',owner+'.ext')
        app = {'spring':{'application':{'name':owner},'datasource':{
            'url':'jdbc:postgresql://${UIO_DB_HOST}/'+name+'?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt',
            'username':'uio_accounts_app' if owner == 'accounts-access' else 'uio_studies_app','password':secrets.token_urlsafe(48)}},
            'server':{'port':8080},'uio':{'environment':'qa','qa-stage':'partial','delivery':{'enabled':False}},'MESSAGING_PROFILE':'qa-partial'}
        grpc={'port':9091,'certificate':'/run/uio-tls/tls.crt','private-key':'/run/uio-tls/tls.key','trust-certificate':'/run/uio-tls/ca.crt'}
        if owner == 'accounts-access':
            grpc['host']='studies.'+variables['private_domain']; app['uio']['studies']=grpc
            app['uio']['auth']={k.replace('_','-'):value for k,value in variables['qa_auth'].items()}; app['uio']['auth']['publishable-key']=key
            app['server']['ssl']={'enabled':True,'certificate':'/run/uio-tls/tls.crt','certificate-private-key':'/run/uio-tls/tls.key'}
        else: app['uio']['grpc']=grpc
        bundle={'application':json.dumps(app),'tlsCert':(release/(owner+'.crt')).read_text(),
                'tlsKey':(release/(owner+'.key')).read_text(),'caCert':(release/'ca.crt').read_text(),'rdsCa':rds_ca}
        config={'owner':owner,'region':'us-east-1','hostname':hostname,'studies_hostname':'studies.'+variables['private_domain'],
                'db_host':db['Endpoint']['Address'],'auth':variables['qa_auth'] if owner == 'accounts-access' else None}
        runner.validate_bundle(bundle, config)
        pki('verify','-CAfile','ca.crt','-verify_hostname',hostname,'-purpose','sslserver',owner+'.crt')
        if owner == 'accounts-access':pki('verify','-CAfile','ca.crt','-purpose','sslclient',owner+'.crt')
        (release/(owner+'-bundle.json')).write_text(json.dumps(bundle)+'\n')
        configurations[owner]=config;secret_refs[owner]=secret['ARN']
    (release/'target-references.json').write_text(json.dumps({'configurations':configurations,'secret_arns':secret_refs},indent=2)+'\n')
    manifest={'kind':'protected-first-release-material','owners':list(OWNERS),'leaf_validity_days':30,
              'tls':'MS-01 HTTPS/client SPIFFE; MS-02 gRPC mTLS; owned RDS verify-full',
              'private_file_sha256':{file.name:hashlib.sha256(file.read_bytes()).hexdigest() for file in release.iterdir() if file.is_file()},
              'cloud_secret_values_written':False,'database_roles_initialized':False}
    manifest_path.write_text(json.dumps(manifest,indent=2)+'\n')
    print(json.dumps({k:v for k,v in manifest.items() if k!='private_file_sha256'},indent=2))


if __name__ == '__main__':
    try: main()
    except (ValueError, KeyError, OSError, subprocess.SubprocessError) as error:
        raise SystemExit(str(error) if isinstance(error,ValueError) else 'Private first-release material preparation failed; inspect protected inputs locally.') from None
