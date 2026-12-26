import sys,time,win32gui,win32ui,ctypes,win32process,cv2,numpy as np
from PIL import Image,ImageDraw
from pywinauto import Application
from pathlib import Path
pid=int(sys.argv[1])
app=Application(backend='uia').connect(process=pid,timeout=10)
w=app.window(title='互传',control_type='Window')
w.wait('exists',timeout=9)
if len(sys.argv)>2:
    for action in sys.argv[2:]:
        w.child_window(auto_id=action).invoke();time.sleep(.65)
    if sys.argv[-1]=='ExitButton':sys.exit(0)
time.sleep(1)
h=w.handle
if win32gui.IsIconic(h):
    win32gui.ShowWindow(h,9);time.sleep(.8)
l,t,r,b=win32gui.GetWindowRect(h); W,H=r-l,b-t
print('APP',W,H,win32gui.IsWindowVisible(h))
assert '127.0.0.1' in w.child_window(auto_id='NetworkText').window_text()
dc=win32gui.GetWindowDC(h); src=win32ui.CreateDCFromHandle(dc); mem=src.CreateCompatibleDC();bmp=win32ui.CreateBitmap();bmp.CreateCompatibleBitmap(src,W,H);mem.SelectObject(bmp)
assert ctypes.windll.user32.PrintWindow(h,mem.GetSafeHdc(),2)
im=Image.frombuffer('RGB',(W,H),bmp.GetBitmapBits(True),'raw','BGRX',0,1)
win32gui.DeleteObject(bmp.GetHandle());mem.DeleteDC();src.DeleteDC();win32gui.ReleaseDC(h,dc)
v,pts,_=cv2.QRCodeDetector().detectAndDecode(np.asarray(im))
if not v and w.child_window(auto_id='PairCode').exists(timeout=.3):
    for scale in [2,3,.8]:
        v,_,_=cv2.QRCodeDetector().detectAndDecode(cv2.resize(np.asarray(im)[100:H-140,10:340],None,fx=scale,fy=scale))
        if v:break
    if not v and 'NewCode' in sys.argv:
        code=w.child_window(auto_id='PairCode').window_text().replace(' ','')
        assert len(code)==6 and code.isdigit()
        Path('.qa/pin.test').write_text(code)
        print('Refreshed PIN read via UI automation');sys.exit(0)
    assert v,'Unable to decode initial QR'
if v:
    assert v.startswith('http://127.0.0.1:')
    Path('.qa/qr.test').write_text(v)
    print('QR decoded:',v.split('#')[0]);print('PIN shown:',len(w.child_window(auto_id='PairCode').window_text()))
    Path('.qa/pin.test').write_text(w.child_window(auto_id='PairCode').window_text().replace(' ',''))
    d=ImageDraw.Draw(im)
    for control in ['Qr','PairCode']:
        rect=w.child_window(auto_id=control).rectangle()
        left,top,right,bottom=win32gui.GetWindowRect(h)
        assert (right-left,bottom-top)==(W,H)
        assert rect.width()>0 and rect.height()>0
        d.rectangle((rect.left-left-3,rect.top-top-3,rect.right-left+3,rect.bottom-top+3),fill='#E5ECF8')
else:
    assert w.child_window(auto_id='Disconnect').exists(timeout=2)
    assert w.child_window(title='空白.txt',control_type='Text').exists(timeout=2)
    print('Paired device panel OK')
    im.save('.qa/connected.png')
im.save('.qa/window.png')


