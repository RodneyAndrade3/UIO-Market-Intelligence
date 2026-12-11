"""Only dependency rate limits get bounded retries; test/build failures stay red."""
from ast import literal_eval
from contextlib import redirect_stdout
import io
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from ci_retry import rate_limited_dependency, run


RATE_LIMIT = "Could not resolve org.example:fixture:1.0\nCould not GET 'https://repo.maven.apache.org/maven2/fixture.pom'. Received status code 429 from server: Too Many Requests"


class RetryTests(unittest.TestCase):
    def command(self, root, message, succeeding=False):
        counter = root/'attempts'
        code = ('from pathlib import Path; import sys; '
                f'p=Path({str(counter)!r}); n=int(p.read_text())+1 if p.exists() else 1; p.write_text(str(n)); '
                f'print({message!r} if n == 1 or not {succeeding!r} else "BUILD SUCCESSFUL"); '
                f'sys.exit(0 if {succeeding!r} and n > 1 else 7)')
        return [sys.executable, '-c', code], counter

    def test_dependency_429_retries_then_succeeds(self):
        with tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()):
            command, counter = self.command(Path(tmp), RATE_LIMIT, True)
            delays = []
            self.assertEqual(run(command, sleep=delays.append).returncode, 0)
            self.assertEqual(counter.read_text(), '2')
            self.assertEqual(delays, [30])

    def test_persistent_429_stops_after_three_attempts_with_original_exit(self):
        with tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()):
            command, counter = self.command(Path(tmp), RATE_LIMIT)
            delays = []
            result = run(command, check=False, sleep=delays.append)
            self.assertEqual(result.returncode, 7)
            self.assertEqual(counter.read_text(), '3')
            self.assertEqual(delays, [30, 60])

    def test_tests_compiler_lint_and_other_download_failures_do_not_retry(self):
        failures = ['There were failing tests', 'Compilation failed', 'Checkstyle rule violations',
                    '> Task :test FAILED', 'AssertionError', '12 tests completed, 1 failed']
        for message in [RATE_LIMIT + '\n' + value for value in failures] + [
                RATE_LIMIT.replace('429', '404'), 'Received status code 429 from https://other.invalid/data']:
            with self.subTest(message=message), tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()):
                command, counter = self.command(Path(tmp), message)
                delays = []
                with self.assertRaises(subprocess.CalledProcessError):
                    run(command, sleep=delays.append)
                self.assertEqual(counter.read_text(), '1')
                self.assertEqual(delays, [])

    def test_docker_buildkit_prefixed_dependency_error_is_recognized(self):
        self.assertTrue(rate_limited_dependency('\n'.join('#17 13.47 '+line for line in RATE_LIMIT.splitlines())))

    def test_proto_extraction_dependency_429_retries_then_succeeds(self):
        for task in ('extractIncludeProto', 'extractIncludeTestProto', 'extractProto', 'extractTestProto'):
            message = ('> Task :' + task + ' FAILED\n'
                       "Execution failed for task ':" + task + "'.\n"
                       "> Could not resolve all files for configuration ':compileProtoPath'.\n"
                       "> Did not resolve 'org.example:fixture:1.0' which is part of the dependency lock state\n"
                       + RATE_LIMIT)
            with self.subTest(task=task), tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()):
                command, counter = self.command(Path(tmp), message, True)
                delays = []
                self.assertEqual(run(command, sleep=delays.append).returncode, 0)
                self.assertEqual(counter.read_text(), '2')
                self.assertEqual(delays, [30])

    def test_429_does_not_retry_unknown_compiler_or_test_task_failures(self):
        for task in ('compileJava', 'compileTestJava', 'test', 'studyFlowTest', 'deliveryTest',
                     'checkstyleMain', 'checkstyleTest', 'unknownTask'):
            message = RATE_LIMIT + '\n> Task :subproject:' + task + ' FAILED'
            self.assertFalse(rate_limited_dependency(message), task)

    def test_mixed_resolution_and_real_failure_is_not_retried(self):
        for failure in ('> Task :test FAILED', 'AssertionError', 'Compilation failed'):
            self.assertFalse(rate_limited_dependency(
                '> Task :extractIncludeProto FAILED\n' + RATE_LIMIT + '\n' + failure))

    def test_dependency_preparation_429_can_retry_but_real_failures_cannot(self):
        message = '> Task :ciResolveDependencies FAILED\n' + RATE_LIMIT
        self.assertTrue(rate_limited_dependency(message))
        self.assertFalse(rate_limited_dependency(message + '\n> Task :test FAILED'))

    def test_ci_gradle_consumers_use_offline_mode_but_other_commands_do_not(self):
        with tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()):
            root = Path(tmp)
            for name, expected in [('gradlew', True), ('gradlew.bat', True), ('other.py', False)]:
                script = root/name
                result = root/'arguments'
                script.write_text('from pathlib import Path; import sys; '
                                  f'Path({str(result)!r}).write_text(repr(sys.argv[1:]))')
                run([sys.executable, str(script), 'check'],
                    env={**os.environ, 'UIO_CI_GRADLE_OFFLINE': '1'})
                self.assertEqual('--offline' in result.read_text(), expected)
                self.assertEqual('ci_dependencies.gradle' in result.read_text(), expected)

    def test_online_ci_mirror_preserves_tasks_without_enabling_offline(self):
        with tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()):
            root = Path(tmp)
            result = root/'arguments'
            for name, expected in [('gradlew', True), ('gradlew.bat', True), ('other.py', False)]:
                with self.subTest(name=name):
                    script = root/name
                    script.write_text('from pathlib import Path; import sys; '
                                      f'Path({str(result)!r}).write_text(repr(sys.argv[1:]))')
                    run([sys.executable, str(script), 'postgresTest'],
                        env={**os.environ, 'UIO_CI_GRADLE_MIRROR': '1', 'UIO_CI_GRADLE_OFFLINE': ''})
                    arguments = literal_eval(result.read_text())
                    self.assertEqual(arguments[0], 'postgresTest')
                    self.assertNotIn('--offline', arguments)
                    if expected:
                        self.assertEqual(arguments[1], '--init-script')
                        self.assertEqual(Path(arguments[2]).name, 'ci_dependencies.gradle')
                    else:
                        self.assertEqual(arguments, ['postgresTest'])

    def test_local_gradle_commands_keep_online_behavior(self):
        with tempfile.TemporaryDirectory() as tmp, redirect_stdout(io.StringIO()):
            root = Path(tmp)
            script = root/'gradlew'
            result = root/'arguments'
            script.write_text('from pathlib import Path; import sys; '
                              f'Path({str(result)!r}).write_text(repr(sys.argv[1:]))')
            run([sys.executable, str(script), 'check'], env={**os.environ, 'UIO_CI_GRADLE_OFFLINE': '', 'UIO_CI_GRADLE_MIRROR': ''})
            self.assertNotIn('--offline', result.read_text())
            self.assertNotIn('--init-script', result.read_text())

    def test_mirror_rate_limits_have_the_same_bounded_retry_policy(self):
        self.assertTrue(rate_limited_dependency(RATE_LIMIT.replace(
            'repo.maven.apache.org/maven2', 'maven-central.storage-download.googleapis.com/maven2')))
        self.assertFalse(rate_limited_dependency(RATE_LIMIT.replace(
            'repo.maven.apache.org/maven2', 'maven-central.storage-download.googleapis.com.attacker.invalid/maven2')))


if __name__ == '__main__':
    unittest.main()
