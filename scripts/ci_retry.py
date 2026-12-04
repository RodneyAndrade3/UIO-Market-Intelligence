"""Retry Maven dependency HTTP 429 twice; never retry failed tests or compilation."""
import re
import subprocess
import sys
import time


def rate_limited_dependency(log):
    limited = re.search(r'https://(?:repo\.maven\.apache\.org|plugins\.gradle\.org)/[^\s]*', log)
    return bool(limited and 'Received status code 429' in log and 'Could not resolve' in log
                and not re.search(r'There were failing tests|Compilation failed|Checkstyle rule violations|'
                                  r'> Task [^\r\n]* FAILED|AssertionError|tests? completed, [1-9]\d* failed', log))


def run(command, *, env=None, cwd=None, check=True, sleep=time.sleep):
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
