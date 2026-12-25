import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import MagicMock, patch

sys.path.insert(0, str(Path(__file__).parent))
spec = importlib.util.spec_from_file_location('local', Path(__file__).with_name('local_device_tests.py'))
local = importlib.util.module_from_spec(spec)
spec.loader.exec_module(local)
SHA = 'a' * 40


class LocalDeviceTestsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.result = Path(directory.name) / 'result.json'
        patch.object(local, 'RESULT', self.result).start()
        self.facts = dict(dirty='', memory=9000, processes='')
        patch.object(local, 'git', side_effect=lambda *a: self.facts['dirty'] if a[0] == 'status' else SHA).start()
        patch.object(local, 'free_memory_mb', side_effect=lambda: self.facts['memory']).start()
        patch.object(local, 'processes', side_effect=lambda: self.facts['processes']).start()
        self.addCleanup(patch.stopall)

    def test_run_starts_only_on_a_clean_checkout_with_memory_and_nothing_else_running(self):
        local.check_ready()
        for fact in [dict(dirty=' M app/x.kt'), dict(memory=local.NEEDED_MB - 1),
                     dict(processes='java -cp gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain test'),
                     dict(processes='/sdk/emulator/qemu/linux-x86_64/qemu-system-x86_64-headless -avd x')]:
            with self.subTest(fact), patch.dict(self.facts, fact), self.assertRaises(ValueError):
                local.check_ready()

    def test_report_sends_success_only_for_a_full_pass_of_this_exact_commit(self):
        with patch.object(local, 'send') as send, patch.object(local, 'changed_files', return_value=['app/src/A.kt']):
            with self.assertRaises(ValueError): local.report()
            for saved in [dict(sha='b' * 40, passed=True), dict(sha=SHA, passed=False)]:
                self.result.write_text(json.dumps(saved))
                with self.subTest(saved), self.assertRaises(ValueError): local.report()
            send.assert_not_called()
            self.result.write_text(json.dumps(dict(sha=SHA, passed=True, seconds=1200)))
            local.report()
            self.assertEqual(SHA, send.call_args.args[0])

    def test_only_documentation_needs_no_device_run(self):
        for files, needed in [(['docs/CI.md', 'README_AR.md', 'AGENTS.md'], False), (['docs/CI.md', 'app/src/A.kt'], True),
                              (['scripts/ci_device.py'], True), (['gradle/libs.versions.toml'], True),
                              (['.github/workflows/ci.yml'], True), (['app/src/test/resources/x/README.md'], True), ([], True)]:
            with self.subTest(files): self.assertEqual(needed, local.needs_device(files))

    def test_a_source_file_moved_into_the_documentation_is_still_a_source_change(self):
        patch.stopall()
        with tempfile.TemporaryDirectory() as root:
            def git(*args):
                return subprocess.run(['git', '-c', 'user.name=t', '-c', 'user.email=t@t', *args], cwd=root, check=True, capture_output=True)
            git('init', '-q'); (Path(root) / 'app').mkdir(); (Path(root) / 'docs').mkdir()
            (Path(root) / 'app/A.kt').write_text('class A\n' * 20); git('add', '.'); git('commit', '-qm', 'a')
            git('update-ref', 'refs/remotes/origin/main', 'HEAD'); git('mv', 'app/A.kt', 'docs/A.md'); git('commit', '-qm', 'b')
            with patch.object(local, 'ROOT', Path(root)):
                self.assertTrue(local.needs_device(local.changed_files()))

    def test_a_run_without_the_required_screenshots_is_not_a_pass(self):
        with patch.object(local, 'call', return_value=0), patch.object(local.device, 'bundle'), \
                patch.object(local, 'emulator'), patch.object(local, 'lock'), patch.object(local, 'use_sdk'):
            with self.assertRaises(ValueError): local.run()
            with patch.object(local, 'call', side_effect=lambda command, **_: (self.result.parent / 'm19-a.png').touch() or 0):
                local.run()
        self.assertTrue(json.loads(self.result.read_text())['passed'])

    def test_the_emulator_is_stopped_even_when_adb_hangs(self):
        process = MagicMock()
        process.wait.side_effect = [subprocess.TimeoutExpired('emulator', 30), 0]
        with patch.object(local.device, 'adb', side_effect=subprocess.TimeoutExpired('adb', 30)):
            local.stop(process)
        process.kill.assert_called_once()

    def test_a_failed_part_is_never_recorded_as_a_pass(self):
        parts = []
        def part(command, **_):
            parts.append(command)
            return 1 if '--shard' in command and '2' in command else 0
        with patch.object(local, 'call', side_effect=part), patch.object(local.device, 'bundle'), \
                patch.object(local, 'emulator'), patch.object(local, 'lock'), patch.object(local, 'use_sdk'):
            with self.assertRaises(ValueError): local.run()
        self.assertFalse(json.loads(self.result.read_text())['passed'])
        self.assertEqual(4, sum('--shard' in p for p in parts))  # every part still runs, so one run shows every failure
        self.assertTrue(any('run-lifecycle-suite.sh' in ' '.join(p) for p in parts))


if __name__ == '__main__': unittest.main()
