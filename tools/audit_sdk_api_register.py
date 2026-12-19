#!/usr/bin/env python3
"""Bind independent consumer imports to the unfrozen preview API register."""

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path, PurePosixPath
import re

ROOT = Path(__file__).resolve().parents[1]
REGISTER = 'fixtures/sdk/c1-preview-api-register.json'
IMPORT_KEYWORD = re.compile(r'\bimport\b')
IMPORT_NAME = re.compile(
    r'^(?P<name>dev\.notecore(?:\.[A-Za-z_$][A-Za-z0-9_$]*)+)'
    r'(?:\s+as\s+(?P<alias>[A-Za-z_][A-Za-z0-9_]*))?$'
)
CLASSIFICATIONS = {
    'selected_signature_or_value',
    'reachable_only_via_other_members',
    'outside_candidate_signature_graph',
}


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def mask_comments_and_literals(source):
    """Mask non-code tokens without joining statements across physical newlines."""
    masked = list(source)
    length = len(source)

    def blank(start, end):
        for index in range(start, end):
            if masked[index] not in '\r\n':
                masked[index] = ' '

    index = 0
    while index < length:
        if source.startswith('//', index):
            end = source.find('\n', index + 2)
            end = length if end < 0 else end
            blank(index, end)
            index = end
        elif source.startswith('/*', index):
            end = source.find('*/', index + 2)
            assert end >= 0, 'Unclosed block comment in Android consumer'
            end += 2
            blank(index, end)
            index = end
        elif source.startswith('"""', index):
            end = source.find('"""', index + 3)
            assert end >= 0, 'Unclosed raw/text string in Android consumer'
            end += 3
            blank(index, end)
            index = end
        elif source[index] in ('"', "'", '`'):
            quote = source[index]
            cursor = index + 1
            while cursor < length:
                char = source[cursor]
                if quote != '`' and char == '\\':
                    cursor += 2
                    continue
                if char == quote:
                    cursor += 1
                    break
                if quote != '`' and char in '\r\n':
                    raise AssertionError('Unclosed string/char literal in Android consumer')
                cursor += 1
            else:
                raise AssertionError('Unclosed quoted token in Android consumer')
            assert cursor <= length
            blank(index, cursor)
            index = cursor
        else:
            index += 1
    return ''.join(masked)


def read_imports(source):
    """Return normalized FQNs, retaining Kotlin aliases so alias drift is visible."""
    code = mask_comments_and_literals(source)
    imports = set()
    for match in IMPORT_KEYWORD.finditer(code):
        tail = code[match.end():]
        end = len(tail)
        for separator in (';', '\n', '\r'):
            position = tail.find(separator)
            if position >= 0:
                end = min(end, position)
        declaration = ' '.join(tail[:end].split())
        assert declaration and declaration != 'static', (
            'Unsupported multiline or incomplete import syntax; review explicitly')
        if declaration.startswith('static '):
            target = declaration[len('static '):].strip()
            if target.startswith('dev.notecore.'):
                raise AssertionError(
                    'Static dev.notecore imports require explicit declaration-type/member review')
            continue
        if declaration != 'dev.notecore' and not declaration.startswith('dev.notecore.'):
            continue
        assert '*' not in declaration, 'Wildcard dev.notecore imports require explicit review'
        parsed = IMPORT_NAME.fullmatch(declaration)
        assert parsed, ('Unsupported dev.notecore import syntax; review explicitly', declaration)
        alias = parsed.group('alias')
        imports.add(parsed.group('name') if alias is None else f"{parsed.group('name')} as {alias}")
    return sorted(imports)


def imported_fqn(declaration):
    return declaration.split(' as ', 1)[0]


def safe_input(root, relative):
    path = PurePosixPath(relative)
    assert not path.is_absolute() and '..' not in path.parts, ('Unsafe register path', relative)
    return root / path


def check_register(register, profile, observed_imports):
    assert register['schema'] == 'c1-preview-api-register-1', 'Unknown API register schema'
    assert register['status'] == 'draft-pending-owner-review', 'API register requires a new review status'
    assert register['production_api_frozen'] is False, 'Preview register cannot claim production API freeze'
    assert register['c1_gate_complete'] is False, 'Preview register cannot close C1'
    assert profile['schema'] == 'c1-supported-objc-profile-1', 'Unknown ObjC support profile'

    classifications = profile['type_classification']
    assert classifications, 'Empty exported-type classification'
    assert set(classifications.values()) <= CLASSIFICATIONS, 'Unknown exported-type classification'
    selected = {name for name, classification in classifications.items()
                if classification == 'selected_signature_or_value'}
    assert set(profile['support']) == selected, 'Support members and selected type classification differ'

    consumers = register['android_consumers']
    assert len(consumers) == 2, 'Expected the Java failure and Kotlin recovery consumers'
    assert len({item['id'] for item in consumers}) == len(consumers), 'Duplicate Android consumer id'
    consumer_results = []
    all_android_types = set()
    for consumer in consumers:
        relative = consumer['path']
        expected = consumer['imports']
        assert expected == sorted(set(expected)), ('Imports must be sorted and unique', relative)
        actual = observed_imports[relative]
        assert actual == expected, ('Android consumer import set changed; review API register',
                                    relative, sorted(set(actual) ^ set(expected)))
        objc_types = []
        for imported in actual:
            fqn = imported_fqn(imported)
            assert fqn.startswith('dev.notecore.'), ('Unexpected import', imported)
            simple_name = fqn.rsplit('.', 1)[-1]
            objc_name = 'NCP' + simple_name
            assert objc_name in selected, ('Android import is outside selected Apple signature profile',
                                          relative, imported, objc_name)
            objc_types.append(objc_name)
            all_android_types.add(fqn)
        consumer_results.append({
            'id': consumer['id'],
            'path': relative,
            'import_count': len(actual),
            'imports': actual,
            'objc_types': objc_types,
        })

    return {
        'schema': 'c1-preview-api-register-audit-1',
        'status': 'passed',
        'policy_status': register['status'],
        'production_api_frozen': False,
        'c1_gate_complete': False,
        'android_consumers': consumer_results,
        'android_consumer_type_count': len(all_android_types),
        'apple_profile': {
            'path': register['apple_profile'],
            'candidate_source_commit': profile['candidate_source_commit'],
            'header_sha256': profile['header_sha256'],
            'selected_types': len(selected),
            'selected_members': sum(len(item['members']) for item in profile['support'].values()),
            'classified_types': len(classifications),
            'classification_counts': dict(sorted(Counter(classifications.values()).items())),
        },
        'scope': (
            'Exact Android consumer import sets and their presence in the selected Apple signature '
            'profile. This is not an Android member-level ABI report, an Apple binary compatibility '
            'proof, semantic failure/owner conformance, or owner approval.'
        ),
    }


def audit(root=ROOT):
    root = Path(root)
    register_path = safe_input(root, REGISTER)
    register = json.loads(register_path.read_text(encoding='utf-8'))
    profile_path = safe_input(root, register['apple_profile'])
    profile = json.loads(profile_path.read_text(encoding='utf-8'))
    observed = {}
    consumer_paths = []
    for consumer in register['android_consumers']:
        path = safe_input(root, consumer['path'])
        observed[consumer['path']] = read_imports(path.read_text(encoding='utf-8'))
        consumer_paths.append(path)
    apple_consumer = safe_input(root, register['apple_consumer']['path'])
    assert apple_consumer.is_file(), 'Missing Apple independent consumer'
    member_auditor = safe_input(root, register['apple_consumer']['member_profile_auditor'])
    assert member_auditor.is_file(), 'Missing Apple member-profile auditor'

    result = check_register(register, profile, observed)
    sources = [register_path, profile_path, apple_consumer, member_auditor,
               Path(__file__).resolve(), *consumer_paths]
    result['source_sha256'] = {
        path.relative_to(root).as_posix(): sha256(path) for path in sorted(set(sources))
    }
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, help='Optional JSON receipt path')
    args = parser.parse_args()
    result = audit(ROOT)
    encoded = json.dumps(result, ensure_ascii=False, indent=2) + '\n'
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(encoded, encoding='utf-8')
    print(json.dumps({key: result[key] for key in (
        'status', 'policy_status', 'android_consumer_type_count')}))


if __name__ == '__main__':
    main()
