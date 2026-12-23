from pathlib import Path
from pywinauto import Application
import sys, time
pid=int(sys.argv[1]); app=Application(backend='uia').connect(process=pid,timeout=10);w=app.window(title='互传',control_type='Window'); w.wait('exists',timeout=8)
assert '127.0.0.1' in w.child_window(auto_id='NetworkText').window_text()
w.child_window(auto_id='Pick').invoke()
dialog=w.child_window(title='选择要发给手机的文件',control_type='Window');dialog.wait('exists',timeout=10)
name=dialog.child_window(auto_id='1148',control_type='ComboBox').child_window(control_type='Edit')
name.set_edit_text(str(Path('.qa/desktop-QA.bin').resolve()));dialog.child_window(auto_id='1', control_type='Button').invoke();time.sleep(.8)
assert w.child_window(title='desktop-QA.bin', control_type='Text').exists(timeout=3)
print('Desktop selection and progress row rendering OK')
