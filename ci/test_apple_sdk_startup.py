"""Check fail-closed startup and retained command evidence for the SDK consumer."""
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import Mock, call, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'tools'))
from verify_c1_apple_failure_channels import run_consumer, run_recorded


class AppleSdkStartupTest(unittest.TestCase):
    def test_readiness_precedes_one_recovery_run_on_the_same_binary(self):
        run = Mock(side_effect=[b'C1_SDK_READY\n', b'{"pid": 42}'])
        self.assertEqual(run_consumer(run, 'simulator', 'binary', 'pending', 'committed'), {'pid': 42})
        command = ('xcrun', 'simctl', 'spawn', 'simulator', 'binary')
        self.assertEqual(run.call_args_list, [
            call('consumer-ready', *command, '--ready', timeout=180),
            call('consumer', *command, 'pending', 'committed'),
        ])

    def test_missing_readiness_never_opens_the_fixtures(self):
        run = Mock(return_value=b'')
        with self.assertRaisesRegex(RuntimeError, 'readiness marker'):
            run_consumer(run, 'simulator', 'binary', 'pending', 'committed')
        run.assert_called_once()

    def test_timeout_keeps_both_partial_streams_and_is_raised(self):
        service = 'verify_c1_apple_failure_channels.subprocess.run'
        timeout = subprocess.TimeoutExpired(['simctl'], 60, output=b'partial stdout', stderr=b'partial stderr')
        with TemporaryDirectory() as folder, patch(service, side_effect=timeout) as run:
            output = Path(folder)
            with self.assertRaises(subprocess.TimeoutExpired):
                run_recorded(output, 'consumer', 'simctl')
            self.assertEqual((output / 'consumer.stdout.log').read_bytes(), b'partial stdout')
            self.assertEqual((output / 'consumer.stderr.log').read_bytes(), b'partial stderr')
            run.assert_called_once()
