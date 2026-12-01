"""Publish only the two verified owner images and pinned private application bundles."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import uuid

from review_plan import read_aws, verify_target

ROOT=Path(__file__).resolve().parent
OWNERS=('accounts-access','studies')


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder',type=Path)
    parser.add_argument('--publish-images',action='store_true')
    parser.add_argument('--upload-owner-bundles',action='store_true')
    args=parser.parse_args();folder=args.folder.resolve(strict=True)
    if not folder.is_relative_to(ROOT.parents[2]/'.local'):parser.error('Use the existing protected QA directory.')
    if not args.publish_images and not args.upload_owner_bundles:parser.error('Explicitly select the reviewed publication step.')
    os.environ.update(AWS_IGNORE_CONFIGURED_ENDPOINT_URLS='true',AWS_EC2_METADATA_DISABLED='true')
    v=json.loads((folder/'runtime-infrastructure.tfvars.json').read_text());b=json.loads((folder/'bootstrap-academy.tfvars.json').read_text());verify_target(v['expected_account_id'],b['existing_state_bucket'])
    release=folder/'service-release';material=json.loads((release/'material-review.json').read_text())
    for name,digest in material['private_file_sha256'].items():
        if hashlib.sha256((release/name).read_bytes()).hexdigest()!=digest:raise ValueError('Private material changed; refuse to rotate accepted credentials.')
    references=json.loads((release/'target-references.json').read_text())
    receipt=release/'publication-private.json'
    published=json.loads(receipt.read_text()) if receipt.exists() else {'images':{},'bundles':{}}
    def save():receipt.write_text(json.dumps(published,indent=2)+'\n')
    source=subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip()
    for owner in OWNERS:
        if subprocess.run(['git','diff','--quiet','HEAD','--','services/'+owner]).returncode:raise ValueError('Application source must be committed and reviewed before building images.')
    if args.publish_images:
        registry=v['expected_account_id']+'.dkr.ecr.us-east-1.amazonaws.com'
        with tempfile.TemporaryDirectory(prefix='ecr-login-',dir=release) as docker_config:
            if not Path(docker_config).resolve().is_relative_to(release):raise ValueError('Unexpected temporary credential path.')
            token=subprocess.run(['aws','ecr','get-login-password','--profile','default','--region','us-east-1'],capture_output=True,check=True).stdout
            subprocess.run(['docker','--config',docker_config,'login','--username','AWS','--password-stdin',registry],input=token,capture_output=True,check=True)
            for owner in OWNERS:
                repo=read_aws('ecr','describe-repositories','--registry-id',v['expected_account_id'],'--repository-names','uio/qa/'+owner)['repositories'][0]
                if repo['imageTagMutability']!='IMMUTABLE' or repo['encryptionConfiguration']['kmsKey']!=v['data_key_arn']:raise ValueError('Owner image repository differs from its protected retained contract.')
                if owner in published['images']:
                    old=published['images'][owner]
                    if old['source_commit']!=source:raise ValueError('This first-release receipt already belongs to another source commit; review a new release separately.')
                    image=read_aws('ecr','describe-images','--repository-name','uio/qa/'+owner,'--image-ids','imageDigest='+old['digest'])['imageDetails'][0]
                    if source not in image.get('imageTags',[]):raise ValueError('Existing image provenance changed.')
                    continue
                tag=repo['repositoryUri']+':'+source
                with (release/(owner+'-image-build-push.log')).open('w',encoding='utf-8') as log:
                    result=subprocess.run(['docker','build','--label','org.opencontainers.image.revision='+source,'--label','org.opencontainers.image.source=https://github.com/RodneyAndrade3/UIO-Market-Intelligence','--tag',tag,str(ROOT.parents[2]/'services'/owner)],stdout=log,stderr=subprocess.STDOUT)
                    if result.returncode:raise ValueError('Owner image build failed; inspect the protected build log.')
                    result=subprocess.run(['docker','--config',docker_config,'push',tag],stdout=log,stderr=subprocess.STDOUT)
                    if result.returncode:raise ValueError('Owner image publication failed; no mutable tag or dependency shortcut will be used.')
                actual=read_aws('ecr','describe-images','--repository-name','uio/qa/'+owner,'--image-ids','imageTag='+source)['imageDetails'][0]
                local=json.loads(subprocess.run(['docker','image','inspect',tag],capture_output=True,text=True,check=True).stdout)[0]
                if repo['repositoryUri']+'@'+actual['imageDigest'] not in local.get('RepoDigests',[]):raise ValueError('Published ECR manifest must match the actual locally pushed artifact.')
                published['images'][owner]={'digest':actual['imageDigest'],'source_commit':source};save()
    if args.upload_owner_bundles:
        for owner in OWNERS:
            path=release/(owner+'-bundle.json');arn=references['secret_arns'][owner]
            if not arn.startswith('arn:aws:secretsmanager:us-east-1:'+v['expected_account_id']+':secret:uio/qa/'+owner+'-'):raise ValueError('Unexpected owner bundle target.')
            if owner not in published['bundles']:
                metadata=read_aws('secretsmanager','describe-secret','--secret-id',arn)
                if metadata.get('VersionIdsToStages'):raise ValueError('An existing owner secret may not be replaced by first-release publication.')
                published['bundles'][owner]={'arn':arn,'version_id':str(uuid.uuid4()),'sha256':hashlib.sha256(path.read_bytes()).hexdigest(),'uploaded':False};save()
            item=published['bundles'][owner]
            if hashlib.sha256(path.read_bytes()).hexdigest()!=item['sha256']:raise ValueError('Owner bundle differs from its immutable publication receipt.')
            if not item['uploaded']:
                result=read_aws('secretsmanager','put-secret-value','--secret-id',arn,'--client-request-token',item['version_id'],'--secret-string','file://'+str(path))
                if result['ARN']!=arn or result['VersionId']!=item['version_id']:raise ValueError('Owner bundle publication returned an unexpected identity.')
                item['uploaded']=True;save()
    print(json.dumps({'images_published':sorted(published['images']),'owner_bundles_uploaded':[k for k,v in published['bundles'].items() if v['uploaded']],'source_commit':source,'instances_or_databases_recreated':False},indent=2))


if __name__=='__main__':
    try:main()
    except (ValueError,KeyError,OSError,subprocess.SubprocessError) as error:
        raise SystemExit(str(error) if isinstance(error,ValueError) else 'Owner publication failed; inspect protected logs locally.') from None
