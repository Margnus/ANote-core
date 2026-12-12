"""Build the original Release App for iPad M-1, with optional local development signing."""

import argparse
from datetime import datetime, timezone
from hashlib import sha256 as hash_bytes
import json
from pathlib import Path
import plistlib
import re
import subprocess
from tempfile import TemporaryDirectory

from capture_apple_m1 import read_candidate, sha256

ROOT = Path(__file__).resolve().parents[1]
NAME = 'NoteCorePreview'
BUNDLE = 'dev.notecore.preview'
SOURCE_SCOPE = ('ios-app/NoteCorePreview', 'ios-app/NoteCorePreview.xcodeproj', 'shared-core/src', 'canvas-core/src',
                'build.gradle.kts', 'settings.gradle.kts', 'gradle.properties', 'shared-core/build.gradle.kts',
                'canvas-core/build.gradle.kts', 'gradle/wrapper')


def source_digest():
    listed = subprocess.check_output(['git', 'ls-files', '-z', '--cached', '--others', '--exclude-standard',
                                      '--', *SOURCE_SCOPE], cwd=ROOT)
    names = sorted(set(listed.decode().rstrip('\0').split('\0')))
    payload = ''.join(f'{sha256(ROOT / name)}  {name}\n' for name in names).encode()
    return hash_bytes(payload).hexdigest()


def check_device_binary(binary):
    platform = subprocess.check_output(['xcrun', 'vtool', '-arch', 'arm64', '-show-build', binary], text=True)
    if not re.search(r'(?m)^\s*platform IOS\s*$', platform) or not re.search(r'(?m)^\s*minos 17\.0\s*$', platform):
        raise ValueError('expected an arm64 iPhoneOS binary with deployment target 17.0')
    return sha256(binary)


def candidate_build_number(report):
    inputs = [report[key] for key in ('source_inputs_sha256', 'framework_sha256', 'xcode')]
    digest = hash_bytes(json.dumps(inputs, separators=(',', ':')).encode()).digest()
    major, remainder = divmod(int.from_bytes(digest, 'big') % 90_000_000, 10_000)
    minor, patch = divmod(remainder, 100)
    return f'{major + 1000}.{minor}.{patch}'


def package(output, team_id=None):
    output = output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    report = {'status': 'incomplete', 'configuration': 'Release', 'platform': 'iPhoneOS',
              'signed_ipa_verified': False, 'physical_device_verified': False, 'm1_accepted': False}

    def run(label, *command):
        with (output / (label + '.log')).open('wb') as log:
            subprocess.run(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, check=True)

    try:
        report['source_commit'] = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
        report['source_inputs_sha256'] = source_digest()
        report['xcode'] = subprocess.check_output(['xcodebuild', '-version'], text=True).strip()
        run('framework-build', './gradlew', '--no-daemon', '--console=plain', '-PenableAppleTargets=true',
            ':shared-core:linkReleaseFrameworkIosArm64')
        search = ROOT / 'shared-core/build/bin/iosArm64/releaseFramework'
        framework = search / 'NoteCanvasPrototype.framework/NoteCanvasPrototype'
        # Kotlin/Native emits a static framework. Inspect its member load commands.
        framework_load = subprocess.check_output(['xcrun', 'otool', '-arch', 'arm64', '-l', framework], text=True)
        if set(re.findall(r'(?m)^\s*platform (\S+)\s*$', framework_load)) != {'2'}:
            raise ValueError('expected an arm64 iPhoneOS static framework')
        report['framework_sha256'] = sha256(framework)
        build_number = candidate_build_number(report)
        report['expected_build'] = build_number

        archive = output / (NAME + '.xcarchive')
        signing = (f'DEVELOPMENT_TEAM={team_id}',) if team_id else ('CODE_SIGNING_ALLOWED=NO',)
        run('app-archive', 'xcodebuild', '-project', ROOT / 'ios-app/NoteCorePreview.xcodeproj', '-scheme', NAME,
            '-configuration', 'Release', '-sdk', 'iphoneos', '-destination', 'generic/platform=iOS',
            '-derivedDataPath', output / 'derived', '-archivePath', archive,
            f'FRAMEWORK_SEARCH_PATHS={search}', f'CURRENT_PROJECT_VERSION={build_number}', *signing, 'archive')
        app = archive / f'Products/Applications/{NAME}.app'
        info = plistlib.loads((app / 'Info.plist').read_bytes())
        if (info['CFBundleIdentifier'], info['CFBundleSupportedPlatforms'], info['CFBundleExecutable']) != (
                BUNDLE, ['iPhoneOS'], NAME) or list(app.rglob('*.xctest')):
            raise ValueError('expected the original device App without XCTest bundles')
        if info['CFBundleVersion'] != build_number:
            raise ValueError('archive does not contain its assigned M-1 build number')
        report.update(archive_executable_sha256=check_device_binary(app / NAME),
                      bundle=BUNDLE, build=info['CFBundleVersion'], version=info['CFBundleShortVersionString'])
        if sha256(framework) != report['framework_sha256']:
            raise ValueError('device framework changed while archiving')

        if team_id:
            options = output / 'ExportOptions.plist'
            options.write_bytes(plistlib.dumps({'method': 'debugging', 'destination': 'export', 'teamID': team_id,
                                                'manageAppVersionAndBuildNumber': False}))
            run('ipa-export', 'xcodebuild', '-exportArchive', '-archivePath', archive,
                '-exportOptionsPlist', options, '-exportPath', output / 'export')
            ipa, = (output / 'export').glob('*.ipa')
            _, candidate = read_candidate(ipa)
            if (candidate['build'], candidate['version']) != (build_number, report['version']):
                raise ValueError('IPA export changed the M-1 build number or version')
            with TemporaryDirectory(dir=output) as extracted:
                run('ipa-extract', 'ditto', '-x', '-k', ipa, extracted)
                exported = Path(extracted) / f'Payload/{NAME}.app'
                run('ipa-signature', 'codesign', '--verify', '--deep', '--strict', exported)
                provision = plistlib.loads(subprocess.check_output([
                    'security', 'cms', '-D', '-i', exported / 'embedded.mobileprovision'], stderr=subprocess.PIPE))
                expires = provision['ExpirationDate'].replace(tzinfo=timezone.utc)
                if (provision['TeamIdentifier'] != [team_id] or not provision.get('ProvisionedDevices')
                        or expires <= datetime.now(timezone.utc)):
                    raise ValueError('expected a current development profile with registered devices')
                claims = plistlib.loads(subprocess.check_output([
                    'codesign', '-d', '--entitlements', ':-', exported], stderr=subprocess.PIPE))
                if claims.get('application-identifier') != f'{team_id}.{BUNDLE}' or claims.get('get-task-allow') is not True:
                    raise ValueError('expected signed entitlements for the NoteCore development App')
                if check_device_binary(exported / NAME) != candidate['ipa_executable_sha256']:
                    raise ValueError('exported executable does not match the IPA')
            report.update(status='development-ipa-verified', signed_ipa_verified=True, candidate=candidate,
                          provisioning_expiration=expires.isoformat())
        else:
            report['status'] = 'unsigned-device-archive-verified'
        if source_digest() != report['source_inputs_sha256']:
            raise ValueError('App build inputs changed while preparing the candidate')
    except (OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        report.update(status='incomplete', signed_ipa_verified=False, error=str(error))
        raise
    finally:
        hashes = {path.relative_to(output).as_posix(): sha256(path) for path in sorted(output.glob('*.log'))}
        report['log_sha256'] = hashes
        (output / 'verification.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    return report


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True, help='New archive and evidence directory')
    parser.add_argument('--team-id', help='Existing Apple development team with local signing and provisioning')
    args = parser.parse_args()
    if args.team_id is not None and not re.fullmatch(r'[A-Z0-9]{10}', args.team_id):
        parser.error('--team-id must be a 10-character Apple team identifier')
    print(json.dumps(package(args.output, args.team_id), indent=2))
