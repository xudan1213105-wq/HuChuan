"""Synthetic, sequential Windows loopback benchmark. Run from a signed-in desktop."""
import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import random
import re
import shutil
import subprocess
import tempfile
import time
import uuid

import requests
from pywinauto import Application
import pywintypes
import win32api
import win32con
import win32event
import win32security
import winerror

from series import InvalidRun, check, compare

ROOT = Path(__file__).resolve().parents[2]
MIB = 1024 * 1024
BLOCK = 128 * 1024
DEFAULT_EXE = 'out/fixes-20261213-1797144370/HuChuan.exe'


@contextmanager
def test_channel():
    # Same session-scoped mutex as tools/e2e/test.ps1. Hold across all pairs.
    lock = win32event.CreateMutex(None, False, r'Local\HuChuan.LocalTest.QA')
    try:
        status = win32event.WaitForSingleObject(lock, 0)
        check(status in (win32event.WAIT_OBJECT_0, win32event.WAIT_ABANDONED),
              'local test channel busy: wait for loopback or E2E to finish')
        try:
            yield
        finally:
            win32event.ReleaseMutex(lock)
    finally:
        lock.Close()


def check_instance():
    # Also refuse an already-running standalone --local-test (App.xaml.cs).
    token = win32security.OpenProcessToken(win32api.GetCurrentProcess(), win32con.TOKEN_QUERY)
    try:
        sid = win32security.GetTokenInformation(token, win32security.TokenUser)[0]
        name = r'Local\HuChuan.Native.' + win32security.ConvertSidToStringSid(sid) + '.Test'
    finally:
        token.Close()
    try:
        existing = win32event.OpenMutex(win32event.SYNCHRONIZE, False, name)
    except pywintypes.error as exc:
        if exc.winerror != winerror.ERROR_FILE_NOT_FOUND:
            raise
    else:
        existing.Close()
        raise InvalidRun('standalone local test instance already running')


def sha(path):
    with path.open('rb') as data:
        return hashlib.file_digest(data, 'sha256').hexdigest()


def make_data(root, label, count, size):
    rng = random.Random('hu-chuan-v1:' + label)
    paths = []
    for idx in range(count):
        path = root / f'{label}-{idx:03d}.bin'
        with path.open('xb') as f:
            for start in range(0, size, BLOCK):
                f.write(rng.randbytes(min(BLOCK, size - start)))
        paths.append(path)
    return paths


def verify(paths, folder, expected):
    for source in paths:
        actual = folder / source.name
        check(actual.is_file() and actual.stat().st_size == source.stat().st_size,
              'missing output or wrong length: ' + source.name)
        check(sha(actual) == expected[source.name], 'SHA-256 mismatch: ' + source.name)


class Client:
    def __init__(self, window, session):
        # Only the window owned by this temporary child process. No screenshots or clipboard.
        label = window.child_window(auto_id='AppHeading').window_text()
        check('仅本机测试' in label, 'not the local test build')
        check('127.0.0.1' in window.child_window(auto_id='NetworkText').window_text(),
              'unexpected network selection')
        address = window.child_window(auto_id='Address').window_text()
        match = re.fullmatch(r'http://127\.0\.0\.1:([0-9]{1,5})/?', address)
        check(match and 0 < int(match[1]) < 65536, 'not a loopback test URL')
        self.base = 'http://127.0.0.1:' + match[1] + '/api/'
        self.session = session
        session.trust_env = False
        session.headers.update({'X-HuChuan': '1', 'Accept-Encoding': 'identity'})
        pin = window.child_window(auto_id='PairCode').window_text().replace(' ', '')
        check(re.fullmatch(r'[0-9]{6}', pin), 'test code not displayed')
        with self.call('POST', 'pair', 204, headers={'X-Pair': pin}):
            pass

    def call(self, method, endpoint, expected=200, **kwargs):
        response = self.session.request(method, self.base + endpoint,
                                        timeout=(4, 45), allow_redirects=False, **kwargs)
        if response.status_code != expected:
            response.close()
            raise InvalidRun(f'{method} {endpoint.split("/")[0]} HTTP {response.status_code}')
        return response

    def offers(self):
        with self.call('GET', 'files') as response:
            return {f['name']: f['id'] for f in response.json()['files']}

    def upload(self, source, operation):
        headers = {'Content-Type': 'application/octet-stream',
                   'X-File-Name': source.name, 'X-Transfer-Id': operation}
        with source.open('rb') as stream, self.call('POST', 'upload', headers=headers, data=stream) as reply:
            receipt = reply.json()
            check(receipt['name'] == source.name and receipt['size'] == source.stat().st_size,
                  'server did not confirm expected file')

    def download(self, offer, target):
        with self.call('GET', 'get/' + offer, stream=True) as response, target.open('xb') as out:
            for chunk in response.iter_content(BLOCK):
                out.write(chunk)


def throughput(seconds, total):
    return {'elapsed_ms': round(seconds * 1000, 3),
            'MiB_per_sec': round(total / MIB / seconds, 2)}


def benchmark(client, proc, exe, folder, batches, sink):
    check(not client.offers(), 'test instance not empty')
    files = [path for paths in batches.values() for path in paths]
    check(proc.poll() is None, 'test process stopped')
    # Exercise the normal Explorer entry point, after pairing. No user data is selected.
    subprocess.run([str(exe), '--local-test', *map(str, files)], cwd=folder,
                   check=True, timeout=20)
    offers = client.offers()
    check(set(offers) == {f.name for f in files} and
          all(re.fullmatch('[a-f0-9]{32}', value) for value in offers.values()),
          'Explorer test handoff did not publish exactly the generated files')
    inbox = folder / 'test-inbox'
    rows = []
    for label, paths in batches.items():
        expected = {f.name: sha(f) for f in paths}
        operations = [uuid.uuid4().hex for _ in paths]
        total = sum(f.stat().st_size for f in paths)
        start = time.perf_counter()
        for path, operation in zip(paths, operations):
            client.upload(path, operation)
        upload = time.perf_counter() - start
        verify(paths, inbox, expected)
        start = time.perf_counter()
        for path in paths:
            client.download(offers[path.name], sink / path.name)
        download = time.perf_counter() - start
        verify(paths, sink, expected)
        digest = hashlib.sha256(''.join(expected.values()).encode('ascii')).hexdigest()
        rows.append({'dataset': label, 'count': len(paths), 'bytes_per_direction': total,
                     'client_to_windows': throughput(upload, total),
                     'windows_to_client': throughput(download, total),
                     'verified_SHA256_each_direction': len(paths), 'manifest_hash': digest})
    for directory in (inbox, sink):
        check({p.name for p in directory.iterdir()} == set(offers), 'unexpected extra output')
    return rows


def run(folder, source, smoke, expected_hash):
    exe = folder / 'HuChuan.exe'
    shutil.copyfile(source, exe)
    check(sha(exe) == expected_hash, 'copy mismatch or executable changed')
    sources = folder / 'synthetic'
    sources.mkdir()
    sink = folder / 'client-received'
    sink.mkdir()
    batches = {'warmup': make_data(sources, 'warmup', 1, MIB)}
    if smoke:
        batches['small'] = make_data(sources, 'small', 3, 64 * 1024)
    else:
        batches['large'] = make_data(sources, 'large', 1, 256 * MIB)
        batches['small'] = make_data(sources, 'small', 100, 64 * 1024)
    check_instance()
    proc = subprocess.Popen([str(exe), '--local-test'], cwd=folder)
    window = None
    try:
        app = Application(backend='uia').connect(process=proc.pid, timeout=15)
        window = app.window(title='互传', control_type='Window')
        window.wait('exists', timeout=12)
        window.child_window(auto_id='PairCode').wait('visible', timeout=12)
        check(proc.poll() is None, 'test channel already in use')
        with requests.Session() as session:
            client = Client(window, session)
            rows = benchmark(client, proc, exe, folder, batches, sink)
            with client.call('POST', 'leave', 204):
                pass
            return rows
    finally:
        if proc.poll() is None:
            try:
                if window is not None:
                    window.child_window(auto_id='ExitButton').invoke()
                proc.wait(timeout=6)
            finally:
                if proc.poll() is None:
                    proc.terminate()
                    proc.wait(timeout=8)
        check(proc.returncode == 0, 'temporary test application did not exit cleanly')


def executable(name):
    source = (ROOT / name).resolve(strict=True)
    check(source.is_relative_to(ROOT / 'out') and source.is_file() and
          re.fullmatch(r'HuChuan(?:-\d+\.\d+\.\d+)?\.exe', source.name), 'invalid test executable')
    return source


def execute(args, qa, log=None):
    def emit(record):
        line = json.dumps({'utc': datetime.now(timezone.utc).isoformat(), **record})
        if log is not None:
            print(line, file=log, flush=True)
        print(line, flush=True)

    def measure(arm):
        source = builds[arm]
        need = (160 if args.smoke else 1024) * MIB + source.stat().st_size
        check(shutil.disk_usage(qa).free >= need, 'insufficient test disk space')
        with tempfile.TemporaryDirectory(prefix='perf-', dir=qa) as work:
            return run(Path(work), source, args.smoke, hashes[arm])

    try:
        with test_channel():
            check_instance()
            builds = {'A': executable(args.exe)}
            if args.compare:
                builds['B'] = executable(args.compare)
            hashes = {arm: sha(path) for arm, path in builds.items()}
            if args.compare:
                compare(args.pairs, hashes, measure, emit)
            else:
                emit({'mode': 'loopback-only', 'exe_sha256': hashes['A'],
                      'profile': 'smoke' if args.smoke else 'full'})
                for row in measure('A'):
                    emit(row)
    except (Exception, KeyboardInterrupt) as exc:
        # External exceptions may contain a private path or a HTTP request.
        reason = str(exc) if isinstance(exc, InvalidRun) else type(exc).__name__
        emit({'event': 'invalid', 'reason': reason})
        raise SystemExit(1) from None
    print('PASS: synthetic streams verified, isolated test directory removed.', flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--exe', default=DEFAULT_EXE, help='Project build under out/ only')
    parser.add_argument('--smoke', action='store_true', help='Use only 1 MiB and three 64 KiB files')
    parser.add_argument('--compare', metavar='B', help='Alternate full runs of --exe (A) and B')
    parser.add_argument('--pairs', type=int, help='Pairs for --compare (default/minimum: 5)')
    args = parser.parse_args()
    if args.compare and args.smoke:
        parser.error('smoke data cannot be used for comparison')
    if args.pairs is not None and (not args.compare or args.pairs < 5):
        parser.error('--pairs requires --compare and at least 5 pairs')
    if args.pairs is None:
        args.pairs = 5
    qa = ROOT / '.qa'
    qa.mkdir(exist_ok=True)
    check(qa.resolve() == qa, 'refusing redirected QA directory')
    if args.compare:
        report = qa / f'perf-{uuid.uuid4().hex}.jsonl'
        with report.open('x', encoding='utf-8') as log:
            print('Report: ' + report.relative_to(ROOT).as_posix(), flush=True)
            execute(args, qa, log)
    else:
        execute(args, qa)


if __name__ == '__main__':
    main()
