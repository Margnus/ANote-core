"""Negative and retained-evidence tests for A08 Apple reopen verification."""
from pathlib import Path
import sys
import unittest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'tools'))
from verify_a08_apple_reopen import (  # noqa: E402
    EvidenceError, parse_preview_ncp, verify_journey_source,
)


def sample_rows(point_counts):
    rows = [
        ['NCPREVIEW', '2'],
        ['D', 'document-1', 'AppleUI-test', '2', '3', '11'],
        ['G', 'page-1', 'layer-1', '595.0', '842.0', 'BLANK', '9'],
        ['G', 'page-2', 'layer-2', '595.0', '842.0', 'BLANK', '11'],
    ]
    layers = ['layer-1', 'layer-1', 'layer-2']
    for index, (layer, count) in enumerate(zip(layers, point_counts), start=1):
        rows.append(['S', f'stroke-{index}', layer, str(index), 'MONOLINE', '1',
                     '-16777216', '2.0', str(count), '1.0', '0.0', '0.0', '1.0', '0.0', '0.0'])
        for point in range(count):
            rows.append(['P', str(point + 1), '2.0', '0.5', '1234'])
    rows.append(['END'])
    return rows


def encode(rows):
    return ('\n'.join('\t'.join(row) for row in rows) + '\n').encode('utf-8')


class PreviewNcpEvidenceTest(unittest.TestCase):
    def test_pages_revisions_and_sample_counts_are_parsed(self):
        document = parse_preview_ncp(encode(sample_rows([3, 4, 5])))
        self.assertEqual(document['revision'], 11)
        self.assertEqual(document['page_count'], 2)
        self.assertEqual(document['object_count'], 3)
        self.assertEqual(document['sample_count'], 12)
        self.assertEqual([page['stroke_count'] for page in document['pages']], [2, 1])
        self.assertEqual([page['sample_count'] for page in document['pages']], [7, 5])

    def test_missing_sample_is_rejected(self):
        rows = sample_rows([3, 4, 5])
        sample_index = next(i for i, row in enumerate(rows) if row[0] == 'P')
        del rows[sample_index]
        with self.assertRaises(EvidenceError):
            parse_preview_ncp(encode(rows))

    def test_unknown_stroke_layer_is_rejected(self):
        rows = sample_rows([3, 4, 5])
        stroke_index = next(i for i, row in enumerate(rows) if row[0] == 'S')
        rows[stroke_index][2] = 'unknown-layer'
        with self.assertRaisesRegex(EvidenceError, 'unknown layer'):
            parse_preview_ncp(encode(rows))

    def test_extra_row_after_end_is_rejected(self):
        rows = sample_rows([3, 4, 5])
        rows.append(['P', '1', '2', '3', '4'])
        with self.assertRaises(EvidenceError):
            parse_preview_ncp(encode(rows))


class JourneySourceEvidenceTest(unittest.TestCase):
    def test_retained_journey_contains_required_restart_sequence(self):
        source = (ROOT / 'reports/a08-apple-reopen-20261222/PreviewJourneyUITests.swift').read_text(encoding='utf-8')
        result = verify_journey_source(source)
        self.assertEqual(result['test'], 'testTwoPageInkHistoryBackgroundSaveAndProcessReopen()')
        self.assertEqual(len(result['sequence_verified']), 7)
        with self.assertRaisesRegex(EvidenceError, 'missing journey anchor'):
            verify_journey_source(source.replace('XCUIDevice.shared.press(.home)', '', 1))


if __name__ == '__main__':
    unittest.main()
