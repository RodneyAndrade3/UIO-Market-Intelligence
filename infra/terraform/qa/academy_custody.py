"""Fresh Academy state custody. All AWS operations here are read-only."""
import json
import re
import secrets

from reconcile_academy import EXPECTED, PROTECTIONS
from review_plan import read_aws, verify_target

RECEIPT = 'fresh-academy-bucket-custody.json'
PREFIX = 'uio-qa-tfstate-'
LIFECYCLE = 'external-preserved-no-delete'


def custody(account, owner, token):
    if not re.fullmatch('[0-9]{8}3748', account) or not owner.strip():
        raise ValueError('Fresh custody requires the approved QA account and owner.')
    if not re.fullmatch('[0-9a-f]{32}', token):
        raise ValueError('Invalid private Academy custody identifier.')
    tags = {'Project': 'UIO-Market-Intelligence', 'Environment': 'qa', 'Service': 'terraform-state',
            'Owner': owner, 'Custody': token, 'ManagedBy': 'External'}
    return {'account': account, 'bucket': PREFIX + token, 'region': 'us-east-1',
            'lifecycle': LIFECYCLE, 'protections': list(PROTECTIONS),
            'tagging': {'TagSet': [{'Key': k, 'Value': v} for k, v in tags.items()]}}


def verify_custody(folder, account, owner, *, request=False, applied=False):
    receipt = folder / RECEIPT
    buckets = [b['Name'] for b in read_aws('s3api', 'list-buckets')['Buckets'] if b['Name'].startswith(PREFIX)]
    if request:
        if buckets or any(folder.iterdir()):
            raise ValueError('Use an empty private folder and a new account without a QA state bucket.')
        with receipt.open('x', encoding='utf-8') as out:
            json.dump(custody(account, owner, secrets.token_hex(16)), out, indent=2)
        return
    record = json.loads(receipt.read_text())
    bucket = record['bucket']
    if record != custody(account, owner, bucket.removeprefix(PREFIX)) or buckets != [bucket]:
        raise ValueError('Missing, ambiguous or mismatched Academy state custody.')
    common = ['--bucket', bucket, '--expected-bucket-owner', account]
    if read_aws('s3api', 'get-bucket-location', *common)['LocationConstraint'] is not None:
        raise ValueError('State bucket outside us-east-1.')
    tags = read_aws('s3api', 'get-bucket-tagging', *common)['TagSet']
    if sorted(tags, key=lambda t: t['Key']) != sorted(record['tagging']['TagSet'], key=lambda t: t['Key']):
        raise ValueError('Bucket tags differ from private custody.')
    block = read_aws('s3api', 'get-public-access-block', *common)['PublicAccessBlockConfiguration']
    if not all(block.get(k) is True for k in ('BlockPublicAcls', 'IgnorePublicAcls', 'BlockPublicPolicy', 'RestrictPublicBuckets')):
        raise ValueError('Keep all public access blocks enabled.')
    if applied:
        verify_target(account, bucket)
        return bucket
    versions = read_aws('s3api', 'list-object-versions', *common, '--max-keys', '1', '--no-paginate')
    if versions.get('Versions') or versions.get('DeleteMarkers') or versions.get('IsTruncated') is not False:
        raise ValueError('Fresh state custody requires an unused bucket.')
    if read_aws('s3api', 'get-bucket-versioning', *common).get('Status'):
        raise ValueError('Existing versioning requires preservation review.')
    try:
        read_aws('s3api', 'get-bucket-policy', *common)
    except ValueError as exc:
        if str(exc) != 'get-bucket-policy failed (NoSuchBucketPolicy).':
            raise
    else:
        raise ValueError('Never overwrite an existing bucket policy.')
    rules = read_aws('s3api', 'get-bucket-encryption', *common)['ServerSideEncryptionConfiguration']['Rules']
    if [r['ApplyServerSideEncryptionByDefault'] for r in rules] != [{'SSEAlgorithm': 'AES256'}]:
        raise ValueError('Existing custom encryption requires preservation review.')
    return bucket


def verify_fresh_account(account):
    profile = read_aws('iam', 'get-instance-profile', '--instance-profile-name', 'LabInstanceProfile')['InstanceProfile']
    if profile['Arn'] != f'arn:aws:iam::{account}:instance-profile/LabInstanceProfile' or [
            r['Arn'] for r in profile['Roles']] != [f'arn:aws:iam::{account}:role/LabRole']:
        raise ValueError('Unexpected Academy profile or LabRole.')
    if any(s['Name'].startswith('uio/qa/') for s in read_aws(
            'secretsmanager', 'list-secrets', '--include-planned-deletion')['SecretList']):
        raise ValueError('Existing project secret metadata requires review.')


def inspect_creation(document, counts, bucket):
    if counts != EXPECTED:
        raise ValueError('Expected only four state protections, two keys, two aliases and two secret slots.')
    for item in document['resource_changes']:
        if item['mode'] == 'managed' and item['change']['actions'] != ['create']:
            raise ValueError('Fresh Academy plans allow only new managed objects.')
        if item['type'].startswith('aws_s3_') and item['change']['after']['bucket'] != bucket:
            raise ValueError('Plan targets another state bucket.')


def verify_applied_custody(folder, variables, state):
    """Require the fresh bootstrap outputs and four controls before runtime or retention."""
    account = variables['expected_account_id']
    bucket = variables['existing_state_bucket']
    if variables['iam_mode'] != 'academy' or verify_custody(
            folder, account, variables['owner'], applied=True) != bucket:
        raise ValueError('Academy inputs differ from external custody.')
    resources = {r['type']+'.'+r['name']: r for r in state['resources'] if r['mode'] == 'managed'}
    for address in PROTECTIONS:
        if [i['attributes']['bucket'] for i in resources[address]['instances']] != [bucket]:
            raise ValueError('Bootstrap state is missing a recorded bucket protection.')
    key = resources['aws_kms_key.state']['instances'][0]['attributes']['arn']
    if not key.startswith(f'arn:aws:kms:us-east-1:{account}:key/'):
        raise ValueError('Invalid state KMS identity.')
    common = ['--bucket', bucket, '--expected-bucket-owner', account]
    rules = read_aws('s3api', 'get-bucket-encryption', *common)['ServerSideEncryptionConfiguration']['Rules']
    if [r['ApplyServerSideEncryptionByDefault'] for r in rules] != [{'SSEAlgorithm': 'aws:kms', 'KMSMasterKeyID': key}]:
        raise ValueError('State encryption differs from its bootstrap key.')
    policy = json.loads(read_aws('s3api', 'get-bucket-policy', *common)['Policy'])
    statements = policy['Statement']
    if len(statements) != 1:
        raise ValueError('Unexpected grants in the state bucket policy.')
    deny = statements[0]
    if not (deny.get('Effect') == 'Deny' and deny.get('Principal') == '*' and deny.get('Action') == 's3:*'
            and deny.get('Condition') == {'Bool': {'aws:SecureTransport': 'false'}}
            and set(deny.get('Resource', [])) == {f'arn:aws:s3:::{bucket}', f'arn:aws:s3:::{bucket}/*'}):
        raise ValueError('State requires the recorded TLS-only policy.')
