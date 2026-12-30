"""Routing and merge-gate regressions, including real Git deletion/rename diffs."""
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
from ci_scope import JOBS, changed_paths, plan, select
from ci_gate import verify


class ScopeTests(unittest.TestCase):
    def test_dev_controller_changes_keep_only_related_integrations(self):
        prefix = 'services/accounts-access/src/main/java/ec/uio/accountsaccess/adapters/in/'
        suites = ('notification', 'study-integration', 'geography-check', 'evidence-check', 'evidence-load')
        for name, expected in [('NotificationCallback', {'notification'}), ('Evidence', {'evidence-load'}),
                               ('Geography', {'geography-check', 'evidence-load'})]:
            with self.subTest(name=name):
                result = select([prefix + name + 'Controller.java'])
                self.assertEqual({key for key in suites if result[key] == 'true'}, expected)
                self.assertEqual([i['service'] for i in json.loads(result['java-matrix'])['include']], ['accounts-access'])
                self.assertEqual([i['component'] for i in json.loads(result['docker-matrix'])['include']], ['accounts-access'])

    def test_dev_push_requires_four_owner_artifacts_and_integration_for_facades(self):
        prefix = 'services/accounts-access/src/main/java/ec/uio/accountsaccess/adapters/in/'
        owners = {'accounts-access', 'studies', 'geography-competition', 'sources-evidence'}
        for name in ('Evidence', 'Geography'):
            paths = [prefix + name + 'Controller.java', 'README.md']
            with self.subTest(name=name), patch('ci_scope.changed_paths', return_value=paths):
                result = plan('push', {}, 'refs/heads/dev')
                self.assertEqual({job for job in JOBS if result[job] == 'true'},
                                 {'dependencies', 'java', 'docker', 'expansion-integration'})
                self.assertEqual(set(result['gradle-services'].split()), owners)
                self.assertEqual({i['service'] for i in json.loads(result['java-matrix'])['include']}, owners)
                self.assertEqual([i['component'] for i in json.loads(result['docker-matrix'])['include']],
                                 ['accounts-access'])
                self.assertEqual(result['qa-baseline-deploy'], 'false')
                needs = {job: {'result': 'success' if result[job] == 'true' else 'skipped'} for job in JOBS}
                needs.update(changes={'result': 'success'}, tooling={'result': 'success'})
                verify(needs, result)
                needs['expansion-integration']['result'] = 'skipped'
                with self.assertRaisesRegex(ValueError, 'expansion-integration'):
                    verify(needs, result)
                pr = plan('pull_request', {'pull_request': {'base': {'ref': 'dev'}}}, 'refs/pull/1/merge')
                self.assertEqual(pr['expansion-integration'], 'false')
                self.assertEqual(pr['evidence-load'], 'true')
                self.assertEqual(pr['gradle-services'], 'accounts-access')

    def test_documentation_does_not_widen_isolated_development_checks(self):
        prefix = 'services/accounts-access/src/main/java/ec/uio/accountsaccess/adapters/in/'
        for path in (prefix + 'NotificationCallbackController.java', prefix + 'EvidenceController.java',
                     'services/accounts-access/src/test/java/ec/uio/accountsaccess/AuthenticationTest.java'):
            with self.subTest(path=path):
                self.assertEqual(select([path, 'README.md', 'docs/plan.txt', 'services/studies/README.md']),
                                 select([path]))
        with patch('ci_scope.changed_paths', return_value=[prefix + 'NotificationCallbackController.java']):
            self.assertEqual(plan('push', {}, 'refs/heads/dev')['expansion-integration'], 'false')

    def test_known_unit_tests_run_on_owner_without_images_or_integrations(self):
        for owner, test in [('accounts-access', 'accountsaccess/AuthenticationTest'), ('studies', 'studies/StudyRulesTest')]:
            result = select([f'services/{owner}/src/test/java/ec/uio/{test}.java'])
            self.assertEqual(result['gradle-services'], owner)
            self.assertEqual({job for job in JOBS if result[job] == 'true'}, {'dependencies', 'java'})
            self.assertTrue(all(result[key] == 'false' for key in ('geography-check', 'evidence-load', 'evidence-check')))

    def test_mixed_or_uncertain_diffs_keep_shared_coverage(self):
        prefix = 'services/accounts-access/src/main/java/ec/uio/accountsaccess/adapters/in/'
        targeted = prefix + 'EvidenceController.java'
        both = select([targeted, prefix + 'NotificationCallbackController.java'])
        self.assertEqual(both['notification'], 'true')
        self.assertEqual(both['evidence-load'], 'true')
        for path in ('security/SecurityConfiguration.java', 'NewController.java'):
            result = select([targeted, prefix + path])
            self.assertTrue(all(result[key] == 'true' for key in (
                'notification', 'study-integration', 'geography-check', 'evidence-check', 'evidence-load')))
        with patch('ci_scope.changed_paths', return_value=[targeted]):
            for base in ('qa', 'main'):
                result = plan('pull_request', {'pull_request': {'base': {'ref': base}}}, 'refs/pull/1/merge')
                self.assertTrue(all(result[key] == 'true' for key in (*JOBS, 'geography-check', 'evidence-check', 'evidence-load')))

    def test_ci_routing_only_promotion_does_not_select_runtime_deployment(self):
        with patch('ci_scope.changed_paths', return_value=['.github/workflows/geography-ci.yml',
                                                         '.github/workflows/sources-evidence-ci.yml',
                                                         'scripts/ci_scope_test.py', 'scripts/ci_scope.py',
                                                         '.github/workflows/README.md']):
            result = plan('push', {}, 'refs/heads/qa')
            self.assertEqual(result['qa-baseline-deploy'], 'false')
            self.assertEqual(result['full'], 'true')

    def test_docs_run_only_unconditional_checks(self):
        result = select(['docs/qa-promotion-manifest.json', 'README.md'])
        self.assertTrue(all(result[job] == 'false' for job in JOBS))

    def test_frontend_does_not_rebuild_backend(self):
        result = select(['clients/web/src/views/AccessView.jsx'])
        self.assertEqual(result['java'], 'false')
        self.assertEqual(result['notification'], 'false')
        self.assertEqual(result['foundation'], 'false')
        self.assertEqual(result['study-integration'], 'false')
        self.assertEqual(result['event-delivery'], 'false')
        self.assertEqual(result['infrastructure'], 'false')
        self.assertEqual(result['brokers'], 'false')
        self.assertEqual(json.loads(result['docker-matrix'])['include'],
                         [dict(component='web', context='clients/web')])

    def test_each_owner_builds_independently_with_affected_integrations(self):
        for owner in ('accounts-access', 'studies'):
            with self.subTest(owner=owner):
                result = select([f'services/{owner}/src/main/java/Changed.java'])
                self.assertEqual([x['service'] for x in json.loads(result['java-matrix'])['include']], [owner])
                self.assertEqual([x['component'] for x in json.loads(result['docker-matrix'])['include']], [owner])
                self.assertEqual(result['web'], 'false')
                self.assertEqual(result['foundation'], 'false')
                self.assertEqual(result['study-integration'], 'true')
                self.assertEqual(result['notification'], 'true')
                self.assertEqual(result['event-delivery'], str(owner == 'studies').lower())
                self.assertEqual(result['dependencies'], 'true')
                self.assertEqual(result['gradle-services'], 'accounts-access studies')

    def test_combined_changes_are_unioned(self):
        result = select(['services/studies/build.gradle', 'clients/web/package-lock.json'])
        self.assertEqual([x['component'] for x in json.loads(result['docker-matrix'])['include']], ['studies', 'web'])
        self.assertEqual(result['web'], 'true')
        self.assertEqual(result['event-delivery'], 'true')
        self.assertEqual(result['foundation'], 'true')

    def test_expansion_owner_is_built_for_a_focused_service_change(self):
        for owner in ('geography-competition', 'sources-evidence'):
            with self.subTest(owner=owner):
                result = select([f'services/{owner}/build.gradle'])
                self.assertEqual(result['gradle-services'], owner)
                self.assertEqual([item['service'] for item in json.loads(result['java-matrix'])['include']], [owner])
                self.assertEqual([item['component'] for item in json.loads(result['docker-matrix'])['include']], [owner])

    def test_web_and_automation_changes_require_cross_component_acceptance(self):
        result = select(['clients/web/src/App.jsx', 'workflows/n8n/runtime/runtime.py'])
        self.assertEqual(result['foundation'], 'true')
        self.assertEqual(result['notification'], 'true')
        self.assertEqual(result['java'], 'false')

    def test_infrastructure_and_brokers_do_not_build_applications(self):
        for path, brokers in [('infra/terraform/qa/runtime-ec2/compute.tf', 'false'),
                              ('infra/terraform/qa/brokers/cold_shutdown.py', 'true'),
                              ('infra/terraform/qa/test_brokers.py', 'true')]:
            with self.subTest(path=path):
                result = select([path])
                self.assertEqual(result['infrastructure'], 'true')
                self.assertEqual(result['brokers'], brokers)
                self.assertEqual(result['foundation'], 'false')
                self.assertEqual(result['java'], 'false')
                self.assertEqual(result['docker'], 'false')

    def test_demo_infrastructure_rehearses_the_four_owner_contract(self):
        for path in ('infra/terraform/demo/session/network.tf',
                     'infra/terraform/modules/demo-private-bucket/main.tf'):
            with self.subTest(path=path):
                result = select([path])
                self.assertEqual(result['infrastructure'], 'true')
                self.assertEqual(result['expansion-integration'], 'true')
                self.assertEqual(result['gradle-services'],
                                 'accounts-access geography-competition sources-evidence studies')
                self.assertEqual(result['docker'], 'false')

    def test_automation_validates_callback_without_unrelated_builds_or_load(self):
        result = select(['workflows/n8n/runtime/runtime.py'])
        self.assertEqual(result['notification'], 'true')
        self.assertEqual(result['foundation'], 'false')
        self.assertEqual(result['infrastructure'], 'true')
        self.assertEqual(result['docker'], 'false')

    def test_shared_test_harness_changes_keep_their_real_consumers(self):
        for path, expected in [
                ('scripts/test_notifications.py', ('notification', 'foundation')),
                ('scripts/messaging_tls.py', ('event-delivery', 'foundation')),
                ('scripts/study_tls.py', ('study-integration', 'event-delivery', 'notification', 'foundation')),
                ('scripts/foundation_acceptance.py', ('foundation',))]:
            with self.subTest(path=path):
                result = select([path])
                self.assertEqual({job for job in JOBS if result[job] == 'true'}, set(expected) | {'dependencies'})

    def test_dependency_preparation_follows_actual_java_consumers(self):
        for path, services in [
                ('clients/web/src/App.jsx', ''),
                ('docs/README.md', ''),
                ('infra/terraform/qa/brokers/probe_runtime.py', ''),
                ('scripts/test_event_delivery.py', 'studies'),
                ('workflows/n8n/runtime/runtime.py', 'accounts-access studies'),
                ('scripts/test_studies.py', 'accounts-access studies')]:
            with self.subTest(path=path):
                result = select([path])
                self.assertEqual(result['gradle-services'], services)
                self.assertEqual(result['dependencies'], str(bool(services)).lower())

    def test_shared_contracts_workflow_and_unknown_paths_require_full_validation(self):
        for path in ['contracts/protobuf/uio/studies/v1/studies.proto', '.github/workflows/service-ci.yml',
                     'scripts/ci_scope.py', 'scripts/ci_tests.py', 'new-service/config.json', '../unsafe', 'bad\\path']:
            with self.subTest(path=path):
                self.assertTrue(all(select([path])[job] == 'true' for job in JOBS))

    def test_qa_and_main_are_full_for_pr_and_push_even_documentation_only(self):
        with patch('ci_scope.changed_paths', return_value=['docs/README.md']):
            for branch in ('qa', 'main'):
                for event, payload, ref in [('push', {}, 'refs/heads/' + branch),
                                            ('pull_request', {'pull_request': {'base': {'ref': branch}}}, 'refs/pull/1/merge')]:
                    with self.subTest(event=event, branch=branch):
                        result = plan(event, payload, ref)
                        self.assertTrue(all(result[job] == 'true' for job in JOBS))
                        self.assertEqual({item['service'] for item in json.loads(result['java-matrix'])['include']},
                                         {'accounts-access', 'studies', 'geography-competition', 'sources-evidence'})
                        self.assertEqual({item['component'] for item in json.loads(result['docker-matrix'])['include']},
                                         {'accounts-access', 'studies', 'geography-competition', 'sources-evidence', 'web'})

    def test_expansion_only_promotion_keeps_full_ci_and_skips_the_baseline_deployment(self):
        paths = [
            'infra/terraform/qa/expansion-ec2/compute.tf',
            '.github/workflows/service-ci.yml',
            '.github/workflows/qa-four-service-release.yml',
            'infra/terraform/qa/deploy_qa_expansion.py',
            'infra/terraform/qa/qa_four_acceptance.py',
            'infra/terraform/qa/test_qa_four_acceptance.py',
            'infra/terraform/qa/test_qa_release_expansion.py',
            'scripts/ci_scope.py',
            'scripts/ci_scope_test.py',
            'docs/qa-four-service-release.md',
        ]
        with patch('ci_scope.changed_paths', return_value=paths):
            result = plan('push', {}, 'refs/heads/qa')
        self.assertEqual(result['qa-baseline-deploy'], 'false')
        self.assertTrue(all(result[job] == 'true' for job in JOBS))
        self.assertEqual({item['component'] for item in json.loads(result['docker-matrix'])['include']},
                         {'accounts-access', 'studies', 'geography-competition', 'sources-evidence', 'web'})

    def test_demo_only_promotion_runs_full_qa_ci_without_redeploying_the_baseline(self):
        paths = [
            '.github/workflows/README.md',
            '.github/workflows/demo-release-review.yml',
            '.github/workflows/service-ci.yml',
            'docs/demo-learner-lab.md',
            'infra/terraform/demo/bootstrap/main.tf',
            'infra/terraform/demo/session/compute.tf',
            'infra/terraform/modules/demo-private-bucket/main.tf',
            'scripts/ci_scope.py',
            'scripts/ci_scope_test.py',
        ]
        with patch('ci_scope.changed_paths', return_value=paths):
            result = plan('push', {}, 'refs/heads/qa')
        self.assertEqual(result['qa-baseline-deploy'], 'false')
        self.assertTrue(all(result[job] == 'true' for job in JOBS))

    def test_sonar_only_qa_changes_run_checks_without_deploying(self):
        paths = ['.github/workflows/sonar-qa.yml', 'sonar-project.properties', 'docs/sonarqube-qa.md',
                 'scripts/sonar_qa_coverage.py', 'scripts/sonar_qa_coverage_test.py',
                 'scripts/sonar_qa_version.py', 'scripts/sonar_qa_version_test.py']
        with patch('ci_scope.changed_paths', return_value=paths):
            result = plan('push', {}, 'refs/heads/qa')
        self.assertEqual(result['qa-baseline-deploy'], 'false')
        self.assertTrue(all(result[job] == 'true' for job in JOBS))
        with patch('ci_scope.changed_paths', return_value=paths + ['services/accounts-access/build.gradle']):
            self.assertEqual(plan('push', {}, 'refs/heads/qa')['qa-baseline-deploy'], 'true')

    def test_commit_policy_promotion_runs_full_qa_ci_without_redeploying_the_baseline(self):
        paths = [
            '.github/commit-policy.json',
            '.github/scripts/commit-policy.cjs',
            '.github/scripts/commit-policy.test.cjs',
            '.github/workflows/README.md',
            'scripts/ci_scope.py',
            'scripts/ci_scope_test.py',
        ]
        with patch('ci_scope.changed_paths', return_value=paths):
            result = plan('push', {}, 'refs/heads/qa')
        self.assertEqual(result['qa-baseline-deploy'], 'false')
        self.assertTrue(all(result[job] == 'true' for job in JOBS))

    def test_redirect_review_files_only_use_tooling_and_never_trigger_deployment_alone(self):
        paths = ['docs/qa-sign-in-redirects.md', 'scripts/qa_redirects.py', 'scripts/ci_qa_redirects_test.py']
        result = select(paths)
        self.assertTrue(all(result[job] == 'false' for job in JOBS))
        with patch('ci_scope.changed_paths', return_value=paths):
            qa = plan('push', {}, 'refs/heads/qa')
            self.assertTrue(all(qa[job] == 'true' for job in JOBS))
            self.assertEqual(qa['qa-baseline-deploy'], 'false')
        with patch('ci_scope.changed_paths', return_value=paths + ['services/accounts-access/build.gradle']):
            self.assertEqual(plan('push', {}, 'refs/heads/qa')['qa-baseline-deploy'], 'true')

    def test_mixed_qa_promotion_preserves_the_ordinary_deployment(self):
        expansion = 'infra/terraform/qa/expansion-ec2/compute.tf'
        for path in ('services/accounts-access/build.gradle', 'services/studies/build.gradle',
                     'infra/terraform/qa/runtime-ec2/compute.tf', 'new-owner/settings.json'):
            with self.subTest(path=path), patch('ci_scope.changed_paths', return_value=[
                expansion, 'infra/terraform/demo/session/compute.tf', '.github/commit-policy.json', path,
            ]):
                self.assertEqual(plan('push', {}, 'refs/heads/qa')['qa-baseline-deploy'], 'true')
                self.assertEqual(plan('push', {}, 'refs/heads/dev')['qa-baseline-deploy'], 'false')
                event = {'pull_request': {'base': {'ref': 'qa'}}}
                self.assertEqual(plan('pull_request', event, 'refs/pull/49/merge')['qa-baseline-deploy'], 'false')

    def test_missing_zero_or_invalid_history_falls_back_to_full(self):
        for payload in [{}, {'before': '0'*40, 'after': 'a'*40}, {'before': '--bad', 'after': 'a'*40},
                        {'before': 'b'*40, 'after': 'a'*40}]:
            with self.subTest(payload=payload):
                result = plan('push', payload, 'refs/heads/qa')
                self.assertTrue(all(result[job] == 'true' for job in JOBS))
                self.assertEqual(result['qa-baseline-deploy'], 'false')

    def test_no_300_file_limit(self):
        result = select([f'docs/file-{i}.json' for i in range(350)] + ['services/studies/build.gradle'])
        self.assertEqual(result['event-delivery'], 'true')

    def test_git_diff_includes_deleted_and_both_renamed_paths_and_pr_merge_base(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            def git(*args):
                return subprocess.run(['git', *args], cwd=root, capture_output=True, text=True, check=True).stdout.strip()
            git('init', '-b', 'dev')
            git('config', 'user.email', 'ci@example.invalid')
            git('config', 'user.name', 'CI fixture')
            original = root/'services/accounts-access/old.txt'
            original.parent.mkdir(parents=True)
            original.write_text('fixture')
            deleted = root/'services/studies/removed.txt'
            deleted.parent.mkdir(parents=True)
            deleted.write_text('fixture')
            git('add', '.')
            git('commit', '-m', 'initial')
            before = git('rev-parse', 'HEAD')
            git('switch', '-c', 'feature')
            renamed = root/'clients/web/new.txt'
            renamed.parent.mkdir(parents=True)
            original.rename(renamed)
            deleted.unlink()
            git('add', '-A')
            git('commit', '-m', 'move and delete')
            head = git('rev-parse', 'HEAD')
            expected = {'services/accounts-access/old.txt', 'services/studies/removed.txt', 'clients/web/new.txt'}
            self.assertEqual(set(changed_paths('push', {'before': before, 'after': head}, root)), expected)
            git('switch', 'dev')
            (root/'base-only.txt').write_text('base advanced')
            git('add', '.')
            git('commit', '-m', 'base change')
            base = git('rev-parse', 'HEAD')
            payload = {'pull_request': {'base': {'sha': base}, 'head': {'sha': head}}}
            self.assertEqual(set(changed_paths('pull_request', payload, root)), expected)


class GateTests(unittest.TestCase):
    def fixture(self):
        selection = select(['clients/web/src/App.jsx'])
        needs = {job: {'result': 'success' if selection[job] == 'true' else 'skipped'} for job in JOBS}
        needs.update(changes={'result': 'success'}, tooling={'result': 'success'})
        return needs, selection

    def test_unaffected_skips_are_allowed(self):
        verify(*self.fixture())

    def test_selected_skipped_failed_and_cancelled_are_rejected(self):
        for status in ('skipped', 'failure', 'cancelled'):
            needs, selection = self.fixture()
            needs['web']['result'] = status
            with self.subTest(status=status), self.assertRaises(ValueError):
                verify(needs, selection)

    def test_failed_selector_or_tooling_cannot_be_hidden_by_skips(self):
        for job in ('changes', 'tooling'):
            needs, selection = self.fixture()
            needs[job]['result'] = 'failure'
            with self.subTest(job=job), self.assertRaises(ValueError):
                verify(needs, selection)

    def test_missing_selection_or_results_fail_closed(self):
        needs, selection = self.fixture()
        with self.assertRaises(ValueError):
            verify(needs, {})
        del needs['java']
        with self.assertRaises(ValueError):
            verify(needs, selection)

    def test_failed_or_skipped_dependency_preparation_blocks_integration(self):
        selection = select(['workflows/n8n/runtime/runtime.py'])
        for status in ('failure', 'skipped', 'cancelled'):
            needs = {job: {'result': 'success' if selection[job] == 'true' else 'skipped'} for job in JOBS}
            needs.update(changes={'result': 'success'}, tooling={'result': 'success'})
            needs['dependencies']['result'] = status
            with self.subTest(status=status), self.assertRaises(ValueError):
                verify(needs, selection)


if __name__ == '__main__':
    unittest.main()
