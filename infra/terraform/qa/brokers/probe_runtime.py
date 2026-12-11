"""Keep registry downloads outside probe deadlines and clean up timed-out clients."""
import subprocess
import render


N8N = 'ghcr.io/n8n-io/n8n:2.49.8@sha256:9a83f64039070a846723cdf7d95b85db9ad1e6fadb38cad1ca12eceb04e04f33'
IMAGE_PULL_SECONDS = 180
PROBE_SECONDS = 40


def prepare_images(runner=subprocess.run):
    for image in (*render.IMAGES.values(), N8N):
        cached = runner(['docker', 'image', 'inspect', image], capture_output=True,
                        text=True, timeout=15)
        if cached.returncode == 0:
            continue
        print('BROKER_IMAGE_PREPARE: ' + image, flush=True)
        try:
            result = runner(['docker', 'pull', image], capture_output=True,
                            text=True, timeout=IMAGE_PULL_SECONDS)
        except subprocess.TimeoutExpired:
            raise AssertionError('Broker fixture image preparation timed out: ' + image) from None
        if result.returncode:
            raise AssertionError('Broker fixture image preparation failed: ' + image)
        print('BROKER_IMAGE_READY: ' + image, flush=True)


def run_probe(arguments, env, container, expected_ok, runner=subprocess.run):
    if not container.startswith('uio-rabbit-probe-'):
        raise ValueError('Probe cleanup is restricted to its disposable container')
    try:
        try:
            result = runner(['docker', 'run', '--rm', '--pull=never', '--name', container,
                             *arguments], env=env, text=True, capture_output=True,
                            timeout=PROBE_SECONDS)
        except subprocess.TimeoutExpired:
            raise AssertionError('RabbitMQ probe execution timed out after image preparation') from None
        if expected_ok:
            valid = result.returncode == 0 and 'PROBE_OK' in result.stdout.splitlines()
        else:
            # A Docker error or a stalled client does not prove TLS/ACL rejection.
            valid = result.returncode == 1 and 'PROBE_REJECTED' in result.stderr.splitlines()
        if not valid:
            raise AssertionError('RabbitMQ probe did not produce its expected result '
                                 f'(exit={result.returncode}, expected_success={expected_ok})')
        return result
    finally:
        runner(['docker', 'rm', '-f', '-v', container], capture_output=True,
               text=True, timeout=15)


if __name__ == '__main__':
    prepare_images()
