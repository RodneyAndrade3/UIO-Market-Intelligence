"""CI deployment of tested artifacts to the existing QA hosts only."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time

from review_plan import read_aws, verify_plan, managed_resources

ROOT=Path(__file__).resolve().parent
OWNERS=('accounts-access','studies')
REPOSITORY='RodneyAndrade3/UIO-Market-Intelligence'


def verify_context(env):
    if (env.get('GITHUB_EVENT_NAME')!='push' or env.get('GITHUB_REF')!='refs/heads/qa' or
            env.get('GITHUB_REPOSITORY')!=REPOSITORY or not re.fullmatch('[0-9a-f]{40}',env.get('GITHUB_SHA',''))):
        raise ValueError('Automatic deployment is restricted to the trusted qa branch after its push checks pass.')


def owner_release_contract(content):
    steps=json.loads(content)['mainSteps']
    commands=steps[0]['inputs']['runCommand']
    if len(steps)!=1 or len(commands) not in (1,3,4):
        raise ValueError('Unexpected owner SSM release script.')
    if len(commands)>=3 and ' > /opt/uio-qa/partial_host_service.py' not in commands[1]:
        raise ValueError('Unexpected owner SSM release launcher.')
    match=re.search(r"printf '%s' '([A-Za-z0-9+/=]+)' \| base64 --decode > /opt/uio-qa/config\.json",commands[-1])
    if not match:
        raise ValueError('The owner SSM release is missing its pinned configuration.')
    config=json.loads(base64.b64decode(match[1],validate=True))
    config.pop('image')
    gateway=config.get('expansion_gateway')
    if gateway is not None:
        if (config['owner']!='accounts-access' or type(gateway.get('callback_enabled')) is not bool
                or len(commands)!=(4 if gateway['callback_enabled'] else 3)):
            raise ValueError('Unexpected MS-01 expansion gateway launcher.')
    if len(commands)==4 and (gateway is None or ' > /opt/uio-qa/accounts_callback.py' not in commands[2]):
        raise ValueError('Unexpected MS-01 expansion gateway callback launcher.')
    return config,len(commands)>=3


def inspect_deployment_plan(document):
    verify_plan(document,'partial',topology='ec2')
    allowed={f'aws_ssm_{kind}.application["{owner}"]' for kind in ('document','association') for owner in OWNERS}
    for item in document.get('resource_changes',[]):
        actions=item['change']['actions']
        if actions in (['no-op'],['read']):continue
        if item['address'] not in allowed or actions!=['update']:
            raise ValueError('Automatic QA releases may only update the four existing owner SSM resources; infrastructure changes require separate review.')
        if item['address'].startswith('aws_ssm_document.application['):
            before=owner_release_contract(item['change']['before']['content'])
            after=owner_release_contract(item['change']['after']['content'])
            if before!=after:
                raise ValueError('Automatic QA releases must preserve the active launcher and owner bundle. Reconcile the accepted manifest before deploying.')
    outputs=document['planned_values'].get('outputs',{})
    if outputs.get('application_release_enabled',{}).get('value') is not True:
        raise ValueError('Automatic QA deployment cannot create an initial environment or disable its accepted service release.')


def verify_artifact(folder, owner, sha, *, allowed_owners=OWNERS):
    if owner not in allowed_owners:raise ValueError('Unexpected deployable component.')
    if (folder/'source-sha.txt').read_text().strip()!=sha:raise ValueError('Image artifact comes from a different commit.')
    checksum=(folder/'SHA256SUMS').read_text().split()
    if len(checksum)!=2 or checksum[1]!='image.tar.gz' or hashlib.sha256((folder/'image.tar.gz').read_bytes()).hexdigest()!=checksum[0]:
        raise ValueError('Image artifact checksum failed.')
    inspect=json.loads((folder/'inspect.json').read_text())
    if len(inspect)!=1 or 'uio/'+owner+':ci' not in inspect[0].get('RepoTags',[]):raise ValueError('Image artifact owner does not match.')
    return inspect[0]['Id']


def verify_registry_artifact(response, digest, expected_id, resolve_manifest=None):
    images=response.get('images',[])
    if response.get('failures') or len(images)!=1 or images[0]['imageId']['imageDigest']!=digest:
        raise ValueError('The immutable registry manifest is missing or changed.')
    manifest=json.loads(images[0]['imageManifest'])
    if manifest.get('schemaVersion')==2 and 'manifests' in manifest:
        # BuildKit can wrap the runnable image and attestations in an OCI index.
        # Match the single platform used by these reviewed x86_64 QA hosts.
        candidates=[m for m in manifest['manifests'] if m.get('platform',{}).get('os')=='linux'
                    and m.get('platform',{}).get('architecture')=='amd64'
                    and m.get('platform',{}).get('variant') in (None,'')]
        if len(candidates)!=1 or resolve_manifest is None or not re.fullmatch('sha256:[0-9a-f]{64}',candidates[0]['digest']):
            raise ValueError('Registry index must contain exactly one reviewed linux/amd64 image.')
        # The containerd image store reports the index digest as image Id; the
        # classic store reports the configuration digest. Both bind exact bytes.
        if expected_id==digest:return
        child=candidates[0]['digest']
        # A nested index is refused: the selected child must be the image manifest.
        return verify_registry_artifact(resolve_manifest(child),child,expected_id)
    if manifest.get('schemaVersion')!=2 or not manifest.get('config',{}).get('digest') or expected_id not in (digest,manifest['config']['digest']):
        raise ValueError('The registry tag does not contain the exact image tested by this CI run; refusing to deploy a different artifact.')


def host_probe(owner, image, *, studies_delivery=False, accounts_callback=False, gateway_environment=()):
    # Only checked image references enter this remote read-only probe; no secret values.
    return '''import json,subprocess
from pathlib import Path
d=json.loads(subprocess.check_output(['docker','inspect','uio-qa']))[0]
assert d['State']['Running'] and d['State'].get('Health',{}).get('Status')=='healthy'
assert d['Config']['Image']==EXPECTED_IMAGE and d['Config']['User']=='10001:10001' and d['HostConfig']['ReadonlyRootfs']
assert set(EXPECTED_GATEWAY_ENV) <= set(d['Config']['Env'])
if OWNER=='studies':
 expected={'UIO_QA_STAGE=full','UIO_DELIVERY_ENABLED=true','MESSAGING_PROFILE=mtls'} if STUDIES_DELIVERY else {'UIO_QA_STAGE=partial','UIO_DELIVERY_ENABLED=false','MESSAGING_PROFILE=qa-partial'}
 assert expected <= set(d['Config']['Env'])
c=json.loads(Path('/opt/uio-qa/config.json').read_text())
args=['docker','exec','uio-qa','curl','--fail','--silent','--max-time','8']
if OWNER=='audit-retention':
 # The dedicated audit image uses a Java healthcheck and has no curl binary.
 args=['curl','--noproxy','*','--fail','--silent','--max-time','8','http://127.0.0.1:8080/actuator/health/readiness']
elif OWNER=='accounts-access':
 args+=['--cacert','/run/uio-tls/ca.crt','--resolve',c['hostname']+':8080:127.0.0.1','https://'+c['hostname']+':8080/actuator/health/readiness']
else:args+=['http://127.0.0.1:8080/actuator/health/readiness']
assert json.loads(subprocess.check_output(args))['status']=='UP'
if OWNER=='accounts-access' and ACCOUNTS_CALLBACK:
 import time,uuid
 probe=['docker','exec','uio-qa','curl','--silent','--max-time','8','--cacert','/run/uio-tls/ca.crt',
        '--resolve',c['hostname']+':8080:127.0.0.1',
        '--header','Content-Type: application/json','--header','X-UIO-Timestamp: '+str(int(time.time())),
        '--header','X-UIO-Nonce: '+str(uuid.uuid4()),'--header','X-UIO-Signature: '+'0'*64,
        '--data','{}','--write-out',r'\\n%{http_code}','https://'+c['hostname']+':8080/api/v1/notification-outcomes']
 body,status=subprocess.check_output(probe,text=True).rsplit('\\n',1)
 assert status=='401' and json.loads(body).get('code')=='INVALID_CALLBACK'
print(json.dumps({'healthy':True,'owner':OWNER}))
'''.replace('EXPECTED_IMAGE',repr(image)).replace('EXPECTED_GATEWAY_ENV',repr(tuple(gateway_environment))).replace('OWNER',repr(owner)).replace(
        'STUDIES_DELIVERY',repr(studies_delivery)).replace('ACCOUNTS_CALLBACK',repr(accounts_callback))


def main():
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('--artifacts',type=Path,required=True);parser.add_argument('--apply',action='store_true',required=True);args=parser.parse_args()
    verify_context(os.environ);sha=os.environ['GITHUB_SHA']
    os.environ.update(AWS_IGNORE_CONFIGURED_ENDPOINT_URLS='true',AWS_EC2_METADATA_DISABLED='true')
    account=os.environ['UIO_QA_ACCOUNT_ID'];state_bucket=os.environ['UIO_QA_STATE_BUCKET'];state_key=os.environ['UIO_QA_STATE_KEY_ARN']
    release_bucket=os.environ['UIO_QA_RELEASE_BUCKET'];release_key=os.environ['UIO_QA_RELEASE_MANIFEST_KEY']
    if not re.fullmatch('[0-9]{12}',account) or not release_key.startswith('qa/ec2/releases/') or '..' in Path(release_key).parts:raise ValueError('Unexpected QA release target.')
    identity=read_aws('sts','get-caller-identity')
    if identity['Account']!=account or not identity['Arn'].startswith(f'arn:aws:sts::{account}:assumed-role/voclabs/'):
        raise ValueError('Academy credentials target a different account or role; renew the approved QA session.')
    registry=account+'.dkr.ecr.us-east-1.amazonaws.com'
    with tempfile.TemporaryDirectory(prefix='uio-qa-release-',dir=os.environ['RUNNER_TEMP']) as temporary:
        private=Path(temporary).resolve()
        if not private.is_relative_to(Path(os.environ['RUNNER_TEMP']).resolve()):raise ValueError('Unexpected private runner path.')
        def command(arguments, log_name):
            result=subprocess.run(arguments,capture_output=True,text=True)
            (private/log_name).write_text(result.stdout+'\n'+result.stderr,encoding='utf-8')
            if result.returncode:raise ValueError('QA deployment command failed; private values and raw logs are not published.')
            return result.stdout
        config_path=private/'accepted-release.json'
        metadata=read_aws('s3api','get-object','--bucket',release_bucket,'--key',release_key,'--expected-bucket-owner',account,str(config_path))
        accepted=json.loads(config_path.read_text())
        if (accepted.get('expected_account_id')!=account or accepted.get('environment')!='qa' or accepted.get('qa_stage')!='partial' or
                accepted.get('iam_mode')!='academy' or accepted.get('enable_application_release') is not True):
            raise ValueError('The accepted QA release configuration does not match this environment.')
        new=json.loads(json.dumps(accepted));new['app_digests']={}
        auth=private/'registry';auth.mkdir(mode=0o700)
        token=subprocess.run(['aws','ecr','get-login-password','--profile','default','--region','us-east-1'],capture_output=True,check=True).stdout
        subprocess.run(['docker','--config',str(auth),'login','--username','AWS','--password-stdin',registry],input=token,capture_output=True,check=True)
        for owner in OWNERS:
            artifact=args.artifacts.resolve()/owner;expected_id=verify_artifact(artifact,owner,sha)
            command(['docker','load','--input',str(artifact/'image.tar.gz')],owner+'-load.log')
            image=json.loads(command(['docker','image','inspect','uio/'+owner+':ci'],owner+'-inspect.log'))[0]
            if image['Id']!=expected_id:raise ValueError('Loaded image differs from the tested artifact.')
            repository='uio/qa/'+owner;tag=registry+'/'+repository+':'+sha
            try:existing=read_aws('ecr','describe-images','--repository-name',repository,'--image-ids','imageTag='+sha)['imageDetails'][0]
            except ValueError as error:
                if 'ImageNotFoundException' not in str(error):raise
                command(['docker','tag','uio/'+owner+':ci',tag],owner+'-tag.log')
                command(['docker','--config',str(auth),'push',tag],owner+'-push.log')
                existing=read_aws('ecr','describe-images','--repository-name',repository,'--image-ids','imageTag='+sha)['imageDetails'][0]
            manifest=read_aws('ecr','batch-get-image','--repository-name',repository,'--image-ids','imageDigest='+existing['imageDigest'])
            verify_registry_artifact(manifest,existing['imageDigest'],expected_id,
                lambda digest:read_aws('ecr','batch-get-image','--repository-name',repository,'--image-ids','imageDigest='+digest))
            new['app_digests'][owner]=existing['imageDigest']
        inputs=private/'runtime.tfvars.json';inputs.write_text(json.dumps(new));inputs.chmod(0o600)
        env=dict(os.environ,UIO_QA_ACCOUNT_ID=account,UIO_QA_STATE_BUCKET=state_bucket,UIO_QA_STATE_KEY_ARN=state_key)
        result=subprocess.run([sys.executable,str(ROOT/'review_plan.py'),'runtime',str(inputs),'--stage','partial','--topology','ec2','--release-update'],capture_output=True,text=True,env=env)
        (private/'terraform-plan.log').write_text(result.stdout+'\n'+result.stderr,encoding='utf-8')
        if result.returncode:raise ValueError('QA plan failed; no infrastructure fallback or credential bypass is attempted.')
        tf=['terraform','-chdir='+str(ROOT/'runtime-ec2')];plan=ROOT/'runtime-ec2/.terraform/creation.tfplan'
        document=json.loads(command([*tf,'show','-json',str(plan)],'render-plan.log'));inspect_deployment_plan(document)
        # Store an immutable audit copy of nonsecret references before applying.
        read_aws('s3api','put-object','--bucket',release_bucket,'--key','qa/ec2/releases/'+sha+'.json',
                 '--expected-bucket-owner',account,'--body',str(inputs),'--server-side-encryption','aws:kms','--ssekms-key-id',new['data_key_arn'])
        command([*tf,'apply','-input=false','-lock-timeout=60s',str(plan)],'terraform-apply.log')
        current=json.loads(command([*tf,'show','-json'],'state.log'))
        hosts={r['index']:r['values']['id'] for r in managed_resources(current['values']['root_module']) if r['type']=='aws_instance'}
        deadline=time.monotonic()+480
        while True:
            commands={}
            for owner in OWNERS:
                code=host_probe(owner,registry+'/uio/qa/'+owner+'@'+new['app_digests'][owner],
                                studies_delivery=new.get('enable_studies_broker_delivery',False),
                                accounts_callback=new.get('enable_qa_notification_callback',False))
                encoded=base64.b64encode(code.encode()).decode()
                call=read_aws('ssm','send-command','--document-name','AWS-RunShellScript','--instance-ids',hosts[owner],
                    '--timeout-seconds','60','--parameters',json.dumps({'commands':["python3 -c \"import base64; exec(base64.b64decode('"+encoded+"'))\""]}),
                    '--comment','Read-only post-release image and owned-database readiness verification')
                commands[owner]=call['Command']['CommandId']
            finished={};until=time.monotonic()+65
            while time.monotonic()<until and len(finished)<2:
                time.sleep(3)
                for owner,c in commands.items():
                    if owner in finished:continue
                    try:check=read_aws('ssm','get-command-invocation','--command-id',c,'--instance-id',hosts[owner])
                    except ValueError as error:
                        if 'InvocationDoesNotExist' in str(error):continue
                        raise
                    if check['Status'] not in ('Pending','InProgress','Delayed'):
                        finished[owner]=check['Status']=='Success' and check['ResponseCode']==0
            if len(finished)==2 and all(finished.values()):break
            if time.monotonic()>=deadline:raise ValueError('QA service readiness failed; accepted manifest remains unchanged. Review or revert the release; databases are never rolled back automatically.')
            time.sleep(15)
        # Commit acceptance only after both running images and readiness checks pass.
        read_aws('s3api','put-object','--bucket',release_bucket,'--key',release_key,'--expected-bucket-owner',account,
                 '--body',str(inputs),'--if-match',metadata['ETag'],'--server-side-encryption','aws:kms','--ssekms-key-id',new['data_key_arn'])
        print(json.dumps({'deployment':'healthy','source_commit':sha,'services':list(OWNERS),'instances_recreated':False,'infrastructure_changed':False,'brokers_or_n8n_activated':False}))


if __name__=='__main__':
    try:main()
    except (ValueError,KeyError,OSError,subprocess.SubprocessError) as error:
        raise SystemExit(str(error) if isinstance(error,ValueError) else 'QA deployment failed; private values are not printed. Renew Academy credentials if required.') from None
