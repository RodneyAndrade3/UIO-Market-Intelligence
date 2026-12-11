"""Configure only the qa deployment environment; credentials never enter Git or output."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile

from review_plan import read_aws, verify_target

ROOT=Path(__file__).resolve().parent
REPOSITORY='RodneyAndrade3/UIO-Market-Intelligence'


def main():
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('folder',type=Path);parser.add_argument('--gh',type=Path,required=True)
    mode=parser.add_mutually_exclusive_group(required=True);mode.add_argument('--configure-first',action='store_true');mode.add_argument('--refresh-session',action='store_true')
    args=parser.parse_args();folder=args.folder.resolve(strict=True)
    if not folder.is_relative_to(ROOT.parents[2]/'.local'):parser.error('Use the protected ignored QA directory.')
    v=json.loads((folder/'runtime-services.tfvars.json').read_text());base=json.loads((folder/'bootstrap-academy.tfvars.json').read_text());retained=json.loads((folder/'retained-release.tfvars.json').read_text())
    verify_target(v['expected_account_id'],base['existing_state_bucket'])
    origin=subprocess.check_output(['git','remote','get-url','origin'],text=True).strip().removesuffix('.git').rstrip('/')
    if origin!='https://github.com/'+REPOSITORY:raise ValueError('GitHub deployment configuration is restricted to the approved repository.')
    credential=subprocess.run(['git','credential','fill'],input='protocol=https\nhost=github.com\nusername=RodneyAndrade3\n\n',capture_output=True,text=True,
                              env=dict(os.environ,GIT_TERMINAL_PROMPT='0',GCM_INTERACTIVE='never'))
    if credential.returncode:raise ValueError('Authenticate the repository owner in Git Credential Manager before configuring QA.')
    fields=dict(line.split('=',1) for line in credential.stdout.splitlines() if '=' in line)
    if not fields.get('password'):raise ValueError('The local GitHub connection did not provide the required owner authorization.')
    env=dict(os.environ,GH_HOST='github.com',GH_TOKEN=fields['password'],GH_PROMPT_DISABLED='1');env.pop('GH_DEBUG',None)
    def gh(arguments,body=None,allow_missing=False):
        result=subprocess.run([str(args.gh.resolve()),*arguments],input=body,capture_output=True,env=env)
        if result.returncode:
            if allow_missing and b'HTTP 404' in result.stderr:return None
            raise ValueError('GitHub QA environment operation failed; credentials and API response bodies are not printed.')
        return json.loads(result.stdout) if arguments[0]=='api' and result.stdout.strip() else {}
    repo=gh(['api','repos/'+REPOSITORY])
    if repo['full_name']!=REPOSITORY or not repo.get('permissions',{}).get('admin'):raise ValueError('Repository administration permission is required for QA environment secrets.')
    receipt=folder/'github-qa-connection-private.json'
    if args.refresh_session and not receipt.exists():raise ValueError('Configure and verify the QA environment before refreshing only its session.')
    exported=subprocess.run(['aws','configure','export-credentials','--profile','default','--format','process'],capture_output=True,text=True,check=True)
    credentials=json.loads(exported.stdout)
    if not all(credentials.get(k) for k in ('AccessKeyId','SecretAccessKey','SessionToken')):raise ValueError('Only temporary Academy session credentials may be connected.')
    if args.configure_first:
        existing=gh(['api','repos/'+REPOSITORY+'/environments/qa'],allow_missing=True)
        if existing and existing.get('protection_rules'):raise ValueError('The existing QA environment has approval rules; review them before enabling automatic deployments.')
        if existing:
            policies=gh(['api','repos/'+REPOSITORY+'/environments/qa/deployment-branch-policies'])['branch_policies']
            if any(p['name']!='qa' or p.get('type','branch')!='branch' for p in policies):raise ValueError('Existing QA branch permissions need separate review before storing deployment credentials.')
        gh(['api','--method','PUT','repos/'+REPOSITORY+'/environments/qa','--input','-'],json.dumps({'wait_timer':0,'deployment_branch_policy':{'protected_branches':False,'custom_branch_policies':True}}).encode())
        policies=gh(['api','repos/'+REPOSITORY+'/environments/qa/deployment-branch-policies'])['branch_policies']
        if not any(p['name']=='qa' for p in policies):
            gh(['api','--method','POST','repos/'+REPOSITORY+'/environments/qa/deployment-branch-policies','--input','-'],json.dumps({'name':'qa','type':'branch'}).encode())
        bootstrap_state=json.loads((folder/'bootstrap.tfstate').read_text());state_key=next(r for r in bootstrap_state['resources'] if r['type']=='aws_kms_key' and r['name']=='state')['instances'][0]['attributes']['arn']
        manifest_key='qa/ec2/releases/accepted-runtime.json';bucket=retained['recovery_bucket']
        try:read_aws('s3api','head-object','--bucket',bucket,'--key',manifest_key,'--expected-bucket-owner',v['expected_account_id'])
        except ValueError as error:
            if not any(x in str(error) for x in ('404','NotFound')):raise
            read_aws('s3api','put-object','--bucket',bucket,'--key',manifest_key,'--expected-bucket-owner',v['expected_account_id'],
                     '--body',str(folder/'runtime-services.tfvars.json'),'--if-none-match','*','--server-side-encryption','aws:kms','--ssekms-key-id',v['data_key_arn'])
        settings={'UIO_QA_ACCOUNT_ID':v['expected_account_id'],'UIO_QA_STATE_BUCKET':base['existing_state_bucket'],
                  'UIO_QA_STATE_KEY_ARN':state_key,'UIO_QA_RELEASE_BUCKET':bucket,'UIO_QA_RELEASE_MANIFEST_KEY':manifest_key}
        for key,value in settings.items():gh(['secret','set',key,'--env','qa','--repo',REPOSITORY],value.encode())
    for key,field in [('AWS_ACCESS_KEY_ID','AccessKeyId'),('AWS_SECRET_ACCESS_KEY','SecretAccessKey'),('AWS_SESSION_TOKEN','SessionToken')]:
        gh(['secret','set',key,'--env','qa','--repo',REPOSITORY],credentials[field].encode())
    secrets=gh(['api','repos/'+REPOSITORY+'/environments/qa/secrets'])
    required={'AWS_ACCESS_KEY_ID','AWS_SECRET_ACCESS_KEY','AWS_SESSION_TOKEN','UIO_QA_ACCOUNT_ID','UIO_QA_STATE_BUCKET','UIO_QA_STATE_KEY_ARN','UIO_QA_RELEASE_BUCKET','UIO_QA_RELEASE_MANIFEST_KEY'}
    if not required.issubset({s['name'] for s in secrets['secrets']}):raise ValueError('QA deployment environment secrets are incomplete.')
    policies=gh(['api','repos/'+REPOSITORY+'/environments/qa/deployment-branch-policies'])['branch_policies']
    if len(policies)!=1 or policies[0]['name']!='qa' or policies[0].get('type','branch')!='branch':raise ValueError('Deployment secrets must be available only to the exact qa branch.')
    result={'repository':REPOSITORY,'environment':'qa','allowed_branch':'qa','required_secret_names_verified':sorted(required),
            'credentials_are_temporary':True,'credential_expiration':credentials.get('Expiration'),'deployment_after':'qa push with all required CI jobs successful',
            'workflow_activation':'After the reviewed workflow reaches qa through a promotion PR','account_migration':'Only after explicit authorization when credits require moving accounts; never implicit on credential expiry.'}
    receipt.write_text(json.dumps(result,indent=2)+'\n');print(json.dumps({k:v for k,v in result.items() if k!='credential_expiration'},indent=2))


if __name__=='__main__':
    try:main()
    except (ValueError,KeyError,OSError,subprocess.SubprocessError) as error:
        raise SystemExit(str(error) if isinstance(error,ValueError) else 'GitHub QA connection failed; no credential values are printed.') from None
