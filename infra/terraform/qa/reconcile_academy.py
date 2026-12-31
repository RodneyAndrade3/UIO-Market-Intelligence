"""Reconcile only the recorded Academy bootstrap; never create cloud resources."""
import argparse
from collections import Counter
import datetime
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess

from review_plan import managed_resources, read_aws, verify_target

ROOT = Path(__file__).resolve().parent
PROTECTIONS = ('aws_s3_bucket_versioning.state', 'aws_s3_bucket_public_access_block.state',
               'aws_s3_bucket_server_side_encryption_configuration.state', 'aws_s3_bucket_policy.state')
EXPECTED = {'aws_kms_key': 2, 'aws_kms_alias': 2, 'aws_secretsmanager_secret': 2,
            **{name.split('.')[0]: 1 for name in PROTECTIONS}}


def inspect_reconciliation_plan(document):
    resources = managed_resources(document.get('planned_values', {}).get('root_module', {}))
    if Counter(item['type'] for item in resources) != EXPECTED:
        raise ValueError('The reconciled bootstrap must contain only the six original objects and four protections.')
    for item in document.get('resource_changes', []):
        change = item.get('change', {})
        if item.get('previous_address') or change.get('importing') or change.get('actions') not in (['no-op'], ['read']):
            raise ValueError('Reconciliation may not create, update, replace, delete, move or import cloud resources in its final plan.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder', type=Path, help='Existing protected private bootstrap folder')
    parser.add_argument('--reconcile-state', action='store_true', required=True,
                        help='Explicitly permit local state-only handoff/import; no cloud apply')
    args = parser.parse_args()
    folder = args.folder.resolve(strict=True)
    if not folder.is_relative_to(ROOT.parents[2] / '.local'):
        parser.error('Keep private state and inputs below the checkout .local directory.')
    if any(name.startswith('TF_CLI_ARGS') for name in os.environ) or any(os.environ.get(name) for name in (
            'AWS_ACCESS_KEY_ID', 'AWS_SECRET_ACCESS_KEY', 'AWS_SESSION_TOKEN', 'AWS_ROLE_ARN',
            'AWS_WEB_IDENTITY_TOKEN_FILE', 'TF_DATA_DIR')) or os.environ.get('TF_WORKSPACE', 'default') != 'default':
        parser.error('Use the named default profile and default workspace without overrides.')
    os.environ.update(AWS_IGNORE_CONFIGURED_ENDPOINT_URLS='true', AWS_EC2_METADATA_DISABLED='true',
                      AWS_PROFILE='default', AWS_REGION='us-east-1', TF_WORKSPACE='default')
    if (folder / 'fresh-academy-bucket-custody.json').exists():
        raise ValueError('Fresh Academy custody cannot use legacy state handoff or imports.')
    state = folder / 'bootstrap.tfstate'
    variables = json.loads((folder / 'bootstrap.tfvars.json').read_text())
    before = json.loads(state.read_text())
    objects = {r['type']+'.'+r['name']: r for r in before['resources'] if r['mode'] == 'managed'}
    base = {'aws_kms_key.state', 'aws_kms_key.data', 'aws_kms_alias.state', 'aws_kms_alias.data',
            'aws_secretsmanager_secret.owner'}
    if not base.issubset(objects) or set(objects) - base - set(PROTECTIONS) - {'aws_s3_bucket.state'}:
        raise ValueError('Unexpected partial bootstrap inventory; refuse automatic adoption.')
    receipt = folder / 'academy-bucket-custody.json'
    if 'aws_s3_bucket.state' in objects:
        instance = objects['aws_s3_bucket.state']['instances']
        if len(instance) != 1 or instance[0].get('index_key') is not None:
            raise ValueError('Only the exact original singleton bucket may be handed off.')
        bucket = instance[0]['attributes']['id']
    else:
        if not receipt.exists(): raise ValueError('Missing bucket custody receipt; do not guess its identity.')
        bucket = json.loads(receipt.read_text())['bucket']
    account = variables['expected_account_id']
    if not bucket.startswith('uio-qa-tfstate-'): raise ValueError('Unexpected state bucket identity.')
    verify_target(account, bucket)
    key = objects['aws_kms_key.state']['instances'][0]['attributes']['arn']
    bucket_args = ['--bucket', bucket, '--expected-bucket-owner', account]
    rules = read_aws('s3api', 'get-bucket-encryption', *bucket_args)['ServerSideEncryptionConfiguration']['Rules']
    if not any(rule['ApplyServerSideEncryptionByDefault'] == {'SSEAlgorithm': 'aws:kms', 'KMSMasterKeyID': key} for rule in rules):
        raise ValueError('Existing state encryption differs from its recorded key.')
    policy = json.loads(read_aws('s3api', 'get-bucket-policy', *bucket_args)['Policy'])
    if not any(s.get('Effect') == 'Deny' and s.get('Principal') == '*' and s.get('Action') == 's3:*'
               and s.get('Condition', {}).get('Bool', {}).get('aws:SecureTransport') in ('false', False)
               and set(s.get('Resource', [])) == {f'arn:aws:s3:::{bucket}', f'arn:aws:s3:::{bucket}/*'} for s in policy['Statement']):
        raise ValueError('The original TLS-only bucket policy must be verified before handoff.')
    profile = read_aws('iam', 'get-instance-profile', '--instance-profile-name', 'LabInstanceProfile')['InstanceProfile']
    if profile['Arn'] != f'arn:aws:iam::{account}:instance-profile/LabInstanceProfile' or [r['Arn'] for r in profile['Roles']] != [f'arn:aws:iam::{account}:role/LabRole']:
        raise ValueError('The Academy profile must resolve to the exact existing LabRole in this account.')
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%SZ')
    backup = folder / ('pre-academy-state-'+stamp+'.json')
    shutil.copy2(state, backup)
    # This receipt preserves bucket custody outside the provider's unsupported lifecycle read.
    receipt.write_text(json.dumps({'bucket': bucket, 'account': account, 'state_backup': backup.name,
                                  'state_sha256': hashlib.sha256(backup.read_bytes()).hexdigest(),
                                  'lifecycle': 'external-preserved-no-delete', 'protections': list(PROTECTIONS)}, indent=2)+'\n')
    variables.update(iam_mode='academy', existing_state_bucket=bucket)
    inputs = folder / 'bootstrap-academy.tfvars.json'
    inputs.write_text(json.dumps(variables, indent=2)+'\n')
    tf = ['terraform', '-chdir='+str(ROOT/'bootstrap')]
    log = folder / 'academy-reconciliation.log'
    def run(arguments):
        result = subprocess.run([*tf, *arguments], capture_output=True, text=True)
        with log.open('a', encoding='utf-8') as output: output.write(result.stdout+'\n'+result.stderr+'\n')
        if result.returncode: raise ValueError('State reconciliation stopped; inspect the protected log and backup. No cloud apply was executed.')
        return result.stdout
    run(['init', '-reconfigure', '-input=false', '-lockfile=readonly', '-backend-config=path='+str(state)])
    if 'aws_s3_bucket.state' in objects:
        run(['state', 'rm', '-dry-run', 'aws_s3_bucket.state'])
        # Local bookkeeping only: never calls DeleteBucket or changes Object Lock.
        run(['state', 'rm', '-lock-timeout=30s', 'aws_s3_bucket.state'])
    for address in PROTECTIONS:
        if address not in objects:
            run(['import', '-input=false', '-lock-timeout=30s', '-var-file='+str(inputs), address, bucket])
    plan = folder / 'bootstrap-academy.tfplan'
    run(['plan', '-input=false', '-lock-timeout=30s', '-var-file='+str(inputs), '-out='+str(plan)])
    inspect_reconciliation_plan(json.loads(run(['show', '-json', str(plan)])))
    after = json.loads(state.read_text())
    after_objects = {r['type']+'.'+r['name']:r for r in after['resources'] if r['mode'] == 'managed'}
    for address in base:
        if [i['attributes']['id'] for i in objects[address]['instances']] != [i['attributes']['id'] for i in after_objects[address]['instances']]:
            raise ValueError('An original object identity changed; stop and review the protected state backup.')
    summary = {'status':'reconciled-no-cloud-changes', 'original_objects_preserved':7,
               'managed_objects':10, 'bucket_lifecycle':'external-preserved', 'bucket_protections':'terraform-managed',
               'iam_mode':'academy-existing-shared-LabRole', 'instances_created':0, 'plan_sha256':hashlib.sha256(plan.read_bytes()).hexdigest()}
    (folder/'academy-reconciliation-review.json').write_text(json.dumps(summary, indent=2)+'\n')
    print(json.dumps(summary, indent=2))


if __name__ == '__main__':
    try: main()
    except (ValueError, OSError, KeyError, subprocess.SubprocessError) as error:
        raise SystemExit(str(error) if isinstance(error, ValueError) else 'Reconciliation stopped; inspect protected custody files locally.') from None
