using System.ComponentModel;
using System.Windows;
using System.Windows.Threading;
using Forms = System.Windows.Forms;

namespace HuChuan;

public partial class MainWindow
{
    private ReceiptWindow? _banner;
    private sealed record ReceiptTarget(string? FileId);
    private ReceiptTarget? _receiptTarget;

    // Activation can lag a hide/minimize. A tray send must not restore a hidden window.
    private bool InForeground => IsVisible && IsActive && WindowState != WindowState.Minimized;

    private void ShowReceipt(TransferView? file = null)
    {
        if (InForeground) return;
        ShowBanner(file == null ? "收到手机文字" : "已收到文件",
            file?.Name ?? "手机发来了一条文字消息", file == null ? "查看消息" : "查看收件",
            new ReceiptTarget(file?.Id));
    }

    private void Feedback(string message, bool files = false)
    {
        if (InForeground) Notify(message);
        else ShowBanner(files ? "文件发送" : "文字互传", message, files ? "查看发送列表" : "打开互传");
    }

    private void ShowBanner(string heading, string detail, string action, ReceiptTarget? target = null)
    {
        if (_stopping) return;
        _receiptTarget = target;
        _tray.Visible = true;
        if (ReceiptWindow.CanShowBanner())
        {
            try
            {
                if (_banner == null)
                {
                    _banner = new ReceiptWindow(OpenFromTray);
                    _banner.Closed += (_, _) => _banner = null;
                }
                _banner.ShowLatest(heading, detail, action, target != null);
                return;
            }
            catch (Exception ex) when (ex is InvalidOperationException or Win32Exception or System.Windows.Markup.XamlParseException)
            {
                // Keep transfers running even if the window cannot be created.
            }
        }
        // Respect quiet desktops. A native balloon can be attributed to the launcher.
        _banner?.Close();
        _tray.Text = "互传 · " + heading;
    }

    private void DismissBanner()
    {
        _receiptTarget = null;
        _banner?.Close();
        _tray.Text = App.LocalTest ? "互传 · 仅本机测试" : "互传";
    }

    private void OpenFromTray()
    {
        // Capture before activation, which dismisses the banner. Finish handling
        // the click before removing its source window or notification icon.
        var target = _receiptTarget;
        Dispatcher.InvokeAsync(() =>
        {
            if (_stopping) return;
            Restore();
            if (target == null) return;
            if (target.FileId == null)
            {
                if (History.Items.OfType<Note>().FirstOrDefault(n => n.FromPhone) is { } note)
                    History.ScrollIntoView(note);
                Draft.Focus();
                return;
            }
            ReceivedTab.IsChecked = true;
            var row = _rows.FirstOrDefault(r => r.Id == target.FileId && r.Available);
            if (row == null) return;
            Rows.SelectedItem = _anchor = row;
            Rows.ScrollIntoView(row);
            Rows.Focus();
        }, DispatcherPriority.Input);
    }

    public void Restore()
    {
        if (_stopping) return;
        if (!App.LocalTest) RefreshLoginStartup();
        if (!IsVisible) Show();
        if (WindowState == WindowState.Minimized) WindowState = WindowState.Normal;
        if (WindowState == WindowState.Normal)
        {
            // Recover a window left on a disconnected display, without moving a
            // window that still has a usable title bar on any connected monitor.
            var corner = PointToScreen(new Point(0, 0));
            var edge = PointToScreen(new Point(ActualWidth, Math.Min(48, ActualHeight)));
            var title = System.Drawing.Rectangle.FromLTRB((int)corner.X, (int)corner.Y, (int)edge.X, (int)edge.Y);
            if (title.Width > 0 && !Forms.Screen.AllScreens.Any(s => s.WorkingArea.IntersectsWith(title)))
            {
                var work = SystemParameters.WorkArea;
                Left = work.Left + Math.Max(0, (work.Width - ActualWidth) / 2);
                Top = work.Top + Math.Max(0, (work.Height - ActualHeight) / 2);
            }
        }
        if (!Activate() && !Topmost && IsEnabled)
        {
            // A shell callback may arrive without foreground permission. Raise the
            // window for this explicit click only, without leaving it pinned.
            try { Topmost = true; }
            finally { Topmost = false; }
            Activate();
        }
        DismissBanner();
        _tray.Visible = false;
        if (_prefs.SaveBlocked) Notify("设置读取失败，暂用默认设置；已保护原文件");
    }
}
