"""Fail-closed tests for the current-candidate Android consumer JVM profile."""

import copy
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tools'))

from audit_android_jvm_profile import (  # noqa: E402
    ANDROID_PROBE_CONTRACT, PROFILE, _collect_enclosing_declarations,
    check_probe_class_digests, check_probe_class_set,
    check_probe_classpath_ids, check_probe_contract, check_profile, collect_observed,
    compare_historical_profile, extract_verified_historical_aars,
    parse_class_declaration, parse_declarations, parse_disassembly, parse_enclosing_class,
    parse_superclass, read_probe_class_digests,
)

OWNER = 'dev/notecore/document/DocumentBudget'
METHOD = f'method {OWNER}.validated:()Ldev/notecore/document/DocumentBudgetCreation;'
DECLARATION = 'public final dev.notecore.document.DocumentBudgetCreation validated();'
FIELD = f'field {OWNER}.INSTANCE:Ldev/notecore/document/DocumentBudget;'
FIELD_DECLARATION = 'public static final dev.notecore.document.DocumentBudget INSTANCE;'
OWNER_DECLARATION = 'public final class dev.notecore.document.DocumentBudget {'
ENCLOSING_OWNER = 'dev/notecore/document/PreviewEdit'
ENCLOSING_DECLARATION = 'public interface dev.notecore.document.PreviewEdit {'
CLASS_SHA256 = 'a' * 64


def profile():
    return {
        'schema': 'c1-android-jvm-consumer-profile-1',
        'status': 'draft-pending-owner-review',
        'current_candidate_only': True,
        'production_api_frozen': False,
        'c1_gate_complete': False,
        'probes': [{
            'id': 'test-java-current',
            'consumer_id': 'test-consumer',
            'origin': 'compiled-current-source',
            'class_names': ['example.Consumer'],
            'class_sha256': {'example.Consumer': CLASS_SHA256},
            'references': [METHOD],
        }],
        'declarations': {METHOD: DECLARATION},
        'owner_declarations': {OWNER: OWNER_DECLARATION},
        'enclosing_owner_declarations': {},
    }


class AndroidJvmProfileTest(unittest.TestCase):
    def setUp(self):
        self.profile = profile()
        self.references = {'test-java-current': [METHOD]}
        self.declarations = {METHOD: DECLARATION}
        self.owner_declarations = {OWNER: OWNER_DECLARATION}
        self.enclosing_declarations = {}

    def check(self, profile_value=None, references=None, declarations=None, owners=None,
              enclosing=None, consumers=None):
        return check_profile(
            copy.deepcopy(self.profile) if profile_value is None else profile_value,
            copy.deepcopy(self.references) if references is None else references,
            copy.deepcopy(self.declarations) if declarations is None else declarations,
            copy.deepcopy(self.owner_declarations) if owners is None else owners,
            copy.deepcopy(self.enclosing_declarations) if enclosing is None else enclosing,
            expected_consumer_ids={'test-consumer'} if consumers is None else consumers,
        )

    def test_valid_profile_passes(self):
        result = self.check()
        self.assertEqual(result['status'], 'passed')
        self.assertEqual(result['reference_count'], 1)
        self.assertFalse(result['production_api_frozen'])

    def test_current_register_profile_is_bound_to_both_consumers(self):
        register = json.loads((ROOT / 'fixtures/sdk/c1-preview-api-register.json').read_text(encoding='utf-8'))
        current = json.loads((ROOT / PROFILE).read_text(encoding='utf-8'))
        consumer_ids = {item['id'] for item in register['android_consumers']}
        result = check_profile(current, {
            probe['id']: probe['references'] for probe in current['probes']
        }, current['declarations'], current['owner_declarations'],
            current['enclosing_owner_declarations'],
            expected_consumer_ids=consumer_ids, probe_contract=ANDROID_PROBE_CONTRACT)
        self.assertEqual({probe['consumer_id'] for probe in current['probes']}, consumer_ids)
        self.assertEqual({probe['id'] for probe in current['probes']}, {
            'android-java-current', 'android-kotlin-current', 'android-kotlin-historical-binary',
        })
        self.assertGreaterEqual(result['reference_count'], 20)
        self.assertEqual(result['additional_enclosing_owner_count'], 1)
        self.assertEqual(set(current['enclosing_owner_declarations']), {ENCLOSING_OWNER})
        self.assertTrue(current['current_candidate_only'])

    def test_canonical_probe_contract_cannot_be_trimmed_or_misbound(self):
        current = json.loads((ROOT / PROFILE).read_text(encoding='utf-8'))
        check_probe_contract(current, ANDROID_PROBE_CONTRACT)
        for probe_id in (item['id'] for item in ANDROID_PROBE_CONTRACT):
            changed = copy.deepcopy(current)
            changed['probes'] = [probe for probe in changed['probes'] if probe['id'] != probe_id]
            with self.subTest(removed=probe_id):
                with self.assertRaisesRegex(AssertionError, 'probe contract ids differ'):
                    check_probe_contract(changed, ANDROID_PROBE_CONTRACT)
        changed = copy.deepcopy(current)
        changed['probes'][0]['path'] = 'tools/probes/OtherConsumer.java'
        with self.assertRaisesRegex(AssertionError, 'probe contract mismatch'):
            check_probe_contract(changed, ANDROID_PROBE_CONTRACT)
        changed = copy.deepcopy(current)
        class_name = changed['probes'][0]['class_names'][0]
        changed['probes'][0]['class_sha256'][class_name] = '0' * 64
        with self.assertRaisesRegex(AssertionError, 'probe contract mismatch'):
            check_probe_contract(changed, ANDROID_PROBE_CONTRACT)

    def test_probe_class_digests_must_exactly_cover_class_names(self):
        for mutation in ('missing', 'extra', 'malformed'):
            changed = copy.deepcopy(self.profile)
            probe = changed['probes'][0]
            if mutation == 'missing':
                del probe['class_sha256']
            elif mutation == 'extra':
                probe['class_sha256']['example.Extra'] = 'b' * 64
            else:
                probe['class_sha256']['example.Consumer'] = 'not-a-sha256'
            with self.subTest(mutation=mutation):
                with self.assertRaises(AssertionError):
                    self.check(profile_value=changed)

    def test_changed_consumer_class_bytes_are_rejected(self):
        probe = self.profile['probes'][0]
        check_probe_class_digests(probe, {'example.Consumer': CLASS_SHA256})
        with self.assertRaisesRegex(AssertionError, 'consumer class bytes changed'):
            check_probe_class_digests(probe, {'example.Consumer': 'b' * 64})

    def test_collector_rejects_changed_bytes_before_running_javap(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            package = root / 'classes/example'
            package.mkdir(parents=True)
            (package / 'Consumer.class').write_bytes(b'not-a-real-class')
            artifact = root / 'empty-sdk.jar'
            with zipfile.ZipFile(artifact, 'w'):
                pass
            with self.assertRaisesRegex(AssertionError, 'consumer class bytes changed'):
                collect_observed(
                    self.profile, [artifact], {'test-java-current': [root / 'classes']},
                    javap=str(root / 'javap-must-not-run'))

    def test_duplicate_consumer_class_across_classpath_is_rejected(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            first = root / 'first'
            second = root / 'second'
            for output in (first, second):
                package = output / 'example'
                package.mkdir(parents=True)
                (package / 'Consumer.class').write_bytes(b'probe identity')
            with self.assertRaisesRegex(AssertionError, 'Duplicate consumer class'):
                read_probe_class_digests([first, second])

    def test_collector_requires_exact_probe_classpath_id_set(self):
        current = json.loads((ROOT / PROFILE).read_text(encoding='utf-8'))
        probe_classpaths = {probe['id']: [] for probe in current['probes']}
        check_probe_classpath_ids(current, probe_classpaths)
        for probe_id in probe_classpaths:
            missing = dict(probe_classpaths)
            del missing[probe_id]
            with self.subTest(missing=probe_id):
                with self.assertRaisesRegex(AssertionError, 'classpath ids differ'):
                    check_probe_classpath_ids(current, missing)
        extra = dict(probe_classpaths, unexpected_probe=[])
        with self.assertRaisesRegex(AssertionError, 'classpath ids differ'):
            check_probe_classpath_ids(current, extra)

    def test_optimized_python_cannot_strip_fail_closed_assertions(self):
        result = subprocess.run(
            [sys.executable, '-O', str(ROOT / 'tools/audit_android_jvm_profile.py'), '--help'],
            capture_output=True, text=True, encoding='utf-8', errors='replace', check=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('requires non-optimized Python', result.stderr)

    def test_new_consumer_reference_requires_explicit_profile_update(self):
        references = {'test-java-current': [METHOD, FIELD]}
        with self.assertRaisesRegex(AssertionError, 'consumer JVM reference set changed'):
            self.check(references=references)

    def test_removed_consumer_reference_is_rejected(self):
        references = {'test-java-current': []}
        with self.assertRaisesRegex(AssertionError, 'consumer JVM reference set changed'):
            self.check(references=references)

    def test_missing_artifact_member_is_rejected(self):
        with self.assertRaisesRegex(AssertionError, 'Missing Android JVM declaration'):
            self.check(declarations={})

    def test_changed_member_visibility_or_shape_is_rejected(self):
        declarations = {METHOD: 'public dev.notecore.document.DocumentBudgetCreation validated();'}
        with self.assertRaisesRegex(AssertionError, 'Android JVM declaration drift'):
            self.check(declarations=declarations)

    def test_owner_class_visibility_or_shape_drift_is_rejected(self):
        self.assertEqual(parse_class_declaration('class example.Owner {'), 'class example.Owner {')
        package_private = {
            OWNER: 'final class dev.notecore.document.DocumentBudget {',
        }
        with self.assertRaisesRegex(AssertionError, 'owner declaration drift'):
            self.check(owners=package_private)
        with self.assertRaisesRegex(AssertionError, 'owner declarations must exactly cover'):
            stale = copy.deepcopy(self.profile)
            stale['owner_declarations']['dev/notecore/document/StaleOwner'] = (
                'public final class dev.notecore.document.StaleOwner {')
            self.check(profile_value=stale)

    def test_enclosing_owner_visibility_and_coverage_are_enforced(self):
        registered = copy.deepcopy(self.profile)
        registered['enclosing_owner_declarations'] = {
            ENCLOSING_OWNER: ENCLOSING_DECLARATION,
        }
        observed = {ENCLOSING_OWNER: ENCLOSING_DECLARATION}
        result = self.check(profile_value=registered, enclosing=observed)
        self.assertEqual(result['additional_enclosing_owner_count'], 1)

        drifted = {ENCLOSING_OWNER: 'interface dev.notecore.document.PreviewEdit {'}
        with self.assertRaisesRegex(AssertionError, 'enclosing owner declaration drift'):
            self.check(profile_value=registered, enclosing=drifted)
        with self.assertRaisesRegex(AssertionError, 'enclosing owner set differs'):
            self.check(profile_value=registered, enclosing={})
        with self.assertRaisesRegex(AssertionError, 'enclosing owner set differs'):
            self.check(enclosing=observed)

        overlap = copy.deepcopy(self.profile)
        overlap['enclosing_owner_declarations'] = {OWNER: OWNER_DECLARATION}
        with self.assertRaisesRegex(AssertionError, 'must contain only outer classes'):
            self.check(profile_value=overlap, enclosing={})

    @staticmethod
    def _fake_enclosing_javap(relations):
        def run(javap, args):
            owner = args[-1].replace('.', '/')
            if '-v' not in args:
                return f'public class {owner.replace("/", ".")} {{\n'
            outer = relations.get(owner)
            if outer is None:
                return f'public class {owner.replace("/", ".")} {{\n'
            return (
                f'public class {owner.replace("/", ".")} {{\n}}\n'
                'InnerClasses:\n'
                f'  public static final #1= #2 of #3; // Inner=class {owner} of class {outer}\n'
            )
        return run

    def test_enclosing_chain_recurses_without_duplicating_direct_owner(self):
        child = 'dev/notecore/document/Root$Child$Nested'
        middle = 'dev/notecore/document/Root$Child'
        root = 'dev/notecore/document/Root'
        relations = {child: middle, middle: root}
        runner = self._fake_enclosing_javap(relations)
        with mock.patch('audit_android_jvm_profile._run_javap', side_effect=runner):
            observed = _collect_enclosing_declarations(
                {child, middle}, {}, {}, {}, {child, middle, root}, 'javap', 'candidate.jar')
        self.assertEqual(set(observed), {root})

    def test_enclosing_outer_must_exist_in_candidate_artifacts(self):
        child = 'dev/notecore/document/Child$Nested'
        outer = 'dev/notecore/document/Child'
        runner = self._fake_enclosing_javap({child: outer})
        with mock.patch('audit_android_jvm_profile._run_javap', side_effect=runner):
            with self.assertRaisesRegex(AssertionError, 'missing from the candidate artifacts'):
                _collect_enclosing_declarations(
                    {child}, {}, {}, {}, {child}, 'javap', 'extra-classpath.jar')

    def test_stale_profile_declaration_is_rejected(self):
        stale = copy.deepcopy(self.profile)
        stale['declarations'][FIELD] = FIELD_DECLARATION
        with self.assertRaisesRegex(AssertionError, 'profile declarations must exactly cover'):
            self.check(profile_value=stale)

    def test_probe_and_consumer_cannot_disappear(self):
        with self.assertRaisesRegex(AssertionError, 'Missing observed JVM probes'):
            self.check(references={})
        with self.assertRaisesRegex(AssertionError, 'consumer ids differ'):
            self.check(consumers={'another-consumer'})

    def test_profile_cannot_claim_cross_version_abi_or_freeze(self):
        for key, value in (
            ('current_candidate_only', False),
            ('production_api_frozen', True),
            ('c1_gate_complete', True),
        ):
            changed = copy.deepcopy(self.profile)
            changed[key] = value
            with self.subTest(key=key):
                with self.assertRaises(AssertionError):
                    self.check(profile_value=changed)

    def test_unsafe_or_noncanonical_reference_is_rejected(self):
        for reference in (
            'method ../etc/Owner.m:()V',
            'method Owner.m:()V',
            'field Owner.m:Ldev/notecore/document/DocumentBudget;',
            METHOD + ' ',
        ):
            changed = copy.deepcopy(self.profile)
            changed['probes'][0]['references'] = [reference]
            with self.subTest(reference=reference):
                with self.assertRaises(AssertionError):
                    self.check(profile_value=changed)

    def test_disassembly_parser_keeps_only_sdk_owner_references(self):
        text = f'''
  0: getstatic     #2 // Field {OWNER}.INSTANCE:Ldev/notecore/document/DocumentBudget;
  3: invokevirtual #8 // Method {OWNER}.validated:()Ldev/notecore/document/DocumentBudgetCreation;
  6: invokevirtual #9 // Method java/lang/String.length:()I
  9: invokeinterface #10 // InterfaceMethod {OWNER}.read:()V
 12: invokespecial #11 // Method {OWNER}."<init>":()V
'''
        references = parse_disassembly(text, {OWNER})
        self.assertEqual(references, {
            FIELD,
            METHOD,
            f'method {OWNER}.read:()V',
            f'method {OWNER}.<init>:()V',
        })

    def test_constant_pool_references_keep_jvm_member_kind(self):
        text = f'''
  #1 = Methodref          #2.#3  // {OWNER}.validated:()Ldev/notecore/document/DocumentBudgetCreation;
  #4 = InterfaceMethodref #5.#6  // {OWNER}.read:()V
  #7 = Fieldref           #8.#9  // {OWNER}.INSTANCE:Ldev/notecore/document/DocumentBudget;
  #10 = Methodref         #11.#12 // java/lang/invoke/MethodHandle.invokeExact:()V
'''
        self.assertEqual(parse_disassembly(text, {OWNER}), {
            METHOD,
            f'method {OWNER}.read:()V',
            FIELD,
        })

    def test_new_or_removed_consumer_class_fails_closed(self):
        probe = self.profile['probes'][0]
        check_probe_class_set(probe, ['example.Consumer'])
        with self.assertRaisesRegex(AssertionError, 'class set changed'):
            check_probe_class_set(probe, ['example.Consumer', 'example.Consumer$1'])
        with self.assertRaisesRegex(AssertionError, 'class set changed'):
            check_probe_class_set(probe, [])

    def test_declaration_parser_uses_descriptor_and_constructor_name(self):
        text = f'''Compiled from "DocumentBudget.kt"
public final class {OWNER.replace("/", ".")} {{
  public static final dev.notecore.document.DocumentBudget INSTANCE;
    descriptor: Ldev/notecore/document/DocumentBudget;
  public final dev.notecore.document.DocumentBudgetCreation validated();
    descriptor: ()Ldev/notecore/document/DocumentBudgetCreation;
  public {OWNER.replace("/", ".")}();
    descriptor: ()V
}}
'''
        declarations = parse_declarations(text, OWNER)
        self.assertEqual(parse_class_declaration(text), OWNER_DECLARATION)
        self.assertEqual(declarations[FIELD], FIELD_DECLARATION)
        self.assertEqual(declarations[METHOD], DECLARATION)
        constructor = f'method {OWNER}.<init>:()V'
        self.assertIn(constructor, declarations)
        self.assertEqual(declarations[constructor], f'public {OWNER.replace("/", ".")}();')

    def test_nested_constructor_and_generic_superclass_parsing(self):
        owner = 'dev/notecore/document/PreviewEdit$SelectPen'
        text = '''public final class dev.notecore.document.PreviewEdit$SelectPen {
  public dev.notecore.document.PreviewEdit$SelectPen(int);
    descriptor: (I)V
}
'''
        declarations = parse_declarations(text, owner)
        self.assertIn(f'method {owner}.<init>:(I)V', declarations)
        self.assertEqual(parse_superclass(
            'public final class java.lang.Enum<E extends java.lang.Enum<E>> '
            'extends java.lang.Object implements java.lang.Comparable<E> {'), 'java/lang/Object')

    def test_enclosing_class_selector_ignores_other_inner_classes(self):
        nested = 'dev/notecore/document/PreviewEdit$SelectPen'
        text = f'''Compiled from "PreviewEdit.kt"
public final class dev.notecore.document.PreviewEdit$SelectPen {{
}}
InnerClasses:
  public static final #100= #2 of #24; // Other=class dev/notecore/document/Other$Nested of class dev/notecore/document/Other
  public static final #108= #2 of #6; // SelectPen=class {nested} of class {ENCLOSING_OWNER}
SourceFile: "PreviewEdit.kt"
'''
        self.assertEqual(parse_enclosing_class(text, nested), ENCLOSING_OWNER)
        self.assertIsNone(parse_enclosing_class(
            'public interface dev.notecore.document.PreviewEdit {', ENCLOSING_OWNER))
        with self.assertRaisesRegex(AssertionError, 'Missing named enclosing class relation'):
            parse_enclosing_class('InnerClasses:\n', nested)
        no_dollar = 'dev/notecore/document/Local'
        with self.assertRaisesRegex(AssertionError, 'EnclosingMethod requires explicit review'):
            parse_enclosing_class('EnclosingMethod:\n  #1\n', no_dollar)
        no_dollar_named = (
            f'InnerClasses:\n  #1= #2 of #3; // Nested=class {no_dollar} '
            f'of class {ENCLOSING_OWNER}\n')
        self.assertEqual(parse_enclosing_class(no_dollar_named, no_dollar), ENCLOSING_OWNER)


class AndroidHistoricalJvmDiffTest(unittest.TestCase):
    def setUp(self):
        self.profile = profile()
        self.profile['probes'][0]['origin'] = 'historical-binary-consumer'
        self.references = {'test-java-current': [METHOD]}
        self.declarations = {METHOD: DECLARATION}
        self.owners = {OWNER: OWNER_DECLARATION}
        self.enclosing = {}

    def compare(self, historical_declarations=None, owners=None, enclosing=None,
                references=None, profile_value=None):
        return compare_historical_profile(
            copy.deepcopy(self.profile) if profile_value is None else profile_value,
            copy.deepcopy(self.references) if references is None else references,
            copy.deepcopy(self.declarations) if historical_declarations is None
            else historical_declarations,
            copy.deepcopy(self.owners) if owners is None else owners,
            copy.deepcopy(self.enclosing) if enclosing is None else enclosing,
        )

    def test_identical_declaration_is_observed_but_not_called_compatible(self):
        result = self.compare()
        self.assertEqual(result['declaration_status_counts']['unchanged'], 1)
        self.assertEqual(result['differences'], [])
        self.assertEqual(result['compatibility_verdict'], 'not-assessed')
        self.assertFalse(result['production_api_frozen'])
        self.assertFalse(result['c1_gate_complete'])

    def test_throws_presence_and_exception_list_are_distinct(self):
        illegal_argument = DECLARATION[:-1] + ' throws java.lang.IllegalArgumentException;'
        changed = copy.deepcopy(self.profile)
        changed['declarations'][METHOD] = illegal_argument
        result = self.compare(profile_value=changed)
        self.assertEqual(
            result['declaration_status_counts']['throws_presence_only'], 1)
        self.assertEqual(result['differences'][0]['historical'], DECLARATION)

        illegal_state = DECLARATION[:-1] + ' throws java.lang.IllegalStateException;'
        result = self.compare(
            historical_declarations={METHOD: illegal_state}, profile_value=changed)
        self.assertEqual(
            result['declaration_status_counts']['throws_exception_list_changed'], 1)

    def test_visibility_or_shape_change_is_not_normalized_away(self):
        historical = {
            METHOD: 'public dev.notecore.document.DocumentBudgetCreation validated();'
        }
        result = self.compare(historical_declarations=historical)
        self.assertEqual(
            result['declaration_status_counts']['other_declaration_changed'], 1)
        self.assertEqual(result['differences'][0]['status'], 'other_declaration_changed')

    def test_missing_descriptor_records_same_name_alternatives_without_guessing_identity(self):
        alternative = f'method {OWNER}.validated:()V'
        historical = {alternative: 'public final void validated();'}
        result = self.compare(historical_declarations=historical)
        difference = result['differences'][0]
        self.assertEqual(difference['status'], 'absent_from_historical_public_closure')
        self.assertEqual(difference['same_name_other_collected_public_descriptors'], [alternative])
        self.assertIn('not an exhaustive hierarchy-wide overload search',
                      difference['same_name_diagnostic_scope'])
        self.assertIsNone(difference['historical'])

    def test_owner_header_drift_is_recorded_and_owner_set_is_closed(self):
        historical_owners = {OWNER: 'public class dev.notecore.document.DocumentBudget {'}
        result = self.compare(owners=historical_owners)
        self.assertEqual(len(result['direct_owner_header_differences']), 1)
        with self.assertRaisesRegex(AssertionError, 'owner set differs'):
            self.compare(owners={})

    def test_historical_binary_and_current_source_usage_are_not_conflated(self):
        old_probe = copy.deepcopy(self.profile['probes'][0])
        old_probe.update(id='old-binary', origin='historical-binary-consumer', references=[METHOD])
        current_probe = copy.deepcopy(self.profile['probes'][0])
        current_probe.update(id='current-source', origin='compiled-current-source', references=[FIELD])
        changed = copy.deepcopy(self.profile)
        changed['probes'] = [old_probe, current_probe]
        changed['declarations'] = {METHOD: DECLARATION, FIELD: FIELD_DECLARATION}
        result = self.compare(
            profile_value=changed,
            references={'old-binary': [METHOD], 'current-source': [FIELD]},
            historical_declarations={METHOD: DECLARATION})
        missing = [item for item in result['differences']
                   if item['status'] == 'absent_from_historical_public_closure']
        self.assertEqual(len(missing), 1)
        self.assertEqual(missing[0]['reference'], FIELD)
        self.assertEqual(missing[0]['used_by_probes'], ['current-source'])
        binary = result['historical_binary_direction']
        self.assertEqual(binary['probe_ids'], ['old-binary'])
        self.assertEqual(binary['reference_count'], 1)
        self.assertEqual(binary['declaration_status_counts']['unchanged'], 1)
        self.assertEqual(binary['differences'], [])

    def test_historical_reference_extraction_cannot_silently_drop_an_owner(self):
        with self.assertRaisesRegex(AssertionError, 'reference extraction changed'):
            self.compare(references={'test-java-current': []})

    def run_collector_with_fake_javap(self, runner, artifact_classes=()):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            artifact = root / 'historical-sdk.jar'
            with zipfile.ZipFile(artifact, 'w') as archive:
                for owner in artifact_classes:
                    archive.writestr(f'{owner}.class', b'')
            probe = root / 'consumer.jar'
            probe.write_bytes(b'')
            with mock.patch(
                    'audit_android_jvm_profile.read_probe_class_digests',
                    return_value={'example.Consumer': CLASS_SHA256}), \
                 mock.patch('audit_android_jvm_profile._run_javap', side_effect=runner):
                return collect_observed(
                    self.profile, [artifact], {'test-java-current': [probe]}, javap='javap')

    def test_collector_rejects_a_missing_historical_direct_owner(self):
        def runner(javap, arguments):
            if arguments[-1] == 'example.Consumer':
                return ''
            raise AssertionError(('javap failed; historical owner is absent', arguments[-1]))

        with self.assertRaisesRegex(AssertionError, 'historical owner is absent'):
            self.run_collector_with_fake_javap(runner)

    def test_collector_rejects_a_missing_historical_outer_before_outer_resolution(self):
        def runner(javap, arguments):
            if arguments[-1] == 'example.Consumer':
                return ''
            if '-v' in arguments:
                return (
                    f'public final class {OWNER.replace("/", ".")} {{\n}}\n'
                    'InnerClasses:\n'
                    f'  #1= #2 of #3; // Budget=class {OWNER} of class {ENCLOSING_OWNER}\n'
                )
            return f'public final class {OWNER.replace("/", ".")} {{\n'

        with self.assertRaisesRegex(AssertionError, 'missing from the candidate artifacts'):
            self.run_collector_with_fake_javap(runner, artifact_classes=[OWNER])

    @staticmethod
    def _write_historical_fixture(root):
        records = {}
        for name in ('canvas-core', 'shared-core'):
            payload = f'{name}-classes'.encode()
            aar = root / f'{name}-release.aar'
            with zipfile.ZipFile(aar, 'w') as archive:
                archive.writestr('classes.jar', payload)
            records[name] = {
                'aar_sha256': hashlib.sha256(aar.read_bytes()).hexdigest(),
                'classes_sha256': hashlib.sha256(payload).hexdigest(),
            }
        manifest = root / 'artifacts.json'
        manifest.write_text(json.dumps({'aar': records}), encoding='utf-8')
        return manifest

    def test_historical_aar_and_classes_hashes_are_verified(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            manifest = self._write_historical_fixture(root)
            destination = root / 'extracted'
            jars, provenance = extract_verified_historical_aars(
                [root / 'canvas-core-release.aar', root / 'shared-core-release.aar'],
                manifest, destination)
            self.assertEqual({path.name for path in jars}, {
                'canvas-core-classes.jar', 'shared-core-classes.jar'})
            self.assertFalse(provenance['source_level_attribution_available'])
            self.assertEqual(provenance['manifest_origin'], 'caller-supplied-manifest')
            self.assertIn('Git review and any external trust anchor are not verified',
                          provenance['manifest_trust_root'])

            (root / 'canvas-core-release.aar').write_bytes(b'tampered')
            with self.assertRaisesRegex(AssertionError, 'AAR SHA-256 mismatch'):
                extract_verified_historical_aars(
                    [root / 'canvas-core-release.aar', root / 'shared-core-release.aar'],
                    manifest, destination)

    def test_historical_classes_jar_hash_cannot_be_substituted(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            manifest = self._write_historical_fixture(root)
            data = json.loads(manifest.read_text(encoding='utf-8'))
            data['aar']['shared-core']['classes_sha256'] = '0' * 64
            manifest.write_text(json.dumps(data), encoding='utf-8')
            with self.assertRaisesRegex(AssertionError, 'classes.jar SHA-256 mismatch'):
                extract_verified_historical_aars(
                    [root / 'canvas-core-release.aar', root / 'shared-core-release.aar'],
                    manifest, root / 'extracted')


if __name__ == '__main__':
    unittest.main()
