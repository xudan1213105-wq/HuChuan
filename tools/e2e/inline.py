from pywinauto import Application
import sys,time
w=Application(backend='uia').connect(process=int(sys.argv[1])).window(title='互传').wrapper_object()
controls={item.element_info.automation_id:item for item in w.descendants()}
assert controls['Pick'].is_visible()
draft=controls['Draft'];assert draft.is_visible()
assert 'TextButton' not in controls
assert controls['ClearNoteHistory'].is_visible()
assert 'CopyNewest' not in controls or not controls['CopyNewest'].is_visible()
send=controls['SendText']
assert not send.is_enabled()
draft.set_edit_text('desktop inline 123')
assert send.is_enabled()
send.invoke();time.sleep(.4)
assert controls['Pick'].is_visible() and draft.is_visible()
assert not send.is_enabled()
assert any(item.element_info.automation_id=='CopyNewest' and item.is_visible() for item in w.descendants(control_type='Button'))
