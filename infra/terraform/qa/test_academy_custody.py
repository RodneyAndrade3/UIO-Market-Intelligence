"""Offline checks for fresh Academy state custody."""
import json
import os
import subprocess
import sys
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import academy_custody as ac
import prepare_bootstrap


class FreshAcademyTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        self.account = '000000003748'
        self.record = ac.custody(self.account, 'fixture', 'a' * 32)
        self.bucket = self.record['bucket']
        self.receipt = self.folder / ac.RECEIPT
        self.receipt.write_text(json.dumps(self.record))
        self.responses = {
            'list-buckets': {'Buckets': [{'Name': self.bucket}]},
            'get-bucket-location': {'LocationConstraint': None},
            'get-bucket-tagging': self.record['tagging'],
            'get-public-access-block': {'PublicAccessBlockConfiguration': dict.fromkeys(
                ('BlockPublicAcls', 'IgnorePublicAcls', 'BlockPublicPolicy', 'RestrictPublicBuckets'), True)},
            'list-object-versions': {'IsTruncated': False},
            'get-bucket-versioning': {},
            'get-bucket-policy': ValueError('get-bucket-policy failed (NoSuchBucketPolicy).'),
            'get-bucket-encryption': {'ServerSideEncryptionConfiguration': {'Rules': [
                {'ApplyServerSideEncryptionByDefault': {'SSEAlgorithm': 'AES256'}}]}}
        }

    def aws(self, service, operation, *args):
        self.assertEqual(service, 's3api')
        if operation != 'list-buckets':
            self.assertEqual(args[:4], ('--bucket', self.bucket, '--expected-bucket-owner', self.account))
        response = self.responses[operation]
        if isinstance(response, Exception):
            raise response
        return response

    def verify(self, **kwargs):
        with patch.object(ac, 'read_aws', self.aws):
            return ac.verify_custody(self.folder, self.account, 'fixture', **kwargs)

    def test_private_request_once_without_adoption(self):
        self.receipt.unlink()
        self.responses['list-buckets'] = {'Buckets': []}
        with self.assertRaises(FileNotFoundError):
            self.verify()
        self.verify(request=True)
        receipt = self.receipt.read_bytes()
        with self.assertRaises(ValueError):
            self.verify(request=True)
        self.assertEqual(receipt, self.receipt.read_bytes())
        with self.assertRaises(ValueError):
            self.verify()

    def test_exact_empty_bucket_and_no_cloud_writes(self):
        self.assertEqual(self.verify(), self.bucket)

    def test_refuse_ambiguous_or_used_bucket(self):
        for op, result in [
                ('list-buckets', {'Buckets': [{'Name': self.bucket}, {'Name': ac.PREFIX + 'other'}]}),
                ('get-bucket-location', {'LocationConstraint': 'us-west-2'}),
                ('get-bucket-tagging', {'TagSet': []}),
                ('get-public-access-block', {'PublicAccessBlockConfiguration': {}}),
                ('list-object-versions', {'IsTruncated': False, 'DeleteMarkers': [{}]}),
                ('get-bucket-versioning', {'Status': 'Suspended'}),
                ('get-bucket-policy', {'Policy': '{}'}),
                ('get-bucket-policy', ValueError('get-bucket-policy failed (AccessDenied).')),
                ('get-bucket-encryption', {'ServerSideEncryptionConfiguration': {'Rules': []}})]:
            with self.subTest(op=op), patch.dict(self.responses, {op: result}), self.assertRaises(ValueError):
                self.verify()

    def test_receipt_binding(self):
        for key, value in [('account', '111111111111'), ('region', 'us-west-2'), ('lifecycle', 'delete'),
                           ('protections', []), ('bucket', ac.PREFIX + 'b' * 32)]:
            self.receipt.write_text(json.dumps(dict(self.record, **{key: value})))
            with self.subTest(key=key), self.assertRaises(ValueError):
                self.verify()

    def test_creation_only_and_exact_bucket(self):
        changes = [{'mode': 'managed', 'type': kind, 'change': {'actions': ['create'], 'after': {'bucket': self.bucket}}}
                   for kind, count in ac.EXPECTED.items() for _ in range(count)]
        plan = {'planned_values': {'root_module': {'resources': changes}}, 'resource_changes': changes}
        ac.inspect_creation(plan, prepare_bootstrap.inspect_plan(plan), self.bucket)
        with self.assertRaises(ValueError):
            ac.inspect_creation(plan, ac.EXPECTED, 'foreign')
        for field in ('aws_s3_bucket', 'aws_iam_role'):
            with self.assertRaises(ValueError):
                ac.inspect_creation(plan, dict(ac.EXPECTED, **{field: 1}), self.bucket)
        changes[0]['change']['actions'] = ['no-op']
        with self.assertRaises(ValueError):
            ac.inspect_creation(plan, ac.EXPECTED, self.bucket)

    def test_runtime_requires_exact_applied_key_and_tls(self):
        key = f'arn:aws:kms:us-east-1:{self.account}:key/state'
        variables = {'expected_account_id': self.account, 'owner': 'fixture', 'iam_mode': 'academy',
                     'existing_state_bucket': self.bucket}
        resources = [{'mode': 'managed', 'type': address.split('.')[0], 'name': 'state',
                      'instances': [{'attributes': {'bucket': self.bucket}}]} for address in ac.PROTECTIONS]
        resources.append({'mode': 'managed', 'type': 'aws_kms_key', 'name': 'state',
                          'instances': [{'attributes': {'arn': key}}]})
        state = {'resources': resources}
        arn = 'arn:aws:s3:::' + self.bucket
        statement = {'Effect': 'Deny', 'Principal': '*', 'Action': 's3:*', 'Resource': [arn, arn + '/*'],
                     'Condition': {'Bool': {'aws:SecureTransport': 'false'}}}
        self.responses['get-bucket-policy'] = {'Policy': json.dumps({'Statement': [statement]})}
        encryption = {'SSEAlgorithm': 'aws:kms', 'KMSMasterKeyID': key}
        self.responses['get-bucket-encryption'] = {'ServerSideEncryptionConfiguration': {'Rules': [
            {'ApplyServerSideEncryptionByDefault': encryption}]}}
        with patch.object(ac, 'read_aws', self.aws), patch.object(ac, 'verify_target') as verify:
            ac.verify_applied_custody(self.folder, variables, state)
            verify.assert_called_once_with(self.account, self.bucket)
            for invalid in ([statement, {'Effect': 'Allow'}],
                            [dict(statement, Condition={**statement['Condition'], 'StringEquals': {}})]):
                policy = {'Policy': json.dumps({'Statement': invalid})}
                with patch.dict(self.responses, {'get-bucket-policy': policy}), self.assertRaises(ValueError):
                    ac.verify_applied_custody(self.folder, variables, state)
            with patch.dict(encryption, KMSMasterKeyID='other'), self.assertRaises(ValueError):
                ac.verify_applied_custody(self.folder, variables, state)
            self.responses['get-bucket-policy'] = {'Policy': '{"Statement":[]}'}
            with self.assertRaises(ValueError):
                ac.verify_applied_custody(self.folder, variables, state)

    def test_main_request_then_plan_and_legacy_fences(self):
        self.receipt.unlink()
        self.responses['list-buckets'] = {'Buckets': []}
        root = self.folder / 'infra/terraform/qa'
        folder = self.folder / '.local/fresh'
        folder.mkdir(parents=True)
        arn = f'arn:aws:iam::{self.account}:'
        metadata = {
            'get-caller-identity': {'Account': self.account, 'Arn': f'arn:aws:sts::{self.account}:assumed-role/voclabs/test'},
            'list-roles': {'Roles': [{'RoleName': 'voclabs', 'Arn': arn + 'role/voclabs'}]},
            'list-aliases': {'Aliases': []},
            'get-instance-profile': {'InstanceProfile': {'Arn': arn + 'instance-profile/LabInstanceProfile',
                                                         'Roles': [{'Arn': arn + 'role/LabRole'}]}},
            'list-secrets': {'SecretList': []}
        }

        def mock_read(service, operation, *args):
            if service == 's3api':
                return self.aws(service, operation, *args)
            return metadata[operation]

        def terraform(command, **kwargs):
            self.assertEqual(command[0], 'terraform')
            self.assertIn(command[2], ('init', 'plan', 'show'))
            if command[2] == 'plan':
                (folder / 'bootstrap.tfplan').write_bytes(b'fixture')
            changes = [{'mode': 'managed', 'type': kind, 'change': {'actions': ['create'], 'after': {'bucket': self.bucket}}}
                       for kind, count in ac.EXPECTED.items() for _ in range(count)]
            plan = {'planned_values': {'root_module': {'resources': changes}}, 'resource_changes': changes}
            return subprocess.CompletedProcess(command, 0, json.dumps(plan), '')

        argv = ['prepare_bootstrap.py', str(folder), '--owner', 'fixture', '--request-academy-bucket']
        with (
            patch.object(prepare_bootstrap, 'ROOT', root),
            patch.object(sys, 'argv', argv),
            patch.dict(os.environ, {'UIO_QA_ACCOUNT_ID': self.account}, clear=True),
            patch.object(prepare_bootstrap, 'read_aws', mock_read),
            patch.object(ac, 'read_aws', mock_read),
            patch.object(subprocess, 'run', side_effect=terraform) as run,
            patch('builtins.print'),
            patch('sys.stderr'),
        ):
            prepare_bootstrap.main()
            run.assert_not_called()
            self.record = json.loads((folder / ac.RECEIPT).read_text())
            self.bucket = self.record['bucket']
            self.responses['list-buckets'] = {'Buckets': [{'Name': self.bucket}]}
            self.responses['get-bucket-tagging'] = self.record['tagging']
            argv[-1] = '--academy'
            prepare_bootstrap.main()
            self.assertEqual(run.call_count, 3)
            values = json.loads((folder / 'bootstrap-academy.tfvars.json').read_text())
            self.assertEqual(values['existing_state_bucket'], self.bucket)
            self.assertEqual(values['iam_mode'], 'academy')
            (folder / 'academy-bucket-custody.json').write_text('{}')
            with self.assertRaises(SystemExit):
                prepare_bootstrap.main()
            (folder / 'academy-bucket-custody.json').unlink()
            os.environ['UIO_QA_ACCOUNT_ID'] = '111111111111'
            with self.assertRaises(SystemExit):
                prepare_bootstrap.main()
            self.assertEqual(run.call_count, 3)
