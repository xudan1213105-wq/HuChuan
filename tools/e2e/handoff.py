"""Exercise copies of both Windows builds. Never attach to a user's app or select user files."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import time

import requests
from pywinauto import Application
from pywinauto.timings import wait_until

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "perf"))
from loopback import Client, ROOT, check, check_instance, executable, sha, test_channel


def window(proc):
    check(proc.poll() is None, "test process exited before showing its window")
    app = Application(backend="uia").connect(process=proc.pid, timeout=10)
    ui = app.window(title="互传", control_type="Window")
    ui.wait("exists", timeout=10)
    check("仅本机测试" in ui.child_window(auto_id="AppHeading").window_text(), "not a test window")
    wait_until(12, .1, lambda: "127.0.0.1" in ui.child_window(auto_id="NetworkText").window_text())
    return ui


def stop(proc):
    if proc.poll() is None:
        app = Application(backend="win32").connect(process=proc.pid, timeout=5)
        notice = app.window(class_name="#32770", title="互传 · 未切换版本")
        if notice.exists(timeout=.25):
            notice.close()
        elif proc.poll() is None:
            window(proc).child_window(auto_id="ExitButton").invoke()
    check(proc.wait(timeout=10) == 0, "test process did not exit normally")


def launch(exe, children, *paths):
    proc = subprocess.Popen([str(exe), "--local-test", *map(str, paths)], cwd=exe.parent)
    children.append(proc)
    return proc


def ready(proc):
    ui = window(proc)
    ui.child_window(auto_id="PairCode").wait("visible", timeout=12)
    return ui


def confirm_legacy(proc, accept):
    dialog = Application(backend="win32").connect(process=proc.pid, timeout=12).window(
        class_name="#32770", title="互传 · 接替旧版")
    dialog.wait("visible", timeout=12)
    dialog.child_window(control_id=6 if accept else 7, class_name="Button").click()


def handoff(owner, exe, children, label, legacy=False):
    if legacy:
        declined = launch(exe, children)
        confirm_legacy(declined, False)
        check(declined.wait(timeout=8) == 0, "cancelled launch did not exit")
        ready(owner)
        print("Declining upgrade left the previous test owner running", flush=True)
    replacement = launch(exe, children)
    if legacy:
        confirm_legacy(replacement, True)
    check(owner.wait(timeout=22) == 0, "previous test instance did not exit normally")
    ready(replacement)
    check([p for p in children if p.poll() is None] == [replacement], "expected one new owner")
    print(label + ": old instance exited normally and replacement is ready", flush=True)
    return replacement


def reopen(owner, exe, children):
    launcher = launch(exe, children)
    check(launcher.wait(timeout=14) == 0, "same-version launcher did not exit")
    check(owner.poll() is None, "same-version launch shut down the receiver")
    return window(owner)


def during_upload(client, owner, exe, children):
    release = threading.Event()
    body = bytes(range(256)) * 1024

    class TwoParts:
        def __len__(self):
            return len(body)

        def __iter__(self):
            yield body[:len(body) // 2]
            check(release.wait(30), "timed out waiting for the repeat launch")
            yield body[len(body) // 2:]

    def send():
        headers = {"X-File-Name": "active.bin", "Content-Type": "application/octet-stream"}
        with client.call("POST", "upload", headers=headers, data=TwoParts()) as response:
            check(response.json()["size"] == len(body), "incomplete upload")

    inbox = exe.parent / "test-inbox"
    with ThreadPoolExecutor(max_workers=1) as worker:
        sending = worker.submit(send)
        try:
            deadline = time.monotonic() + 8
            while not any(inbox.glob("*.partial")):
                check(time.monotonic() < deadline and not sending.done(), "transfer did not start")
                time.sleep(.05)
            reopen(owner, exe, children)
            check(owner.poll() is None and not sending.done(), "active owner was interrupted")
        finally:
            release.set()
        sending.result(timeout=12)
    check((inbox / "active.bin").read_bytes() == body, "uploaded bytes changed")
    check(not any(inbox.glob("*.partial")), "partial file still present")
    print("Busy repeat launch: original PID kept the active upload, verified all bytes", flush=True)


def run(folder, previous, current, transfer_only=False, cooperative=False):
    children = []
    old, new = folder / previous.name, folder / current.name
    for source, copy in ((previous, old), (current, new)):
        shutil.copyfile(source, copy)
        check(sha(source) == sha(copy), "test copy differs from the original")
    check_instance()
    try:
        if transfer_only:
            owner = launch(new, children)
        else:
            original = launch(old, children)
            ready(original)
            owner = handoff(original, new, children, "Previous -> current", legacy=not cooperative)
            reopen(owner, new, children)
        with requests.Session() as session:
            client = Client(ready(owner), session)
            during_upload(client, owner, new, children)
            sample = folder / "本机交接 sample.txt"
            sample.write_bytes(b"sent through the normal file association entry")
            forwarded = launch(new, children, sample)
            check(forwarded.wait(timeout=15) == 0, "file launch did not complete")
            check(owner.poll() is None, "file launch restarted the owner")
            offers = client.offers()
            check(list(offers) == [sample.name], "file not queued on original test session")
            with client.call("GET", "get/" + offers[sample.name]) as reply:
                check(reply.content == sample.read_bytes(), "forwarded file changed")
            print("File launch: same PID and pairing, exact file delivered", flush=True)
    finally:
        for child in reversed(children):
            if child.poll() is None:
                stop(child)
    check_instance()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--previous", default="out/hu-chuan-candidate-1.4.7/HuChuan-1.6.2.exe")
    parser.add_argument("--exe", required=True, help="published Windows EXE under out/")
    parser.add_argument("--transfer-only", action="store_true", help="only busy and file launches")
    parser.add_argument("--cooperative", action="store_true", help="previous version supports cooperative exit (1.6.3+)")
    args = parser.parse_args()
    previous, current = executable(args.previous), executable(args.exe)
    check(previous.name != current.name, "supply differently named versioned executables")
    qa = ROOT / ".qa"
    qa.mkdir(exist_ok=True)
    check(qa.resolve() == qa, "refusing redirected QA directory")
    with test_channel(), tempfile.TemporaryDirectory(prefix="handoff-", dir=qa) as work:
        run(Path(work), previous, current, args.transfer_only, args.cooperative)
    print("PASS: all test instances closed normally and temporary files removed.")
