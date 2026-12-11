"""Start the existing QA MS-01 release with its private callback enabled."""
import json
import re
import subprocess

import partial_host_service as host


CALLBACK_KEY = 'UIO_NOTIFICATION_CALLBACK_SECRET'


def bundle_validator(validate):
    def validate_callback_bundle(bundle, config):
        host.require(config['owner'] == 'accounts-access' and set(bundle) == {*host.FILES, 'callbackKey'})
        host.require(len(json.dumps(bundle).encode('utf-8')) <= 65536)
        key = bundle['callbackKey']
        host.require(isinstance(key, str) and re.fullmatch(r'[A-Za-z0-9_-]{43,86}', key) is not None)
        base = {name: bundle[name] for name in host.FILES}
        app = validate(base, config)
        app[CALLBACK_KEY] = key
        # The shared launcher mounts the result in tmpfs. Docker only receives its path.
        bundle.clear()
        bundle.update(base, application=json.dumps(app))
        return app
    return validate_callback_bundle


if __name__ == '__main__':
    try:
        host.validate_bundle = bundle_validator(host.validate_bundle)
        host.main()
    except (ValueError, TypeError, KeyError, AttributeError, OSError, subprocess.SubprocessError):
        raise SystemExit('QA MS-01 callback release could not start with its pinned owner bundle.') from None
