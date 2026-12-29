"""Scope temporary Academy credentials to one trusted QA deployment job."""
import configparser
import os
from pathlib import Path
from deploy_qa import verify_context


def main():
    if os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch":
        from qa_release_gate import require_approved_head
        scope = os.environ.get("QA_RELEASE_SCOPE")
        if scope not in ("four", "seven", "ten"):
            raise ValueError("Unknown manual release scope.")
        require_approved_head(os.environ, ten=scope == "ten", seven=scope == "seven")
    else:
        verify_context(os.environ)
    if any(not os.environ.get(k) for k in ('AWS_ACCESS_KEY_ID','AWS_SECRET_ACCESS_KEY','AWS_SESSION_TOKEN')):
        raise ValueError('Renew the temporary AWS Academy credentials in the qa environment before deploying.')
    root=Path(os.environ['RUNNER_TEMP']).resolve();path=root/'uio-qa-aws-credentials'
    config=configparser.ConfigParser();config['default']={
        'aws_access_key_id':os.environ['AWS_ACCESS_KEY_ID'],
        'aws_secret_access_key':os.environ['AWS_SECRET_ACCESS_KEY'],
        'aws_session_token':os.environ['AWS_SESSION_TOKEN']}
    path.touch(mode=0o600,exist_ok=False)
    with path.open('w') as stream:config.write(stream)
    with Path(os.environ['GITHUB_ENV']).open('a') as stream:
        stream.write('AWS_SHARED_CREDENTIALS_FILE='+str(path)+'\nAWS_PROFILE=default\nAWS_REGION=us-east-1\nAWS_EC2_METADATA_DISABLED=true\nAWS_IGNORE_CONFIGURED_ENDPOINT_URLS=true\n')
    print('Temporary QA deployment credentials configured; values are not printed.')


if __name__=='__main__':
    try:main()
    except (ValueError,KeyError,OSError):raise SystemExit('Temporary QA credentials could not be configured; no values are logged.') from None
