"""Fail-closed tests for the preview consumer/API adoption register."""

import copy
import json
from pathlib import Path
import sys
import unittest

ROOT = Path(__file__).resolve().parents[1]
CI = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT / 'tools'))
sys.path.insert(0, str(CI))

from audit_sdk_api_register import (  # noqa: E402
    REGISTER, audit, check_register, imported_fqn, read_imports,
)
import verify_android_sdk  # noqa: E402
import verify_apple_sdk  # noqa: E402


class SdkApiRegisterTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.register = json.loads((ROOT / REGISTER).read_text(encoding='utf-8'))
        cls.profile = json.loads((ROOT / cls.register['apple_profile']).read_text(encoding='utf-8'))
        cls.observed = {
            consumer['path']: list(consumer['imports'])
            for consumer in cls.register['android_consumers']
        }

    def check(self, register=None, profile=None, observed=None):
        return check_register(
            copy.deepcopy(self.register) if register is None else register,
            copy.deepcopy(self.profile) if profile is None else profile,
            copy.deepcopy(self.observed) if observed is None else observed,
        )

    def test_current_register_matches_consumers_and_profile(self):
        result = audit(ROOT)
        self.assertEqual(result['status'], 'passed')
        self.assertEqual(result['android_consumer_type_count'], 16)
        apple = result['apple_profile']
        self.assertEqual(apple['selected_types'], 58)
        self.assertEqual(apple['selected_members'], 213)
        self.assertEqual(apple['classified_types'], 168)
        self.assertEqual(apple['classification_counts'], {
            'outside_candidate_signature_graph': 83,
            'reachable_only_via_other_members': 27,
            'selected_signature_or_value': 58,
        })
        self.assertFalse(result['production_api_frozen'])
        self.assertFalse(result['c1_gate_complete'])

    def test_wrapper_inputs_cover_every_audited_source(self):
        audited = set(audit(ROOT)['source_sha256'])
        for module in (verify_android_sdk, verify_apple_sdk):
            with self.subTest(module=module.__name__):
                missing = audited - set(module.inputs())
                self.assertEqual(missing, set(), 'Audited files missing from wrapper source hash')

    def test_new_android_import_requires_register_and_profile_adoption(self):
        register = copy.deepcopy(self.register)
        observed = copy.deepcopy(self.observed)
        path = register['android_consumers'][0]['path']
        added = 'dev.notecore.document.PreviewSaveLedger'
        register['android_consumers'][0]['imports'].append(added)
        register['android_consumers'][0]['imports'].sort()
        observed[path].append(added)
        with self.assertRaisesRegex(AssertionError, 'outside selected Apple signature profile'):
            self.check(register=register, observed=observed)

    def test_source_import_addition_without_register_change_is_rejected(self):
        observed = copy.deepcopy(self.observed)
        path = self.register['android_consumers'][0]['path']
        source = (ROOT / path).read_text(encoding='utf-8')
        marker = 'import dev.notecore'
        index = source.index(marker)
        added = 'dev.notecore.document.PreviewSaveLedger'
        changed_source = source[:index] + f'import {added};\n' + source[index:]
        observed[path] = read_imports(changed_source)
        with self.assertRaisesRegex(AssertionError, 'Android consumer import set changed'):
            self.check(observed=observed)

    def test_removed_or_unreviewed_import_is_rejected(self):
        observed = copy.deepcopy(self.observed)
        path = self.register['android_consumers'][0]['path']
        observed[path] = observed[path][:-1]
        with self.assertRaisesRegex(AssertionError, 'Android consumer import set changed'):
            self.check(observed=observed)

    def test_wildcard_static_and_multiline_imports_are_rejected(self):
        with self.assertRaisesRegex(AssertionError, 'Wildcard dev.notecore imports'):
            read_imports('import dev.notecore.document.*\n')
        with self.assertRaisesRegex(AssertionError, 'Static dev.notecore imports'):
            read_imports('import static dev.notecore.document.DocumentBudget.validated;\n')
        for source in (
            'import\ndev.notecore.document.PreviewSaveLedger;\n',
            'import static\ndev.notecore.document.DocumentBudget.validated;\n',
        ):
            with self.subTest(source=source):
                with self.assertRaisesRegex(AssertionError, 'Unsupported multiline or incomplete import'):
                    read_imports(source)

    def test_import_scanner_handles_same_line_and_ignores_non_code_tokens(self):
        budget = 'dev.notecore.document.DocumentBudget'
        edit = 'dev.notecore.document.PreviewEdit'
        same_line = (
            f'package sample; import other.Ignored; import {budget}; import {edit};\n'
        )
        self.assertEqual(read_imports(same_line), sorted([budget, edit]))

        masked = (
            '// import dev.notecore.document.PreviewSaveLedger\n'
            '/* import dev.notecore.document.PreviewSaveLedger */\n'
            'val text = "import dev.notecore.document.PreviewSaveLedger"\n'
            'val raw = """\nimport dev.notecore.document.PreviewSaveLedger\n"""\n'
            f'  import {budget}\n'
        )
        self.assertEqual(read_imports(masked), [budget])

    def test_kotlin_alias_is_part_of_registered_import_declaration(self):
        fqn = 'dev.notecore.document.DocumentBudget'
        declaration = f'{fqn} as Budget'
        self.assertEqual(read_imports(f'import {declaration}\n'), [declaration])
        self.assertEqual(imported_fqn(declaration), fqn)

    def test_explicit_empty_register_is_not_replaced_by_fixture(self):
        with self.assertRaises(KeyError):
            self.check(register={})

    def test_support_and_type_classification_must_agree(self):
        profile = copy.deepcopy(self.profile)
        name = next(iter(profile['support']))
        del profile['support'][name]
        with self.assertRaisesRegex(AssertionError, 'Support members and selected type classification'):
            self.check(profile=profile)

    def test_register_cannot_silently_claim_production_freeze(self):
        register = copy.deepcopy(self.register)
        register['production_api_frozen'] = True
        with self.assertRaisesRegex(AssertionError, 'cannot claim production API freeze'):
            self.check(register=register)


if __name__ == '__main__':
    unittest.main()
