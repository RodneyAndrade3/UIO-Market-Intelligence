"""Prepare scoped release assets on Academy; preserve the existing runtime and state."""
import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys

from academy_custody import RECEIPT, verify_applied_custody
from review_plan import managed_resources, read_aws, verify_target

ROOT = Path(__file__).resolve().parent
EXPECTED = {'aws_ecr_repository':2, 'aws_cloudwatch_log_group':2, 'terraform_data':3,
            'aws_s3_bucket_public_access_block':1, 'aws_s3_bucket_versioning':1,
            'aws_s3_bucket_server_side_encryption_configuration':1, 'aws_s3_bucket_policy':1}


def inspect_plan(document):
    if Counter(x['type'] for x in managed_resources(document.get('planned_values',{}).get('root_module',{}))) != EXPECTED:
        raise ValueError('Retained EC2 assets may only include two images/logs, recovery protections and state fences.')
    for item in document.get('resource_changes',[]):
        change=item.get('change',{})
        if item.get('previous_address') or change.get('importing') or change.get('actions') not in (['create'],['no-op'],['read']):
            raise ValueError('Retained preparation must not update, delete, replace, move or adopt other resources.')


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder',type=Path)
    parser.add_argument('--create-recovery-storage',action='store_true',help='Explicitly create only the dedicated recovery bucket and its protections if absent')
    args=parser.parse_args();folder=args.folder.resolve(strict=True)
    if not folder.is_relative_to(ROOT.parents[2]/'.local'):parser.error('Use the existing protected ignored QA directory.')
    v=json.loads((folder/'runtime-infrastructure.tfvars.json').read_text());base=json.loads((folder/'bootstrap-academy.tfvars.json').read_text())
    account=v['expected_account_id'];verify_target(account,base['existing_state_bucket'])
    state=json.loads((folder/'bootstrap.tfstate').read_text())
    if (folder / RECEIPT).exists() or account.endswith('3748'):
        if account != base['expected_account_id'] or v['owner'] != base['owner']:
            raise ValueError('Runtime account or owner differs from fresh bootstrap custody.')
        verify_applied_custody(folder, base, state)
    state_key=next(r for r in state['resources'] if r['type']=='aws_kms_key' and r['name']=='state')['instances'][0]['attributes']['arn']
    bucket='uio-qa-recovery-'+account+'-ec2';receipt=folder/'recovery-bucket-custody.json'
    exists=any(b['Name']==bucket for b in read_aws('s3api','list-buckets')['Buckets'])
    if not exists:
        if receipt.exists():raise ValueError('A recorded recovery bucket disappeared; do not silently recreate lost backup custody.')
        if not args.create_recovery_storage:raise ValueError('Dedicated recovery storage is absent; review and explicitly authorize its creation.')
        receipt.write_text(json.dumps({'bucket':bucket,'account':account,'lifecycle':'external-preserved','status':'creating'},indent=2)+'\n')
        read_aws('s3api','create-bucket','--bucket',bucket)
        tags={'Project':'UIO-Market-Intelligence','Environment':'qa','Service':'recovery','Owner':v['owner'],'ManagedBy':'Terraform'}
        read_aws('s3api','put-bucket-tagging','--bucket',bucket,'--expected-bucket-owner',account,
                 '--tagging',json.dumps({'TagSet':[{'Key':k,'Value':value} for k,value in tags.items()]}))
        common=['--bucket',bucket,'--expected-bucket-owner',account]
        read_aws('s3api','put-public-access-block',*common,'--public-access-block-configuration','BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true')
        read_aws('s3api','put-bucket-versioning',*common,'--versioning-configuration','Status=Enabled')
        read_aws('s3api','put-bucket-encryption',*common,'--server-side-encryption-configuration',json.dumps({'Rules':[{'ApplyServerSideEncryptionByDefault':{'SSEAlgorithm':'aws:kms','KMSMasterKeyID':v['data_key_arn']},'BucketKeyEnabled':True}]}))
        read_aws('s3api','put-bucket-policy',*common,'--policy',json.dumps({'Version':'2012-10-17','Statement':[{'Sid':'RequireTLS','Effect':'Deny','Principal':'*','Action':'s3:*','Resource':[f'arn:aws:s3:::{bucket}',f'arn:aws:s3:::{bucket}/*'],'Condition':{'Bool':{'aws:SecureTransport':'false'}}}]}))
        receipt.write_text(json.dumps({'bucket':bucket,'account':account,'lifecycle':'external-preserved','status':'protected','protections_owner':'qa/ec2/retained'},indent=2)+'\n')
    if exists and receipt.exists() and json.loads(receipt.read_text()).get('status')=='creating':
        # Resume only the exact bucket whose creation was recorded before the API call,
        # after independently checking its account and complete ownership tags.
        common=['--bucket',bucket,'--expected-bucket-owner',account]
        existing_tags={t['Key']:t['Value'] for t in read_aws('s3api','get-bucket-tagging',*common)['TagSet']}
        if any(existing_tags.get(k)!=value for k,value in {'Project':'UIO-Market-Intelligence','Environment':'qa','Service':'recovery','Owner':v['owner'],'ManagedBy':'Terraform'}.items()):raise ValueError('Partial recovery custody has unexpected tags; stop instead of adopting storage.')
        read_aws('s3api','put-public-access-block',*common,'--public-access-block-configuration','BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true')
        read_aws('s3api','put-bucket-versioning',*common,'--versioning-configuration','Status=Enabled')
        read_aws('s3api','put-bucket-encryption',*common,'--server-side-encryption-configuration',json.dumps({'Rules':[{'ApplyServerSideEncryptionByDefault':{'SSEAlgorithm':'aws:kms','KMSMasterKeyID':v['data_key_arn']},'BucketKeyEnabled':True}]}))
        read_aws('s3api','put-bucket-policy',*common,'--policy',json.dumps({'Version':'2012-10-17','Statement':[{'Sid':'RequireTLS','Effect':'Deny','Principal':'*','Action':'s3:*','Resource':[f'arn:aws:s3:::{bucket}',f'arn:aws:s3:::{bucket}/*'],'Condition':{'Bool':{'aws:SecureTransport':'false'}}}]}))
        receipt.write_text(json.dumps({'bucket':bucket,'account':account,'lifecycle':'external-preserved','status':'protected','protections_owner':'qa/ec2/retained'},indent=2)+'\n')
    if not receipt.exists() or json.loads(receipt.read_text()).get('status')!='protected':raise ValueError('Existing recovery storage requires its completed dedicated custody receipt; no automatic adoption.')
    common=['--bucket',bucket,'--expected-bucket-owner',account]
    tags={t['Key']:t['Value'] for t in read_aws('s3api','get-bucket-tagging',*common)['TagSet']}
    if any(tags.get(k)!=value for k,value in {'Project':'UIO-Market-Intelligence','Environment':'qa','Service':'recovery','Owner':v['owner'],'ManagedBy':'Terraform'}.items()):raise ValueError('Recovery storage ownership differs from its original approved purpose.')
    if read_aws('s3api','get-bucket-location',*common)['LocationConstraint'] is not None:raise ValueError('Recovery storage region differs from the approved target.')
    inputs=folder/'retained-release.tfvars.json'
    inputs.write_text(json.dumps({k:v[k] for k in ('expected_account_id','environment','qa_stage','owner','data_key_arn')} | {'qa_topology':'ec2','recovery_bucket':bucket},indent=2)+'\n')
    env=dict(os.environ,UIO_QA_ACCOUNT_ID=account,UIO_QA_STATE_BUCKET=base['existing_state_bucket'],UIO_QA_STATE_KEY_ARN=state_key)
    result=subprocess.run([sys.executable,str(ROOT/'review_plan.py'),'retained',str(inputs),'--stage','partial','--topology','ec2'],capture_output=True,text=True,env=env)
    (folder/'retained-release-plan.log').write_text(result.stdout+'\n'+result.stderr,encoding='utf-8')
    if result.returncode:raise ValueError('Retained planning stopped; inspect the protected log. No Terraform apply was executed.')
    plan=ROOT/'retained-ec2/.terraform/creation.tfplan'
    rendered=subprocess.run(['terraform','-chdir='+str(ROOT/'retained-ec2'),'show','-json',str(plan)],capture_output=True,text=True,check=True)
    inspect_plan(json.loads(rendered.stdout))
    saved=folder/'retained-release.tfplan';saved.write_bytes(plan.read_bytes())
    summary={'kind':'two-owner-retained-assets-plan','resource_counts':EXPECTED,'total_managed':sum(EXPECTED.values()),'compute_created':0,'database_or_alb_changes':0,'deletions':0,'replacements':0,'terraform_apply_executed':False,'plan_sha256':hashlib.sha256(saved.read_bytes()).hexdigest(),'recovery_bucket_lifecycle':'external-preserved-with-managed-protections'}
    (folder/'retained-release-review.json').write_text(json.dumps(summary,indent=2)+'\n');print(json.dumps(summary,indent=2))


if __name__=='__main__':
    try:main()
    except (ValueError,KeyError,OSError,subprocess.SubprocessError) as error:
        raise SystemExit(str(error) if isinstance(error,ValueError) else 'Retained preparation failed; inspect protected inputs locally.') from None
