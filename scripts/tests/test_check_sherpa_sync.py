"""Pins for the workflow leg of check-sherpa-sync.sh.

The leg used to read android-release.yml by name. This fork deleted that
workflow, so the check failed on every nightly with nothing out of sync.
These tests run the real script on a scratch copy of the real sync points:
the tree as committed is green, and a mismatch in any of them is red.
"""

import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent.parent
# Resolved through PATH: on Windows a bare 'bash' starts System32's WSL launcher.
BASH = shutil.which('bash')
SYNC_POINTS = [
    '.sherpa-version',
    'scripts/check-sherpa-sync.sh',
    'scripts/fetch-sherpa-aar.sh',
    'app/build.gradle.kts',
    'eval/requirements.txt',
    'metadata/com.antivocale.app.yml',
]
STALE_URL = ('https://github.com/k2-fsa/sherpa-onnx/releases/download/'
             'v0.0.1/sherpa-onnx-0.0.1.aar')


class CheckSherpaSyncTest(unittest.TestCase):
    def setUp(self):
        self.scratch = Path(tempfile.mkdtemp())
        for name in SYNC_POINTS:
            target = self.scratch / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(REPO / name, target)
        self.workflows = self.scratch / '.github/workflows'
        shutil.copytree(REPO / '.github/workflows', self.workflows)
        marker = (self.scratch / '.sherpa-version').read_text(encoding='utf-8')
        self.version = marker.split()[1].removeprefix('v')

    def tearDown(self):
        shutil.rmtree(self.scratch, ignore_errors=True)

    def run_check(self):
        return subprocess.run(
            [BASH, 'scripts/check-sherpa-sync.sh'],
            cwd=self.scratch, capture_output=True, text=True, timeout=60)

    def replace(self, name, old, new):
        path = self.scratch / name
        data = path.read_bytes()
        self.assertIn(old.encode(), data)
        path.write_bytes(data.replace(old.encode(), new.encode()))

    def assert_red(self, message):
        result = self.run_check()
        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn(message, result.stdout)

    def test_green_on_the_committed_tree(self):
        result = self.run_check()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_stale_fetch_script_fails(self):
        self.replace('scripts/fetch-sherpa-aar.sh',
                     f'SHERPA_ONNX_VERSION="{self.version}"',
                     'SHERPA_ONNX_VERSION="0.0.1"')
        self.assert_red('sherpa version out of sync')

    def test_stale_gradle_pin_fails(self):
        self.replace('app/build.gradle.kts',
                     f'sherpa-onnx v{self.version}', 'sherpa-onnx v0.0.1')
        self.assert_red('sherpa version out of sync')

    def test_stale_eval_pin_fails(self):
        self.replace('eval/requirements.txt',
                     f'sherpa-onnx=={self.version}', 'sherpa-onnx==0.0.1')
        self.assert_red('sherpa version out of sync')

    def test_stale_inline_url_in_any_workflow_fails(self):
        with (self.workflows / 'publish-apk.yml').open('a', encoding='utf-8') as f:
            f.write(f'\n      - run: curl -fLO "{STALE_URL}"\n')
        self.assert_red('publish-apk.yml carries a stale sherpa URL: v0.0.1')

    def test_stale_url_in_a_comment_is_ignored(self):
        with (self.workflows / 'publish-apk.yml').open('a', encoding='utf-8') as f:
            f.write(f'\n# {STALE_URL}\n')
        result = self.run_check()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def only_workflow_line(self, line):
        for workflow in self.workflows.iterdir():
            workflow.unlink()
        (self.workflows / 'only.yml').write_text(
            f'jobs:\n  build:\n    steps:\n      - {line}\n', encoding='utf-8')

    def test_real_fetch_commands_count(self):
        for line in ('run: ./scripts/fetch-sherpa-aar.sh',
                     'run: chmod +x gradlew && ./scripts/fetch-sherpa-aar.sh',
                     'run: "bash ./scripts/fetch-sherpa-aar.sh"',
                     'run: |\n          ./scripts/fetch-sherpa-aar.sh'):
            with self.subTest(line):
                self.only_workflow_line(line)
                result = self.run_check()
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)

    def test_text_that_fetches_nothing_fails(self):
        url = STALE_URL.replace('0.0.1', self.version)
        for line in ('run: true',
                     f'run: true # {url}',
                     'run: true # ./scripts/fetch-sherpa-aar.sh',
                     'run: echo "./scripts/fetch-sherpa-aar.sh"'):
            with self.subTest(line):
                self.only_workflow_line(line)
                self.assert_red('no workflow runs ./scripts/fetch-sherpa-aar.sh')


if __name__ == '__main__':
    unittest.main()
