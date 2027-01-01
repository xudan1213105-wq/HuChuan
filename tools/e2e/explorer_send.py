"""Test the Explorer file-argument entry on a private loopback copy."""
import argparse
import base64
import shutil
import tempfile
from pathlib import Path

import requests
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from pywinauto import Application
from pywinauto.timings import wait_until

from background import visible
from handoff import (Client, ROOT, check, check_instance, executable, launch, ready,
                     reopen, sha, stop, test_channel)


def run(exe, check_notices=False):
    children = []
    check_instance()

    def sample(name):
        path = exe.parent / name
        path.write_bytes(name.encode() + bytes(range(256)) * 81)
        return path

    def forward(*paths):
        sender = launch(exe, children, *paths)
        check(sender.wait(timeout=15) == 0, 'file argument was not forwarded')
        check(owner.poll() is None, 'file argument replaced the running instance')

    def no_approval():
        button = ui.child_window(auto_id='SendPending')
        check(not button.exists(timeout=.3) or not button.is_visible(), 'Explorer requires manual approval')

    def send_notice(expected):
        app = Application(backend='uia').connect(process=owner.pid)
        banner = app.window(title='互传 · 操作提醒', control_type='Window')
        banner.wait('visible', timeout=4)
        check(banner.child_window(auto_id='Heading').window_text() == '互传 · 文件发送', 'wrong sender')
        check(expected in banner.child_window(auto_id='Detail').window_text(), 'wrong send status')
        check(not visible(owner.pid), 'send banner opened the main window')
        return banner

    try:
        cold = sample('冷启动 文件.txt')
        owner = launch(exe, children, cold)
        ui = ready(owner)
        ui.child_window(title=cold.name, control_type='Text').wait('visible', timeout=6)
        no_approval()
        ui.child_window(title='待连接', control_type='Text').wait('visible', timeout=5)
        warm = sample('第二个 # 文件.bin')
        forward(warm)
        no_approval()
        with requests.Session() as session:
            # Ephemeral Android test identity, matching the background smoke test.
            public = ec.generate_private_key(ec.SECP256R1()).public_key()
            session.headers['X-Device-Key'] = base64.b64encode(
                public.public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)).decode()
            session.headers['User-Agent'] = 'HuChuan/Android-Test'
            client = Client(ui, session)
            del session.headers['X-Device-Key']

            def verify(*samples):
                offers = client.offers()
                for path in samples:
                    check(path.name in offers, 'missing Explorer offer: ' + path.name)
                    with client.call('GET', 'get/' + offers[path.name]) as reply:
                        check(reply.content == path.read_bytes(), 'bytes changed: ' + path.name)

            verify(cold, warm)
            print('Cold and forwarded file arguments sent on first pairing without approval', flush=True)
            ui.child_window(auto_id='CloseButton').invoke()
            wait_until(5, .1, lambda: not visible(owner.pid))
            online = [sample('online 1.bin'), sample('online 2.bin')]
            forward(*online)
            if check_notices:
                banner = send_notice('已加入 2 个文件')
                banner.child_window(auto_id='DismissButton').invoke()
                banner.wait_not('visible', timeout=3)
            verify(*online)
            check(not visible(owner.pid), 'online Explorer send opened the tray window')
            print('Paired tray instance sent both files without showing the window', flush=True)
            ui = reopen(owner, exe, children)
            wait_until(18, .25, lambda: ui.child_window(auto_id='Status').window_text() == '等待手机返回')
            offline = sample('offline.bin')
            forward(offline)
            ui.child_window(title='待原手机', control_type='Text').wait('visible', timeout=5)
            no_approval()
            verify(offline)
            with client.call('POST', 'leave', 204):
                pass
            ui = ready(owner)
            ui.child_window(auto_id='CloseButton').invoke()
            wait_until(5, .1, lambda: not visible(owner.pid))
            forward(sample('等原手机重连.bin'))
            check(not visible(owner.pid), 'offline Explorer send opened the tray window')
            if check_notices:
                banner = send_notice('原手机重连后自动发送 1 个文件')
                banner.child_window(auto_id='OpenReceiptButton').invoke()
                wait_until(5, .1, lambda: visible(owner.pid))
                banner.wait_not('visible', timeout=3)
                ui.child_window(title='等原手机重连.bin', control_type='Text').wait('visible', timeout=5)
            else:
                ui = reopen(owner, exe, children)
            ui.child_window(title='待原手机', control_type='Text').wait('visible', timeout=5)
            no_approval()
            with requests.Session() as other:
                check(not Client(ui, other).offers(), 'a different peer inherited the original phone queue')
            print('Offline send, exact bytes and replacement peer isolation passed', flush=True)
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
    parser.add_argument('--check-notices', action='store_true', help='Also check custom banners on a desktop allowing notifications')
    args = parser.parse_args()
    source = executable(args.exe)
    (ROOT / '.qa').mkdir(exist_ok=True)
    with test_channel(), tempfile.TemporaryDirectory(prefix='explorer-', dir=ROOT / '.qa') as work:
        copied = Path(work) / source.name
        shutil.copyfile(source, copied)
        check(sha(source) == sha(copied), 'test copy mismatch')
        run(copied, args.check_notices)
