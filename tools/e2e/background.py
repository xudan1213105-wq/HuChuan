"""Desktop drop and tray smoke test. Uses a private copy, loopback and synthetic data only."""
import argparse
import base64
import shutil
import subprocess
import tempfile
import time
import uuid
from pathlib import Path

import psutil
import requests
import win32api
import win32con
import win32gui
import win32process
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from pywinauto import mouse
from pywinauto.timings import wait_until

from handoff import (Client, ROOT, check, check_instance, executable, launch, reopen,
                     sha, stop, test_channel)


def visible(pid):
    found = []
    def inspect(handle, _):
        if (win32process.GetWindowThreadProcessId(handle)[1] == pid and
                win32gui.GetWindowText(handle) == '互传' and win32gui.IsWindowVisible(handle)):
            found.append(handle)
    win32gui.EnumWindows(inspect, None)
    return bool(found)


def native_drop(ui, source):
    # Keep only this test-owned receiver above other windows for the gesture.
    flags = win32con.SWP_NOMOVE | win32con.SWP_NOSIZE | win32con.SWP_NOACTIVATE
    win32gui.SetWindowPos(ui.handle, win32con.HWND_TOPMOST, 0, 0, 0, 0, flags)
    try:
        perform_drop(ui, source)
    finally:
        win32gui.SetWindowPos(ui.handle, win32con.HWND_NOTOPMOST, 0, 0, 0, 0, flags)


def perform_drop(ui, source):
    target = ui.child_window(auto_id='Pick').rectangle()
    end = (target.left - 60, target.top + 12)
    start = (ui.rectangle().left + 115, target.top + 15)
    sender = subprocess.Popen(['pwsh', '-NoProfile', '-STA', '-File',
                               str(ROOT / 'tools/e2e/drop-source.ps1'), str(source),
                               str(start[0] - 70), str(start[1] - 60)],
                              creationflags=subprocess.CREATE_NO_WINDOW)
    def owner(point):
        return win32process.GetWindowThreadProcessId(win32gui.WindowFromPoint(point))[1]
    wait_until(9, .1, lambda: owner(start) == sender.pid)
    check(owner(end) == ui.process_id(), 'drop target obscured')
    mouse.press(coords=start)
    try:
        for n in range(1, 17):
            win32api.SetCursorPos(tuple(a + (b-a)*n//16 for a, b in zip(start, end)))
            time.sleep(.04)
        time.sleep(.15)
    finally:
        mouse.release(coords=end)
    check(sender.wait(timeout=18) == 0, 'drag source failed')
    ui.child_window(title=source.name, control_type='Text').wait('visible', timeout=6)


def run(exe):
    children = []
    check_instance()
    try:
        owner = launch(exe, children, '--background')
        def listeners():
            return [s.laddr for s in psutil.Process(owner.pid).net_connections(kind='tcp')
                    if s.status == psutil.CONN_LISTEN]
        wait_until(16, .1, lambda: len(listeners()) == 1)
        address = listeners()[0]
        check(address.ip == '127.0.0.1' and not visible(owner.pid), 'background startup was not isolated')
        with requests.Session() as session:
            session.trust_env = False
            with session.get(f'http://127.0.0.1:{address.port}/api/files', timeout=5) as result:
                check(result.status_code == 401, 'hidden receiver did not enforce pairing')
            duplicate = launch(exe, children, '--background')
            check(duplicate.wait(timeout=10) == 0 and not visible(owner.pid), 'logon opened a window')
            print('Hidden startup, unauthenticated rejection and duplicate logon passed', flush=True)
            ui = reopen(owner, exe, children)
            first = exe.parent / 'first.bin'
            first.write_bytes(bytes(range(256)) * 143)
            native_drop(ui, first)
            button = ui.child_window(auto_id='SendPending')
            ui.child_window(title='待连接', control_type='Text').wait('visible', timeout=4)
            check(not button.exists(timeout=.3) or not button.is_visible(), 'first drop requires approval')
            ui.child_window(auto_id='CloseButton').invoke()
            wait_until(5, .1, lambda: not visible(owner.pid))
            ui = reopen(owner, exe, children)
            ui.child_window(title='待连接', control_type='Text').wait('visible', timeout=4)
            # Enroll a throwaway test identity using the same HTTP interface as the app.
            public = ec.generate_private_key(ec.SECP256R1()).public_key()
            session.headers['X-Device-Key'] = base64.b64encode(
                public.public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)).decode()
            session.headers['User-Agent'] = 'HuChuan/Android-Test'
            client = Client(ui, session)
            del session.headers['X-Device-Key']
            with client.call('GET', 'get/' + client.offers()[first.name]) as response:
                check(response.content == first.read_bytes(), 'first batch mismatch')
            print('Native drop before first pairing, automatic send and exact bytes passed', flush=True)
            online = exe.parent / 'online.bin'
            online.write_bytes(bytes(range(231)) * 91)
            native_drop(ui, online)
            check(not button.exists(timeout=.3) or not button.is_visible(), 'online drop requires approval')
            with client.call('GET', 'get/' + client.offers()[online.name]) as response:
                check(response.content == online.read_bytes(), 'online drop mismatch')
            print('Connected native drop, no approval and exact bytes passed', flush=True)
            wait_until(18, .25, lambda: ui.child_window(auto_id='Status').window_text() == '等待手机返回')
            second = exe.parent / 'offline.bin'
            second.write_bytes(bytes(range(250)) * 919)
            native_drop(ui, second)
            ui.child_window(title='待原手机', control_type='Text').wait('visible', timeout=5)
            ui.child_window(auto_id='CloseButton').invoke()
            wait_until(5, .1, lambda: not visible(owner.pid))
            with client.call('GET', 'get/' + client.offers()[second.name]) as response:
                check(response.content == second.read_bytes(), 'automatic drop mismatch')
            incoming = exe.parent / 'incoming.bin'
            incoming.write_bytes(bytes(range(238)) * 2020)
            client.upload(incoming, uuid.uuid4().hex)
            check(sha(exe.parent / 'test-inbox' / incoming.name) == sha(incoming), 'hidden upload mismatch')
            check(not visible(owner.pid), 'incoming transfer stole focus')
            ui = reopen(owner, exe, children)
            ui.child_window(title=incoming.name, control_type='Text').wait('visible', timeout=5)
            check(len(client.offers()) == 3, 'reopening reset the session')
            win32gui.PostMessage(ui.handle, win32con.WM_CLOSE, 0, 0)
            wait_until(5, .1, lambda: not visible(owner.pid))
            check(len(client.offers()) == 3, 'system close stopped the session')
            reopen(owner, exe, children)
            print('Offline trusted drop, hidden receive, exact bytes and restore passed', flush=True)
    finally:
        if children and children[0].poll() is None and not visible(children[0].pid):
            reopen(children[0], exe, children)
        for child in reversed(children):
            if child.poll() is None:
                stop(child)
    check_instance()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--exe', required=True)
    source = executable(parser.parse_args().exe)
    with test_channel(), tempfile.TemporaryDirectory(prefix='background-', dir=ROOT / '.qa') as work:
        copied = Path(work) / source.name
        shutil.copyfile(source, copied)
        check(sha(source) == sha(copied), 'test copy mismatch')
        run(copied)
