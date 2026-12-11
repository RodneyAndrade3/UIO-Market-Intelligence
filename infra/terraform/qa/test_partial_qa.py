import copy
import json
import unittest
import hashlib
from pathlib import Path
import tempfile

import validate_messaging
import review_plan
import recovery
from unittest.mock import patch


class PartialBundleChecks(unittest.TestCase):
    def bundle(self):
        config = {'uio': {'environment': 'qa', 'qa-stage': 'partial', 'delivery': {'enabled': False}},
            'MESSAGING_PROFILE': 'qa-partial', 'spring': {'datasource': {
                'url': 'jdbc:postgresql://studies.synthetic.invalid/studies_db?sslmode=verify-full&sslrootcert=/run/uio-tls/rds-ca.crt',
                'username': 'synthetic-studies', 'password': 'synthetic-only'}}}
        return dict(application=json.dumps(config), tlsCert='synthetic-only', tlsKey='synthetic-only',
                    caCert='synthetic-only', rdsCa='synthetic-only')

    def test_partial_needs_only_owned_database_and_grpc_material(self):
        self.assertEqual(validate_messaging.validate(self.bundle()), dict(owner='studies', stage='partial', stores=0, delivery='deferred'))

    def test_stage_cannot_be_inferred_from_disabled_delivery(self):
        b = self.bundle()
        config = json.loads(b['application'])
        del config['uio']['qa-stage']
        b['application'] = json.dumps(config)
        with self.assertRaises(ValueError):
            validate_messaging.validate(b)

    def test_no_cross_stage_secret_or_configuration_is_accepted(self):
        original = self.bundle()
        for field, value in [('kafkaKeystoreBase64', 'synthetic-only'), ('n8n', 'foreign-owner')]:
            b = dict(original, **{field:value})
            with self.assertRaises(ValueError):
                validate_messaging.validate(b)
        with self.assertRaises(ValueError):
            validate_messaging.validate(original, {'qa_stage':'full'})
        for field, value in [('MESSAGING_PROFILE','mtls'), ('KAFKA_BOOTSTRAP_SERVERS','foreign'), ('RABBITMQ_HOST','foreign')]:
            b = copy.deepcopy(original)
            config = json.loads(b['application'])
            config[field] = value
            b['application'] = json.dumps(config)
            with self.assertRaises(ValueError):
                validate_messaging.validate(b)

    def test_partial_keeps_required_grpc_trust_and_database_tls(self):
        for field in ('tlsCert', 'tlsKey', 'caCert', 'rdsCa'):
            b = self.bundle()
            b.pop(field)
            with self.assertRaises(ValueError):
                validate_messaging.validate(b)


        for query in ('sslmode=disable', 'sslmode=require', 'sslmode=verify-full&sslfactory=foreign'):
            b = self.bundle()
            config = json.loads(b['application'])
            config['spring']['datasource']['url'] = 'jdbc:postgresql://synthetic.invalid/studies_db?'+query
            b['application'] = json.dumps(config)
            with self.assertRaises(ValueError):
                validate_messaging.validate(b)


class StagePlanChecks(unittest.TestCase):
    def test_state_boundaries_and_legacy_state_are_not_rebound(self):
        self.assertNotEqual(review_plan.state_key('runtime','partial'), review_plan.state_key('runtime','full'))
        self.assertNotEqual(review_plan.state_key('runtime','partial'), review_plan.state_key('retained','partial'))
        review_plan.verify_stage_state({}, 'partial')
        for stage in (None,'full'):
            state = {'values': {'outputs': {'qa_stage': {'value':stage}}, 'root_module': {'resources': [{'mode':'managed'}]}}}
            with self.assertRaises(ValueError):
                review_plan.verify_stage_state(state,'partial')

    def test_another_stage_blocks_duplicate_initialization(self):
        with patch.object(review_plan,'read_aws',return_value={'Contents':[{'Key':'qa/runtime/terraform.tfstate'}]}):
            with self.assertRaises(ValueError):
                review_plan.verify_stage_slot('0'*12,'synthetic','runtime','partial')

    def test_destructive_imported_or_moved_creation_plan_is_rejected(self):
        for change in ({'change':{'actions':['delete','create']}}, {'previous_address':'old'}, {'change':{'importing':{'id':'synthetic'}}}):
            with self.assertRaises(ValueError):
                review_plan.verify_plan({'resource_changes':[change]},'partial')

    def test_nested_automation_is_rejected_but_owned_data_is_accepted(self):
        def document(kind,service):
            return {'planned_values':{'root_module':{'child_modules':[{'resources':[
                {'mode':'managed','type':kind,'values':{'tags':{'Service':service}}}]}]}}}
        review_plan.verify_plan(document('aws_db_instance','studies'),'partial')
        for kind,service in [('aws_ecs_cluster','platform'),('aws_db_instance','automation'),('aws_ecr_repository','n8n')]:
            with self.assertRaises(ValueError):
                review_plan.verify_plan(document(kind,service),'partial')


class PartialRecoveryChecks(unittest.TestCase):
    def test_two_owner_manifest_requires_explicit_matching_stage_and_preserves_checksums(self):
        from test_session import RecoveryChecks
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            manifest = RecoveryChecks().recovery_set(folder)
            manifest['databases'] = {key:value for key,value in manifest['databases'].items() if key in ('accounts','studies')}
            path = folder/'manifest.json'
            path.write_text(json.dumps(manifest))
            with self.assertRaises(ValueError): recovery.verify(folder)
            manifest['qaStage'] = 'partial'
            path.write_text(json.dumps(manifest))
            with self.assertRaises(ValueError): recovery.verify(folder)
            manifest['fence']['qaStage'] = 'partial'
            path.write_text(json.dumps(manifest))
            recovery.verify(folder)
            with patch.object(recovery,'database') as target, self.assertRaises(ValueError):
                recovery.restore(folder,'n8n','synthetic',folder/'unused-key')
            target.assert_not_called()
            (folder/'studies.dump.age').write_bytes(b'corrupt synthetic fixture')
            with self.assertRaises(ValueError): recovery.verify(folder)

    def test_partial_owner_shortcut_is_rejected_by_full_backup_before_external_commands(self):
        with patch.object(recovery,'run') as run, self.assertRaises(ValueError):
            recovery.backup({'accounts':'synthetic-accounts','studies':'synthetic-studies'},Path('absent'),Path('absent'), 'synthetic',Path('absent'))
        run.assert_not_called()
