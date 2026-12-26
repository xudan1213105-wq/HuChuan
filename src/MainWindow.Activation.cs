using System.ComponentModel;
using System.Windows;
using System.Windows.Threading;
using Forms = System.Windows.Forms;

namespace HuChuan;

public partial class MainWindow
{
    private ReceiptWindow? _receiptWindow;
    private sealed record ReceiptTarget(string? FileId);
    private ReceiptTarget? _receiptTarget;

    private void ShowReceipt(TransferView? file = null)
    {
        if (_stopping || (IsVisible && IsActive && WindowState != WindowState.Minimized)) return;
        _receiptTarget = new ReceiptTarget(file?.Id);
        if (ReceiptWindow.CanShowBanner())
        {
            try
            {
                if (_receiptWindow == null)
                {
                    _receiptWindow = new ReceiptWindow(OpenFromTray);
                    _receiptWindow.Closed += (_, _) => _receiptWindow = null;
                }
                _receiptWindow.ShowLatest(file?.Name);
                return;
            }
            catch (Exception ex) when (ex is InvalidOperationException or Win32Exception or System.Windows.Markup.XamlParseException)
            {
                // A banner failure must not interrupt receiving. Use the tray below.
            }
        }
        _receiptWindow?.Close();
        _tray.Visible = true;
        _tray.ShowBalloonTip(3000, file == null ? "互传" : "互传 · 已收到文件",
            file?.Name ?? "收到手机文字", Forms.ToolTipIcon.Info);
    }

    private void DismissReceipt()
    {
        _receiptTarget = null;
        _receiptWindow?.Close();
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
        DismissReceipt();
        _tray.Visible = false;
        if (_prefs.SaveBlocked) Notify("设置读取失败，暂用默认设置；已保护原文件");
    }
}
