"""Keep evidence when a disposable simulator command times out."""
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'tools'))
from verify_apple_sqlite_s2 import run_recorded


class AppleSqliteCommandTest(unittest.TestCase):
    def test_timeout_retains_partial_streams_without_retry(self):
        command = ('xcrun', 'simctl', 'spawn', 'guest', 'probe', 'ready')
        error = subprocess.TimeoutExpired(command, 180, output=b'partly started\n', stderr=b'guest stderr\n')
        with TemporaryDirectory() as folder, patch('verify_apple_sqlite_s2.subprocess.run', side_effect=error) as run:
            log = Path(folder) / 'commands.log'
            with self.assertRaises(subprocess.TimeoutExpired):
                run_recorded(log, *command, timeout=180)
            self.assertEqual(log.read_text(encoding='utf-8'),
                             'TIMEOUT 180s xcrun simctl spawn guest probe ready\npartly started\nguest stderr\n\n')
            run.assert_called_once()

    def test_expected_process_kill_retains_the_probe_receipt(self):
        command = ('xcrun', 'simctl', 'spawn', 'guest', 'probe', 'staging-cut-first')
        cut = subprocess.CompletedProcess(command, 137, 'CUT staging-cut-first\n', '')
        with TemporaryDirectory() as folder, patch('verify_apple_sqlite_s2.subprocess.run', return_value=cut):
            log = Path(folder) / 'commands.log'
            self.assertEqual(run_recorded(log, *command, codes=(137,)), 'CUT staging-cut-first')
            self.assertTrue(log.read_text(encoding='utf-8').startswith('137 xcrun '))
