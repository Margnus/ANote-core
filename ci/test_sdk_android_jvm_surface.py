"""Synthetic parser/diff tests and byte pins for Android JVM history."""

import json
from pathlib import Path
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tools'))

from audit_android_jvm_surface import (  # noqa: E402
    DEFAULT_BASELINE, MODULES, compare_surfaces, main as audit_main, parse_javap,
    require_jdk17, repository_aars, safe_input, sha256, summarize_member_changes,
    verify_pinned_baseline,
)


def javap_raw(members):
    return 'Compiled from "DocumentBudget.java"\n' + (
        'public final class dev.notecore.document.DocumentBudget {\n'
        + members + '\n}\n')


class AndroidJvmSurfaceTest(unittest.TestCase):
    def test_parser_retains_declarations_and_descriptors(self):
        raw = javap_raw(
            '  public static dev.notecore.document.DocumentBudget validated(int);\n'
            '    descriptor: (I)Ldev/notecore/document/DocumentBudget;\n'
            '  public final int revision();\n'
            '    descriptor: ()I\n')
        surface = parse_javap(raw)
        self.assertEqual(set(surface), {'dev.notecore.document.DocumentBudget'})
        entry = surface['dev.notecore.document.DocumentBudget']
        self.assertEqual(entry['declaration'],
                         'public final class dev.notecore.document.DocumentBudget')
        self.assertEqual(len(entry['members']), 2)
        self.assertIn('descriptor: ()I', '\n'.join(entry['members']))

    def test_member_order_does_not_change_surface_semantics(self):
        first = (
            '  public final int revision();\n'
            '    descriptor: ()I\n'
            '  public final int pageCount();\n'
            '    descriptor: ()I\n')
        second = (
            '  public final int pageCount();\n'
            '    descriptor: ()I\n'
            '  public final int revision();\n'
            '    descriptor: ()I\n')
        self.assertEqual(parse_javap(javap_raw(first)), parse_javap(javap_raw(second)))

    def test_missing_descriptor_pair_fails_closed(self):
        raw = javap_raw('  public final int revision();\n')
        with self.assertRaisesRegex(AssertionError, 'Missing descriptor pair'):
            parse_javap(raw)

    def test_class_coverage_includes_nonpublic_types_and_rejects_missing_output(self):
        public_name = 'dev.notecore.document.DocumentBudget'
        hidden_name = 'dev.notecore.document.PackagePrivateHelper'
        hidden = (
            'final class dev.notecore.document.PackagePrivateHelper {\n'
            '  PackagePrivateHelper();\n'
            '    descriptor: ()V\n'
            '}\n')
        raw = javap_raw(
            '  public final int revision();\n    descriptor: ()I\n') + hidden
        surface = parse_javap(raw, [public_name, hidden_name])
        self.assertEqual(set(surface), {public_name})
        with self.assertRaisesRegex(AssertionError, 'javap type coverage differs'):
            parse_javap(raw, [public_name])

    def test_diff_reconciles_members_in_existing_and_added_removed_types(self):
        name = 'dev.notecore.document.DocumentBudget'
        removed_name = 'dev.notecore.document.RemovedType'
        added_name = 'dev.notecore.document.AddedType'
        old = {
            name: {
                'declaration': 'public final class ' + name,
                'members': ['public final int oldRevision(); descriptor: ()I'],
            },
            removed_name: {
                'declaration': 'public final class ' + removed_name,
                'members': ['public final int oldValue(); descriptor: ()I'],
            },
        }
        new = {
            name: {
                'declaration': 'public class ' + name,
                'members': ['public final int pageCount(); descriptor: ()I'],
            },
            added_name: {
                'declaration': 'public final class ' + added_name,
                'members': [
                    'public final int first(); descriptor: ()I',
                    'public final int second(); descriptor: ()I',
                ],
            },
        }
        delta = compare_surfaces(old, new)
        self.assertEqual(delta['removed_types'], [removed_name])
        self.assertEqual(delta['added_types'], [added_name])
        self.assertEqual(delta['removed_type_details'][removed_name], old[removed_name])
        self.assertEqual(delta['added_type_details'][added_name], new[added_name])
        change = delta['changed_types'][name]
        self.assertEqual(change['removed'], old[name]['members'])
        self.assertEqual(change['added'], new[name]['members'])
        self.assertEqual(change['declaration'], [
            'public final class ' + name,
            'public class ' + name,
        ])
        counts = summarize_member_changes(old, new, delta)
        self.assertEqual(counts, {
            'removed_members_in_existing_types': 1,
            'added_members_in_existing_types': 1,
            'changed_member_declarations_in_existing_types': 0,
            'removed_members_in_removed_observed_types': 1,
            'added_members_in_added_observed_types': 2,
            'removed_members': 2,
            'added_members': 3,
            'changed_members': 0,
        })
        self.assertEqual(
            sum(len(entry['members']) for entry in new.values())
            - sum(len(entry['members']) for entry in old.values()),
            counts['added_members'] - counts['removed_members'])

    def test_same_member_key_declaration_edit_is_not_delete_and_add(self):
        name = 'dev.notecore.document.DocumentBudget'
        member_before = 'public final int revision(); descriptor: ()I'
        member_after = 'public int revision(); descriptor: ()I'
        old = {name: {'declaration': 'public class ' + name, 'members': [member_before]}}
        new = {name: {'declaration': 'public class ' + name, 'members': [member_after]}}
        delta = compare_surfaces(old, new)
        change = delta['changed_types'][name]
        self.assertEqual(change['removed'], [])
        self.assertEqual(change['added'], [])
        self.assertEqual(change['changed'], [{
            'key': 'revision descriptor: ()I',
            'before': member_before,
            'after': member_after,
        }])

    def test_constant_field_value_change_keeps_same_member_key(self):
        name = 'dev.notecore.document.DocumentBudget'
        before = 'public static final int ANSWER = 42; descriptor: I'
        after = 'public static final int ANSWER = 43; descriptor: I'
        old = {name: {'declaration': 'public class ' + name, 'members': [before]}}
        new = {name: {'declaration': 'public class ' + name, 'members': [after]}}
        change = compare_surfaces(old, new)['changed_types'][name]
        self.assertEqual(change['removed'], [])
        self.assertEqual(change['added'], [])
        self.assertEqual(change['changed'][0]['key'], 'ANSWER descriptor: I')

    def test_visibility_removal_is_distinct_from_actual_class_removal(self):
        name = 'dev.notecore.document.DocumentBudget'
        before_declaration = 'public final class ' + name
        after_declaration = 'final class ' + name
        old = {name: {'declaration': before_declaration, 'members': []}}
        delta = compare_surfaces(
            old, {}, {name: before_declaration}, {name: after_declaration})
        self.assertEqual(delta['removed_types'], [name])
        self.assertEqual(delta['removed_classes'], [])
        self.assertEqual(delta['visibility_changed_types'][name], {
            'observed_before': True,
            'observed_after': False,
            'before': before_declaration,
            'after': after_declaration,
        })

    def test_jdk_version_is_pinned_to_17(self):
        from subprocess import CompletedProcess
        from unittest.mock import patch
        with patch('audit_android_jvm_surface.subprocess.run', return_value=CompletedProcess(
                args=[], returncode=0, stdout='17.0.14\n', stderr='')):
            self.assertEqual(require_jdk17(Path('/unused/javap')), '17.0.14')
        with patch('audit_android_jvm_surface.subprocess.run', return_value=CompletedProcess(
                args=[], returncode=0, stdout='21.0.1\n', stderr='')):
            with self.assertRaisesRegex(AssertionError, 'requires JDK 17'):
                require_jdk17(Path('/unused/javap'))

    def test_pinned_f9706fde_aars_match_recorded_hashes(self):
        descriptor = json.loads((ROOT / DEFAULT_BASELINE).read_text(encoding='utf-8'))
        self.assertEqual(tuple(descriptor['modules']), MODULES)
        self.assertFalse(descriptor['production_api_frozen'])
        self.assertFalse(descriptor['c1_gate_complete'])
        self.assertEqual(descriptor['candidate_source_commit'],
                         'f9706fde3c7068f16e2a92822770b1c583dea879')
        for module in MODULES:
            expected = descriptor['modules'][module]
            path = safe_input(ROOT, expected['path'])
            self.assertEqual(sha256(path), expected['sha256'], module)
            self.assertRegex(expected['surface_sha256'], r'^[0-9a-f]{64}$')

    def test_changed_pinned_aar_is_rejected_before_surface_comparison(self):
        descriptor = json.loads((ROOT / DEFAULT_BASELINE).read_text(encoding='utf-8'))
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = safe_input(ROOT, descriptor['modules'][MODULES[0]]['path'])
            changed = root / 'changed.aar'
            changed.write_bytes(source.read_bytes() + b'changed')
            descriptor['modules'][MODULES[0]]['path'] = 'changed.aar'
            descriptor.pop('source_evidence', None)
            descriptor.pop('comparison_evidence', None)
            (root / 'baseline.json').write_text(json.dumps(descriptor), encoding='utf-8')
            with self.assertRaisesRegex(AssertionError, 'Pinned baseline AAR hash mismatch'):
                verify_pinned_baseline(root, 'baseline.json', javap=Path('javap-not-run'))

    def test_output_cannot_overwrite_pinned_baseline_aar(self):
        descriptor = json.loads((ROOT / DEFAULT_BASELINE).read_text(encoding='utf-8'))
        aar = safe_input(ROOT, descriptor['modules'][MODULES[0]]['path'])
        before = sha256(aar)
        from unittest.mock import patch
        argv = ['audit_android_jvm_surface.py', '--baseline-only', '--output', str(aar)]
        with patch('sys.argv', argv):
            with self.assertRaisesRegex(AssertionError, 'must not overwrite baseline evidence'):
                audit_main()
        self.assertEqual(sha256(aar), before)

    def test_missing_current_aar_removes_stale_passed_receipt_before_discovery(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            output = root / 'comparison.json'
            output.write_text('{"status": "passed"}\n', encoding='utf-8')
            argv = ['audit_android_jvm_surface.py', '--current-repository',
                    str(root / 'missing-repository'), '--output', str(output)]
            from unittest.mock import patch
            with patch('sys.argv', argv):
                with self.assertRaisesRegex(AssertionError, 'Missing SDK candidate AAR'):
                    audit_main()
            self.assertFalse(output.exists())

    def test_repository_layout_requires_both_current_aars(self):
        with tempfile.TemporaryDirectory() as temporary:
            repository = Path(temporary)
            for module in MODULES:
                path = repository / module / '0.0.0-c1' / f'{module}-0.0.0-c1.aar'
                path.parent.mkdir(parents=True)
                path.write_bytes(b'fixture')
            artifacts = repository_aars(repository)
            self.assertEqual(set(artifacts), set(MODULES))

    def test_path_traversal_is_rejected(self):
        for relative in ('../outside.aar', '..\\outside.aar', 'C:/outside.aar', '\\\\server\\share.aar'):
            with self.subTest(relative=relative):
                with self.assertRaisesRegex(AssertionError, 'Unsafe artifact path'):
                    safe_input(ROOT, relative)


if __name__ == '__main__':
    unittest.main()
