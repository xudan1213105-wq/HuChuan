from pathlib import Path
from pywinauto import Application
import sys
pid=int(sys.argv[1]); app=Application(backend='uia').connect(process=pid,timeout=10);w=app.window(title='互传',control_type='Window'); w.wait('exists',timeout=8)
assert '127.0.0.1' in w.child_window(auto_id='NetworkText').window_text()
w.child_window(auto_id='Pick').invoke()
dialog=w.child_window(title='选择要发给手机的文件',control_type='Window');dialog.wait('ready',timeout=10)
name=dialog.child_window(auto_id='1148',control_type='ComboBox').child_window(control_type='Edit')
name.wait('ready',timeout=3)
path=str(Path('.qa/desktop-QA.bin').resolve(strict=True))
edit=name.wrapper_object()
edit.set_edit_text(path)
assert edit.get_value()==path
dialog.child_window(auto_id='1', control_type='Button').invoke()
w.child_window(title='desktop-QA.bin', control_type='Text').wait('visible',timeout=3)
print('Desktop selection and progress row rendering OK')
