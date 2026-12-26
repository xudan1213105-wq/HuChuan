using System.Windows;
using System.Windows.Controls;
namespace HuChuan;
public partial class MainWindow
{
    private string? _latest, _incoming;
    private void RefreshNotes()
    {
        var notes = _session.Notes();
        if (notes.FirstOrDefault()?.Id == _latest) return;
        _latest = notes.FirstOrDefault()?.Id;
        History.ItemsSource = notes;
        NoNotes.Visibility = notes.Length == 0 ? Visibility.Visible : Visibility.Collapsed;
        ClearNoteHistory.Visibility = notes.Length == 0 ? Visibility.Collapsed : Visibility.Visible;
        if (notes.Length > 0) History.ScrollIntoView(notes[0]);
        var incoming = notes.FirstOrDefault(n => n.FromPhone)?.Id;
        CopyNewest.Visibility = incoming != null && incoming != _latest ? Visibility.Visible : Visibility.Collapsed;
        if (incoming != null && incoming != _incoming && !IsActive)
        {
            Feedback("收到手机文字");
        }
        _incoming = incoming;
    }
    private SessionView? _draftOrigin;

    private void TrackDraft()
    {
        SendText.IsEnabled = Draft.Text.Length > 0 || _pictures.Count > 0 || _encodingPicture;
        if (Draft.Text.Length == 0 && _pictures.Count == 0 && !_encodingPicture) _draftOrigin = null;
        else _draftOrigin ??= _session.View();
    }

    private void SendNote(object sender, RoutedEventArgs e)
    {
        var target = _session.View();
        if (target.Peer == null) { Notify("请先连接手机，草稿已保留"); return; }
        if (_draftOrigin != null && _draftOrigin.Target != target.Key)
        {
            // Never pre-approve an unseen, still-encoding screenshot for another device.
            if (_encodingPicture) { Notify("连接已更换，请等截图处理完成后确认发送"); return; }
            if (!ConfirmDestination($"草稿创建后连接已更换。要将当前草稿发送到 {target.Peer} 吗？")) return;
        }
        if (_encodingPicture)
        {
            _sendAfterPaste = target.Key;
            Draft.IsReadOnly = true;
            return;
        }
        if (_pictures.Count > 0) { SendPictures(target.Key); return; }
        var code = _session.PostText(Draft.Text, false, expectedKey: target.Key);
        if (code == 204) { Draft.Clear(); RefreshNotes(); Draft.Focus(); }
        else Notify(code switch { 401 => "请先连接手机", 409 => "连接已更换，文字未发送", 413 => "超过 1 MiB，请拆分或发文件", _ => "请输入文字" });
    }
    private void SendPictures(string key)
    {
        int result = _session.SendPictures(_pictures.Select(p => p.Png).ToArray(), Draft.Text, key);
        if (result != 204)
        {
            Notify(result switch { 401 => "请先连接手机，截图已保留", 409 => "连接已更换，截图未发送", 413 => "文字超过 1 MiB，请拆分后再发",
                507 => "发送列表已满，请清理已发送文件后重试", _ => "请减少截图数量后重试" });
            return;
        }
        _pictures.Clear();
        UpdatePictures();
        SentTab.IsChecked = true;
        Render();
        if (_rows.Count > 0) Rows.ScrollIntoView(_rows[^1]);
        Draft.Clear();
        TrackDraft();
        Draft.Focus();
    }
    private void CopyNewestClick(object sender, RoutedEventArgs e) => CopyLatest();

    private void CopyNote(object sender, RoutedEventArgs e)
    {
        try { Clipboard.SetText(((Note)((Button)sender).DataContext).Text); Notify("已复制全文"); }
        catch (System.Runtime.InteropServices.ExternalException) { Notify("剪贴板正忙，请重试"); }
    }
    private void ClearNotes(object sender, RoutedEventArgs e)
    {
        if (Confirm("清空双方本次会话的文字记录？")) { _session.ClearNotes(); RefreshNotes(); }
    }
}
