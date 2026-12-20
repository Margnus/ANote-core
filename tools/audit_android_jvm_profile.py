#!/usr/bin/env python3
"""Fail-closed current-candidate JVM member refs for Android SDK consumers.

This deliberately records only direct dev.notecore references found in the
independent consumers' bytecode. It is not a full API dump, Kotlin metadata
check or nullability check. Optional historical mode compares this same narrow
registered closure against the 2026-11-07 artifacts; it is still not a full
cross-version binary compatibility baseline or an approval of a support level.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

from audit_sdk_api_register import REGISTER as API_REGISTER

if sys.flags.optimize:
    raise RuntimeError('audit_android_jvm_profile requires non-optimized Python; do not use -O or PYTHONOPTIMIZE')

ROOT = Path(__file__).resolve().parents[1]
PROFILE = 'fixtures/sdk/c1-android-jvm-member-profile.json'
SCHEMA = 'c1-android-jvm-consumer-profile-1'
HISTORICAL_MANIFEST = 'reports/sdk-artifact-boundary-20261107/android/artifacts.json'
HISTORICAL_DIFFERENCE_STATUSES = (
    'absent_from_historical_public_closure',
    'throws_presence_only',
    'throws_exception_list_changed',
    'other_declaration_changed',
)
ANDROID_PROBE_CONTRACT = (
    {
        'id': 'android-java-current',
        'consumer_id': 'android-java-failure-api26',
        'origin': 'compiled-current-source',
        'path': 'tools/probes/C1AndroidFailureConsumer.java',
        'class_names': ['dev.notecore.probes.C1AndroidFailureConsumer'],
        'class_sha256': {
            'dev.notecore.probes.C1AndroidFailureConsumer':
                'dccab5aea5f0cdd6a31333744c6e2f832854b5054dc465840c4d1655a7bbf32e',
        },
    },
    {
        'id': 'android-kotlin-current',
        'consumer_id': 'android-kotlin-recovery-source-and-historical-binary',
        'origin': 'compiled-current-source',
        'path': 'reports/sdk-artifact-boundary-20261107/android/RecoveryConsumer.kt',
        'class_names': ['dev.notecore.probe.RecoveryConsumerKt'],
        'class_sha256': {
            'dev.notecore.probe.RecoveryConsumerKt':
                '90b57ffd8288871832819897fa1a6dc6727ef80669bcb2149b3909ae5f31236d',
        },
    },
    {
        'id': 'android-kotlin-historical-binary',
        'consumer_id': 'android-kotlin-recovery-source-and-historical-binary',
        'origin': 'historical-binary-consumer',
        'path': 'reports/sdk-artifact-boundary-20261107/android/recovery-consumer.jar',
        'class_names': ['dev.notecore.probe.RecoveryConsumerKt'],
        'class_sha256': {
            'dev.notecore.probe.RecoveryConsumerKt':
                '90b57ffd8288871832819897fa1a6dc6727ef80669bcb2149b3909ae5f31236d',
        },
    },
)
INTERNAL_NAME = r'dev/notecore(?:/[A-Za-z0-9_$]+)+'
MEMBER_NAME = r'(?:<init>|<clinit>|[A-Za-z_$][A-Za-z0-9_$]*)'
FIELD_DESCRIPTOR = r'(?:\[)*(?:[BCDFIJSZ]|L[A-Za-z0-9_$/]+;)'
METHOD_DESCRIPTOR = r'\((?:' + FIELD_DESCRIPTOR + r')*\)(?:V|' + FIELD_DESCRIPTOR + r')'
REFERENCE_PATTERN = re.compile(
    r'^(?P<kind>method|field) (?P<owner>' + INTERNAL_NAME + r')\.'
    r'(?P<member>' + MEMBER_NAME + r'):(?P<descriptor>' + METHOD_DESCRIPTOR + r'|'
    + FIELD_DESCRIPTOR + r')$'
)
DISASSEMBLY_REFERENCE = re.compile(
    r'//\s*(?P<kind>Method|InterfaceMethod|Field)\s+'
    r'(?P<owner>[A-Za-z0-9_$/]+)\.(?P<member>[^:\s]+):(?P<descriptor>\S+)'
)
CONSTANT_POOL_REFERENCE = re.compile(
    r'=\s*(?P<kind>Methodref|InterfaceMethodref|Fieldref)\s+#\d+\.\#\d+\s*//\s*'
    r'(?P<owner>[A-Za-z0-9_$/]+)\.(?P<member>[^:\s]+):(?P<descriptor>\S+)'
)


def reference(kind, owner, member, descriptor):
    normalized = 'method' if kind in (
        'Method', 'InterfaceMethod', 'Methodref', 'InterfaceMethodref', 'method'
    ) else 'field'
    value = f'{normalized} {owner}.{member}:{descriptor}'
    assert REFERENCE_PATTERN.fullmatch(value), ('Invalid JVM reference', value)
    if normalized == 'method':
        assert re.fullmatch(METHOD_DESCRIPTOR, descriptor), ('Invalid method descriptor', value)
    else:
        assert re.fullmatch(FIELD_DESCRIPTOR, descriptor), ('Invalid field descriptor', value)
    return value


def parse_reference(value):
    match = REFERENCE_PATTERN.fullmatch(value)
    assert match, ('Invalid or noncanonical Android JVM reference', value)
    return match.groupdict()


def parse_disassembly(text, sdk_classes):
    """Extract unique code and constant-pool member refs owned by the AARs."""
    result = set()
    for pattern in (DISASSEMBLY_REFERENCE, CONSTANT_POOL_REFERENCE):
        for match in pattern.finditer(text):
            owner = match.group('owner')
            if owner not in sdk_classes:
                continue
            member = match.group('member')
            if len(member) >= 2 and member[0] == member[-1] == '"':
                member = member[1:-1]
            result.add(reference(match.group('kind'), owner, member,
                                 match.group('descriptor')))
    return result


def _declaration_name(declaration, owner, is_method):
    before_arguments = declaration.split('(', 1)[0] if is_method else declaration.split('=', 1)[0]
    token = before_arguments.strip().split()[-1].rstrip(';')
    name = token.rsplit('.', 1)[-1]
    if is_method:
        owner_binary_name = owner.rsplit('/', 1)[-1]
        if name == owner_binary_name:
            name = '<init>'
    return name


def parse_member_declarations(text, owner):
    """Return (member name, descriptor) -> normalized declaration line."""
    result = {}
    pending = None
    for raw_line in text.splitlines():
        stripped = raw_line.strip()
        if stripped.startswith('descriptor:'):
            if pending is None:
                continue
            declaration = pending
            pending = None
            descriptor = stripped[len('descriptor:'):].strip()
            is_method = descriptor.startswith('(')
            name = _declaration_name(declaration, owner, is_method)
            key = (name, descriptor)
            assert key not in result, ('Duplicate JVM declaration', owner, key)
            result[key] = declaration
            continue
        # Member declarations are indented two spaces; their descriptor and
        # flags lines are indented four. Class declarations end in '{' and do
        # not become pending declarations.
        if raw_line.startswith('  ') and not raw_line.startswith('    ') and stripped.endswith(';'):
            pending = ' '.join(stripped.split())
    return result


def parse_declarations(text, owner):
    """Parse javap -public -s output into canonical dev.notecore refs."""
    result = {}
    for (name, descriptor), declaration in parse_member_declarations(text, owner).items():
        kind = 'method' if descriptor.startswith('(') else 'field'
        key = reference(kind, owner, name, descriptor)
        result[key] = declaration
    return result


def _find_class_header(text):
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if line.endswith('{') and re.search(r'\b(class|interface)\b', line):
            return ' '.join(line.split())
    return None


def parse_class_declaration(text):
    """Return the normalized owner class header, including public visibility."""
    header = _find_class_header(text)
    assert header is not None, 'Missing javap class declaration'
    return header


def parse_enclosing_class(text, owner):
    """Return the named outer class, rejecting enclosing-method nesting."""
    lines = text.splitlines()
    assert not any(line.strip() == 'EnclosingMethod:' for line in lines), (
        'Local/anonymous class with EnclosingMethod requires explicit review; '
        'named enclosing-class chain is not supported', owner)
    relations = set()
    in_inner_classes = False
    for raw_line in lines:
        if raw_line.strip() == 'InnerClasses:':
            in_inner_classes = True
            continue
        if in_inner_classes and raw_line and not raw_line.startswith(' '):
            break
        if not in_inner_classes:
            continue
        match = re.search(
            r'//\s*[^=]*=class\s+(?P<inner>[A-Za-z0-9_$/]+)\s+of\s+'
            r'(?:class|interface)\s+(?P<outer>[A-Za-z0-9_$/]+)\s*;?', raw_line)
        if match and match.group('inner') == owner:
            relations.add(match.group('outer'))
    assert len(relations) <= 1, ('Conflicting enclosing class relations', owner, relations)
    if not relations:
        assert '$' not in owner, (
            'Missing named enclosing class relation; local/anonymous or ambiguous nesting '
            'requires explicit review', owner)
        return None
    return relations.pop()


def parse_superclass(text):
    """Read the direct superclass without mistaking a generic bound for it."""
    compact = _find_class_header(text)
    if compact is None:
        return None
    while True:
        without_generics = re.sub(r'<[^<>]*>', '', compact)
        if without_generics == compact:
            break
        compact = without_generics
    match = re.search(r'\bextends\s+([A-Za-z_$][A-Za-z0-9_$.]*)', compact)
    return None if match is None else match.group(1).replace('.', '/')


def _sorted_unique(values, label):
    assert isinstance(values, list), (label, 'must be a list')
    assert values == sorted(set(values)), (label, 'must be sorted and unique')
    return values


def validate_probe_class_digests(probe):
    expected = probe.get('class_sha256')
    class_names = probe.get('class_names')
    assert isinstance(expected, dict), ('Missing probe class_sha256', probe.get('id'))
    assert isinstance(class_names, list) and set(expected) == set(class_names), (
        'Probe class SHA-256 entries must exactly cover class_names', probe.get('id'))
    assert list(expected) == sorted(expected), (
        'Probe class SHA-256 entries must be sorted by class name', probe.get('id'))
    for class_name, digest in expected.items():
        assert isinstance(digest, str) and re.fullmatch(r'[0-9a-f]{64}', digest), (
            'Invalid probe class SHA-256', probe.get('id'), class_name, digest)
    return expected


def check_probe_contract(profile, contract):
    """Bind probe identity, origin, source path, class set and exact class bytes."""
    expected = {item['id']: item for item in contract}
    actual = {probe['id']: probe for probe in profile['probes']}
    assert len(actual) == len(profile['probes']), 'Duplicate Android JVM probe id'
    assert set(actual) == set(expected), (
        'Android JVM probe contract ids differ', sorted(set(actual) ^ set(expected)))
    for probe_id, expected_probe in expected.items():
        probe = actual[probe_id]
        for key in ('consumer_id', 'origin', 'path', 'class_sha256'):
            assert probe.get(key) == expected_probe[key], (
                'Android JVM probe contract mismatch', probe_id, key,
                expected_probe[key], probe.get(key))
        assert probe.get('class_names') == expected_probe['class_names'], (
            'Android JVM probe class set differs from canonical contract', probe_id)


def check_probe_classpath_ids(profile, probe_classpaths):
    expected = {probe['id'] for probe in profile['probes']}
    actual = set(probe_classpaths)
    assert actual == expected, (
        'Android JVM collector classpath ids differ from profile probes',
        sorted(expected ^ actual))


def check_profile(profile, observed_references, observed_declarations,
                  observed_owner_declarations, observed_enclosing_declarations,
                  expected_consumer_ids=None, probe_contract=None):
    assert profile['schema'] == SCHEMA, 'Unknown Android JVM profile schema'
    assert profile['status'] == 'draft-pending-owner-review', 'JVM profile requires review status'
    assert profile['current_candidate_only'] is True, (
        'This profile is current-candidate-only, not a cross-version ABI baseline')
    assert profile['production_api_frozen'] is False, 'Preview profile cannot claim production freeze'
    assert profile['c1_gate_complete'] is False, 'Preview profile cannot close C1'
    if probe_contract is not None:
        check_probe_contract(profile, probe_contract)

    probes = profile['probes']
    assert isinstance(probes, list) and probes, 'Missing Android JVM probes'
    probe_ids = [probe['id'] for probe in probes]
    assert len(probe_ids) == len(set(probe_ids)), 'Duplicate Android JVM probe id'
    consumer_ids = {probe['consumer_id'] for probe in probes}
    if expected_consumer_ids is not None:
        assert consumer_ids == set(expected_consumer_ids), (
            'Android JVM profile consumer ids differ from the import register',
            sorted(consumer_ids ^ set(expected_consumer_ids)))

    expected_by_probe = {}
    all_references = set()
    for probe in probes:
        assert probe['id'] and probe['consumer_id'], ('Invalid probe identity', probe)
        class_names = _sorted_unique(probe['class_names'], f"{probe['id']} class_names")
        assert class_names and all(re.fullmatch(r'[A-Za-z_$][A-Za-z0-9_$.]*', name)
                                   for name in class_names), ('Invalid probe class names', probe['id'])
        validate_probe_class_digests(probe)
        refs = _sorted_unique(probe['references'], f"{probe['id']} references")
        for value in refs:
            parse_reference(value)
        expected_by_probe[probe['id']] = set(refs)
        all_references.update(refs)

    expected_probe_ids = set(probe_ids)
    observed_probe_ids = set(observed_references)
    missing_probes = expected_probe_ids - observed_probe_ids
    extra_probes = observed_probe_ids - expected_probe_ids
    assert not missing_probes, ('Missing observed JVM probes', sorted(missing_probes))
    assert not extra_probes, ('Unexpected observed JVM probes', sorted(extra_probes))

    for probe_id in probe_ids:
        actual = observed_references[probe_id]
        actual_set = set(actual)
        expected = expected_by_probe[probe_id]
        assert actual_set == expected, (
            'Android consumer JVM reference set changed; review member profile',
            probe_id, sorted(expected ^ actual_set))

    declarations = profile['declarations']
    assert isinstance(declarations, dict), 'JVM declarations must be an object'
    for key, declaration in declarations.items():
        parse_reference(key)
        assert isinstance(declaration, str) and declaration == ' '.join(declaration.split()), (
            'Declaration must be one canonical line', key)
    assert set(declarations) == all_references, (
        'Android JVM profile declarations must exactly cover all consumer references',
        sorted(all_references ^ set(declarations)))

    expected_owners = {parse_reference(value)['owner'] for value in all_references}
    owner_declarations = profile.get('owner_declarations')
    assert isinstance(owner_declarations, dict), 'JVM owner declarations must be an object'
    for owner, declaration in owner_declarations.items():
        assert re.fullmatch(INTERNAL_NAME, owner), ('Invalid JVM owner name', owner)
        assert isinstance(declaration, str) and declaration == ' '.join(declaration.split()), (
            'Owner declaration must be one canonical line', owner)
    assert set(owner_declarations) == expected_owners, (
        'Android JVM owner declarations must exactly cover referenced owners',
        sorted(expected_owners ^ set(owner_declarations)))
    assert set(observed_owner_declarations) == expected_owners, (
        'Observed JVM owner set differs from the reference closure',
        sorted(expected_owners ^ set(observed_owner_declarations)))
    for owner in sorted(expected_owners):
        assert observed_owner_declarations[owner] == owner_declarations[owner], (
            'Android JVM owner declaration drift', owner,
            owner_declarations[owner], observed_owner_declarations[owner])

    enclosing_declarations = profile.get('enclosing_owner_declarations')
    assert isinstance(enclosing_declarations, dict), (
        'JVM enclosing owner declarations must be an object')
    for owner, declaration in enclosing_declarations.items():
        assert re.fullmatch(INTERNAL_NAME, owner), ('Invalid JVM enclosing owner name', owner)
        assert isinstance(declaration, str) and declaration == ' '.join(declaration.split()), (
            'Enclosing owner declaration must be one canonical line', owner)
    expected_enclosing = set(enclosing_declarations)
    assert expected_enclosing.isdisjoint(expected_owners), (
        'Enclosing owner map must contain only outer classes not already in the direct closure',
        sorted(expected_enclosing & expected_owners))
    assert set(observed_enclosing_declarations) == expected_enclosing, (
        'Observed JVM enclosing owner set differs from the registered outer chain',
        sorted(expected_enclosing ^ set(observed_enclosing_declarations)))
    for owner in sorted(expected_enclosing):
        assert observed_enclosing_declarations[owner] == enclosing_declarations[owner], (
            'Android JVM enclosing owner declaration drift', owner,
            enclosing_declarations[owner], observed_enclosing_declarations[owner])

    missing_declarations = sorted(all_references - set(observed_declarations))
    assert not missing_declarations, ('Missing Android JVM declaration', missing_declarations)
    for key in sorted(all_references):
        actual = observed_declarations[key]
        expected = declarations[key]
        assert actual == expected, ('Android JVM declaration drift', key, expected, actual)

    return {
        'schema': 'c1-android-jvm-profile-audit-1',
        'status': 'passed',
        'policy_status': profile['status'],
        'current_candidate_only': True,
        'production_api_frozen': False,
        'c1_gate_complete': False,
        'consumer_count': len(consumer_ids),
        'probe_count': len(probe_ids),
        'owner_count': len(expected_owners),
        'additional_enclosing_owner_count': len(expected_enclosing),
        'reference_count': len(all_references),
        'probe_reference_counts': {probe_id: len(expected_by_probe[probe_id]) for probe_id in probe_ids},
        'probe_class_sha256': {
            probe['id']: probe['class_sha256'] for probe in probes
        },
        'scope': (
            'Exact consumer class-byte SHA-256 identity, referenced-owner javap class headers, '
            'recursively resolved named enclosing-class visibility headers and direct JVM '
            'field/method/constructor descriptors and public member declarations for the '
            'registered Java, current Kotlin and historical binary consumers. No unrelated '
            'export completeness, local/anonymous enclosing-method chains, Kotlin metadata, '
            'nullability, full generic signature, semantic owner/failure conformance or '
            'cross-version ABI compatibility is claimed.'
        ),
    }


def _executable(name):
    home = os.environ.get('JAVA_HOME')
    if home:
        suffix = '.exe' if os.name == 'nt' else ''
        candidate = Path(home) / 'bin' / (name + suffix)
        if candidate.is_file():
            return str(candidate)
    found = shutil.which(name)
    assert found, f'Missing {name}; set JAVA_HOME to JDK 17'
    return found


def _classpath(paths):
    return os.pathsep.join(str(path) for path in paths)


def _run_javap(javap, arguments):
    result = subprocess.run([javap, *map(str, arguments)], capture_output=True, text=True,
                            encoding='utf-8', errors='replace')
    assert result.returncode == 0, (
        'javap failed', arguments, result.returncode, result.stdout, result.stderr)
    return result.stdout


def read_probe_class_digests(paths):
    """Read each consumer class exactly once and bind its bytes by qualified name."""
    digests = {}

    def add(entry, class_bytes):
        assert not entry.startswith('META-INF/'), (
            'Multi-release or metadata consumer classes require explicit review', entry)
        assert entry.endswith('.class'), entry
        name = entry[:-6].replace('/', '.')
        assert name != 'module-info', 'module-info is not a consumer probe class'
        assert name not in digests, (
            'Duplicate consumer class on probe classpath; classpath order is not an identity',
            name, entry)
        digests[name] = hashlib.sha256(class_bytes).hexdigest()

    for path in paths:
        if path.is_dir():
            for class_file in sorted(path.rglob('*.class')):
                add(class_file.relative_to(path).as_posix(), class_file.read_bytes())
        elif path.is_file():
            with zipfile.ZipFile(path) as archive:
                for entry in archive.infolist():
                    if entry.filename.endswith('.class'):
                        add(entry.filename, archive.read(entry))
        else:
            raise AssertionError(('Missing probe classpath', path))
    return digests


def discover_probe_classes(paths):
    return sorted(read_probe_class_digests(paths))


def check_probe_class_set(probe, observed_class_names):
    expected = set(probe['class_names'])
    actual = set(observed_class_names)
    assert actual == expected, (
        'Android consumer class set changed; review anonymous/lambda classes in JVM profile',
        probe['id'], sorted(expected ^ actual))


def check_probe_class_digests(probe, observed_digests):
    expected = validate_probe_class_digests(probe)
    assert isinstance(observed_digests, dict), ('Observed class digests must be a mapping', probe['id'])
    assert observed_digests == expected, (
        'Android consumer class bytes changed; review and explicitly update class_sha256',
        probe['id'], expected, observed_digests)


def _resolve_inherited_declaration(owner, name, descriptor, class_texts, member_declarations,
                                   javap, classpath):
    """Resolve a direct-superclass member, naming its actual declaring owner."""
    visited = set()
    parent = parse_superclass(class_texts[owner])
    while parent and parent not in visited:
        visited.add(parent)
        if parent not in class_texts:
            output = _run_javap(javap, [
                '-classpath', classpath, '-public', '-s', parent.replace('/', '.'),
            ])
            class_texts[parent] = output
            member_declarations[parent] = parse_member_declarations(output, parent)
        declaration = member_declarations[parent].get((name, descriptor))
        if declaration is not None:
            return f'{parent} | {declaration}'
        parent = parse_superclass(class_texts[parent])
    return None


def _collect_enclosing_declarations(owners, class_texts, member_declarations,
                                    observed_declarations, sdk_classes, javap, classpath):
    """Resolve every named outer link without trusting an extra-classpath substitute."""
    observed_enclosing_declarations = {}
    pending_owners = list(owners)
    visited_enclosing = set()
    while pending_owners:
        owner = pending_owners.pop()
        if owner in visited_enclosing:
            continue
        visited_enclosing.add(owner)
        verbose = _run_javap(javap, [
            '-classpath', classpath, '-v', '-p', owner.replace('/', '.'),
        ])
        outer = parse_enclosing_class(verbose, owner)
        if outer is None:
            continue
        assert re.fullmatch(INTERNAL_NAME, outer), ('Invalid enclosing owner', owner, outer)
        assert outer in sdk_classes, (
            'Enclosing owner is missing from the candidate artifacts; refusing to resolve it '
            'from extra_classpath', owner, outer)
        if outer not in class_texts:
            outer_output = _run_javap(javap, [
                '-classpath', classpath, '-public', '-s', outer.replace('/', '.'),
            ])
            class_texts[outer] = outer_output
            member_declarations[outer] = parse_member_declarations(outer_output, outer)
            observed_declarations.update(parse_declarations(outer_output, outer))
        if outer not in owners:
            observed_enclosing_declarations[outer] = parse_class_declaration(class_texts[outer])
        pending_owners.append(outer)
    return observed_enclosing_declarations


def collect_observed(profile, artifact_jars, probe_classpaths, extra_classpath=(), javap=None):
    """Compile-independent collection; probe paths may be class directories or jars."""
    javap = javap or _executable('javap')
    check_probe_classpath_ids(profile, probe_classpaths)
    artifact_jars = [Path(path) for path in artifact_jars]
    assert artifact_jars and all(path.is_file() for path in artifact_jars), artifact_jars
    sdk_classes = set()
    for jar in artifact_jars:
        with zipfile.ZipFile(jar) as archive:
            sdk_classes.update(name[:-6] for name in archive.namelist()
                               if name.endswith('.class') and not name.startswith('META-INF/'))

    artifact_cp = [*artifact_jars, *extra_classpath]
    observed_references = {}
    for probe in profile['probes']:
        probe_id = probe['id']
        paths = [Path(path) for path in probe_classpaths[probe_id]]
        assert all(path.exists() for path in paths), (probe_id, paths)
        class_digests = read_probe_class_digests(paths)
        check_probe_class_set(probe, class_digests)
        check_probe_class_digests(probe, class_digests)
        output = _run_javap(javap, [
            '-classpath', _classpath([*paths, *artifact_cp]), '-v', '-p', *probe['class_names'],
        ])
        observed_references[probe_id] = sorted(parse_disassembly(output, sdk_classes))

    owners = {parse_reference(value)['owner'] for refs in observed_references.values() for value in refs}
    owners.update(parse_reference(value)['owner'] for value in profile['declarations'])
    observed_declarations = {}
    observed_owner_declarations = {}
    class_texts = {}
    member_declarations = {}
    classpath = _classpath(artifact_cp)
    for owner in sorted(owners):
        output = _run_javap(javap, [
            '-classpath', classpath, '-public', '-s', owner.replace('/', '.'),
        ])
        class_texts[owner] = output
        observed_owner_declarations[owner] = parse_class_declaration(output)
        member_declarations[owner] = parse_member_declarations(output, owner)
        observed_declarations.update(parse_declarations(output, owner))

    observed_enclosing_declarations = _collect_enclosing_declarations(
        owners, class_texts, member_declarations, observed_declarations,
        sdk_classes, javap, classpath)

    all_references = set(profile['declarations'])
    for refs in observed_references.values():
        all_references.update(refs)
    for value in sorted(all_references):
        if value in observed_declarations:
            continue
        target = parse_reference(value)
        inherited = _resolve_inherited_declaration(
            target['owner'], target['member'], target['descriptor'], class_texts,
            member_declarations, javap, classpath)
        if inherited is not None:
            observed_declarations[value] = inherited
    return (observed_references, observed_declarations, observed_owner_declarations,
            observed_enclosing_declarations)


def artifact_digests(paths):
    return {Path(path).name: hashlib.sha256(Path(path).read_bytes()).hexdigest() for path in paths}


def _sha256_bytes(payload):
    return hashlib.sha256(payload).hexdigest()


def extract_verified_historical_aars(aar_paths, manifest_path, destination):
    """Verify both pinned 2026-11-07 AARs and extract their exact classes.jar bytes."""
    manifest_path = Path(manifest_path)
    manifest_bytes = manifest_path.read_bytes()
    manifest = json.loads(manifest_bytes.decode('utf-8'))
    records = manifest.get('aar')
    assert isinstance(records, dict) and records, 'Historical manifest has no AAR records'
    assert all(re.fullmatch(r'[a-z0-9-]+', name) for name in records), (
        'Invalid historical AAR artifact key', sorted(records))

    aar_paths = [Path(path) for path in aar_paths]
    by_name = {path.name: path for path in aar_paths}
    assert len(by_name) == len(aar_paths), 'Duplicate historical AAR file name'
    expected_names = {f'{name}-release.aar' for name in records}
    assert set(by_name) == expected_names, (
        'Historical AAR set differs from the pinned manifest',
        sorted(expected_names ^ set(by_name)))

    destination = Path(destination)
    destination.mkdir(parents=True, exist_ok=True)
    jars = []
    artifacts = {}
    for name in sorted(records):
        record = records[name]
        path = by_name[f'{name}-release.aar']
        aar_bytes = path.read_bytes()
        actual_aar_digest = _sha256_bytes(aar_bytes)
        assert actual_aar_digest == record['aar_sha256'], (
            'Historical AAR SHA-256 mismatch', name,
            record['aar_sha256'], actual_aar_digest)
        with zipfile.ZipFile(path) as archive:
            classes_bytes = archive.read('classes.jar')
        actual_classes_digest = _sha256_bytes(classes_bytes)
        assert actual_classes_digest == record['classes_sha256'], (
            'Historical classes.jar SHA-256 mismatch', name,
            record['classes_sha256'], actual_classes_digest)
        jar = destination / f'{name}-classes.jar'
        jar.write_bytes(classes_bytes)
        jars.append(jar)
        artifacts[name] = {
            'aar': path.name,
            'aar_sha256': actual_aar_digest,
            'classes_sha256': actual_classes_digest,
        }

    source_commit = manifest.get('core_commit', manifest.get('source_commit'))
    is_repository_manifest = manifest_path.resolve() == (ROOT / HISTORICAL_MANIFEST).resolve()
    provenance = {
        'manifest': manifest_path.name,
        'manifest_sha256': _sha256_bytes(manifest_bytes),
        'manifest_origin': 'default-repository-manifest' if is_repository_manifest else 'caller-supplied-manifest',
        'manifest_trust_root': (
            'Default repository mode: Git-reviewed manifest and its pinned SHA-256 values; '
            'no detached signature or external trust anchor is used'
            if is_repository_manifest else
            'Caller-supplied manifest; Git review and any external trust anchor are not verified. '
            'The SHA-256 values bind the supplied artifacts only to this manifest bytes.'),
        'aars': artifacts,
        'source_commit': source_commit,
        'source_level_attribution_available': source_commit is not None,
    }
    return jars, provenance


def _throws_signature(declaration):
    match = re.search(r'\s+throws\s+([^;]+);$', declaration)
    return None if match is None else ' '.join(match.group(1).split())


def _declaration_without_throws(declaration):
    match = re.search(r'\s+throws\s+[^;]+;$', declaration)
    return declaration if match is None else declaration[:match.start()] + ';'


def classify_historical_declaration(current, historical):
    """Classify an exact JVM descriptor's declaration without calling it compatible."""
    if historical is None:
        return 'absent_from_historical_public_closure'
    if historical == current:
        return 'unchanged'
    historical_core = _declaration_without_throws(historical)
    current_core = _declaration_without_throws(current)
    if historical_core == current_core:
        historical_throws = _throws_signature(historical)
        current_throws = _throws_signature(current)
        if (historical_throws is None) != (current_throws is None):
            return 'throws_presence_only'
        if historical_throws != current_throws:
            return 'throws_exception_list_changed'
    return 'other_declaration_changed'


def _compare_owner_headers(expected, observed, label):
    assert set(observed) == set(expected), (
        f'Historical {label} owner set differs from registered closure',
        sorted(set(expected) ^ set(observed)))
    differences = []
    for owner in sorted(expected):
        if observed[owner] != expected[owner]:
            differences.append({
                'owner': owner,
                'current': expected[owner],
                'historical': observed[owner],
            })
    return differences


def compare_historical_profile(profile, historical_references, historical_declarations,
                               historical_owners, historical_enclosing):
    """Describe the same registered closure in the pinned old AARs.

    Missing means absent from javap's public closure after superclass lookup; it
    does not prove that no private/package-private member ever existed. Current
    source probes and the one historical binary consumer are reported separately.
    """
    expected_by_probe = {
        probe['id']: set(probe['references']) for probe in profile['probes']
    }
    assert set(historical_references) == set(expected_by_probe), (
        'Historical probe id set differs from profile')
    usage = {}
    for probe in profile['probes']:
        expected = expected_by_probe[probe['id']]
        observed = set(historical_references[probe['id']])
        assert observed == expected, (
            'Historical consumer reference extraction changed; refusing to omit an owner '
            'whose class may be absent from the old artifacts',
            probe['id'], sorted(expected ^ observed))
        for value in expected:
            usage.setdefault(value, []).append(probe['id'])

    current_declarations = profile['declarations']
    same_name = {}
    for value in historical_declarations:
        target = parse_reference(value)
        identity = (target['owner'], target['member'], target['kind'])
        same_name.setdefault(identity, []).append(value)

    statuses = {}
    differences = []
    for value in sorted(current_declarations):
        current = current_declarations[value]
        historical = historical_declarations.get(value)
        status = classify_historical_declaration(current, historical)
        statuses[value] = status
        if status == 'unchanged':
            continue
        target = parse_reference(value)
        identity = (target['owner'], target['member'], target['kind'])
        record = {
            'reference': value,
            'status': status,
            'used_by_probes': usage.get(value, []),
            'current': current,
            'historical': historical,
        }
        if status == 'absent_from_historical_public_closure':
            record['same_name_other_collected_public_descriptors'] = sorted(
                candidate for candidate in same_name.get(identity, []) if candidate != value)
            record['same_name_diagnostic_scope'] = (
                'Only public declarations collected for registered direct/enclosing owners '
                'and already-resolved inherited references are listed; this is not an '
                'exhaustive hierarchy-wide overload search.')
        differences.append(record)

    owner_differences = _compare_owner_headers(
        profile['owner_declarations'], historical_owners, 'direct')
    enclosing_differences = _compare_owner_headers(
        profile['enclosing_owner_declarations'], historical_enclosing, 'enclosing')

    categories = ('unchanged', *HISTORICAL_DIFFERENCE_STATUSES)
    probe_results = {}
    for probe in profile['probes']:
        references = expected_by_probe[probe['id']]
        counts = {
            status: sum(statuses[value] == status for value in references)
            for status in categories
        }
        probe_results[probe['id']] = {
            'origin': probe['origin'],
            'reference_count': len(references),
            'declaration_status_counts': counts,
        }

    binary_probes = [probe for probe in profile['probes']
                     if probe['origin'] == 'historical-binary-consumer']
    assert binary_probes, 'Historical comparison requires the historical binary probe'
    binary_references = {
        value for probe in binary_probes for value in expected_by_probe[probe['id']]
    }
    assert not (binary_references - set(current_declarations)), (
        'Current profile does not cover a historical binary consumer reference')
    binary_differences = [record for record in differences
                          if record['reference'] in binary_references]
    binary_counts = {
        status: sum(statuses[value] == status for value in binary_references)
        for status in categories
    }

    overall_counts = {
        status: sum(value == status for value in statuses.values()) for status in categories
    }
    return {
        'schema': 'c1-android-historical-jvm-diff-1',
        'status': 'observed-not-a-compatibility-verdict',
        'comparison_direction': (
            'Current registered declarations and class headers versus the pinned '
            '2026-11-07 historical AARs; probe usage identifies the old binary consumer '
            'separately from probes compiled from current source.'),
        'registered_reference_count': len(current_declarations),
        'declaration_status_counts': overall_counts,
        'differences': differences,
        'direct_owner_count': len(profile['owner_declarations']),
        'direct_owner_header_differences': owner_differences,
        'additional_enclosing_owner_count': len(profile['enclosing_owner_declarations']),
        'enclosing_owner_header_differences': enclosing_differences,
        'probe_results': probe_results,
        'historical_binary_direction': {
            'probe_ids': [probe['id'] for probe in binary_probes],
            'reference_count': len(binary_references),
            'current_profile_covers_every_historical_binary_reference': True,
            'declaration_status_counts': binary_counts,
            'differences': binary_differences,
            'note': (
                'This is the only old-binary-to-current registered consumer direction. '
                'Current-source probes absent from the old public closure are not evidence '
                'that an old consumer lost a member.'),
        },
        'production_api_frozen': False,
        'c1_gate_complete': False,
        'compatibility_verdict': 'not-assessed',
        'limitations': [
            'Only the registered direct references and named owner headers are compared; '
            'unreferenced exports and full API removal are not audited.',
            'Public javap descriptor presence is not an ART linker, runtime or replacement test.',
            'No Kotlin metadata, nullability, generic Signature, semantic failure/owner or '
            'source-compatibility conclusion is made.',
            'The historical manifest pins AAR and classes.jar bytes but records no Core '
            'source commit; source-level attribution remains unavailable.',
            'No owner-approved compatibility level, versioning or deprecation policy is implied.',
        ],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--profile', type=Path, default=ROOT / PROFILE)
    parser.add_argument('--artifact-jar', type=Path, action='append', required=True)
    parser.add_argument('--probe', action='append', default=[], metavar='ID=PATH')
    parser.add_argument('--extra-classpath', type=Path, action='append', default=[])
    parser.add_argument('--historical-aar', type=Path, action='append', default=[],
                        help='Pinned 2026-11-07 AAR; repeat for canvas-core and shared-core')
    parser.add_argument('--historical-manifest', type=Path,
                        default=ROOT / HISTORICAL_MANIFEST)
    parser.add_argument('--javap')
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()

    profile = json.loads(args.profile.read_text(encoding='utf-8'))
    probe_classpaths = {}
    for item in args.probe:
        probe_id, path = item.split('=', 1)
        probe_classpaths.setdefault(probe_id, []).append(path)
    observed_refs, observed_decls, observed_owners, observed_enclosing = collect_observed(
        profile, args.artifact_jar, probe_classpaths, args.extra_classpath, args.javap)
    register = json.loads((ROOT / API_REGISTER).read_text(encoding='utf-8'))
    result = check_profile(
        profile, observed_refs, observed_decls, observed_owners, observed_enclosing,
        expected_consumer_ids={item['id'] for item in register['android_consumers']},
        probe_contract=ANDROID_PROBE_CONTRACT)
    result['artifact_sha256'] = artifact_digests(args.artifact_jar)
    if args.historical_aar:
        build_directory = ROOT / 'build'
        build_directory.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix='historical-jvm-', dir=build_directory) as temporary:
            historical_jars, historical_identity = extract_verified_historical_aars(
                args.historical_aar, args.historical_manifest, Path(temporary))
            old_refs, old_decls, old_owners, old_enclosing = collect_observed(
                profile, historical_jars, probe_classpaths, args.extra_classpath, args.javap)
        result['historical_artifact_identity'] = historical_identity
        result['historical_observation'] = compare_historical_profile(
            profile, old_refs, old_decls, old_owners, old_enclosing)
    encoded = json.dumps(result, ensure_ascii=False, indent=2) + '\n'
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(encoded, encoding='utf-8')
    print(json.dumps({key: result[key] for key in (
        'status', 'consumer_count', 'probe_count', 'owner_count',
        'additional_enclosing_owner_count', 'reference_count')}))


if __name__ == '__main__':
    main()
