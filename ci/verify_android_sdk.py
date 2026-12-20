"""Current Android candidate build and original external-consumer checks on isolated API 26 ART."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

from gradle_download_retry import run_gradle
from sdk_provenance import (
    assert_clean, git_provenance, github_run_metadata, record_final_provenance,
)

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / 'build/android-sdk-ci'
sys.path.insert(0, str(ROOT / 'tools'))
from audit_sdk_api_register import REGISTER as API_REGISTER, audit as audit_api_register
RECOVERY_DIR = 'reports/sdk-artifact-boundary-20261107/android'
VIEW_DIR = 'reports/view-pending-process-20261106'
ANDROID_VIEW_PREPARE_GLOB = f'{VIEW_DIR}/process-checkpoint-*/prepare.ncp'
ANDROID_VIEW_CONFIRMED_GLOB = f'{VIEW_DIR}/process-checkpoint-*/confirmed-final.ncp'
ANDROID_RUNTIME_INPUTS = (
    'gradlew',
    'gradlew.bat',
    'ci/gradle_download_retry.py',
    'ci/sdk_provenance.py',
    'ci/test_sdk_ci_guards.py',
    'ci/test_sdk_api_register.py',
    'ci/test_sdk_android_jvm_surface.py',
    'tools/audit_sdk_api_register.py',
    'tools/audit_android_jvm_surface.py',
    'tools/audit_sdk_type_closure.py',
    API_REGISTER,
    'fixtures/sdk/c1-f9706fde-android-jvm.json',
    'fixtures/sdk/c1-f9706fde-canvas-core-android.aar',
    'fixtures/sdk/c1-f9706fde-shared-core-android.aar',
    'fixtures/sdk/c1-f9706fde-objc-support.json',
    'tools/probes/C1AppleFailureConsumer.swift',
    'tools/verify_android_sdk_candidate.py',
    'tools/verification_hash.py',
    'tools/probes/C1AndroidFailureConsumer.java',
    f'{RECOVERY_DIR}/RecoveryConsumer.kt',
    f'{RECOVERY_DIR}/recovery-consumer.jar',
    'reports/c1-android-failure-channels-20261118.json',
    'reports/c1-sdk-current-20261205/android.json',
    'reports/c1-sdk-pressure-boundary-20261210/verification.json',
    'reports/sdk-maven-metadata-20261110/AppPorts.kt.txt',
    'reports/sdk-maven-metadata-20261110/RenderPort.kt.txt',
)


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def android_view_inputs():
    prepare = sorted(ROOT.glob(ANDROID_VIEW_PREPARE_GLOB))
    return {path for pending in prepare for path in (pending, pending.with_name('confirmed-final.ncp'))}


def inputs():
    paths = set()
    for module in ('canvas-core', 'shared-core'):
        for source in ('commonMain', 'androidMain', 'jvmMain', 'jvmAndAndroidMain'):
            paths.update((ROOT / module / 'src' / source).rglob('*.kt'))
    paths.update(ROOT / name for name in ('build.gradle.kts', 'settings.gradle.kts', 'gradle.properties',
        'canvas-core/build.gradle.kts', 'shared-core/build.gradle.kts',
        'gradle/wrapper/gradle-wrapper.jar', 'gradle/wrapper/gradle-wrapper.properties',
        'ci/verify_android_sdk.py', '.github/workflows/android-sdk.yml'))
    paths.update(ROOT / name for name in ANDROID_RUNTIME_INPUTS)
    paths.update(android_view_inputs())
    return {p.relative_to(ROOT).as_posix(): sha(p) for p in sorted(paths)}


def main():
    assert os.environ.get('GITHUB_ACTIONS') == 'true'
    OUTPUT.mkdir(parents=True, exist_ok=True)
    report = {'status': 'running', 'source_sha256': {}, 'sdk_candidate': True,
              'c1_complete': False, 'physical_device_verified': False, 'production_sdk_frozen': False}
    report.update(github_run_metadata(os.environ))
    try:
        before = inputs()
        report['source_sha256'] = before
        report['api_register'] = audit_api_register(ROOT)
        provenance = git_provenance(ROOT, os.environ.get('GITHUB_SHA'))
        report['git'] = provenance
        report['git']['worktree_clean_before_build'] = not provenance['dirty']
        commit = provenance['head_commit']
        report['commit'] = commit
        assert provenance['head_matches_expected'], (provenance['head_commit'], provenance['expected_commit'])
        assert_clean(provenance, 'before build')
        report['stage'] = 'publish-isolated-candidate'
        run_gradle(['./gradlew', '--no-daemon', '--console=plain', '-PenableAndroidTargets=true',
            '-PsdkCandidate=true', ':canvas-core:publishAllPublicationsToSdkCandidateRepository',
            ':shared-core:publishAllPublicationsToSdkCandidateRepository'], ROOT, OUTPUT / 'build.log', 1200)
        image = Path(os.environ['ANDROID_HOME']) / 'system-images/android-26/default/x86_64'
        assert (image / 'system.img').is_file(), 'API26 image is missing'
        report['stage'] = 'independent-consumers-api26'
        with (OUTPUT / 'verify.log').open('w', encoding='utf-8', newline='\n') as log:
            subprocess.run([sys.executable, str(ROOT / 'tools/verify_android_sdk_candidate.py'),
                '--image', str(image), '--port', '5588', '--output', str(OUTPUT / 'consumer'),
                '--report', str(OUTPUT / 'candidate.json'), '--resolve-build-dependencies'], cwd=ROOT, stdout=log,
                stderr=subprocess.STDOUT, timeout=1200, check=True)
        candidate = json.loads((OUTPUT / 'candidate.json').read_text(encoding='utf-8'))
        assert candidate['status'] == 'passed' and candidate['art']['minimum_api26_verified']
        assert candidate['candidate_source_commit'] == commit and inputs() == before
        published = OUTPUT / 'published'
        published.mkdir()
        for aar, expected in candidate['android_aars_sha256'].items():
            matches = list((ROOT / 'build/sdk-candidate-repository').rglob(aar))
            assert len(matches) == 1 and sha(matches[0]) == expected
            shutil.copyfile(matches[0], published / aar)
        final_provenance = git_provenance(ROOT, os.environ['GITHUB_SHA'])
        report['git_after'] = final_provenance
        assert final_provenance['head_matches_expected'], (
            final_provenance['head_commit'], final_provenance['expected_commit'])
        assert_clean(final_provenance, 'after verification')
        report['git']['worktree_clean_after_verification'] = True
        report.update(status='passed', stage='complete')
    except BaseException as error:
        report.update(status='failed', error=repr(error))
        raise
    finally:
        record_final_provenance(report, ROOT, os.environ.get('GITHUB_SHA'), git_provenance)
        report['artifact_sha256'] = {p.relative_to(OUTPUT).as_posix(): sha(p) for p in OUTPUT.rglob('*')
                                    if p.is_file() and p != OUTPUT / 'report.json'}
        with (OUTPUT / 'report.json').open('w', encoding='utf-8', newline='\n') as stream:
            stream.write(json.dumps(report, indent=2) + '\n')


if __name__ == '__main__':
    main()
