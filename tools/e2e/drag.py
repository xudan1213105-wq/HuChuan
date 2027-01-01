import sys,time,subprocess,json,win32gui,win32api,win32con,win32process
from pathlib import Path
from pywinauto import Application,mouse
pid=int(sys.argv[1]);inbox=Path(sys.argv[2]).resolve()
app=Application(backend='uia').connect(process=pid)
w=app.window(title='互传',control_type='Window');w.set_focus()
assert '127.0.0.1' in w.child_window(auto_id='NetworkText').window_text()
a,b='截图 B.png','截图 A.png'
def point(name):
    rect=w.child_window(title=name,control_type='Text').rectangle()
    return (rect.left-32,rect.top+19)
def check(pos,expected):
    hwnd=win32gui.WindowFromPoint(pos)
    assert hwnd and win32process.GetWindowThreadProcessId(hwnd)[1]==expected,(pos,expected)
def drag(start,end,receiver):
    check(start,pid);check(end,receiver)
    mouse.press(coords=start)
    try:
        for i in range(1,13):
            pos=tuple(u+(v-u)*i//12 for u,v in zip(start,end))
            win32api.SetCursorPos(pos);time.sleep(.035)
        time.sleep(.15)
    finally:mouse.release(coords=end)
    time.sleep(.25)
pos=point(a);pos2=point(b);check(pos,pid)
mouse.click(coords=pos);preview=app.window(title=a,control_type='Window');preview.wait('visible',timeout=3)
preview.child_window(title='关闭  Esc',control_type='Button').invoke();time.sleep(.3)
print('Image preview opened and closed',flush=True)
loc=w.rectangle();x=loc.right+15 if loc.right+235<win32api.GetSystemMetrics(0) else loc.left-210;y=loc.top+200
assert x>=0
result=inbox.parent/'drops.jsonl';target=(x+96,y+96)
proc=subprocess.Popen(['pwsh','-NoProfile','-STA','-File','tools/e2e/drop-target.ps1',str(result),str(x),str(y)],creationflags=subprocess.CREATE_NO_WINDOW)
try:
    for _ in range(45):
        if win32gui.FindWindow(None,'HuChuan drag test'):break
        time.sleep(.1)
    w.set_focus();time.sleep(.2)
    drag(pos,target,proc.pid)
    assert result.exists(),'No native FileDrop received'
    check(pos2,pid)
    win32api.keybd_event(win32con.VK_CONTROL,0,0,0)
    try:mouse.click(coords=pos2)
    finally:win32api.keybd_event(win32con.VK_CONTROL,0,win32con.KEYEVENTF_KEYUP,0)
    drag(pos,target,proc.pid)
    drops=[json.loads(s) for s in result.read_text(encoding='utf-8').splitlines()]
    assert drops==[[str(inbox/a)],[str(inbox/a),str(inbox/b)]],drops
    for name,source in ((a,'src/Assets/logo.png'),(b,'.qa/phone-home.png')):
        assert (inbox/name).read_bytes()==Path(source).read_bytes(),name
    print('Native FileDrop single + multiple verified; originals intact',flush=True)
    area=w.child_window(auto_id='Pick').rectangle();drag(pos,(area.left-60,area.top+8),pid)
finally:
    h=win32gui.FindWindow(None,'HuChuan drag test')
    if h and win32process.GetWindowThreadProcessId(h)[1]==proc.pid:win32gui.PostMessage(h,win32con.WM_CLOSE,0,0)
