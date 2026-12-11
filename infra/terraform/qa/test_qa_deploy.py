"""Automatic QA can consume only tested artifacts and update existing services."""
import base64
import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

import deploy_qa


class QaDeploymentBoundaryChecks(unittest.TestCase):
    def test_immutable_tag_cannot_substitute_a_different_image_on_retry(self):
        registry={'images':[{'imageId':{'imageDigest':'sha256:manifest'},'imageManifest':json.dumps({'schemaVersion':2,'config':{'digest':'sha256:tested'}})}]}
        deploy_qa.verify_registry_artifact(registry,'sha256:manifest','sha256:tested')
        for digest,image_id in [('sha256:other-manifest','sha256:tested'),('sha256:manifest','sha256:different-build')]:
            with self.assertRaises(ValueError):deploy_qa.verify_registry_artifact(registry,digest,image_id)

    def test_buildkit_index_selects_only_the_exact_host_platform_artifact(self):
        digest='sha256:'+'a'*64
        platform={'digest':digest,'platform':{'os':'linux','architecture':'amd64'}}
        index={'images':[{'imageId':{'imageDigest':'sha256:index'},'imageManifest':json.dumps({'schemaVersion':2,'manifests':[platform,{'platform':{'os':'unknown','architecture':'unknown'}}]})}]}
        child={'images':[{'imageId':{'imageDigest':digest},'imageManifest':json.dumps({'schemaVersion':2,'config':{'digest':'sha256:tested'}})}]}
        deploy_qa.verify_registry_artifact(index,'sha256:index','sha256:tested',lambda _:child)
        deploy_qa.verify_registry_artifact(index,'sha256:index','sha256:index',lambda _:child)
        with self.assertRaises(ValueError):deploy_qa.verify_registry_artifact(index,'sha256:index','sha256:different',lambda _:child)
        for entries in ([],[platform,platform],[{'digest':digest,'platform':{'os':'linux','architecture':'arm64'}}]):
            bad=copy.deepcopy(index);bad['images'][0]['imageManifest']=json.dumps({'schemaVersion':2,'manifests':entries})
            with self.assertRaises(ValueError):deploy_qa.verify_registry_artifact(bad,'sha256:index','sha256:tested',lambda _:child)

    def test_only_push_on_the_trusted_qa_branch_can_access_deployment(self):
        env={'GITHUB_EVENT_NAME':'push','GITHUB_REF':'refs/heads/qa','GITHUB_REPOSITORY':deploy_qa.REPOSITORY,'GITHUB_SHA':'a'*40}
        deploy_qa.verify_context(env)
        for key,value in [('GITHUB_EVENT_NAME','pull_request'),('GITHUB_EVENT_NAME','pull_request_target'),
                          ('GITHUB_REF','refs/heads/dev'),('GITHUB_REPOSITORY','other/fork'),('GITHUB_SHA','main')]:
            bad=dict(env);bad[key]=value
            with self.subTest(key=key,value=value),self.assertRaises(ValueError):deploy_qa.verify_context(bad)

    def owner_content(self, image, *, enabled=True, version='accepted-version'):
        config={'owner':'studies','image':image,'secret_version':version,'secret_arn':'fixture-secret'}
        data=base64.b64encode(json.dumps(config).encode()).decode()
        setup=['install -d -m 0700 /opt/uio-qa',
               "umask 077; printf '%s' 'fixture' | base64 --decode > /opt/uio-qa/partial_host_service.py"] if enabled else []
        launch=f"printf '%s' '{data}' | base64 --decode > /opt/uio-qa/config.json"
        return json.dumps({'mainSteps':[{'inputs':{'runCommand':[*setup,launch]}}]})

    def test_automatic_release_preserves_active_features_and_the_secret_version(self):
        plan=self.document()
        before=self.owner_content('existing-image')
        item={'address':'aws_ssm_document.application["studies"]','change':{
            'actions':['update'],'before':{'content':before},'after':{'content':self.owner_content('new-image')}}}
        plan['resource_changes']=[item]
        deploy_qa.inspect_deployment_plan(plan)
        for content in (self.owner_content('new-image',enabled=False),
                        self.owner_content('new-image',version='different-version')):
            item['change']['after']['content']=content
            with self.assertRaisesRegex(ValueError,'preserve the active launcher and owner bundle'):
                deploy_qa.inspect_deployment_plan(plan)

    def test_automatic_digest_update_preserves_separately_enabled_expansion_gateway(self):
        def accounts_content(image, gateway):
            content=json.loads(self.owner_content(image))
            commands=content['mainSteps'][0]['inputs']['runCommand']
            if gateway and gateway['callback_enabled']:
                commands.insert(2, "umask 077; printf '%s' 'fixture' | base64 --decode > /opt/uio-qa/accounts_callback.py")
            config={'owner':'accounts-access','image':image,'secret_version':'approved'}
            if gateway:
                config['expansion_gateway']=gateway
            encoded=base64.b64encode(json.dumps(config).encode()).decode()
            commands[-1]=f"printf '%s' '{encoded}' | base64 --decode > /opt/uio-qa/config.json"
            return json.dumps(content)
        gateway={'geography_hostname':'geography-competition.uio-qa.internal',
                 'evidence_hostname':'sources-evidence.uio-qa.internal','callback_enabled':True}
        item={'address':'aws_ssm_document.application["accounts-access"]','change':{
            'actions':['update'], 'before':{'content':accounts_content('existing-image',gateway)},
            'after':{'content':accounts_content('new-image',gateway)}}}
        plan=self.document()
        plan['resource_changes']=[item]
        deploy_qa.inspect_deployment_plan(plan)
        for changed in (None, dict(gateway, callback_enabled=False),
                        dict(gateway, evidence_hostname='another.internal')):
            item['change']['after']['content']=accounts_content('new-image',changed)
            with self.assertRaisesRegex(ValueError,'preserve the active launcher and owner bundle'):
                deploy_qa.inspect_deployment_plan(plan)

    def test_host_probe_checks_activated_connections(self):
        for owner in deploy_qa.OWNERS:
            probe=deploy_qa.host_probe(owner,'tested-image',studies_delivery=True,accounts_callback=True)
            compile(probe,'qa-probe','exec')
            self.assertIn("INVALID_CALLBACK",probe)
            self.assertIn("UIO_DELIVERY_ENABLED=true",probe)

    def document(self):
        return {'planned_values':{'root_module':{'resources':[
            {'mode':'managed','type':'aws_instance','values':{'associate_public_ip_address':False,'tags':{'Service':owner}}}
            for owner in deploy_qa.OWNERS]},'outputs':{'application_release_enabled':{'value':True}}},
            'resource_changes':[{'address':'aws_ssm_association.application["studies"]','change':{'actions':['update']}}]}

    def test_automatic_release_cannot_create_delete_or_modify_infrastructure(self):
        d=self.document();deploy_qa.inspect_deployment_plan(d)
        for address,actions in [('aws_instance.application["studies"]',['update']),('aws_db_instance.owned["studies"]',['update']),
                                ('aws_lb.facade',['update']),('aws_ssm_document.application["studies"]',['create']),
                                ('aws_ssm_document.application["studies"]',['delete','create'])]:
            bad=copy.deepcopy(d);bad['resource_changes']=[{'address':address,'change':{'actions':actions}}]
            with self.subTest(address=address,actions=actions),self.assertRaises(ValueError):deploy_qa.inspect_deployment_plan(bad)
        bad=copy.deepcopy(d);bad['planned_values']['outputs']['application_release_enabled']['value']=False
        with self.assertRaises(ValueError):deploy_qa.inspect_deployment_plan(bad)

    def test_artifacts_must_match_owner_commit_and_archive_checksum(self):
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp);data=b'controlled synthetic image archive';(p/'image.tar.gz').write_bytes(data)
            (p/'SHA256SUMS').write_text(hashlib.sha256(data).hexdigest()+'  image.tar.gz\n');(p/'source-sha.txt').write_text('a'*40+'\n')
            (p/'inspect.json').write_text(json.dumps([{'Id':'fixture-image-id','RepoTags':['uio/studies:ci']}]))
            self.assertEqual(deploy_qa.verify_artifact(p,'studies','a'*40),'fixture-image-id')
            for owner,sha in [('accounts-access','a'*40),('studies','b'*40)]:
                with self.assertRaises(ValueError):deploy_qa.verify_artifact(p,owner,sha)
            (p/'image.tar.gz').write_bytes(b'changed')
            with self.assertRaises(ValueError):deploy_qa.verify_artifact(p,'studies','a'*40)
