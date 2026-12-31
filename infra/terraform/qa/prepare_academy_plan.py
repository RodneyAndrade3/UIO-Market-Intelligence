"""Prepare the real, closed-entry two-host Academy infrastructure plan. Never apply."""
import argparse
from collections import Counter
import datetime
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

from academy_custody import RECEIPT, verify_applied_custody
from review_plan import managed_resources, read_aws, verify_plan, verify_target

ROOT = Path(__file__).resolve().parent


def inspect_infrastructure_plan(document):
    verify_plan(document, 'partial', topology='ec2')
    resources = managed_resources(document.get('planned_values', {}).get('root_module', {}))
    counts = Counter(r['type'] for r in resources)
    if counts['aws_db_instance'] != 2 or counts['aws_lb'] != 1 or counts['aws_nat_gateway'] != 1:
        raise ValueError('The reviewed infrastructure must contain two owner databases, one ALB and one NAT.')
    if any(kind.startswith(('aws_iam_', 'aws_ssm_')) or kind in ('aws_lb_listener', 'aws_lb_listener_rule') for kind in counts):
        raise ValueError('Infrastructure phase must not create IAM identities, application releases or public listeners.')
    outputs = document['planned_values'].get('outputs', {})
    if outputs.get('application_release_enabled', {}).get('value') is not False or outputs.get('iam_mode', {}).get('value') != 'academy':
        raise ValueError('The saved plan must explicitly use Academy identity and disabled application release.')
    for item in document.get('resource_changes', []):
        if item.get('change', {}).get('actions') not in (['create'], ['no-op'], ['read']):
            raise ValueError('First infrastructure plan cannot update, remove or replace existing assets.')
    return dict(sorted(counts.items()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder', type=Path, help='Protected existing bootstrap folder')
    args = parser.parse_args()
    folder = args.folder.resolve(strict=True)
    if not folder.is_relative_to(ROOT.parents[2] / '.local'):
        parser.error('Use the existing protected bootstrap folder under .local.')
    state = json.loads((folder/'bootstrap.tfstate').read_text())
    variables = json.loads((folder/'bootstrap-academy.tfvars.json').read_text())
    resources = {r['type']+'.'+r['name']:r for r in state['resources'] if r['mode'] == 'managed'}
    account = variables['expected_account_id']; bucket = variables['existing_state_bucket']
    if (folder / RECEIPT).exists() or account.endswith('3748'):
        if variables['iam_mode'] != 'academy' or os.environ['UIO_QA_ACCOUNT_ID'] != account:
            raise ValueError('New Academy target differs from the approved account or mode.')
        verify_applied_custody(folder, variables, state)
    else:
        receipt = json.loads((folder/'academy-reconciliation-review.json').read_text())
        if receipt['status'] != 'reconciled-no-cloud-changes':
            raise ValueError('Complete and review bootstrap reconciliation first.')
        verify_target(account, bucket)
    # Fresh infrastructure only; never adopt an untracked project VPC/host/database/ALB.
    networks = read_aws('ec2', 'describe-vpcs')['Vpcs']
    for vpc in networks:
        tags = {t['Key']:t['Value'] for t in vpc.get('Tags', [])}
        if tags.get('Project') == 'UIO-Market-Intelligence' and tags.get('Environment') == 'qa':
            raise ValueError('A QA VPC already exists; reconcile runtime state before planning new infrastructure.')
    cidr = ipaddress.ip_network('10.42.0.0/16')
    if any(cidr.overlaps(ipaddress.ip_network(vpc['CidrBlock'])) for vpc in networks):
        raise ValueError('The selected private QA range overlaps an existing VPC; review another range.')
    hosts = read_aws('ec2', 'describe-instances', '--filters',
                     'Name=tag:Project,Values=UIO-Market-Intelligence', 'Name=tag:Environment,Values=qa',
                     'Name=instance-state-name,Values=pending,running,stopping,stopped,shutting-down')
    if any(r.get('Instances') for r in hosts['Reservations']): raise ValueError('Existing QA hosts must not be duplicated.')
    if any(db['DBInstanceIdentifier'].startswith('uio-qa-') for db in read_aws('rds', 'describe-db-instances')['DBInstances']):
        raise ValueError('Existing QA databases need a preservation/state review.')
    if any(lb['LoadBalancerName'] == 'uio-qa-ec2-alb' for lb in read_aws('elbv2', 'describe-load-balancers')['LoadBalancers']):
        raise ValueError('The QA ALB already exists; preserve it and review its state.')
    if any(zone['Name'].rstrip('.') == 'uio-qa.internal' for zone in read_aws('route53', 'list-hosted-zones')['HostedZones']):
        raise ValueError('Existing private QA discovery must not be duplicated.')
    ami_parameter = read_aws('ssm', 'get-parameter', '--name', '/aws/service/ecs/optimized-ami/amazon-linux-2023/recommended')['Parameter']
    ami = json.loads(ami_parameter['Value'])['image_id']
    images = read_aws('ec2', 'describe-images', '--image-ids', ami, '--owners', 'amazon')['Images']
    if len(images) != 1 or images[0]['State'] != 'available' or images[0]['Architecture'] != 'x86_64':
        raise ValueError('The pinned official Amazon host image is unavailable or incompatible.')
    now = datetime.datetime.now(datetime.timezone.utc)
    qa_url = json.loads((folder/'qa-readiness-checkpoint.json').read_text())['supabase_qa']['url'].rstrip('/')
    if not qa_url.startswith('https://') or not qa_url.endswith('.supabase.co'):
        raise ValueError('Use the verified QA project URL from the protected readiness checkpoint.')
    inputs = dict(expected_account_id=account, owner=variables['owner'], environment='qa', qa_stage='partial',
                  iam_mode='academy', enable_application_release=False,
                  data_key_arn=resources['aws_kms_key.data']['instances'][0]['attributes']['arn'],
                  network_cidr=str(cidr), private_domain='uio-qa.internal', host_ami=ami,
                  host_ami_origin='amazon-ecs', host_ami_parameter_version=ami_parameter['Version'],
                  instance_profiles={owner:'LabInstanceProfile' for owner in ('accounts-access','studies')},
                  app_digests=None, application_secrets=None, qa_public_hostname=None, listener_certificate_arn=None,
                  qa_auth=dict(issuer=qa_url+'/auth/v1', jwks_uri=qa_url+'/auth/v1/.well-known/jwks.json',
                               audience='authenticated', user_uri=qa_url+'/auth/v1/user'),
                  recovery={owner:dict(snapshot_arn=None, final_snapshot_name=f'uio-qa-{owner}-'+now.strftime('%Y%m%d%H%M%S'))
                            for owner in ('accounts-access','studies')})
    private_inputs = folder/'runtime-infrastructure.tfvars.json'
    private_inputs.write_text(json.dumps(inputs, indent=2)+'\n')
    env = dict(os.environ, UIO_QA_ACCOUNT_ID=account, UIO_QA_STATE_BUCKET=bucket,
               UIO_QA_STATE_KEY_ARN=resources['aws_kms_key.state']['instances'][0]['attributes']['arn'])
    operation = subprocess.run([sys.executable, str(ROOT/'review_plan.py'), 'runtime', str(private_inputs),
                                '--stage', 'partial', '--topology', 'ec2'], capture_output=True, text=True, env=env)
    (folder/'runtime-infrastructure-plan.log').write_text(operation.stdout+'\n'+operation.stderr, encoding='utf-8')
    if operation.returncode: raise ValueError('Real runtime planning stopped; inspect the protected plan log. No apply was executed.')
    saved = folder/'runtime-infrastructure.tfplan'
    shutil.copy2(ROOT/'runtime-ec2/.terraform/creation.tfplan', saved)
    rendered = subprocess.run(['terraform', '-chdir='+str(ROOT/'runtime-ec2'), 'show', '-json', str(saved)],
                              capture_output=True, text=True, check=True)
    document = json.loads(rendered.stdout)
    counts = inspect_infrastructure_plan(document)
    summary = dict(kind='real-account-infrastructure-plan', generated_utc=now.isoformat(),
                   total_managed=sum(counts.values()), resource_counts=counts, ec2_instances=2, databases=2,
                   iam_mode='existing-shared-LabRole', public_entry='closed-no-listener',
                   applications='not-released', brokers=False, n8n=False, apply_executed=False,
                   creates=sum(x['change']['actions']==['create'] for x in document.get('resource_changes', [])),
                   updates=0, deletes=0, replacements=0, plan_sha256=hashlib.sha256(saved.read_bytes()).hexdigest(),
                   authorization='STOP: explicit user approval required before runtime apply',
                   remaining_acceptance=['EC2/SSM boot validation', 'published images and pinned private bundles',
                                         'database owner initialization', 'QA authentication acceptance', 'assigned public domain and certificate'])
    (folder/'runtime-infrastructure-review.json').write_text(json.dumps(summary, indent=2)+'\n')
    print(json.dumps(summary, indent=2))


if __name__ == '__main__':
    try: main()
    except (ValueError, OSError, KeyError, subprocess.SubprocessError) as error:
        raise SystemExit(str(error) if isinstance(error, ValueError) else 'Planning stopped; inspect protected inputs/logs locally.') from None
