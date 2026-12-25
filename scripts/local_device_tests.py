"""The full device run on the owner's machine, before a pull request is opened (docs/CI.md).

run     build the APKs, then run every device test of CI on one fresh emulator
report  send the result of this commit to GitHub, where the merge rule waits for it
"""
import argparse
import contextlib
import fcntl
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys
import tempfile
import time

import ci_device as device

ROOT = device.ROOT
RESULT = ROOT / 'app/build/reports/device-ci/local-run.json'
CONTEXT = 'device-tests'
PORT = 5580
NEEDED_MB = 8000  # one emulator uses about 6 GB; the rest stays for the machine's own services
BUSY = ('GradleWrapperMain', 'GradleWorkerMain', 'qemu-system-')


def git(*args):
    return subprocess.check_output(['git', *args], cwd=ROOT, text=True).strip()


def free_memory_mb():
    fields = dict(line.split(':', 1) for line in Path('/proc/meminfo').read_text().splitlines())
    return int(fields['MemAvailable'].split()[0]) // 1024


def processes():
    return subprocess.check_output(['ps', '-eo', 'args='], text=True)


def call(command, **options):
    return subprocess.run(command, cwd=ROOT, **options).returncode


def check_ready():
    if git('status', '--porcelain'): raise ValueError('Commit first: the run proves one exact commit')
    running = [name for name in BUSY if name in processes()]
    if running: raise ValueError(f'A build or an emulator is already running: {running}')
    if free_memory_mb() < NEEDED_MB: raise ValueError(f'Only {free_memory_mb()} MB of memory is free, {NEEDED_MB} needed')


@contextlib.contextmanager
def lock():
    with open(Path(tempfile.gettempdir()) / 'masroof-device-tests.lock', 'w') as handle:
        try: fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError: raise ValueError('Another device run is in progress') from None
        yield


def stop(process):
    with contextlib.suppress(subprocess.TimeoutExpired): device.adb('emu', 'kill', check=False)
    try: process.wait(timeout=30)
    except subprocess.TimeoutExpired: process.kill(); process.wait()


@contextlib.contextmanager
def emulator():
    sdk = Path(os.environ['ANDROID_HOME'])
    config = json.loads(device.CONFIG.read_text())
    with tempfile.TemporaryDirectory(prefix='masroof-avd-', dir=Path.home() / '.cache') as avd:
        os.environ.update(ANDROID_AVD_HOME=avd, ANDROID_SERIAL=f'emulator-{PORT}')
        subprocess.run([sdk / 'cmdline-tools/latest/bin/avdmanager', '-s', 'create', 'avd', '-n', 'masroof', '-d', 'pixel_2',
                        '-k', f"system-images;android-{config['imageVersion']};google_apis;x86_64"], input='no\n', text=True, check=True)
        # An outdated avdmanager writes android-0 here, and Android 37 then restarts forever.
        if f"target=android-{config['imageVersion']}" not in (Path(avd) / 'masroof.ini').read_text().split():
            raise ValueError('avdmanager does not know this image; update cmdline-tools')
        with (ROOT / 'app/build/reports/device-ci/emulator.log').open('w') as log:
            process = subprocess.Popen(
                [sdk / 'emulator/emulator', '-avd', 'masroof', '-port', str(PORT), '-memory', '4096', '-cores', '6', '-no-window',
                 '-gpu', 'swiftshader_indirect', '-noaudio', '-no-boot-anim', '-no-snapshot', '-partition-size', '8192'],
                stdout=log, stderr=subprocess.STDOUT)
            try:
                deadline = time.monotonic() + 180
                while device.adb('shell', 'getprop', 'sys.boot_completed', check=False).stdout.strip() != '1':
                    if process.poll() is not None or time.monotonic() > deadline: raise ValueError('The emulator did not boot')
                    time.sleep(2)
                for name in ['window_animation_scale', 'transition_animation_scale', 'animator_duration_scale']:
                    device.adb('shell', 'settings', 'put', 'global', name, '0')
                yield
            finally:
                stop(process)


def use_sdk():
    lines = (ROOT / 'local.properties').read_text().splitlines()
    sdk = next(line.split('=', 1)[1] for line in lines if line.startswith('sdk.dir='))
    os.environ.update(ANDROID_HOME=sdk, ANDROID_SDK_ROOT=sdk, PATH=f"{sdk}/platform-tools:{os.environ['PATH']}")


def run():
    with lock():
        check_ready()
        use_sdk()
        sha, started = git('rev-parse', 'HEAD'), time.monotonic()
        shutil.rmtree(RESULT.parent, ignore_errors=True)
        RESULT.parent.mkdir(parents=True)
        if call(['./gradlew', '--no-daemon', '--max-workers=2', ':app:assembleDebug', ':app:assembleDebugAndroidTest']):
            raise ValueError('The build failed')
        device.bundle()
        shards = json.loads(device.CONFIG.read_text())['shards']
        parts = [[sys.executable, 'scripts/ci_device.py', 'run', '--shard', str(i)] for i in range(shards)]
        parts.append(['bash', '.github/scripts/run-lifecycle-suite.sh', 'production', 'test'])
        with emulator():
            failed = [' '.join(part[1:]) for part in parts
                      if call(part, env=dict(os.environ, CI_DEVICE_BUNDLE='app/build/ci-device'))]
        if not any(RESULT.parent.rglob('m19-*.png')): failed.append('statement reconciliation screenshots')  # as emulator-smoke
        passed = not failed and git('rev-parse', 'HEAD') == sha and not git('status', '--porcelain')
        RESULT.write_text(json.dumps(dict(sha=sha, passed=passed, failed=failed, seconds=int(time.monotonic() - started))))
        if not passed: raise ValueError(f'Device run failed: {failed or "the checkout changed during the run"}')
        print(f'PASS: every device test on {sha} in {int(time.monotonic() - started)}s')


def changed_files():
    return git('diff', '--name-only', '--no-renames', 'origin/main...HEAD').splitlines()


def needs_device(files):
    return not files or not all(f.startswith('docs/') or ('/' not in f and f.endswith('.md')) for f in files)


def send(sha, description):
    subprocess.run(['gh', 'api', f'repos/{{owner}}/{{repo}}/statuses/{sha}', '-f', 'state=success', '-f', f'context={CONTEXT}',
                    '-f', f'description={description}', '--silent'], cwd=ROOT, check=True)


def report():
    sha = git('rev-parse', 'HEAD')
    if not needs_device(changed_files()):
        send(sha, 'Documentation only, no device run needed')
        return
    saved = json.loads(RESULT.read_text()) if RESULT.exists() else {}
    if saved.get('sha') != sha or saved.get('passed') is not True:
        raise ValueError(f'No full pass for {sha}: run the device tests first')
    send(sha, f"Every device test passed locally in {saved['seconds'] // 60} min")


if __name__ == '__main__':
    signal.signal(signal.SIGTERM, lambda *_: sys.exit('Stopped'))  # so a stopped run still removes its emulator
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument('command', choices=['run', 'report'])
    try: dict(run=run, report=report)[p.parse_args().command]()
    except (ValueError, OSError, subprocess.CalledProcessError) as e: sys.exit(str(e))
