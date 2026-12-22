"""Keep evidence when a disposable simulator command times out."""
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import MagicMock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'tools'))
from verify_apple_sqlite_s2 import (  # noqa: E402
    capture_process_diagnostics, related_processes, run_recorded,
)


class AppleSqliteCommandTest(unittest.TestCase):
    command = ('xcrun', 'simctl', 'spawn', 'guest', 'probe', 'ready')

    def timeout_process(self, error):
        process = MagicMock()
        process.pid = 4242
        process.communicate.side_effect = error
        process.wait.return_value = 0
        return process

    def test_timeout_retains_partial_streams_without_retry(self):
        error = subprocess.TimeoutExpired(self.command, 180, output=b'partly started\n', stderr=b'guest stderr\n')
        process = self.timeout_process(error)
        with TemporaryDirectory() as folder, \
                patch('verify_apple_sqlite_s2.subprocess.Popen', return_value=process) as popen, \
                patch('verify_apple_sqlite_s2.capture_process_diagnostics') as diagnostics:
            log = Path(folder) / 'commands.log'
            with self.assertRaises(subprocess.TimeoutExpired):
                run_recorded(log, *self.command, timeout=180)
            text = log.read_text(encoding='utf-8')
            self.assertTrue(text.startswith('START '))
            self.assertIn('timeout=180s xcrun simctl spawn guest probe ready', text)
            self.assertIn('TIMEOUT 180s elapsed=', text)
            self.assertIn('pid=4242', text)
            self.assertIn('partly started\nguest stderr', text)
            popen.assert_called_once()
            process.communicate.assert_called_once_with(timeout=180)
            diagnostics.assert_called_once_with(log, 4242, ())
            process.kill.assert_called_once()
            process.wait.assert_called_once_with(timeout=10)

    def test_process_sample_is_attempted_before_kill_and_failure_does_not_mask_timeout(self):
        error = subprocess.TimeoutExpired(self.command, 60)
        process = self.timeout_process(error)
        events = []
        process.kill.side_effect = lambda: events.append('kill')

        def fail_diagnostics(*args):
            events.append('sample')
            raise OSError('diagnostic disk full')

        with TemporaryDirectory() as folder, \
                patch('verify_apple_sqlite_s2.subprocess.Popen', return_value=process), \
                patch('verify_apple_sqlite_s2.capture_process_diagnostics', side_effect=fail_diagnostics):
            log = Path(folder) / 'commands.log'
            with self.assertRaises(subprocess.TimeoutExpired):
                run_recorded(log, *self.command)
            self.assertEqual(events, ['sample', 'kill'])
            self.assertIn('TIMEOUT DIAGNOSTIC FAILED OSError', log.read_text(encoding='utf-8'))

    def test_expected_process_kill_retains_the_probe_receipt(self):
        process = MagicMock()
        process.returncode = 137
        process.communicate.return_value = ('CUT staging-cut-first\n', '')
        with TemporaryDirectory() as folder, \
                patch('verify_apple_sqlite_s2.subprocess.Popen', return_value=process):
            log = Path(folder) / 'commands.log'
            self.assertEqual(run_recorded(log, *self.command, codes=(137,)), 'CUT staging-cut-first')
            text = log.read_text(encoding='utf-8')
            self.assertIn('137 xcrun simctl spawn guest probe ready', text)
            self.assertIn('CUT staging-cut-first', text)

    def test_process_selection_keeps_only_tree_and_exact_temporary_binary(self):
        ps = ''' 10     1 SS  01:02 /usr/bin/xcrun simctl spawn guest /tmp/work/SqliteS2Apple ready
 11    10 S   01:01 /usr/bin/simctl spawn guest /tmp/work/SqliteS2Apple ready
 20     1 S   05:00 /tmp/other/SqliteS2Apple oversize
 30     1 R   00:01 /private/tmp/work/SqliteS2Apple oversize
'''
        result = subprocess.CompletedProcess(('ps',), 0, ps, '')
        with patch('verify_apple_sqlite_s2.subprocess.run', return_value=result):
            rows = related_processes(10, ('/private/tmp/work/SqliteS2Apple',))
        selected = {pid: reason for pid, _, reason in rows}
        self.assertEqual(selected, {10: 'tree', 11: 'tree', 30: 'marker'})

    def test_process_snapshot_does_not_write_full_argv_to_commands_log(self):
        ps = '10 1 SS 01:02 xcrun simctl spawn guest /private/tmp/secret/SqliteS2Apple oversize\n'
        result = subprocess.CompletedProcess(('ps',), 0, ps, '')
        with TemporaryDirectory() as folder, \
                patch('verify_apple_sqlite_s2.subprocess.run', return_value=result):
            log = Path(folder) / 'commands.log'
            capture_process_diagnostics(
                log, 10, ('/private/tmp/secret/SqliteS2Apple',),
                sample_path='/nonexistent/sample')
            text = log.read_text(encoding='utf-8')
            self.assertIn('10 1 SS 01:02 tree', text)
            self.assertNotIn('/private/tmp/secret', text)
            self.assertNotIn('oversize', text)

    def test_ps_failure_is_contained(self):
        result = subprocess.CompletedProcess(('ps',), 1, '', 'ps failed')
        with TemporaryDirectory() as folder, \
                patch('verify_apple_sqlite_s2.subprocess.run', return_value=result):
            log = Path(folder) / 'commands.log'
            capture_process_diagnostics(log, 10, sample_path='/nonexistent/sample')
            self.assertIn('TIMEOUT PROCESS SNAPSHOT FAILED RuntimeError',
                          log.read_text(encoding='utf-8'))


if __name__ == '__main__':
    unittest.main()
