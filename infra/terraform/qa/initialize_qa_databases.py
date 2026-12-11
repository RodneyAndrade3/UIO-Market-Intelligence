"""Initialize only the two empty QA stores through their existing private hosts."""
import argparse
import base64
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys

from review_plan import read_aws, verify_target

ROOT=Path(__file__).resolve().parent


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder',type=Path)
    mode=parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--first-seed',action='store_true',help='Explicit initial empty-store seed; never an update/restore shortcut')
    mode.add_argument('--check',action='store_true',help='Read and record the outcome of previously submitted first-seed commands')
    args=parser.parse_args();folder=args.folder.resolve(strict=True)
    if not folder.is_relative_to(ROOT.parents[2]/'.local'):parser.error('Use the protected ignored QA directory.')
    v=json.loads((folder/'runtime-infrastructure.tfvars.json').read_text());base=json.loads((folder/'bootstrap-academy.tfvars.json').read_text());verify_target(v['expected_account_id'],base['existing_state_bucket'])
    release=folder/'service-release';publication=json.loads((release/'publication-private.json').read_text());targets=json.loads((release/'target-references.json').read_text())
    record=release/'database-first-seed-private.json'
    if args.check:
        receipts=json.loads(record.read_text())
        for owner in ('accounts-access','studies'):
            item=receipts[owner]
            result=read_aws('ssm','get-command-invocation','--command-id',item['command_id'],'--instance-id',item['instance_id'])
            (release/('first-seed-'+owner+'.log')).write_text(result.get('StandardOutputContent','')+'\n'+result.get('StandardErrorContent',''),encoding='utf-8')
            item['status']=result['Status']
            if result['Status']=='Success':
                proof=json.loads(result['StandardOutputContent'])
                if proof.get('owner')!=owner or not proof.get('tls_verified') or not proof.get('application_role_non_admin'):
                    raise ValueError('First-seed proof is incomplete; do not install the service against unverified credentials.')
        record.write_text(json.dumps(receipts,indent=2)+'\n')
        print(json.dumps({'first_seed_status':{k:v['status'] for k,v in receipts.items()}},indent=2));return
    state=json.loads((folder/'runtime-after-apply.tfstate').read_text())
    hosts=next(r for r in state['resources'] if r['mode']=='managed' and r['type']=='aws_instance' and r['name']=='application')['instances']
    instances={i['index_key']:i['attributes']['id'] for i in hosts}
    image=json.loads(subprocess.run(['docker','image','inspect','postgres:17.7-alpine'],capture_output=True,text=True,check=True).stdout)[0]['RepoDigests'][0]
    if not re.fullmatch(r'postgres@sha256:[0-9a-f]{64}',image):raise ValueError('Pin the actual PostgreSQL client manifest before first seed.')
    script=(ROOT/'runtime-ec2/bootstrap_database.py').read_bytes();encoded=base64.b64encode(script).decode('ascii')
    receipts=json.loads(record.read_text()) if record.exists() else {}
    for owner in ('accounts-access','studies'):
        bundle=publication['bundles'][owner]
        if not bundle['uploaded']:raise ValueError('The immutable owner bundle must be uploaded before initializing its credentials.')
        config={'owner':owner,'region':'us-east-1','db_host':targets['configurations'][owner]['db_host'],
                'secret_arn':bundle['arn'],'secret_version':bundle['version_id'],'client_image':image}
        digest=hashlib.sha256(json.dumps(config,sort_keys=True).encode()).hexdigest()
        if owner in receipts:
            if receipts[owner]['configuration_sha256']!=digest:raise ValueError('Existing first-seed receipt belongs to different credentials/targets; do not rotate or overwrite.')
            if receipts[owner].get('status')=='Success':continue
        else:
            payload=base64.b64encode(json.dumps(config).encode()).decode('ascii');path='/run/uio-first-seed-'+owner+'.py'
            commands=['set -eu','umask 077',f"printf '%s' '{encoded}' | base64 --decode > {path}",
                      f"printf '%s' '{payload}' | base64 --decode | python3 {path}",f"python3 -c \"from pathlib import Path; Path('{path}').unlink()\""]
            command=read_aws('ssm','send-command','--document-name','AWS-RunShellScript','--instance-ids',instances[owner],
                    '--timeout-seconds','180','--parameters',json.dumps({'commands':commands,'executionTimeout':['180']}),
                    '--comment','First seed of the approved empty '+owner+' QA database; do not repeat on existing data')
            receipts[owner]={'command_id':command['Command']['CommandId'],'instance_id':instances[owner],
                             'configuration_sha256':digest,'script_sha256':hashlib.sha256(script).hexdigest(),'status':'Submitted'}
            record.write_text(json.dumps(receipts,indent=2)+'\n')
    print(json.dumps({'first_seed_commands':{k:v['status'] for k,v in receipts.items()},'credentials_in_ssm_parameters':False,'instances_recreated':False},indent=2))


if __name__=='__main__':
    try:main()
    except (ValueError,KeyError,OSError,subprocess.SubprocessError) as error:
        raise SystemExit(str(error) if isinstance(error,ValueError) else 'First seed submission failed; inspect protected receipts. Existing data is never replaced.') from None
