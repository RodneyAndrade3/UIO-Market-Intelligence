"""First seed of one empty owned RDS database; secrets stay in memory or /run."""
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

OWNERS = {'accounts-access': ('accounts_db', 'uio_accounts_app'), 'studies': ('studies_db', 'uio_studies_app')}
EMPTY = """SELECT count(*) FROM (
 SELECT oid FROM pg_namespace WHERE nspname <> 'public' AND nspname <> 'information_schema' AND nspname !~ '^pg_'
 UNION ALL SELECT d.objid FROM pg_depend d JOIN pg_namespace n
 ON d.refclassid = 'pg_namespace'::regclass AND d.refobjid = n.oid
 WHERE n.nspname <> 'information_schema' AND n.nspname !~ '^pg_'
 UNION ALL SELECT oid FROM pg_extension WHERE extname <> 'plpgsql'
 UNION ALL SELECT oid FROM pg_event_trigger
) AS existing_objects"""


def require(value):
    if not value: raise ValueError('Owned QA first seed failed its account/database/empty-target checks.')


def seed_sql(owner, password):
    require(owner in OWNERS and isinstance(password, str) and len(password) >= 32)
    database, role = OWNERS[owner]
    literal = "'" + password.replace("'", "''") + "'"
    # CREATEDB exists only inside this transaction, allowing a non-superuser RDS
    # administrator to assign ownership. The committed app role is non-admin.
    return f"""BEGIN;
DO $guard$ BEGIN
 IF current_database() <> '{database}' OR current_user <> 'uio_admin' THEN RAISE EXCEPTION 'Wrong QA target'; END IF;
 IF ({EMPTY}) <> 0 OR EXISTS (SELECT 1 FROM pg_roles WHERE rolname='{role}')
 THEN RAISE EXCEPTION 'Refuse existing objects or application role'; END IF;
 IF NOT (SELECT ssl FROM pg_stat_ssl WHERE pid=pg_backend_pid()) THEN RAISE EXCEPTION 'TLS required'; END IF;
END $guard$;
CREATE ROLE {role} LOGIN NOSUPERUSER CREATEDB NOCREATEROLE NOREPLICATION PASSWORD {literal};
GRANT {role} TO uio_admin;
ALTER DATABASE {database} OWNER TO {role};
ALTER ROLE {role} NOCREATEDB;
REVOKE ALL ON DATABASE {database} FROM PUBLIC;
COMMIT;
"""


def run(args, **kwargs):
    result = subprocess.run(args, capture_output=True, **kwargs)
    if result.returncode: raise ValueError('Protected QA database command failed; no credentials or SQL are logged.')
    return result.stdout


def aws(config, *args):
    return json.loads(run(['aws', *args, '--region', config['region'], '--output', 'json', '--no-cli-pager',
                          '--cli-connect-timeout', '6', '--cli-read-timeout', '15']))


def main(config):
    require(config['owner'] in OWNERS and config['region'] == 'us-east-1')
    owner = config['owner']; database, role = OWNERS[owner]
    require(bool(re.fullmatch(r'postgres@sha256:[0-9a-f]{64}', config['client_image'])))
    db = aws(config, 'rds', 'describe-db-instances', '--db-instance-identifier', 'uio-qa-'+owner)['DBInstances'][0]
    require(db['DBName'] == database and db['Endpoint']['Address'] == config['db_host'] and
            db['MasterUsername'] == 'uio_admin' and db['StorageEncrypted'] and not db['PubliclyAccessible'])
    bundle = aws(config, 'secretsmanager', 'get-secret-value', '--secret-id', config['secret_arn'], '--version-id', config['secret_version'])
    require(bundle['ARN'] == config['secret_arn'] and bundle['VersionId'] == config['secret_version'])
    require(f':secret:uio/qa/{owner}-' in bundle['ARN'])
    private = json.loads(bundle['SecretString']); app = json.loads(private['application'])
    connection = app['spring']['datasource']; require(connection['username'] == role)
    admin = json.loads(aws(config, 'secretsmanager', 'get-secret-value', '--secret-id', db['MasterUserSecret']['SecretArn'])['SecretString'])
    require(admin['username'] == 'uio_admin')
    run(['docker', 'pull', config['client_image']])
    def escape(value): return value.replace('\\', '\\\\').replace(':', '\\:')
    with tempfile.TemporaryDirectory(prefix='uio-first-seed-', dir='/run') as tmp:
        folder = Path(tmp); os.chown(folder, 0, 10001); os.chmod(folder, 0o750)
        (folder/'rds-ca.crt').write_text(private['rdsCa'])
        for username, password in [('uio_admin', admin['password']), (role, connection['password'])]:
            (folder/username).write_text(':'.join(escape(x) for x in (config['db_host'], '5432', database, username, password))+'\n')
        for path in folder.iterdir(): os.chown(path, 10001, 10001); os.chmod(path, 0o400)
        def sql(user, query):
            return run(['docker', 'run', '--rm', '-i', '--read-only', '--user', '10001:10001',
                '--cap-drop=ALL', '--security-opt=no-new-privileges', '--memory=128m', '--pids-limit=64',
                '--mount', f'type=bind,src={folder},dst=/run/qa-db,readonly',
                '--env', 'PGHOST='+config['db_host'], '--env', 'PGPORT=5432', '--env', 'PGDATABASE='+database,
                '--env', 'PGUSER='+user, '--env', 'PGPASSFILE=/run/qa-db/'+user,
                '--env', 'PGSSLMODE=verify-full', '--env', 'PGSSLROOTCERT=/run/qa-db/rds-ca.crt',
                '--env', 'PGCONNECT_TIMEOUT=5', config['client_image'],
                'psql', '-XAt', '--set=ON_ERROR_STOP=1', '--file=-'], input=query.encode()).decode().strip()
        # Credentials are stdin/private file contents, never CLI arguments, env values or SSM parameters.
        sql('uio_admin', seed_sql(owner, connection['password']))
        require(sql(role, "SELECT current_database() || '|' || current_user || '|' || (SELECT ssl::text FROM pg_stat_ssl WHERE pid=pg_backend_pid()) || '|' || (SELECT (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication)::text FROM pg_roles WHERE rolname=current_user)") == database+'|'+role+'|true|false')
    print(json.dumps({'owner': owner, 'first_seed': 'complete', 'tls_verified': True, 'application_role_non_admin': True}))


if __name__ == '__main__':
    try:
        import sys
        main(json.loads(sys.stdin.read()))
    except (ValueError, TypeError, KeyError, OSError, subprocess.SubprocessError):
        raise SystemExit('Owned QA database first seed failed; existing data/roles will not be replaced.') from None
