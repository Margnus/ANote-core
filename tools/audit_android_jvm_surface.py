#!/usr/bin/env python3
"""Reproducible historical javap-surface comparison for Android SDK review.

This observes public/protected JVM declarations and descriptors. It is not a
Kotlin-metadata, generics, annotation, semantic or full binary-ABI allowlist.
"""

import argparse
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_BASELINE = 'fixtures/sdk/c1-f9706fde-android-jvm.json'
MODULES = ('canvas-core-android', 'shared-core-android')
SCHEMA = 'c1-android-jvm-history-1'


class AuditError(AssertionError):
    """A fail-closed input, extraction or accounting error."""


def require(condition, message):
    # Explicit raises remain active under python -O.
    if not condition:
        raise AuditError(message)


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def safe_input(root, relative):
    raw = str(relative)
    portable = raw.replace('\\', '/')
    path = PurePosixPath(portable)
    require(not path.is_absolute() and '..' not in path.parts
            and re.match(r'^[A-Za-z]:', portable) is None,
            ('Unsafe artifact path', relative))
    return root / path


def executable(home, name):
    suffix = '.exe' if os.name == 'nt' else ''
    return home / 'bin' / (name + suffix)


def find_javap():
    java_home = os.environ.get('JAVA_HOME')
    if java_home:
        candidate = executable(Path(java_home), 'javap')
        if candidate.is_file():
            return candidate
    located = shutil.which('javap')
    require(bool(located), 'Set JAVA_HOME to JDK 17 or put javap on PATH')
    return Path(located)


def require_jdk17(javap):
    result = subprocess.run(
        [str(javap), '-J-Duser.language=en', '-version'],
        capture_output=True, text=True, encoding='utf-8', errors='strict', timeout=30)
    require(result.returncode == 0, (
        'javap -version failed', result.returncode, result.stdout, result.stderr))
    version = (result.stdout or result.stderr).strip().splitlines()[0].strip()
    match = re.search(r'(?<![\d.])(\d+)(?:\.(\d+))?', version)
    require(match is not None, ('Unrecognized javap version', version))
    major = int(match.group(1))
    if major == 1 and match.group(2):
        major = int(match.group(2))
    require(major == 17, ('The pinned surface format requires JDK 17', version))
    return version


def parse_javap_type_data(raw, expected_classes=None):
    """Return observed public/protected surfaces and every type declaration."""
    surface = {}
    inventory = {}
    blocks = re.findall(
        r'^([^\n]+) \{\n(.*?)^\}', raw, flags=re.MULTILINE | re.DOTALL)
    for declaration, members in blocks:
        match = re.search(r'\b(?:class|interface|enum|record) ([\w.$]+)', declaration)
        require(match is not None, ('Unrecognized javap type declaration', declaration))
        name = match.group(1)
        require(name not in inventory, ('Duplicate javap type', name))
        inventory[name] = declaration
        if not declaration.startswith(('public ', 'protected ')):
            continue
        lines = [line.strip() for line in members.splitlines() if line.strip()]
        require(len(lines) % 2 == 0, ('Missing descriptor pair', name, lines[:8]))
        require(all(lines[index].startswith(('public ', 'protected '))
                    and lines[index + 1].startswith('descriptor: ')
                    for index in range(0, len(lines), 2)),
                (name, lines[:8]))
        surface[name] = {
            'declaration': declaration,
            'members': sorted(
                f'{lines[index]} {lines[index + 1]}' for index in range(0, len(lines), 2)),
        }
    if expected_classes is not None:
        expected = set(expected_classes)
        require(set(inventory) == expected, (
            'javap type coverage differs from classes.jar',
            sorted(expected - set(inventory)), sorted(set(inventory) - expected)))
        require(len(blocks) == len(expected), (
            'Duplicate or unparsed javap type blocks', len(blocks), len(expected)))
    require(bool(surface), 'No public/protected javap types observed')
    return surface, inventory


def parse_javap(raw, expected_classes=None):
    return parse_javap_type_data(raw, expected_classes)[0]


def surface_digest(surface):
    return hashlib.sha256(
        json.dumps(surface, sort_keys=True).encode('utf-8')).hexdigest()


def surface_from_aar(aar, javap, scratch):
    with zipfile.ZipFile(aar) as archive:
        classes_bytes = archive.read('classes.jar')
    with zipfile.ZipFile(io.BytesIO(classes_bytes)) as jar:
        classes = sorted(
            name.removesuffix('.class').replace('/', '.')
            for name in jar.namelist()
            if name.endswith('.class') and not name.startswith('META-INF/'))
    require(bool(classes), ('AAR contains no JVM classes', aar))

    jar_path = scratch / 'classes.jar'
    jar_path.write_bytes(classes_bytes)
    result = subprocess.run(
        [str(javap), '-J-Duser.language=en', '-J-Dfile.encoding=UTF-8',
         '-J-Dsun.stdout.encoding=UTF-8', '-J-Dsun.stderr.encoding=UTF-8',
         '-protected', '-s', '-constants', '-classpath', str(jar_path), *classes],
        capture_output=True, text=True, encoding='utf-8', errors='strict', timeout=180)
    require(result.returncode == 0, (
        'javap failed', aar, result.returncode, result.stdout[-4000:], result.stderr[-4000:]))
    surface, inventory = parse_javap_type_data(result.stdout, classes)
    return surface, len(classes), inventory


def member_identity(member):
    """Pair same-JVM-key declarations without counting final/throws/value edits as delete+add."""
    declaration, separator, descriptor = member.partition(' descriptor: ')
    require(separator, ('Missing member descriptor', member))
    if '(' in declaration:
        before_name = declaration.split('(', 1)[0].strip()
    else:
        has_constant_value = ' = ' in declaration
        before_name = declaration.split(' = ', 1)[0].strip()
        if not has_constant_value:
            require(before_name.endswith(';'), ('Unrecognized field declaration', member))
            before_name = before_name[:-1].rstrip()
    parts = before_name.split()
    require(bool(parts), ('Missing member name', member))
    return f'{parts[-1]} descriptor: {descriptor}'


def compare_members(before_members, after_members):
    before = {}
    after = {}
    for member in before_members:
        key = member_identity(member)
        require(key not in before, ('Duplicate baseline member key', key))
        before[key] = member
    for member in after_members:
        key = member_identity(member)
        require(key not in after, ('Duplicate current member key', key))
        after[key] = member
    changed = [
        {'key': key, 'before': before[key], 'after': after[key]}
        for key in sorted(before.keys() & after.keys())
        if before[key] != after[key]
    ]
    return {
        'removed': sorted(before[key] for key in before.keys() - after.keys()),
        'added': sorted(after[key] for key in after.keys() - before.keys()),
        'changed': changed,
    }


def compare_surfaces(baseline, current, baseline_inventory=None, current_inventory=None):
    if baseline_inventory is None:
        baseline_inventory = {name: entry['declaration'] for name, entry in baseline.items()}
    if current_inventory is None:
        current_inventory = {name: entry['declaration'] for name, entry in current.items()}
    changed = {}
    for name in sorted(baseline.keys() & current.keys()):
        before, after = baseline[name], current[name]
        delta = compare_members(before['members'], after['members'])
        if before['declaration'] != after['declaration']:
            delta['declaration'] = [before['declaration'], after['declaration']]
        if any(delta.values()):
            changed[name] = delta

    removed_types = sorted(baseline.keys() - current.keys())
    added_types = sorted(current.keys() - baseline.keys())
    visibility_changes = {}
    for name in sorted(baseline_inventory.keys() & current_inventory.keys()):
        was_observed = name in baseline
        is_observed = name in current
        if was_observed != is_observed:
            visibility_changes[name] = {
                'observed_before': was_observed,
                'observed_after': is_observed,
                'before': baseline_inventory[name],
                'after': current_inventory[name],
            }
    return {
        'removed_types': removed_types,
        'added_types': added_types,
        'removed_classes': sorted(baseline_inventory.keys() - current_inventory.keys()),
        'added_classes': sorted(current_inventory.keys() - baseline_inventory.keys()),
        'visibility_changed_types': visibility_changes,
        'changed_types': changed,
        'removed_type_details': {name: baseline[name] for name in removed_types},
        'added_type_details': {name: current[name] for name in added_types},
    }


def summarize_member_changes(baseline, current, delta):
    existing_removed = sum(len(change['removed']) for change in delta['changed_types'].values())
    existing_added = sum(len(change['added']) for change in delta['changed_types'].values())
    existing_changed = sum(len(change['changed']) for change in delta['changed_types'].values())
    removed_with_types = sum(len(baseline[name]['members']) for name in delta['removed_types'])
    added_with_types = sum(len(current[name]['members']) for name in delta['added_types'])
    removed_total = existing_removed + removed_with_types
    added_total = existing_added + added_with_types
    return {
        'removed_members_in_existing_types': existing_removed,
        'added_members_in_existing_types': existing_added,
        'changed_member_declarations_in_existing_types': existing_changed,
        'removed_members_in_removed_observed_types': removed_with_types,
        'added_members_in_added_observed_types': added_with_types,
        'removed_members': removed_total,
        'added_members': added_total,
        'changed_members': existing_changed,
    }


def surface_counts(surface, class_count):
    return {
        'jar_classes': class_count,
        'observed_types': len(surface),
        'observed_members': sum(len(entry['members']) for entry in surface.values()),
        'surface_sha256': surface_digest(surface),
    }


def load_baseline(root=ROOT, baseline_relative=DEFAULT_BASELINE):
    path = safe_input(root, baseline_relative)
    descriptor = json.loads(path.read_text(encoding='utf-8'))
    require(descriptor['schema'] == SCHEMA, 'Unknown Android JVM baseline schema')
    require(descriptor['status'] == 'historical-review-only',
            'Baseline policy changed unexpectedly')
    require(descriptor['production_api_frozen'] is False,
            'Historical review cannot freeze production API')
    require(descriptor['c1_gate_complete'] is False,
            'JVM comparison cannot close C1-3')
    require(re.fullmatch(r'[0-9a-f]{40}', descriptor['candidate_source_commit']) is not None,
            'Baseline must pin a full source commit')
    require(tuple(descriptor['modules']) == MODULES,
            'Expected exactly the two SDK modules')
    return path, descriptor


def verify_pinned_baseline(root=ROOT, baseline_relative=DEFAULT_BASELINE, javap=None):
    descriptor_path, descriptor = load_baseline(root, baseline_relative)
    pinned_aars = {}
    for module in MODULES:
        expected = descriptor['modules'][module]
        aar = safe_input(root, expected['path'])
        require(aar.is_file(), ('Missing pinned baseline AAR', aar))
        actual_sha256 = sha256(aar)
        require(actual_sha256 == expected['sha256'], (
            'Pinned baseline AAR hash mismatch', module, actual_sha256, expected['sha256']))
        pinned_aars[module] = (aar, actual_sha256)

    javap = Path(javap) if javap is not None else find_javap()
    javap_version = require_jdk17(javap)
    observed = {}
    inventories = {}
    artifacts = {}
    evidence = {}
    for key in ('source_evidence', 'comparison_evidence'):
        if key in descriptor:
            evidence_path = safe_input(root, descriptor[key])
            require(evidence_path.is_file(), ('Missing historical evidence', key, evidence_path))
            evidence[key] = {'path': descriptor[key], 'sha256': sha256(evidence_path)}
    with tempfile.TemporaryDirectory(prefix='notecore-jvm-baseline-') as temporary:
        scratch = Path(temporary)
        for module in MODULES:
            expected = descriptor['modules'][module]
            aar, actual_sha256 = pinned_aars[module]
            surface, class_count, inventory = surface_from_aar(aar, javap, scratch)
            counts = surface_counts(surface, class_count)
            for key in ('jar_classes', 'observed_types', 'observed_members', 'surface_sha256'):
                require(counts[key] == expected[key], (
                    'Pinned baseline surface mismatch', module, key, counts[key], expected[key]))
            observed[module] = surface
            inventories[module] = inventory
            artifacts[module] = {
                'path': expected['path'],
                'sha256': actual_sha256,
                **counts,
            }
    result = {
        'schema': SCHEMA,
        'status': 'passed',
        'mode': 'baseline-verification',
        'baseline_descriptor': descriptor_path.relative_to(root).as_posix(),
        'candidate_source_commit': descriptor['candidate_source_commit'],
        'javap': {'major': 17, 'version': javap_version},
        'historical_evidence': evidence,
        'artifacts': artifacts,
        'production_api_frozen': False,
        'c1_gate_complete': False,
        'scope': descriptor['scope'],
    }
    return result, observed, inventories


def compare_with_baseline(current_aars, root=ROOT, baseline_relative=DEFAULT_BASELINE,
                          javap=None, current_source_commit=None):
    require(set(current_aars) == set(MODULES),
            'Current AAR set differs from the two SDK modules')
    if current_source_commit is not None:
        require(re.fullmatch(r'[0-9a-f]{40}', current_source_commit) is not None,
                'Current source commit must be a full lowercase commit hash')
    javap = Path(javap) if javap is not None else find_javap()
    baseline, old_surfaces, old_inventories = verify_pinned_baseline(
        root, baseline_relative, javap)
    modules = {}
    current_artifacts = {}
    with tempfile.TemporaryDirectory(prefix='notecore-jvm-current-') as temporary:
        scratch = Path(temporary)
        for module in MODULES:
            aar = Path(current_aars[module]).resolve()
            require(aar.is_file(), ('Missing current AAR', module, aar))
            surface, class_count, inventory = surface_from_aar(aar, javap, scratch)
            current_counts = surface_counts(surface, class_count)
            baseline_counts = {
                key: baseline['artifacts'][module][key]
                for key in ('jar_classes', 'observed_types', 'observed_members', 'surface_sha256')
            }
            delta = compare_surfaces(old_surfaces[module], surface,
                                    old_inventories[module], inventory)
            member_counts = summarize_member_changes(old_surfaces[module], surface, delta)
            net_members = current_counts['observed_members'] - baseline_counts['observed_members']
            require(net_members == member_counts['added_members'] - member_counts['removed_members'],
                    ('Observed member accounting does not reconcile', module, net_members,
                     member_counts))
            modules[module] = {
                **baseline_counts,
                'current_jar_classes': class_count,
                'current_observed_types': current_counts['observed_types'],
                'current_observed_members': current_counts['observed_members'],
                'current_surface_sha256': current_counts['surface_sha256'],
                **delta,
                **member_counts,
                'net_observed_member_delta': net_members,
                'member_count_reconciled': True,
            }
            try:
                artifact_relative = aar.relative_to(root).as_posix()
            except ValueError:
                artifact_relative = str(aar)
            current_artifacts[module] = {
                'path': artifact_relative,
                'sha256': sha256(aar),
                **current_counts,
            }

    totals = {
        'removed_types': sum(len(item['removed_types']) for item in modules.values()),
        'added_types': sum(len(item['added_types']) for item in modules.values()),
        'removed_classes': sum(len(item['removed_classes']) for item in modules.values()),
        'added_classes': sum(len(item['added_classes']) for item in modules.values()),
        'visibility_changed_types': sum(
            len(item['visibility_changed_types']) for item in modules.values()),
        'changed_types': sum(len(item['changed_types']) for item in modules.values()),
        'removed_members': sum(item['removed_members'] for item in modules.values()),
        'added_members': sum(item['added_members'] for item in modules.values()),
        'changed_members': sum(item['changed_members'] for item in modules.values()),
        'removed_members_in_existing_types': sum(
            item['removed_members_in_existing_types'] for item in modules.values()),
        'added_members_in_existing_types': sum(
            item['added_members_in_existing_types'] for item in modules.values()),
        'removed_members_in_removed_observed_types': sum(
            item['removed_members_in_removed_observed_types'] for item in modules.values()),
        'added_members_in_added_observed_types': sum(
            item['added_members_in_added_observed_types'] for item in modules.values()),
        'net_observed_member_delta': sum(
            item['net_observed_member_delta'] for item in modules.values()),
    }
    return {
        'schema': SCHEMA,
        'status': 'passed',
        'mode': 'historical-comparison',
        'baseline_descriptor': baseline['baseline_descriptor'],
        'baseline_source_commit': baseline['candidate_source_commit'],
        'current_source_commit': current_source_commit,
        'javap': baseline['javap'],
        'historical_evidence': baseline['historical_evidence'],
        'baseline_artifacts': baseline['artifacts'],
        'current_artifacts': current_artifacts,
        'modules': modules,
        'totals': totals,
        'compatibility_verdict': 'not-assessed',
        'owner_approved_policy': False,
        'production_api_frozen': False,
        'c1_gate_complete': False,
        'provenance_scope': (
            'AAR SHA-256 values bind the observed artifacts. current_source_commit is a '
            'supplied source label (HEAD in the candidate wrapper), not proof that an '
            'uncommitted/dirty build produced those AARs; '
            'use the candidate Android input manifest and clean CI provenance for that chain.'
        ),
        'scope': (
            'Pinned-AAR hash, JDK 17 and javap extraction checks passed; deltas are observations '
            'for review. Added/removed observed types include their full member records, and '
            'same-JVM-key declaration edits are separated from member add/remove. This tool '
            'does not declare source/binary compatibility, reject removals, cover Kotlin '
            'metadata/generics/annotations/full ABI, or close C1-3.'
        ),
    }


def repository_aars(repository, version='0.0.0-c1'):
    repository = Path(repository)
    result = {}
    for module in MODULES:
        artifact = repository / module / version / f'{module}-{version}.aar'
        require(artifact.is_file(), ('Missing SDK candidate AAR', artifact))
        result[module] = artifact
    return result


def write_json_atomic(path, result):
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(f'.{path.name}.{os.getpid()}.tmp')
    try:
        with temporary.open('w', encoding='utf-8', newline='\n') as stream:
            json.dump(result, stream, ensure_ascii=False, indent=2)
            stream.write('\n')
        os.replace(temporary, path)
    finally:
        if temporary.exists():
            temporary.unlink()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--baseline', default=DEFAULT_BASELINE)
    parser.add_argument('--javap', type=Path)
    parser.add_argument('--current-repository', type=Path,
                        help='Path containing <module>/<version>/<module>-<version>.aar')
    parser.add_argument('--current-aar', action='append', default=[],
                        help='Explicit current AAR as module=path; repeat for both modules')
    parser.add_argument('--source-commit', help='Optional current source commit for the receipt')
    parser.add_argument('--baseline-only', action='store_true',
                        help='Only verify pinned AAR hashes and recorded surface counts')
    parser.add_argument('--output', type=Path, help='Optional JSON receipt path')
    args = parser.parse_args()

    root = ROOT
    current = None
    output = None
    if args.output:
        output = args.output.resolve()
        baseline_path, descriptor = load_baseline(root, args.baseline)
        protected = {baseline_path.resolve()}
        protected.update(safe_input(root, entry['path']).resolve()
                         for entry in descriptor['modules'].values())
        protected.update(safe_input(root, descriptor[key]).resolve()
                         for key in ('source_evidence', 'comparison_evidence') if key in descriptor)
        for item in args.current_aar:
            _, separator, path = item.partition('=')
            if separator and path:
                protected.add(Path(path).resolve())
        require(output not in protected, '--output must not overwrite baseline evidence or current AARs')
        require(output.suffix == '.json', '--output must be a .json receipt path')
        output.parent.mkdir(parents=True, exist_ok=True)
        if output.exists():
            # Once fixed input protection checks pass, an input-discovery failure must not
            # leave an earlier passed receipt looking current.
            output.unlink()

    if not args.baseline_only:
        current = {}
        if args.current_repository:
            current.update(repository_aars(args.current_repository))
        for item in args.current_aar:
            module, separator, path = item.partition('=')
            require(separator and module in MODULES and path,
                    ('Expected --current-aar module=path', item))
            require(module not in current, ('Duplicate current AAR', module))
            current[module] = Path(path).resolve()
        require(set(current) == set(MODULES),
                'Supply both current AARs, --current-repository, or --baseline-only')

    if args.baseline_only:
        result, _, _ = verify_pinned_baseline(root, args.baseline, args.javap)
    else:
        result = compare_with_baseline(
            current, root, args.baseline, args.javap, args.source_commit)

    if output is not None:
        write_json_atomic(output, result)
    summary = result.get('totals', {'mode': result['mode']})
    print(json.dumps({'status': result['status'], 'mode': result['mode'], **summary},
                     ensure_ascii=False))


if __name__ == '__main__':
    main()
