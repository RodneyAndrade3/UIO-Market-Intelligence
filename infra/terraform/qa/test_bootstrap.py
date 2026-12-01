import unittest
import prepare_bootstrap


class BootstrapBoundaryChecks(unittest.TestCase):
    def plan(self, kind='aws_s3_bucket', actions=None):
        return {'planned_values':{'root_module':{'resources':[{'mode':'managed','type':kind}]}},
                'resource_changes':[{'change':{'actions':actions or ['create']}}]}

    def test_creation_plan_cannot_include_runtime_or_secret_values(self):
        self.assertEqual(prepare_bootstrap.inspect_plan(self.plan()), {'aws_s3_bucket':1})
        for kind in ('aws_instance','aws_db_instance','aws_lb','aws_secretsmanager_secret_version','aws_ecs_service'):
            with self.subTest(kind=kind), self.assertRaises(ValueError):
                prepare_bootstrap.inspect_plan(self.plan(kind))

    def test_bootstrap_cannot_destroy_update_import_or_move_existing_assets(self):
        for actions in (['delete'],['delete','create'],['update']):
            with self.assertRaises(ValueError): prepare_bootstrap.inspect_plan(self.plan(actions=actions))
        for field,value in [('previous_address','old'),('change',{'actions':['create'],'importing':{'id':'fixture'}})]:
            plan=self.plan();plan['resource_changes'][0][field]=value
            with self.assertRaises(ValueError): prepare_bootstrap.inspect_plan(plan)
