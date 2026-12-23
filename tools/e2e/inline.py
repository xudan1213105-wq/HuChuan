from pywinauto import Application
import sys,time
w=Application(backend='uia').connect(process=int(sys.argv[1])).window(title='互传')
assert w.child_window(auto_id='Pick').is_visible()
draft=w.child_window(auto_id='Draft');assert draft.is_visible()
assert not w.child_window(auto_id='TextButton').exists(timeout=.1)
draft.set_edit_text('desktop inline 123')
w.child_window(auto_id='SendText').invoke();time.sleep(.4)
assert w.child_window(auto_id='Pick').is_visible() and draft.is_visible()
