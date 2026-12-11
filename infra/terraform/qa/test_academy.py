"""The Academy recovery exception never permits cloud mutations or adoption."""
import copy
import unittest
import reconcile_academy
import prepare_academy_plan


class AcademyReconciliationChecks(unittest.TestCase):
    def document(self):
        return {'planned_values': {'root_module': {'resources': [
            {'mode': 'managed', 'type': kind}
            for kind, count in reconcile_academy.EXPECTED.items() for _ in range(count)]}},
                'resource_changes': [{'change': {'actions': ['no-op']}}]}

    def test_only_existing_bootstrap_objects_and_protections_are_accepted(self):
        document = self.document()
        reconcile_academy.inspect_reconciliation_plan(document)
        for kind in ('aws_instance', 'aws_s3_bucket', 'aws_iam_role', 'aws_secretsmanager_secret_version'):
            bad = copy.deepcopy(document)
            bad['planned_values']['root_module']['resources'].append({'mode': 'managed', 'type': kind})
            with self.subTest(kind=kind), self.assertRaises(ValueError):
                reconcile_academy.inspect_reconciliation_plan(bad)

    def test_final_reconciliation_plan_cannot_modify_or_adopt_cloud_resources(self):
        for actions in (['create'], ['update'], ['delete'], ['delete', 'create']):
            bad = self.document()
            bad['resource_changes'][0]['change']['actions'] = actions
            with self.subTest(actions=actions), self.assertRaises(ValueError):
                reconcile_academy.inspect_reconciliation_plan(bad)
        for entry in ({'previous_address': 'other', 'change': {'actions': ['no-op']}},
                      {'change': {'actions': ['no-op'], 'importing': {'id': 'other'}}}):
            bad = self.document(); bad['resource_changes'] = [entry]
            with self.assertRaises(ValueError): reconcile_academy.inspect_reconciliation_plan(bad)


class AcademyInfrastructureChecks(unittest.TestCase):
    def document(self):
        resources = [{'mode': 'managed', 'type': 'aws_instance', 'values': {
            'associate_public_ip_address': False, 'tags': {'Service': owner}}}
            for owner in ('accounts-access', 'studies')]
        resources += [{'mode': 'managed', 'type': kind} for kind in
                      ('aws_db_instance', 'aws_db_instance', 'aws_lb', 'aws_nat_gateway')]
        return {'planned_values': {'root_module': {'resources': resources}, 'outputs': {
            'application_release_enabled': {'value': False}, 'iam_mode': {'value': 'academy'}}},
                'resource_changes': [{'change': {'actions': ['create']}}]}

    def test_no_application_release_public_listener_or_iam_creation_in_infrastructure_phase(self):
        document = self.document()
        prepare_academy_plan.inspect_infrastructure_plan(document)
        for kind in ('aws_iam_role', 'aws_iam_role_policy', 'aws_ssm_association', 'aws_lb_listener'):
            bad = copy.deepcopy(document)
            bad['planned_values']['root_module']['resources'].append({'mode': 'managed', 'type': kind})
            with self.subTest(kind=kind), self.assertRaises(ValueError):
                prepare_academy_plan.inspect_infrastructure_plan(bad)
        for key, value in [('application_release_enabled', True), ('iam_mode', 'owned')]:
            bad = copy.deepcopy(document); bad['planned_values']['outputs'][key]['value'] = value
            with self.assertRaises(ValueError): prepare_academy_plan.inspect_infrastructure_plan(bad)
