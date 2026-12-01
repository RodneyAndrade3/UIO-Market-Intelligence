"""Schema validation with kubeconform, without Kubernetes credentials or access."""
import argparse
import json
from pathlib import Path
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from test_brokers import references
import render


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--kubeconform', default='kubeconform')
    parser.add_argument('--output', type=Path, default=Path('.local/qa-brokers'))
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    items = render.render(references())['items']
    for kind in ('core','csi'):
        selected = [x for x in items if (x['kind']=='SecretProviderClass') == (kind=='csi')]
        path = args.output/(kind+'.json')
        path.write_text(json.dumps(dict(apiVersion='v1',kind='List',items=selected)))
        schema = str(render.HERE/'secretproviderclass_v1.json') if kind=='csi' else 'default'
        subprocess.run([args.kubeconform,'-strict','-summary','-kubernetes-version','1.35.0','-schema-location',schema,str(path)],check=True)


if __name__ == '__main__':
    main()
