"""Prepare an in-place first service release; never recreate infrastructure or apply."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys

from review_plan import read_aws, verify_plan, managed_resources, verify_target

ROOT=Path(__file__).resolve().parent


def inspect_plan(document):
    verify_plan(document,'partial',topology='ec2')
    changes=[x for x in document.get('resource_changes',[]) if x['change']['actions'] not in (['no-op'],['read'])]
    expected={f'aws_ssm_{kind}.application["{owner}"]' for kind in ('document','association') for owner in ('accounts-access','studies')}
    if {x['address'] for x in changes}!=expected or any(x['change']['actions']!=['create'] for x in changes):
        raise ValueError('The first service plan may only add two SSM documents/associations; no host, database, ALB or network changes.')
    outputs=document['planned_values'].get('outputs',{})
    if outputs.get('application_release_enabled',{}).get('value') is not True:
        raise ValueError('The service plan must explicitly enable only its reviewed application release.')


def main():
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('folder',type=Path);args=parser.parse_args()
    folder=args.folder.resolve(strict=True)
    if not folder.is_relative_to(ROOT.parents[2]/'.local'):parser.error('Use the protected ignored QA directory.')
    v=json.loads((folder/'runtime-infrastructure.tfvars.json').read_text());base=json.loads((folder/'bootstrap-academy.tfvars.json').read_text());verify_target(v['expected_account_id'],base['existing_state_bucket'])
    release=folder/'service-release';published=json.loads((release/'publication-private.json').read_text());seeds=json.loads((release/'database-first-seed-private.json').read_text())
    for owner in ('accounts-access','studies'):
        if seeds[owner]['status']!='Success' or not published['bundles'][owner]['uploaded']:raise ValueError('Complete verified owner initialization and pinned bundle/image publication first.')
        image=read_aws('ecr','describe-images','--repository-name','uio/qa/'+owner,'--image-ids','imageDigest='+published['images'][owner]['digest'])['imageDetails'][0]
        if published['images'][owner]['source_commit'] not in image.get('imageTags',[]):raise ValueError('Owner artifact provenance does not match its immutable published manifest.')
    v.update(enable_application_release=True,app_digests={k:x['digest'] for k,x in published['images'].items()},application_secrets={k:{'arn':x['arn'],'version_id':x['version_id']} for k,x in published['bundles'].items()})
    inputs=folder/'runtime-services.tfvars.json';inputs.write_text(json.dumps(v,indent=2)+'\n')
    state=json.loads((folder/'bootstrap.tfstate').read_text());key=next(r for r in state['resources'] if r['type']=='aws_kms_key' and r['name']=='state')['instances'][0]['attributes']['arn']
    env=dict(os.environ,UIO_QA_ACCOUNT_ID=v['expected_account_id'],UIO_QA_STATE_BUCKET=base['existing_state_bucket'],UIO_QA_STATE_KEY_ARN=key)
    result=subprocess.run([sys.executable,str(ROOT/'review_plan.py'),'runtime',str(inputs),'--stage','partial','--topology','ec2'],capture_output=True,text=True,env=env)
    (folder/'runtime-services-plan.log').write_text(result.stdout+'\n'+result.stderr,encoding='utf-8')
    if result.returncode:raise ValueError('Service planning stopped; inspect the protected log. No apply was executed.')
    plan=ROOT/'runtime-ec2/.terraform/creation.tfplan'
    rendered=subprocess.run(['terraform','-chdir='+str(ROOT/'runtime-ec2'),'show','-json',str(plan)],capture_output=True,text=True,check=True)
    document=json.loads(rendered.stdout);inspect_plan(document)
    saved=folder/'runtime-services.tfplan';saved.write_bytes(plan.read_bytes())
    summary={'kind':'two-owner-in-place-service-release-plan','ssm_additions':4,'host_database_alb_network_changes':0,'deletions':0,'replacements':0,'public_entry':'closed','brokers_enabled':False,'n8n_enabled':False,'apply_executed':False,'plan_sha256':hashlib.sha256(saved.read_bytes()).hexdigest()}
    (folder/'runtime-services-review.json').write_text(json.dumps(summary,indent=2)+'\n');print(json.dumps(summary,indent=2))


if __name__=='__main__':
    try:main()
    except (ValueError,KeyError,OSError,subprocess.SubprocessError) as error:
        raise SystemExit(str(error) if isinstance(error,ValueError) else 'Service planning failed; inspect protected inputs locally.') from None
