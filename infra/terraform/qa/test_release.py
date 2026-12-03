"""Release storage boundaries and actual first seed as a non-superuser DBA."""
import copy
import importlib.util
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import prepare_retained_ec2
import review_plan

ROOT=Path(__file__).resolve().parent
spec=importlib.util.spec_from_file_location('bootstrap_database',ROOT/'runtime-ec2/bootstrap_database.py')
seed=importlib.util.module_from_spec(spec);spec.loader.exec_module(seed)


class ReleaseBoundaries(unittest.TestCase):
    def test_retained_plan_cannot_introduce_compute_or_replace_existing_assets(self):
        document={'planned_values':{'root_module':{'resources':[
            {'mode':'managed','type':kind} for kind,n in prepare_retained_ec2.EXPECTED.items() for _ in range(n)]}},
            'resource_changes':[{'change':{'actions':['create']}}]}
        prepare_retained_ec2.inspect_plan(document)
        for kind in ('aws_instance','aws_db_instance','aws_lb','aws_s3_bucket','aws_iam_role'):
            bad=copy.deepcopy(document);bad['planned_values']['root_module']['resources'].append({'mode':'managed','type':kind})
            with self.subTest(kind=kind),self.assertRaises(ValueError):prepare_retained_ec2.inspect_plan(bad)
        for actions in (['update'],['delete'],['delete','create']):
            bad=copy.deepcopy(document);bad['resource_changes'][0]['change']['actions']=actions
            with self.assertRaises(ValueError):prepare_retained_ec2.inspect_plan(bad)

    def test_empty_successful_aws_setter_response_is_not_a_failed_protection(self):
        with patch.object(review_plan.subprocess,'run',return_value=SimpleNamespace(returncode=0,stdout='',stderr='')):
            self.assertEqual(review_plan.read_aws('s3api','put-bucket-versioning'),{})

    def test_first_seed_accepts_only_the_two_owned_databases_and_strong_private_passwords(self):
        with self.assertRaises(ValueError):seed.seed_sql('postgres',secrets.token_urlsafe(48))
        with self.assertRaises(ValueError):seed.seed_sql('accounts-access','short')


@unittest.skipUnless(os.environ.get('UIO_QA_FIRST_SEED_TEST')=='1','Explicit disposable PostgreSQL first-seed test required')
class FirstSeedPostgres(unittest.TestCase):
    def test_non_superuser_dba_seeds_once_without_retaining_admin_app_privileges_or_replacing_data(self):
        sys.path.insert(0,str(ROOT.parents[2]/'scripts'))
        from partial_qa import PartialDatabases
        with tempfile.TemporaryDirectory(prefix='uio-first-seed-test-') as tmp:
            dbs=PartialDatabases(Path(tmp)/'pki')
            try:
                dbs.start()
                for owner,fixture in [('accounts-access','accounts'),('studies','studies')]:
                    name,role=seed.OWNERS[owner];member=dbs.members[fixture];password=secrets.token_urlsafe(48)
                    def sql(query,user='fixture_admin',private=None,check=True):
                        env=dict(os.environ,PGPASSWORD=private or '',PGSSLMODE='verify-full',PGSSLROOTCERT='/pki/ca.crt')
                        args=['docker','exec','-i','-e','PGPASSWORD','-e','PGSSLMODE','-e','PGSSLROOTCERT',member['name'],
                              'psql','-XAt','--set=ON_ERROR_STOP=1','--file=-','--username='+user,'--dbname='+name]
                        if private:args.extend(['--host=localhost'])
                        result=subprocess.run(args,input=query,capture_output=True,text=True,env=env)
                        if check and result.returncode:raise AssertionError('Private disposable first-seed SQL failed; values suppressed.')
                        return result
                    # Create a dedicated target with local trust, then exercise the production
                    # seed over verified TLS using a DBA without PostgreSQL superuser privilege.
                    setup=f"CREATE ROLE uio_admin LOGIN CREATEDB CREATEROLE NOSUPERUSER PASSWORD '{password}'; CREATE DATABASE {name} OWNER uio_admin;"
                    result=subprocess.run(['docker','exec','-i',member['name'],'psql','-XAt','--set=ON_ERROR_STOP=1','--username=fixture_admin','--dbname=postgres','--file=-'],input=setup,capture_output=True,text=True)
                    self.assertEqual(result.returncode,0,'Disposable DBA setup failed; values suppressed.')
                    app_password=secrets.token_urlsafe(48)
                    if owner=='studies':
                        sql('CREATE SCHEMA preserved_data;',user='uio_admin',private=password)
                        self.assertNotEqual(sql(seed.seed_sql(owner,app_password),user='uio_admin',private=password,check=False).returncode,0)
                        self.assertEqual(sql("SELECT count(*) FROM pg_namespace WHERE nspname='preserved_data'").stdout.strip(),'1')
                        self.assertEqual(sql("SELECT count(*) FROM pg_roles WHERE rolname='uio_studies_app'").stdout.strip(),'0')
                    else:
                        sql(seed.seed_sql(owner,app_password),user='uio_admin',private=password)
                        self.assertEqual(sql('SELECT rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication FROM pg_roles WHERE rolname=current_user',user=role,private=app_password).stdout.strip(),'f')
                        sql('CREATE SCHEMA accounts; CREATE TABLE accounts.preserved(id int); INSERT INTO accounts.preserved VALUES (1);',user=role,private=app_password)
                        self.assertNotEqual(sql(seed.seed_sql(owner,secrets.token_urlsafe(48)),user='uio_admin',private=password,check=False).returncode,0)
                        self.assertEqual(sql('SELECT count(*) FROM accounts.preserved',user=role,private=app_password).stdout.strip(),'1')
            finally:dbs.close()
