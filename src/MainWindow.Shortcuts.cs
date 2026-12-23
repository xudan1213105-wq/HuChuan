using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
namespace HuChuan;
public partial class MainWindow
{
    [DllImport("user32.dll")] private static extern bool RegisterHotKey(IntPtr hwnd,int id,uint modifiers,uint key);
    [DllImport("user32.dll")] private static extern bool UnregisterHotKey(IntPtr hwnd,int id);
    private HwndSource? _keys;
    private Window? _quick;
    private void SetupShortcuts()
    {
        _tray.ContextMenuStrip!.Items.Insert(1,new System.Windows.Forms.ToolStripMenuItem("速发文字    Ctrl+Alt+H",null,(_,_)=>QuickSend()));
        _tray.ContextMenuStrip.Items.Insert(2,new System.Windows.Forms.ToolStripMenuItem("复制手机最新文字    Ctrl+Alt+J",null,(_,_)=>CopyLatest()));
        if (App.LocalTest) return;
        _keys = HwndSource.FromHwnd(new WindowInteropHelper(this).Handle);
        _keys.AddHook(ShortcutMessage);
        bool send = RegisterHotKey(_keys.Handle, 501, 0x4003, 0x48);
        bool copy = RegisterHotKey(_keys.Handle, 502, 0x4003, 0x4a);
        if (!send || !copy) ShortcutHint.Text = (send ? "Ctrl+Alt+H 速发" : "速发键被占用") + "   ·   " + (copy ? "Ctrl+Alt+J 复制" : "复制键被占用") + "，可用托盘菜单";
    }
    private IntPtr ShortcutMessage(IntPtr h,int msg,IntPtr id,IntPtr l,ref bool handled)
    {
        if (msg == 0x312 && !_stopping && id.ToInt64() is 501 or 502)
        {
            handled = true;
            Dispatcher.InvokeAsync(()=>{if(_stopping)return; if(id==501)QuickSend();else CopyLatest();});
        }
        return IntPtr.Zero;
    }
    private void StopShortcuts()
    {
        _quick?.Close();
        if(_keys==null)return;
        UnregisterHotKey(_keys.Handle,501); UnregisterHotKey(_keys.Handle,502);
        _keys.RemoveHook(ShortcutMessage);
    }
    private void CopyLatest()
    {
        _session.View();
        var note=_session.Notes().FirstOrDefault(n=>n.FromPhone);
        if(note==null){Feedback("本次连接还没有手机发来的文字");return;}
        try { Clipboard.SetText(note.Text); Feedback("已复制手机最新文字"); }
        catch(ExternalException){Feedback("剪贴板正忙，请重试");}
    }
    private void Feedback(string message)
    {
        if(IsActive) Notify(message);
        else {
            _tray.Visible=true;
            _tray.ShowBalloonTip(2200,"互传",message,System.Windows.Forms.ToolTipIcon.Info);
        }
    }
    private void QuickSend()
    {
        if(_quick!=null){_quick.Activate();return;}
        var peer=_session.View();
        if(peer.Peer==null){Restore();Notify("请先用手机扫码连接，再按 Ctrl+Alt+H");return;}
        string text;
        try { text=Clipboard.GetText(); }catch(ExternalException){Feedback("无法读取剪贴板");return;}
        if(string.IsNullOrWhiteSpace(text)){Feedback("请先复制文字");return;}
        var panel=new DockPanel { Margin=new Thickness(18) };
        var popup=new Window {Title="互传 · 速发文字",Width=500,Height=308,MinWidth=400,MinHeight=200,WindowStartupLocation=WindowStartupLocation.CenterScreen,Topmost=true,Content=panel};
        var caption=new TextBlock {Text=$"发送到 {peer.Peer}   ·   {text.Length:N0} 字符",Margin=new Thickness(0,0,0,10)};
        var buttons=new StackPanel { Orientation=Orientation.Horizontal,HorizontalAlignment=HorizontalAlignment.Right,Margin=new Thickness(0,12,0,0) };
        var cancel=new Button { Content="取消  Esc",Margin=new Thickness(0,0,12,0) };
        var send=new Button { Content="发送  Enter",Style=(Style)FindResource("Primary") };
        buttons.Children.Add(cancel);buttons.Children.Add(send);
        DockPanel.SetDock(caption,Dock.Top);DockPanel.SetDock(buttons,Dock.Bottom);
        panel.Children.Add(caption);panel.Children.Add(buttons);
        panel.Children.Add(new TextBox {Text=text,IsReadOnly=true,TextWrapping=TextWrapping.Wrap,VerticalScrollBarVisibility=ScrollBarVisibility.Auto,Padding=new Thickness(8),FontSize=15});
        void Submit(){
            if(_session.View().Key!=peer.Key){popup.Close();Feedback("连接已更换，未发送");return;}
            int result=_session.PostText(text,false,expectedKey:peer.Key);
            popup.Close();
            Feedback(result switch {204=>"文字已加入会话",413=>"超过 1 MiB，请拆分或发文件",_=>"未发送，请检查连接"});
        }
        send.Click+=(_,_)=>Submit();cancel.Click+=(_,_)=>popup.Close();
        popup.PreviewKeyDown+=(_,e)=>{
            if(e.Key==Key.Escape){e.Handled=true;popup.Close();}
            if(e.Key==Key.Enter && !e.IsRepeat){e.Handled=true;Submit();}
        };
        popup.Closed+=(_,_)=>_quick=null;
        _quick=popup;popup.Show();popup.Activate();send.Focus();
    }
}
