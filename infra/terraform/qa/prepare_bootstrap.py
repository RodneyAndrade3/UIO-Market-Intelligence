"""Create a private account-bound bootstrap plan. Never execute AWS creation."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import re

from academy_custody import PREFIX, RECEIPT, inspect_creation, verify_custody, verify_fresh_account

from review_plan import read_aws, managed_resources

ROOT = Path(__file__).resolve().parent
ALLOWED = {'aws_kms_key', 'aws_kms_alias', 'aws_s3_bucket', 'aws_s3_bucket_versioning',
           'aws_s3_bucket_public_access_block', 'aws_s3_bucket_server_side_encryption_configuration',
           'aws_s3_bucket_policy', 'aws_iam_role', 'aws_iam_instance_profile',
           'aws_iam_role_policy_attachment', 'aws_iam_role_policy', 'aws_secretsmanager_secret'}


def inspect_plan(document):
    resources = managed_resources(document.get('planned_values', {}).get('root_module', {}))
    if not resources or any(item['type'] not in ALLOWED for item in resources):
        raise ValueError('Bootstrap plan contains an unexpected resource or no resources.')
    for item in document.get('resource_changes', []):
        change = item.get('change', {})
        if item.get('previous_address') or change.get('importing') or change.get('actions') not in (['create'], ['no-op'], ['read']):
            raise ValueError('Bootstrap creation must not update, delete, replace, move or import resources.')
    return {kind: sum(item['type'] == kind for item in resources) for kind in sorted(ALLOWED)
            if any(item['type'] == kind for item in resources)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('destination', type=Path, help='Protected ignored folder below repository .local')
    parser.add_argument('--owner', required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--request-academy-bucket', action='store_true', help='Reserve a random name locally only')
    mode.add_argument('--academy', action='store_true', help='Plan against the recorded external state bucket')
    args = parser.parse_args()
    academy = args.academy or args.request_academy_bucket
    folder = args.destination.resolve()
    if not folder.is_relative_to(ROOT.parents[2] / '.local') or not folder.is_dir():
        parser.error('Use an existing protected private folder below repository .local.')
    if not args.owner.strip(): parser.error('Supply the approved owner tag.')
    if any(name.startswith('TF_CLI_ARGS') for name in os.environ) or any(os.environ.get(name) for name in (
            'AWS_ACCESS_KEY_ID', 'AWS_SECRET_ACCESS_KEY', 'AWS_SESSION_TOKEN', 'AWS_ROLE_ARN',
            'AWS_WEB_IDENTITY_TOKEN_FILE', 'TF_DATA_DIR')) or os.environ.get('TF_WORKSPACE','default') != 'default':
        parser.error('Use the named default profile/default workspace without credential or CLI overrides.')
    account = os.environ['UIO_QA_ACCOUNT_ID']
    if not re.fullmatch('[0-9]{12}', account):
        parser.error('Set the private approved QA account ID.')
    if academy and not account.endswith('3748'):
        parser.error('Use only the approved new Academy account ending in 3748.')
    if not academy and account.endswith('3748'):
        parser.error('Lab 3748 requires --request-academy-bucket or --academy.')
    if any(folder.glob('bootstrap.tfstate*')) or (folder / 'academy-bucket-custody.json').exists():
        parser.error('Existing state or recovery custody requires separate review.')
    if academy and any((folder / f).exists() for f in ('bootstrap.tfvars.json', 'academy-reconciliation-review.json')):
        parser.error('Legacy creation inputs require separate review.')
    if not academy and (folder / RECEIPT).exists():
        parser.error('Use the Academy custody workflow in this directory.')
    os.environ.update(AWS_IGNORE_CONFIGURED_ENDPOINT_URLS='true', AWS_EC2_METADATA_DISABLED='true',
                      AWS_PROFILE='default', AWS_REGION='us-east-1', TF_WORKSPACE='default')
    identity = read_aws('sts', 'get-caller-identity')
    if identity['Account'] != account or not identity['Arn'].startswith(f'arn:aws:sts::{account}:assumed-role/voclabs/'):
        raise ValueError('The authenticated account/role differs from the private expected QA target.')
    roles = read_aws('iam', 'list-roles')['Roles']
    operator = next((r['Arn'] for r in roles if r['RoleName'] == 'voclabs'), None)
    if not operator: raise ValueError('The operator role cannot be verified from permitted metadata.')
    if any(r['RoleName'].startswith('uio-qa-') for r in roles):
        raise ValueError('Existing QA roles require inventory/state review; bootstrap will not adopt them.')
    if not academy and any(b['Name'].startswith(PREFIX) for b in read_aws('s3api','list-buckets')['Buckets']):
        raise ValueError('A QA state bucket already exists; do not initialize another bootstrap.')
    aliases = read_aws('kms','list-aliases')['Aliases']
    if any(a['AliasName'] in ('alias/uio-qa-state','alias/uio-qa-data') for a in aliases):
        raise ValueError('QA encryption aliases already exist; review their state before planning creation.')
    state = folder / 'bootstrap.tfstate'
    values = {'expected_account_id': account, 'operator_role_arn': operator, 'owner': args.owner}
    if academy:
        verify_fresh_account(account)
        bucket = verify_custody(folder, account, args.owner, request=args.request_academy_bucket)
        if args.request_academy_bucket:
            print('Private custody request recorded. No cloud changes or Terraform plan.')
            return
        values.update(iam_mode='academy', existing_state_bucket=bucket)
    variables = folder / ('bootstrap-academy.tfvars.json' if academy else 'bootstrap.tfvars.json')
    variables.write_text(json.dumps(values, indent=2)+'\n', encoding='utf-8')
    terraform = ['terraform', '-chdir='+str(ROOT/'bootstrap')]
    log = folder / 'bootstrap-plan.log'
    def run(arguments):
        result = subprocess.run([*terraform,*arguments], capture_output=True, text=True)
        with log.open('a',encoding='utf-8') as output: output.write(result.stdout+'\n'+result.stderr+'\n')
        if result.returncode: raise ValueError('Terraform failed; inspect the protected bootstrap-plan.log locally.')
        return result.stdout
    run(['init','-reconfigure','-input=false','-lockfile=readonly','-backend-config=path='+str(state)])
    plan = folder/'bootstrap.tfplan'
    run(['plan','-input=false','-lock-timeout=30s','-var-file='+str(variables),'-out='+str(plan)])
    # Plan JSON stays in memory; neither raw plan nor target identifiers enter shared output.
    rendered = subprocess.run([*terraform,'show','-json',str(plan)],capture_output=True,text=True,check=True)
    document = json.loads(rendered.stdout)
    counts = inspect_plan(document)
    if academy:
        inspect_creation(document, counts, bucket)
    summary = {'kind':'real-account-bootstrap-plan','resource_counts':counts,'total_managed':sum(counts.values()),
               'instances':0,'aws_creation_executed':False,'plan_sha256':hashlib.sha256(plan.read_bytes()).hexdigest(),
               'permission_gate':'External custody and existing LabRole verified; review KMS and S3 permissions.' if academy else
                                 'IAM role creation/PassRole still require effective lab authorization; simulation is inconclusive.',
               'next':'Review/authorize bootstrap first. Its outputs feed retained/runtime plans. No apply command is implemented here.'}
    (folder/'bootstrap-review.json').write_text(json.dumps(summary,indent=2)+'\n',encoding='utf-8')
    print(json.dumps(summary,indent=2))


if __name__ == '__main__':
    try: main()
    except (ValueError,KeyError,OSError,subprocess.SubprocessError) as error:
        raise SystemExit(str(error) if isinstance(error,ValueError) else 'Bootstrap preparation failed; inspect protected inputs locally.') from None
