"""Regression checks for the M-1 optical annotation calculator."""

import csv
from fractions import Fraction
from hashlib import sha256
import json
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from summarize_m1_pen_video import FIELDS, decoded_cadence, decoded_frame_count, summarize


class PenVideoTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.manifest = self.root / 'run.json'
        self.annotations = self.root / 'annotations.csv'
        self.clip = self.root / 'clip.mov'
        self.clip.write_bytes(b'original annotation fixture')
        self.metadata = {'platform': 'iPadOS', 'device': 'Fixture', 'os_build': 'fixture-build',
                         'build_mode': 'Release', 'environment': 'synthetic fixture',
                         'refresh_hz': 120, 'camera_fps': '240', 'commit': 'a' * 40,
                         'candidate_sha256': 'b' * 64, 'fixture_sha256': 'c' * 64}

    def write(self, rows):
        self.manifest.write_text(json.dumps(self.metadata), encoding='utf-8')
        with self.annotations.open('w', encoding='utf-8-sig', newline='') as stream:
            writer = csv.writer(stream)
            writer.writerow(FIELDS)
            writer.writerows(rows)

    def samples(self, delays):
        for index, delay in enumerate(delays):
            first = index * 50
            yield [self.clip.name, first, first + 49, first + 2, first + 2 + delay, '', '']

    def test_120_hz_exact_threshold_and_tail(self):
        rows = list(self.samples([6] * 190 + [7] * 10))
        rows[0][-1] = '0.5'
        self.write(rows)
        result = summarize(self.manifest, self.annotations)
        self.assertEqual(result['latency_ms'], {'p50': 25.0, 'p95': 25.0, 'max': 29.166667})
        self.assertEqual(result['annotated_p95_verdict'], 'within-target')
        self.assertEqual(result['prediction_error_px']['p95'], 0.5)
        self.assertEqual(result['prediction_unmeasured'], 199)
        self.assertEqual(result['clip_sha256'][self.clip.name], sha256(self.clip.read_bytes()).hexdigest())
        self.assertFalse(result['m1_accepted'])
        self.write(self.samples([6] * 189 + [7] * 11))
        self.assertEqual(summarize(self.manifest, self.annotations)['annotated_p95_verdict'], 'over-target')

    def test_60_hz_rational_camera_rate_and_exit_codes(self):
        self.metadata.update(platform='Android', refresh_hz=60, camera_fps='240000/1001')
        for delay, status in ((10, 0), (11, 2)):
            with self.subTest(delay=delay):
                self.write(self.samples([delay] * 200))
                run = subprocess.run([sys.executable, str(Path(__file__).with_name('summarize_m1_pen_video.py')),
                                      '--manifest', str(self.manifest), '--annotations', str(self.annotations)],
                                     capture_output=True, check=False)
                self.assertEqual(run.returncode, status, run.stderr.decode())
                result = json.loads(run.stdout)
                self.assertEqual(result['p95_target_ms'], 45)
                self.assertEqual(result['latency_ms']['p95'], round(delay * 1001 / 240, 6))

    def test_exclusions_cannot_satisfy_minimum(self):
        rows = list(self.samples([1] * 199))
        rows.append([self.clip.name, 9950, 9999, '', '', 'pen obscured', ''])
        self.write(rows)
        result = summarize(self.manifest, self.annotations)
        self.assertEqual(result['annotated_p95_verdict'], 'insufficient-samples')
        self.assertEqual(result['valid_samples'], 199)
        self.assertEqual(result['exclusion_reasons'], {'pen obscured': 1})
        rows[-1][3] = 9950
        self.write(rows)
        with self.assertRaisesRegex(ValueError, 'excluded rows'):
            summarize(self.manifest, self.annotations)

    def test_copied_clip_cannot_reuse_frames(self):
        copy = self.root / 'copy.mov'
        copy.write_bytes(self.clip.read_bytes())
        rows = list(self.samples([2, 3]))
        rows.append([copy.name, 49, 51, 50, 51, '', ''])
        self.write(rows)
        with self.assertRaisesRegex(ValueError, 'overlapping ranges'):
            summarize(self.manifest, self.annotations)
        copy.write_bytes(b'other original clip')
        self.assertEqual(summarize(self.manifest, self.annotations)['valid_samples'], 3)

    @patch('summarize_m1_pen_video.decoded_frame_count', return_value=100)
    def test_decoding_binds_ranges_including_exclusions(self, decode):
        copy = self.root / 'copy.mov'
        copy.write_bytes(self.clip.read_bytes())
        rows = list(self.samples([2]))
        rows.append([copy.name, 50, 99, '', '', 'pen obscured', ''])
        self.write(rows)
        result = summarize(self.manifest, self.annotations, ffprobe='ffprobe')
        self.assertEqual(result['decoded_frame_counts'], {self.clip.name: 100, copy.name: 100})
        self.assertFalse(result['m1_accepted'])
        decode.assert_called_once_with('ffprobe', self.clip.resolve())
        rows[-1][2] = 100
        self.write(rows)
        with self.assertRaisesRegex(ValueError, 'line 3: last frame 100 is outside'):
            summarize(self.manifest, self.annotations, ffprobe='ffprobe')
        self.assertIsNone(summarize(self.manifest, self.annotations)['decoded_frame_counts'])

    @patch('summarize_m1_pen_video.subprocess.run')
    def test_decode_stderr_unknown_count_and_multiple_streams_fail(self, run):
        for streams, stderr, message in (
            ([{'nb_read_frames': '10'}], 'invalid packet', 'could not decode'),
            ([{'nb_read_frames': 'N/A'}], '', 'positive decoded frame count'),
            ([{'nb_read_frames': '10'}, {'nb_read_frames': '20'}], '', 'expected one video stream'),
        ):
            with self.subTest(streams=streams, stderr=stderr):
                run.return_value = subprocess.CompletedProcess(
                    [], 0, json.dumps({'streams': streams}), stderr
                )
                with self.assertRaisesRegex(ValueError, message):
                    decoded_frame_count('ffprobe', self.clip)

    @patch('summarize_m1_pen_video.subprocess.run')
    def test_cadence_checks_frame_intervals_before_latency(self, run):
        self.write(self.samples([2]))
        def frames(time_base, timestamps):
            return subprocess.CompletedProcess([], 0, json.dumps({
                'streams': [{'index': 0, 'time_base': time_base}],
                'frames': [{'stream_index': 0, 'pts': timestamp} for timestamp in timestamps],
            }), '')
        run.return_value = frames('1/24000', [100 * frame for frame in range(50)])
        summary = summarize(self.manifest, self.annotations, ffprobe='ffprobe', verify_cadence=True)
        self.assertEqual(summary['decoded_frame_counts'], {self.clip.name: 50})
        self.assertEqual(summary['decoded_cadence'][self.clip.name]['max_timestamp_error_ticks'], '0')
        for timestamps, time_base in (([0, 100, 300], '1/24000'),
                                      ([0, 100, 100], '1/24000'), ([0, 1, 3], '1/240')):
            with self.subTest(timestamps=timestamps):
                run.return_value = frames(time_base, timestamps)
                with self.assertRaisesRegex(ValueError, 'cadence differs'):
                    summarize(self.manifest, self.annotations, ffprobe='ffprobe', verify_cadence=True)
        run.return_value = frames('1/1000', [0, 4, 8, 13, 17])
        sample = decoded_cadence('ffprobe', self.clip, Fraction(240000, 1001))
        self.assertGreater(Fraction(sample['max_timestamp_error_ticks']), 0)
        with self.assertRaisesRegex(ValueError, 'requires ffprobe'):
            summarize(self.manifest, self.annotations, verify_cadence=True)

    def test_rejects_invalid_frames_link_and_refresh_mode(self):
        rows = list(self.samples([2]))
        rows[0][4] = 1
        self.write(rows)
        with self.assertRaisesRegex(ValueError, 'ordered inside'):
            summarize(self.manifest, self.annotations)
        self.write([['missing.mov', 0, 49, 2, 3, '', '']])
        with self.assertRaisesRegex(ValueError, 'missing or empty'):
            summarize(self.manifest, self.annotations)
        self.metadata['refresh_hz'] = 90
        self.write(self.samples([2]))
        with self.assertRaisesRegex(ValueError, '60 or 120 Hz'):
            summarize(self.manifest, self.annotations)


if __name__ == '__main__':
    unittest.main()
