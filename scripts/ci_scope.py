"""Select CI jobs from the entire Git diff; unknown inputs require the full suite."""
import json
import os
from pathlib import Path
import re
import subprocess


JOBS = ('dependencies', 'foundation', 'notification', 'event-delivery', 'study-integration', 'expansion-integration',
        'java', 'web', 'infrastructure', 'brokers', 'docker')
JAVA = [dict(service='accounts-access', label='MS-01 Accounts and Access'),
        dict(service='studies', label='MS-02 Studies'),
        dict(service='geography-competition', label='MS-03 Geography and Competition'),
        dict(service='sources-evidence', label='MS-04 Sources and Evidence')]
DOCKER = [dict(component=service, context='services/' + service)
          for service in (item['service'] for item in JAVA)]
DOCKER.append(dict(component='web', context='clients/web'))
DEMO_INFRASTRUCTURE_ROOTS = ('infra/terraform/demo/', 'infra/terraform/modules/demo-private-bucket/')
# CI, isolated expansion and demo paths do not change the existing QA runtime.
REDIRECT_REVIEW_FILES = frozenset({
    'docs/qa-sign-in-redirects.md',
    'scripts/qa_redirects.py',
    'scripts/ci_qa_redirects_test.py',
})
QA_NON_DEPLOYMENT_FILES = frozenset({
    *REDIRECT_REVIEW_FILES,
    '.github/commit-policy.json',
    '.github/scripts/commit-policy.cjs',
    '.github/scripts/commit-policy.test.cjs',
    '.github/workflows/README.md',
    '.github/workflows/demo-release-review.yml',
    '.github/scripts/main-release-source.cjs',
    '.github/workflows/commit-policy-preview.yml',
    '.github/workflows/commit-policy.yml',
    '.github/workflows/main-batch-ci.yml',
    '.github/workflows/qa-expansion-infrastructure.yml',
    '.github/workflows/qa-four-service-release.yml',
    '.github/workflows/service-ci.yml',
    '.github/workflows/sonar-qa.yml',
    'sonar-project.properties',
    'scripts/sonar_qa_coverage.py',
    'scripts/sonar_qa_coverage_test.py',
    'scripts/sonar_qa_version.py',
    'scripts/sonar_qa_version_test.py',
    'docs/sonarqube-qa.md',
    '.github/workflows/geography-ci.yml',
    '.github/workflows/sources-evidence-ci.yml',
    'docs/demo-learner-lab.md',
    'docs/qa-four-service-release.md',
    'infra/terraform/qa/deploy_qa_expansion.py',
    'infra/terraform/qa/qa_four_acceptance.py',
    'infra/terraform/qa/qa_four_api_acceptance.py',
    'infra/terraform/qa/qa_release_gate.py',
    'infra/terraform/qa/test_qa_four_acceptance.py',
    'infra/terraform/qa/test_qa_release_expansion.py',
    'scripts/ci_scope.py',
    'scripts/ci_scope_test.py',
})
QA_NON_DEPLOYMENT_ROOTS = ('infra/terraform/qa/expansion-ec2/', *DEMO_INFRASTRUCTURE_ROOTS)


# Only these exact files can narrow service-level integration checks on dev.
# New files, shared security, database tests and provider changes retain the broad gates.
ACCOUNT_CONTROLLER = 'services/accounts-access/src/main/java/ec/uio/accountsaccess/adapters/in/'
FOCUSED_CONTROLLERS = {
    ACCOUNT_CONTROLLER + 'NotificationCallbackController.java': {'notification'},
    ACCOUNT_CONTROLLER + 'EvidenceController.java': {'evidence-load'},
    # The evidence fixture also requests the geography scope.
    ACCOUNT_CONTROLLER + 'GeographyController.java': {'geography-check', 'evidence-load'},
}
UNIT_ONLY = {
    'services/accounts-access/src/test/java/ec/uio/accountsaccess/' + name + '.java': 'accounts-access'
    for name in ('AuthenticationTest', 'NotificationSignatureTest', 'StudyAccessPolicyTest')
}
UNIT_ONLY['services/studies/src/test/java/ec/uio/studies/StudyRulesTest.java'] = 'studies'
EXTRA_GATES = ('geography-check', 'evidence-check', 'evidence-load')


def is_documentation(path):
    return path.startswith('docs/') or path.endswith('.md') or path in ('LICENSE', '.gitignore')


def expansion_checks(paths, full):
    """Further narrow the two path-filtered workflows only for known isolated changes."""
    needed = set()
    if full or not paths:
        return dict.fromkeys(EXTRA_GATES, 'true')
    for path in paths:
        if path in UNIT_ONLY or is_documentation(path):
            continue
        if path not in FOCUSED_CONTROLLERS:
            return dict.fromkeys(EXTRA_GATES, 'true')
        needed.update(FOCUSED_CONTROLLERS[path])
    return {gate: str(gate in needed).lower() for gate in EXTRA_GATES}


def select(paths, full=False, *, dev_push=False):
    paths = list(paths)
    flags = {job: False for job in JOBS}
    services, images = set(), set()

    def backend(service):
        services.add(service)
        images.add(service)
        flags.update(notification=True, **{'study-integration': True})
        if service == 'studies':
            flags['event-delivery'] = True

    for path in paths:
        if path.startswith('/') or '\\' in path or '..' in path.split('/'):
            full = True
        elif is_documentation(path):
            continue
        elif path in UNIT_ONLY:
            services.add(UNIT_ONLY[path])
        elif path in FOCUSED_CONTROLLERS:
            services.add('accounts-access')
            images.add('accounts-access')
            # The standalone geography and evidence workflows run only on pull requests.
            # On dev pushes Service CI must verify the merged four-service flow itself.
            if dev_push and 'evidence-load' in FOCUSED_CONTROLLERS[path]:
                flags['expansion-integration'] = True
            if 'notification' in FOCUSED_CONTROLLERS[path]:
                flags['notification'] = True
        elif path.startswith('services/accounts-access/'):
            backend('accounts-access')
        elif path.startswith('services/studies/'):
            backend('studies')
        elif path.startswith('services/geography-competition/'):
            services.add('geography-competition')
            images.add('geography-competition')
        elif path.startswith('services/sources-evidence/'):
            services.add('sources-evidence')
            images.add('sources-evidence')
        elif path.startswith('clients/web/'):
            flags['web'] = True
            images.add('web')
        elif path.startswith('contracts/'):
            # REST/proto/events/auth fixtures are shared by the client and both owners.
            full = True
        elif path.startswith('workflows/n8n/'):
            flags.update(notification=True, infrastructure=True)
        elif path in ('infra/terraform/qa/qa_four_acceptance.py',
                      'infra/terraform/qa/qa_four_api_acceptance.py'):
            # QA acceptance logic also runs in the disposable four-service fixture.
            full = True
        elif path.startswith('infra/terraform/qa/brokers/') or path == 'infra/terraform/qa/test_brokers.py':
            flags.update(brokers=True, infrastructure=True)
        elif path.startswith(DEMO_INFRASTRUCTURE_ROOTS):
            flags.update(infrastructure=True, **{'expansion-integration': True})
        elif path.startswith('infra/'):
            flags['infrastructure'] = True
        elif path in ('scripts/test_notifications.py', 'scripts/notification_fault_proxy.py'):
            flags.update(notification=True, foundation=True)
        elif path.startswith('scripts/foundation') or path == 'scripts/test_foundation.py' or path.startswith('scripts/fixtures/'):
            flags['foundation'] = True
        elif path in ('scripts/test_studies.py', 'scripts/test_accounts_postgres.py', 'scripts/partial_qa.py'):
            flags['study-integration'] = True
        elif path == 'scripts/test_event_delivery.py':
            flags['event-delivery'] = True
        elif path == 'scripts/messaging_tls.py':
            flags.update(foundation=True, **{'event-delivery': True})
        elif path == 'scripts/study_tls.py':
            flags.update(foundation=True, notification=True, **{'study-integration': True, 'event-delivery': True})
        elif path in ('scripts/setup_local.py', 'scripts/smoke_local.py'):
            flags['infrastructure'] = True
        elif path in REDIRECT_REVIEW_FILES:
            # Offline APK review tests run in the unconditional tooling job.
            continue
        elif path.startswith('.github/scripts/') or path in ('scripts/ci_tests_test.py', 'scripts/ci_tools.py'):
            # These are covered by the unconditional tooling job.
            continue
        else:
            # Workflow/selector/retry changes and new, unmapped components fail closed.
            full = True

    if flags['expansion-integration']:
        # The offline integration job consumes all four JARs but needs no extra images.
        services.update(item['service'] for item in JAVA)

    # A single component uses focused gates. Browser/load acceptance is also
    # needed when the same change spans the web client and a backend/automation.
    if flags['web'] and (services or flags['notification'] or flags['event-delivery']):
        flags['foundation'] = True

    if full:
        flags = dict.fromkeys(JOBS, True)
        services = {item['service'] for item in JAVA}
        images = {item['component'] for item in DOCKER}
    flags['java'] = bool(services)
    flags['docker'] = bool(images)
    # Integration harnesses build both peers, even for an automation-only diff.
    dependency_services = set(services)
    if any(flags[job] for job in ('foundation', 'notification', 'study-integration')):
        dependency_services.update(('accounts-access', 'studies'))
    if flags['event-delivery']:
        dependency_services.add('studies')
    flags['dependencies'] = bool(dependency_services)
    return {**{key: str(value).lower() for key, value in flags.items()},
            **expansion_checks(paths, full),
            'full': str(full).lower(),
            'gradle-services': ' '.join(sorted(dependency_services)),
            'java-matrix': json.dumps({'include': [item for item in JAVA if item['service'] in services]}),
            'docker-matrix': json.dumps({'include': [item for item in DOCKER if item['component'] in images]})}


def changed_paths(event_name, event, cwd=None):
    if event_name == 'pull_request':
        base = event['pull_request']['base']['sha']
        head = event['pull_request']['head']['sha']
        separator = '...'
    elif event_name == 'push':
        base, head, separator = event['before'], event['after'], '..'
    else:
        raise ValueError('Unsupported event')
    if not all(isinstance(sha, str) and re.fullmatch(r'[0-9a-f]{40}', sha)
               and sha != '0' * 40 for sha in (base, head)):
        raise ValueError('Missing or invalid comparison SHA')
    result = subprocess.run(['git', 'diff', '--name-only', '--no-renames', '-z',
                             base + separator + head, '--'], cwd=cwd, check=True, capture_output=True)
    return [path.decode('utf-8') for path in result.stdout.split(b'\0') if path]


def plan(event_name, event, ref, cwd=None):
    base = event.get('pull_request', {}).get('base', {}).get('ref')
    full = base in ('qa', 'main') or ref in ('refs/heads/qa', 'refs/heads/main')
    qa_push = event_name == 'push' and ref == 'refs/heads/qa'
    try:
        paths = changed_paths(event_name, event, cwd)
    except (KeyError, TypeError, ValueError, UnicodeError, subprocess.CalledProcessError):
        # Still run the complete CI suite if the comparison cannot be trusted.
        return {**select([], full=True), 'qa-baseline-deploy': 'false'}
    baseline_changed = any(path not in QA_NON_DEPLOYMENT_FILES and not path.startswith(QA_NON_DEPLOYMENT_ROOTS)
                           for path in paths)
    dev_push = event_name == 'push' and ref == 'refs/heads/dev'
    return {**select(paths, full=full, dev_push=dev_push),
            'qa-baseline-deploy': str(qa_push and baseline_changed).lower()}


def main():
    event = json.loads(Path(os.environ['GITHUB_EVENT_PATH']).read_text(encoding='utf-8'))
    result = plan(os.environ['GITHUB_EVENT_NAME'], event, os.environ['GITHUB_REF'])
    with open(os.environ['GITHUB_OUTPUT'], 'a', encoding='utf-8') as output:
        for key, value in result.items():
            output.write(f'{key}={value}\n')
    print(json.dumps(result, indent=2))
    if os.environ.get('GITHUB_STEP_SUMMARY'):
        with open(os.environ['GITHUB_STEP_SUMMARY'], 'a', encoding='utf-8') as summary:
            summary.write('### CI selection\n\n' + ('Full validation\n\n' if result['full'] == 'true' else 'Affected components\n\n'))
            summary.write('| Job | Selected |\n| --- | --- |\n')
            for job in os.environ.get("CI_SUMMARY_GATES", "").split() or JOBS:
                summary.write(f'| {job} | {result[job]} |\n')
            if os.environ['GITHUB_EVENT_NAME'] == 'push' and os.environ['GITHUB_REF'] == 'refs/heads/qa':
                summary.write(f"| MS-01/MS-02 deployment selected | {result['qa-baseline-deploy']} |\n")


if __name__ == '__main__':
    main()
