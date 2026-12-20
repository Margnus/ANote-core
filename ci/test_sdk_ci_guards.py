"""Guards for SDK CI source closure and Git worktree provenance."""
from contextlib import ExitStack
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
CI = Path(__file__).resolve().parent
sys.path.insert(0, str(CI))

import verify_android_sdk as android_sdk
import verify_apple_sdk as apple_sdk
from sdk_provenance import assert_clean, git_provenance
from verify_android_sdk import (
    ANDROID_VIEW_CONFIRMED_GLOB, ANDROID_VIEW_PREPARE_GLOB,
    android_view_inputs, inputs as android_inputs,
)
from verify_apple_sdk import (
    APPLE_FIXTURE_INPUTS, APPLE_WORKFLOW_CONTEXT_INPUTS, inputs as apple_inputs,
)

# Independently list files omitted by the original wiring. Iterating only the
# wrapper's own constants would not detect that those constants were incomplete.
CRITICAL_ANDROID_INPUTS = (
    'gradlew.bat',
    'ci/test_sdk_api_register.py',
    'ci/test_sdk_android_jvm_surface.py',
    'tools/audit_sdk_api_register.py',
    'tools/audit_android_jvm_surface.py',
    'fixtures/sdk/c1-preview-api-register.json',
    'fixtures/sdk/c1-f9706fde-android-jvm.json',
    'fixtures/sdk/c1-f9706fde-canvas-core-android.aar',
    'fixtures/sdk/c1-f9706fde-shared-core-android.aar',
    'tools/verify_android_sdk_candidate.py',
    'tools/verification_hash.py',
    'tools/probes/C1AndroidFailureConsumer.java',
    'reports/sdk-artifact-boundary-20261107/android/RecoveryConsumer.kt',
    'reports/sdk-artifact-boundary-20261107/android/recovery-consumer.jar',
    'reports/c1-android-failure-channels-20261118.json',
    'reports/c1-sdk-current-20261205/android.json',
    'reports/c1-sdk-pressure-boundary-20261210/verification.json',
    'reports/sdk-maven-metadata-20261110/AppPorts.kt.txt',
    'reports/sdk-maven-metadata-20261110/RenderPort.kt.txt',
)
CRITICAL_APPLE_INPUTS = (
    'ci/gradle_download_retry.py',
    'ci/test_gradle_download_retry.py',
    'ci/sdk_provenance.py',
    'ci/test_sdk_ci_guards.py',
    'ci/test_sdk_api_register.py',
    'tools/audit_sdk_api_register.py',
    'fixtures/sdk/c1-preview-api-register.json',
    'tools/verify_c1_apple_failure_channels.py',
    'tools/audit_sdk_type_closure.py',
    'tools/audit_public_boundary.py',
    'tools/probes/C1AppleFailureConsumer.swift',
    'fixtures/sdk/c1-f9706fde-objc-support.json',
    'reports/c1-pinned-sdk-20261117.json',
)


def workflow_patterns(name):
    text = (ROOT / '.github/workflows' / name).read_text(encoding='utf-8')
    return re.findall(r"^\s*-\s+'([^']+)'\s*$", text, flags=re.M)


def workflow_glob_regex(pattern):
    """GitHub-like glob: * stays in one path segment, ** crosses segments."""
    parts = []
    index = 0
    while index < len(pattern):
        if pattern.startswith('**/', index):
            parts.append(r'(?:.*/)?')
            index += 3
        elif pattern.startswith('**', index):
            parts.append('.*')
            index += 2
        elif pattern[index] == '*':
            parts.append('[^/]*')
            index += 1
        elif pattern[index] == '?':
            parts.append('[^/]')
            index += 1
        else:
            parts.append(re.escape(pattern[index]))
            index += 1
    return re.compile(''.join(parts))


def covered(relative, patterns):
    return any(workflow_glob_regex(pattern).fullmatch(relative) for pattern in patterns)


class SdkInputClosureTest(unittest.TestCase):
    def test_workflow_glob_star_does_not_cross_path_segments(self):
        self.assertTrue(covered('ci/test_example.py', ['ci/test_*.py']))
        self.assertFalse(covered('ci/nested/test_example.py', ['ci/test_*.py']))
        self.assertTrue(covered('a/b/c.kt', ['a/**']))
        self.assertTrue(covered('a/c.kt', ['a/**/c.kt']))
        self.assertTrue(covered('a/b/c.kt', ['a/**/c.kt']))

    def test_android_runtime_inputs_are_hashed_and_trigger_workflow(self):
        source_inputs = android_inputs()
        patterns = workflow_patterns('android-sdk.yml')
        for relative in CRITICAL_ANDROID_INPUTS:
            self.assertIn(relative, source_inputs)
            self.assertTrue(covered(relative, patterns), relative)

    def test_windows_wrapper_blob_is_normalized_for_crlf_checkout(self):
        # A CRLF blob with text eol=crlf looks clean only until Git rehashes
        # it; the cleaned LF content then makes every line appear modified.
        blob = subprocess.check_output(['git', 'show', ':gradlew.bat'], cwd=ROOT)
        self.assertNotIn(b'\r', blob)
        working = (ROOT / 'gradlew.bat').read_bytes()
        self.assertIn(b'\r\n', working)

    def test_every_android_hashed_input_triggers_its_workflow(self):
        patterns = workflow_patterns('android-sdk.yml')
        missing = [relative for relative in android_inputs() if not covered(relative, patterns)]
        self.assertEqual(missing, [])

    def test_gradlew_batch_index_is_normalized_to_lf(self):
        # eol=crlf applies on checkout; the indexed blob must use LF or Git
        # reports the unchanged batch wrapper as modified after re-hashing it.
        raw = subprocess.check_output(['git', 'show', ':gradlew.bat'], cwd=ROOT)
        self.assertNotIn(b'\r\n', raw)
        self.assertIn(b'\n', raw)

    def test_android_view_fixture_glob_matches_consumer_discovery(self):
        source_inputs = android_inputs()
        patterns = workflow_patterns('android-sdk.yml')
        self.assertIn(ANDROID_VIEW_PREPARE_GLOB, patterns)
        self.assertIn(ANDROID_VIEW_CONFIRMED_GLOB, patterns)
        fixtures = android_view_inputs()
        self.assertTrue(fixtures)
        for path in fixtures:
            relative = path.relative_to(ROOT).as_posix()
            self.assertIn(relative, source_inputs)
            self.assertTrue(covered(relative, patterns), relative)

    def test_android_source_sets_match_workflow_triggers(self):
        patterns = workflow_patterns('android-sdk.yml')
        for module in ('canvas-core', 'shared-core'):
            for source in ('commonMain', 'androidMain', 'jvmMain', 'jvmAndAndroidMain'):
                relative = f'{module}/src/{source}/**'
                self.assertTrue(covered(relative, patterns), relative)

    def test_ios17_discovers_every_ci_test_for_push_paths(self):
        patterns = workflow_patterns('ios17.yml')
        for path in CI.glob('test_*.py'):
            relative = path.relative_to(ROOT).as_posix()
            self.assertTrue(covered(relative, patterns), relative)

    def test_apple_runtime_inputs_are_hashed_and_trigger_both_workflows(self):
        source_inputs = apple_inputs()
        required = (*CRITICAL_APPLE_INPUTS, *APPLE_FIXTURE_INPUTS)
        apple_patterns = workflow_patterns('apple-sdk.yml')
        ios17_patterns = workflow_patterns('ios17.yml')
        for relative in required:
            self.assertIn(relative, source_inputs)
            self.assertTrue(covered(relative, apple_patterns), f'apple-sdk: {relative}')
            self.assertTrue(covered(relative, ios17_patterns), f'ios17: {relative}')

    def test_every_apple_hash_is_explained_by_a_workflow(self):
        source_inputs = apple_inputs()
        apple_patterns = workflow_patterns('apple-sdk.yml')
        missing_apple = [relative for relative in source_inputs
                         if not covered(relative, apple_patterns)]
        self.assertEqual(missing_apple, [])

        ios17_patterns = workflow_patterns('ios17.yml')
        # The apple-sdk workflow file is run context for apple-sdk.yml, not an
        # input executed by the shared wrapper when invoked from ios17.yml.
        runtime_inputs = set(source_inputs) - set(APPLE_WORKFLOW_CONTEXT_INPUTS)
        missing_ios17 = [relative for relative in runtime_inputs
                         if not covered(relative, ios17_patterns)]
        self.assertEqual(missing_ios17, [])


class GitProvenanceTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix='sdk-provenance-')
        self.repo = Path(self.temporary.name)
        subprocess.run(['git', 'init', '-q'], cwd=self.repo, check=True)
        (self.repo / 'tracked.txt').write_text('initial\n', encoding='utf-8')
        subprocess.run(['git', 'add', 'tracked.txt'], cwd=self.repo, check=True)
        subprocess.run([
            'git', '-c', 'user.name=SDK Test', '-c', 'user.email=sdk-test@example.invalid',
            'commit', '-qm', 'initial',
        ], cwd=self.repo, check=True)
        self.head = subprocess.check_output(
            ['git', 'rev-parse', 'HEAD'], cwd=self.repo, text=True).strip()

    def tearDown(self):
        self.temporary.cleanup()

    def test_clean_tree_and_matching_commit(self):
        result = git_provenance(self.repo, self.head)
        self.assertFalse(result['dirty'])
        self.assertTrue(result['head_matches_expected'])
        self.assertEqual(result['status_porcelain'], [])
        assert_clean(result, 'test')

    def test_tracked_modification_is_rejected(self):
        (self.repo / 'tracked.txt').write_text('changed\n', encoding='utf-8')
        result = git_provenance(self.repo, self.head)
        self.assertTrue(result['dirty'])
        self.assertIn(' M tracked.txt', result['status_porcelain'])
        with self.assertRaisesRegex(AssertionError, 'clean Git worktree'):
            assert_clean(result, 'test')

    def test_untracked_file_is_rejected(self):
        (self.repo / 'untracked.txt').write_text('new\n', encoding='utf-8')
        result = git_provenance(self.repo, self.head)
        self.assertTrue(result['dirty'])
        self.assertIn('?? untracked.txt', result['status_porcelain'])
        with self.assertRaises(AssertionError):
            assert_clean(result, 'test')

    def test_expected_commit_mismatch_is_recorded(self):
        result = git_provenance(self.repo, '0' * 40)
        self.assertFalse(result['head_matches_expected'])
        self.assertFalse(result['dirty'])


class WrapperProvenanceTest(unittest.TestCase):
    def run_wrapper(self, module, provenance=None, inputs_error=None, git_error=None,
                    api_register_error=None, expected=AssertionError):
        if provenance is None:
            provenance = {
                'head_commit': 'actual', 'expected_commit': 'expected', 'head_matches_expected': True,
                'dirty': False, 'status_porcelain': [], 'tracked_diff_sha256': 'empty',
            }
        with tempfile.TemporaryDirectory(prefix='sdk-wrapper-') as directory:
            environment = {
                'GITHUB_ACTIONS': 'true',
                'GITHUB_SHA': 'expected',
                'GITHUB_RUN_ID': '123',
                'GITHUB_RUN_ATTEMPT': '2',
                'GITHUB_REPOSITORY': 'example/repo',
            }
            with ExitStack() as stack:
                stack.enter_context(patch.dict(os.environ, environment, clear=False))
                stack.enter_context(patch.object(module, 'OUTPUT', Path(directory)))
                if git_error is not None:
                    stack.enter_context(patch.object(module, 'git_provenance', side_effect=git_error))
                else:
                    stack.enter_context(patch.object(module, 'git_provenance', return_value=provenance))
                if inputs_error is not None:
                    stack.enter_context(patch.object(module, 'inputs', side_effect=inputs_error))
                if api_register_error is not None:
                    stack.enter_context(patch.object(
                        module, 'audit_api_register', side_effect=api_register_error))
                gradle = stack.enter_context(patch.object(module, 'run_gradle'))
                if module is apple_sdk:
                    stack.enter_context(patch.object(module.platform, 'system', return_value='Darwin'))
                    stack.enter_context(patch.object(module.platform, 'machine', return_value='arm64'))
                with self.assertRaises(expected):
                    module.main()
                gradle.assert_not_called()
            report = json.loads((Path(directory) / 'report.json').read_text(encoding='utf-8'))
            self.assertEqual(report['status'], 'failed')
            self.assertEqual(report['run_id'], '123')
            self.assertEqual(report['run_attempt'], '2')
            self.assertIn('/actions/runs/123/attempts/2', report['run_url'])
            return report

    def test_dirty_tree_blocks_before_gradle(self):
        provenance = {
            'head_commit': 'actual', 'expected_commit': 'expected', 'head_matches_expected': True,
            'dirty': True, 'status_porcelain': [' M source.kt'], 'tracked_diff_sha256': 'abc',
        }
        for module in (android_sdk, apple_sdk):
            with self.subTest(module=module.__name__):
                report = self.run_wrapper(module, provenance)
                self.assertEqual(report['git']['head_commit'], 'actual')
                self.assertEqual(report['git_after']['head_commit'], 'actual')

    def test_commit_mismatch_blocks_before_gradle(self):
        provenance = {
            'head_commit': 'actual', 'expected_commit': 'expected', 'head_matches_expected': False,
            'dirty': False, 'status_porcelain': [], 'tracked_diff_sha256': 'empty',
        }
        for module in (android_sdk, apple_sdk):
            with self.subTest(module=module.__name__):
                report = self.run_wrapper(module, provenance)
                self.assertFalse(report['git']['head_matches_expected'])
                self.assertFalse(report['git_after']['head_matches_expected'])

    def test_api_register_failure_blocks_before_gradle(self):
        for module in (android_sdk, apple_sdk):
            with self.subTest(module=module.__name__):
                report = self.run_wrapper(
                    module, api_register_error=AssertionError('import drift'))
                self.assertIn('import drift', report['error'])
                self.assertNotIn('api_register', report)

    def test_input_failure_still_writes_failed_report(self):
        for module in (android_sdk, apple_sdk):
            with self.subTest(module=module.__name__):
                report = self.run_wrapper(
                    module, inputs_error=FileNotFoundError('missing fixture'),
                    expected=FileNotFoundError)
                self.assertEqual(report['source_sha256'], {})
                self.assertIn('missing fixture', report['error'])
                self.assertFalse(report['git_after']['dirty'])

    def test_git_failure_preserves_original_error_and_writes_report(self):
        for module in (android_sdk, apple_sdk):
            with self.subTest(module=module.__name__):
                report = self.run_wrapper(
                    module, git_error=RuntimeError('git unavailable'), expected=RuntimeError)
                self.assertIn('git unavailable', report['error'])
                self.assertIn('git unavailable', report['git_after_error'])


if __name__ == '__main__':
    unittest.main()
