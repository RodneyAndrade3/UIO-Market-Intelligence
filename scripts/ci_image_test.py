"""Refuse untested/mismatched Java images while keeping web builds independent."""
from contextlib import redirect_stdout
import hashlib
import io
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import ci_image


class ImageTests(unittest.TestCase):
    def test_missing_empty_or_wrong_owner_jar_never_starts_docker(self):
        for content in (None, b'', b'other owner'):
            with self.subTest(content=content), tempfile.TemporaryDirectory() as tmp, patch.object(ci_image, 'ROOT', Path(tmp)):
                folder = Path(tmp)/'services/studies/.local/ci-artifact'
                folder.mkdir(parents=True)
                if content is not None:
                    (folder/('accounts-access.jar' if content else 'studies.jar')).write_bytes(content)
                def forbidden(*args, **kwargs):
                    self.fail('Docker must not run without the tested owner artifact')
                with self.assertRaises(ValueError):
                    ci_image.build('studies', forbidden)

    def test_each_owner_image_contains_the_exact_tested_bytes(self):
        for owner in ('accounts-access', 'studies', 'geography-competition', 'sources-evidence'):
            with self.subTest(owner=owner), tempfile.TemporaryDirectory() as tmp, patch.object(ci_image, 'ROOT', Path(tmp)), redirect_stdout(io.StringIO()):
                root = Path(tmp)
                jar = root/f'services/{owner}/.local/ci-artifact/{owner}.jar'
                jar.parent.mkdir(parents=True)
                data = ('synthetic tested bytes for ' + owner).encode()
                jar.write_bytes(data)
                digest = hashlib.sha256(data).hexdigest()
                calls = []
                def docker(command, **kwargs):
                    calls.append(command)
                    self.assertTrue(kwargs['check'])
                    return subprocess.CompletedProcess(command, 0, stdout=digest+'  /app/service.jar\n')
                ci_image.build(owner, docker)
                self.assertEqual(calls[0], ['docker', 'build', '--target', 'ci-runtime', '--tag',
                                           f'uio/{owner}:ci', str(root/f'services/{owner}')])
                self.assertIn('none', calls[1])
                self.assertEqual(calls[1][-2:], [f'uio/{owner}:ci', '/app/service.jar'])
                self.assertEqual((root/'.local/ci/image/jar-sha256.txt').read_text().strip(), digest)

    def test_mismatched_or_absent_embedded_hash_is_rejected(self):
        for output in ('', 'bad  /app/service.jar\n', 'f'*64+'  /app/service.jar\n'):
            with self.subTest(output=output), tempfile.TemporaryDirectory() as tmp, patch.object(ci_image, 'ROOT', Path(tmp)):
                root = Path(tmp)
                jar = root/'services/studies/.local/ci-artifact/studies.jar'
                jar.parent.mkdir(parents=True)
                jar.write_bytes(b'synthetic JAR')
                def docker(command, **kwargs):
                    return subprocess.CompletedProcess(command, 0, stdout=output)
                with self.assertRaisesRegex(ValueError, 'does not match'):
                    ci_image.build('studies', docker)
                self.assertFalse((root/'.local/ci/image/jar-sha256.txt').exists())

    def test_failed_build_still_fails(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(ci_image, 'ROOT', Path(tmp)):
            jar = Path(tmp)/'services/studies/.local/ci-artifact/studies.jar'
            jar.parent.mkdir(parents=True)
            jar.write_bytes(b'synthetic JAR')
            def docker(command, **kwargs):
                raise subprocess.CalledProcessError(1, command)
            with self.assertRaises(subprocess.CalledProcessError):
                ci_image.build('studies', docker)

    def test_web_build_requires_no_java_artifact(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(ci_image, 'ROOT', Path(tmp)):
            calls = []
            def docker(command, **kwargs):
                calls.append(command)
                self.assertTrue(kwargs['check'])
            ci_image.build('web', docker)
            self.assertEqual(calls, [['docker', 'build', '--tag', 'uio/web:ci', str(Path(tmp)/'clients/web')]])


if __name__ == '__main__':
    unittest.main()
