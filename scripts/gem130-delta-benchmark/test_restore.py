"""Network-free checks that only the requested archive can reach pg_restore."""
import contextlib
import hashlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

import restore


class RestoreTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.dump = Path(temporary.name) / 'source.dump'
        self.dump.write_bytes(b'SOURCE-A')
        self.staged = None
        self.copy_failure = False
        self.info = {
            'Config': {'Labels': {'codex.task': 'gem130-delta'}},
            'HostConfig': {'NetworkMode': 'none'},
            'Image': 'test-postgres-image',
            'Mounts': [{'Destination': '/var/lib/postgresql/data',
                        'Name': 'gem130-delta-data-20261205'}],
        }
        self.public_tables = '0'
        self.process = Mock(returncode=0)
        self.process.poll.return_value = 0
        self.restore_process = self.enterContext(patch.object(restore.subprocess, 'Popen', return_value=self.process))
        self.outputs = self.enterContext(patch.object(restore.subprocess, 'check_output', side_effect=self.output))
        self.stage = self.enterContext(patch.object(restore.subprocess, 'run', side_effect=self.copy))
        self.enterContext(patch.object(restore.sys, 'argv', ['restore.py', str(self.dump)]))
        self.enterContext(contextlib.redirect_stdout(io.StringIO()))

    def output(self, command, **kwargs):
        self.assertEqual(command[:len(restore.DOCKER)], restore.DOCKER)
        if command[3] == 'inspect':
            return json.dumps([self.info])
        if 'psql' in command:
            return self.public_tables
        if 'stat' in command:
            return str(len(self.staged))
        if 'sha256sum' in command:
            return hashlib.sha256(self.staged).hexdigest() + '  /data/gem130-source.dump\n'
        self.fail(f'Unexpected command: {command}')

    def copy(self, command, **kwargs):
        self.assertIn('--no-clobber', command)
        if self.copy_failure:
            raise subprocess.CalledProcessError(1, command)
        # Model cp --no-clobber: a successful exit does not imply a new copy.
        if self.staged is None:
            self.staged = self.dump.read_bytes()
        return subprocess.CompletedProcess(command, 0)

    def test_equal_sized_stale_archive_never_reaches_restore(self):
        self.staged = b'STALE--B'
        self.assertEqual(len(self.staged), self.dump.stat().st_size)
        with self.assertRaisesRegex(SystemExit, 'SHA-256 differs'):
            restore.main()
        self.restore_process.assert_not_called()

    def test_fresh_stage_restores_only_verified_requested_archive(self):
        restore.main()
        self.assertEqual(self.staged, self.dump.read_bytes())
        self.restore_process.assert_called_once()
        command = self.restore_process.call_args.args[0]
        self.assertEqual(command[-1], '/data/gem130-source.dump')
        self.assertIn(f'container:{restore.CONTAINER}', command)
        self.assertEqual(len(list(self.dump.parent.glob('*.restore-*.log'))), 1)

    def test_identical_existing_stage_is_safe_to_reuse(self):
        self.staged = self.dump.read_bytes()
        restore.main()
        self.restore_process.assert_called_once()

    def test_copy_failure_stops_before_restore(self):
        self.copy_failure = True
        with self.assertRaises(subprocess.CalledProcessError):
            restore.main()
        self.restore_process.assert_not_called()

    def test_corrupted_short_stage_stops_before_restore(self):
        self.staged = b'bad'
        with self.assertRaisesRegex(SystemExit, 'size differs'):
            restore.main()
        self.restore_process.assert_not_called()

    def test_container_and_database_guards_still_prevent_staging(self):
        cases = ['label', 'network', 'volume', 'database']
        for case in cases:
            with self.subTest(case=case):
                previous = json.loads(json.dumps(self.info))
                if case == 'label':
                    self.info['Config']['Labels']['codex.task'] = 'another-task'
                elif case == 'network':
                    self.info['HostConfig']['NetworkMode'] = 'bridge'
                elif case == 'volume':
                    self.info['Mounts'][0]['Name'] = 'another-volume'
                else:
                    self.public_tables = '1'
                with self.assertRaises(SystemExit):
                    restore.main()
                self.stage.assert_not_called()
                self.restore_process.assert_not_called()
                self.info = previous
                self.public_tables = '0'


if __name__ == '__main__':
    unittest.main()
