"""Click real receipt banners on a loopback-only copy. Needs an unlocked Windows desktop."""
import argparse
import os
import shutil
import tempfile
import uuid
from pathlib import Path

import requests
import win32api
import win32con
import win32gui
import win32process
from pywinauto import Application, mouse
from pywinauto.timings import wait_until

from handoff import (Client, ROOT, check, check_instance, executable, launch, ready, reopen,
                     sha, stop, test_channel)


def wait_for(test, seconds=6):
    def pump():
        win32gui.PumpWaitingMessages()
        return test()
    wait_until(seconds, .08, pump)


def click_owned(handle, point, pid):
    hit = win32gui.GetAncestor(win32gui.WindowFromPoint(point), win32con.GA_ROOT)
    check(hit == handle and win32process.GetWindowThreadProcessId(hit)[1] == pid,
          'test target obscured; refusing to click')
    mouse.click(coords=point)


def run(exe):
    check_instance()
    children = []
    cursor = win32api.GetCursorPos()
    blocker = main = None
    with requests.Session() as session:
        try:
            owner = launch(exe, children)
            ui = ready(owner)
            main = ui.handle
            app = Application(backend='uia').connect(process=owner.pid)
            client = Client(ui, session)
            draft = ui.child_window(auto_id='Draft')
            draft.set_edit_text('保留这份草稿')

            def notice():
                found = []

                def inspect(handle, _):
                    if (win32process.GetWindowThreadProcessId(handle)[1] == owner.pid
                            and win32gui.IsWindowVisible(handle)
                            and win32gui.GetWindowText(handle) == '互传 · 收件提醒'):
                        found.append(handle)
                win32gui.EnumWindows(inspect, None)
                check(len(found) <= 1, 'stacked multiple receipt banners')
                return found[0] if found else None

            def active():
                return bool(win32gui.IsWindowVisible(main) and not win32gui.IsIconic(main)
                            and win32gui.GetForegroundWindow() == main)

            def receive(name):
                sample = exe.parent / name
                sample.write_bytes(uuid.uuid4().bytes)
                client.upload(sample, uuid.uuid4().hex)
                check(sha(sample) == sha(exe.parent / 'test-inbox' / name), 'file mismatch')
                wait_for(lambda: notice() is not None)
                banner = app.window(handle=notice())
                wait_for(lambda: banner.child_window(auto_id='Detail').window_text() == name)
                check(not active(), 'incoming file stole focus')
                return banner

            def click(banner, control='Detail', filename=None):
                target = banner.child_window(auto_id=control).rectangle()
                point = ((target.left + target.right) // 2, (target.top + target.bottom) // 2)
                click_owned(banner.handle, point, owner.pid)
                wait_for(lambda: notice() is None)
                if control == 'DismissButton':
                    check(not active(), 'dismissal opened the receiver')
                    return
                wait_for(active)
                if filename:
                    row = ui.child_window(title=filename, control_type='ListItem')
                    row.wait('visible', timeout=4)
                    check(row.is_selected(), 'notification did not select the received file')
                check(draft.get_value() == '保留这份草稿', 'draft changed')
                check(not (win32gui.GetWindowLong(main, win32con.GWL_EXSTYLE) & win32con.WS_EX_TOPMOST),
                      'main window stayed pinned')

            ui.child_window(auto_id='CloseButton').invoke()
            wait_for(lambda: not win32gui.IsWindowVisible(main))
            click(receive('tray.txt'), filename='tray.txt')
            print('Clicked filename: hidden window restored, foreground and selected', flush=True)

            win32gui.ShowWindow(main, win32con.SW_MINIMIZE)
            wait_for(lambda: win32gui.IsIconic(main))
            first = receive('first.bin').handle
            second = receive('latest.bin')
            check(first == second.handle, 'receipt did not update in place')
            click(second, 'ActionLabel', 'latest.bin')
            print('Minimized burst: latest file selected and no duplicate banner', flush=True)

            left, top, right, bottom = win32gui.GetWindowRect(main)
            blocker = win32gui.CreateWindowEx(win32con.WS_EX_TOOLWINDOW, 'STATIC', '互传窗口遮挡测试',
                       win32con.WS_OVERLAPPEDWINDOW | win32con.SS_NOTIFY, left, top,
                       right-left, bottom-top, 0, 0, 0, None)
            win32gui.ShowWindow(blocker, win32con.SW_SHOW)
            flags = win32con.SWP_NOMOVE | win32con.SWP_NOSIZE | win32con.SWP_NOACTIVATE
            win32gui.SetWindowPos(blocker, win32con.HWND_TOPMOST, 0, 0, 0, 0, flags)
            center = ((left+right)//2, (top+bottom)//2)
            wait_for(lambda: win32gui.WindowFromPoint(center) == blocker)
            click_owned(blocker, center, os.getpid())
            wait_for(lambda: win32gui.GetForegroundWindow() == blocker)
            win32gui.SetWindowPos(blocker, win32con.HWND_NOTOPMOST, 0, 0, 0, 0, flags)
            click(receive('covered.txt'), 'Heading', 'covered.txt')
            win32gui.DestroyWindow(blocker)
            blocker = None
            print('Covered window: clicking the heading brought it to the foreground', flush=True)

            ui.child_window(auto_id='CloseButton').invoke()
            wait_for(lambda: not win32gui.IsWindowVisible(main))
            click(receive('dismiss.bin'), 'DismissButton')
            check(not win32gui.IsWindowVisible(main), 'dismissal showed window')
            with client.call('POST', 'text', 204, data=b'private text sample'):
                pass
            wait_for(lambda: notice() is not None)
            banner = app.window(handle=notice())
            check('private text sample' not in banner.child_window(auto_id='Detail').window_text(),
                  'text body appeared on the desktop')
            click(banner, 'ActionLabel')
            check(draft.has_keyboard_focus(), 'text receipt did not focus editor')
            print('Dismiss and text receipt passed; original draft preserved', flush=True)

            # Simulate a normal window left on a monitor that is no longer attached.
            x = win32api.GetSystemMetrics(win32con.SM_XVIRTUALSCREEN) - 3200
            win32gui.SetWindowPos(main, 0, x, top, 0, 0, win32con.SWP_NOSIZE | win32con.SWP_NOZORDER)
            ui.child_window(auto_id='CloseButton').invoke()
            wait_for(lambda: not win32gui.IsWindowVisible(main))
            click(receive('screen.bin'), filename='screen.bin')
            check(win32api.MonitorFromWindow(main, win32con.MONITOR_DEFAULTTONULL) is not None,
                  'restored outside the virtual desktop')
            ui.child_window(auto_id='CloseButton').invoke()
            wait_for(lambda: not win32gui.IsWindowVisible(main))
            win32api.SetCursorPos((left+50, top+50))
            receive('timeout.bin')
            wait_for(lambda: notice() is None, seconds=12)
            check(not win32gui.IsWindowVisible(main), 'timeout opened the main window')
            ui = reopen(owner, exe, children)
            check(draft.get_value() == '保留这份草稿', 'reopen lost the draft')
            print('Offscreen recovery, timeout and same-version reopen passed', flush=True)
        finally:
            if blocker:
                win32gui.DestroyWindow(blocker)
            win32api.SetCursorPos(cursor)
            if main and children[0].poll() is None and not win32gui.IsWindowVisible(main):
                reopen(children[0], exe, children)
            for child in reversed(children):
                if child.poll() is None:
                    stop(child)
        check_instance()


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--exe', required=True)
    source = executable(parser.parse_args().exe)
    (ROOT / '.qa').mkdir(exist_ok=True)
    with test_channel(), tempfile.TemporaryDirectory(prefix='receipt-', dir=ROOT / '.qa') as work:
        copied = Path(work) / source.name
        shutil.copyfile(source, copied)
        check(sha(source) == sha(copied), 'test copy mismatch')
        run(copied)
