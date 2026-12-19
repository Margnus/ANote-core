"""Fail-closed tests for the reviewed Apple SDK signature profile."""
import hashlib
import json
from pathlib import Path
import sys
import unittest

ROOT = Path(__file__).resolve().parents[1]
CI = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT / 'tools'))
sys.path.insert(0, str(CI))

from audit_sdk_type_closure import check_support_profile
from verify_apple_sdk import SUPPORT_PROFILE, inputs


HEADER = '@interface NCPBase : NSObject\n@end\n'


def valid_result():
    return {
        'header_sha256': hashlib.sha256(HEADER.encode('utf-8')).hexdigest(),
        'types': {
            'NCPBase': {
                'classification': 'selected_signature_or_value',
                'selected_members': {},
            },
            'NCPOther': {
                'classification': 'outside_candidate_signature_graph',
                'selected_members': {},
            },
        },
    }


def valid_profile():
    return {
        'schema': 'c1-supported-objc-profile-1',
        'candidate_source_commit': 'test-commit',
        'header_sha256': hashlib.sha256(HEADER.encode('utf-8')).hexdigest(),
        'support': {
            'NCPBase': {'inheritance': ': NSObject', 'members': {}},
        },
        'type_classification': {
            'NCPBase': 'selected_signature_or_value',
            'NCPOther': 'outside_candidate_signature_graph',
        },
    }


class AppleSdkSupportProfileTest(unittest.TestCase):
    def check(self, result, profile):
        return check_support_profile(
            result, HEADER, (json.dumps(profile) + '\n').encode('utf-8'))

    def test_exact_profile_matches(self):
        result = self.check(valid_result(), valid_profile())
        self.assertTrue(result['support_profile']['selected_signatures_matched'])

    def test_selected_member_drift_is_rejected(self):
        profile = valid_profile()
        profile['support']['NCPBase']['members']['value'] = 'changed'
        with self.assertRaisesRegex(AssertionError, 'Selected SDK signature contract'):
            self.check(valid_result(), profile)

    def test_type_classification_drift_is_rejected(self):
        profile = valid_profile()
        profile['type_classification']['NCPOther'] = 'reachable_only_via_other_members'
        with self.assertRaisesRegex(AssertionError, 'Exported SDK type classification'):
            self.check(valid_result(), profile)

    def test_header_identity_drift_is_rejected(self):
        profile = valid_profile()
        profile['header_sha256'] = '0' * 64
        with self.assertRaisesRegex(AssertionError, 'Candidate header differs'):
            self.check(valid_result(), profile)

    def test_profile_and_support_tests_are_wired_into_ci(self):
        relative = SUPPORT_PROFILE.relative_to(ROOT).as_posix()
        source_inputs = inputs()
        self.assertIn(relative, source_inputs)
        self.assertIn('ci/test_apple_sdk_support_profile.py', source_inputs)
        workflow = (ROOT / '.github/workflows/apple-sdk.yml').read_text(encoding='utf-8')
        self.assertIn(relative, workflow)
        self.assertIn('ci/test_apple_sdk*.py', workflow)


if __name__ == '__main__':
    unittest.main()
