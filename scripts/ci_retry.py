"""Retry Maven dependency HTTP 429 twice; never retry failed tests or compilation."""
import os
from pathlib import Path
import re
import subprocess
import sys
import time


# These protobuf-plugin tasks only resolve/unpack dependencies. A 429 can mark
# them FAILED before any compiler or test runs; other failed tasks stay fatal.
DEPENDENCY_EXTRACTION_TASKS = frozenset({
    'extractIncludeProto', 'extractIncludeTestProto', 'extractProto', 'extractTestProto',
    'ciResolveDependencies',
})


def rate_limited_dependency(log):
    limited = re.search(r'https://(?:repo\.maven\.apache\.org|plugins\.gradle\.org|'
                        r'maven-central\.storage-download\.googleapis\.com)/[^\s]*', log)
    failed_tasks = re.findall(r'> Task (\S+) FAILED', log)
    return bool(limited and 'Received status code 429' in log and 'Could not resolve' in log
                and all(task.rsplit(':', 1)[-1] in DEPENDENCY_EXTRACTION_TASKS for task in failed_tasks)
                and not re.search(r'There were failing tests|Compilation failed|Checkstyle rule violations|'
                                  r'AssertionError|tests? completed, [1-9]\d* failed', log))


def run(command, *, env=None, cwd=None, check=True, sleep=time.sleep):
    # CI consumers receive one dependency snapshot from this workflow. Fail on
    # a missing dependency instead of silently starting another Maven download.
    command = list(command)
    environment = os.environ if env is None else env
    wrapper = any(Path(str(arg)).name in ('gradlew', 'gradlew.bat') for arg in command[:2])
    offline = environment.get('UIO_CI_GRADLE_OFFLINE') == '1'
    mirror = environment.get('UIO_CI_GRADLE_MIRROR') == '1'
    if wrapper and offline and '--offline' not in command:
        command.append('--offline')
    if wrapper and (offline or mirror):
        # Cache metadata is repository-specific: use the same mirror definition
        # for snapshot producers, offline consumers, and dedicated CI builds.
        command.extend(['--init-script', str(Path(__file__).with_name('ci_dependencies.gradle').resolve())])
    for attempt in range(3):
        tail = ''
        with subprocess.Popen(command, env=env, cwd=cwd, stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, text=True, errors='replace') as process:
            for line in process.stdout:
                print(line, end='', flush=True)
                tail = (tail + line)[-65536:]
            code = process.wait()
        if code == 0 or attempt == 2 or not rate_limited_dependency(tail):
            result = subprocess.CompletedProcess(command, code)
            if check:
                result.check_returncode()
            return result
        delay = (30, 60)[attempt]
        print(f'Maven dependency download was rate limited; waiting {delay}s before retry {attempt + 1}/2.', flush=True)
        sleep(delay)


if __name__ == '__main__':
    arguments = sys.argv[1:]
    if arguments[:1] == ['--']:
        arguments = arguments[1:]
    if not arguments:
        raise SystemExit('Usage: ci_retry.py -- command [args...]')
    raise SystemExit(run(arguments, check=False).returncode)
