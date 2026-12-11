"""Package this workflow's tested Java artifact and verify the embedded JAR bytes."""
import argparse
import hashlib
from pathlib import Path
import subprocess


ROOT = Path(__file__).resolve().parents[1]
CONTEXTS = {'accounts-access': 'services/accounts-access', 'studies': 'services/studies',
            'geography-competition': 'services/geography-competition',
            'sources-evidence': 'services/sources-evidence',
            'web': 'clients/web'}


def build(component, runner=subprocess.run):
    context = ROOT / CONTEXTS[component]
    image = 'uio/' + component + ':ci'
    if component == 'web':
        runner(['docker', 'build', '--tag', image, str(context)], check=True)
        return
    jar = context / '.local/ci-artifact' / (component + '.jar')
    if not jar.is_file() or jar.stat().st_size == 0:
        raise ValueError(f'Missing tested JAR for {component}; refusing source-build fallback')
    expected = hashlib.sha256(jar.read_bytes()).hexdigest()
    runner(['docker', 'build', '--target', 'ci-runtime', '--tag', image, str(context)], check=True)
    result = runner(['docker', 'run', '--rm', '--network', 'none', '--entrypoint', 'sha256sum',
                     image, '/app/service.jar'], check=True, capture_output=True, text=True)
    actual = result.stdout.split()
    if not actual or actual[0] != expected:
        raise ValueError(f'Embedded JAR does not match the tested artifact for {component}')
    evidence = ROOT / '.local/ci/image'
    evidence.mkdir(parents=True, exist_ok=True)
    (evidence / 'jar-sha256.txt').write_text(expected + '\n', encoding='ascii')
    print(f'Verified tested {component} JAR in image: sha256:{expected}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('component', choices=CONTEXTS)
    build(parser.parse_args().component)
