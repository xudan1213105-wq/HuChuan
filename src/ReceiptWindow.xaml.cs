using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Threading;
using Microsoft.Win32;

namespace HuChuan;

// A user click lands on the receiver's own window. No shell shortcut, COM
// registration or external launcher is needed to route it back to the app.
public partial class ReceiptWindow : Window
{
    private readonly DispatcherTimer _dismiss = new() { Interval = TimeSpan.FromSeconds(8) };
    private readonly Action _open;

    internal ReceiptWindow(Action open)
    {
        InitializeComponent();
        _open = open;
        _dismiss.Tick += (_, _) => Close();
        MouseEnter += (_, _) => _dismiss.Stop();
        MouseLeave += (_, _) => { if (IsVisible) _dismiss.Start(); };
        Closed += (_, _) => _dismiss.Stop();
    }

    [DllImport("shell32.dll")]
    private static extern int SHQueryUserNotificationState(out int state);

    internal static bool CanShowBanner()
    {
        // Defer to the shell for fullscreen, presentation, quiet or inaccessible desktops.
        const int acceptsNotifications = 5;
        if (SystemParameters.HighContrast || SHQueryUserNotificationState(out int state) != 0 ||
            state != acceptsNotifications) return false;
        try
        {
            return Registry.GetValue(@"HKEY_CURRENT_USER\Software\Microsoft\Windows\CurrentVersion\PushNotifications",
                "ToastEnabled", 1) is not 0;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or System.Security.SecurityException)
        {
            return false;
        }
    }

    internal void ShowLatest(string? fileName)
    {
        Heading.Text = fileName == null ? "互传 · 收到手机文字" : "互传 · 已收到文件";
        Detail.Text = fileName ?? "手机发来了一条文字消息";
        ActionLabel.Text = fileName == null ? "查看消息  →" : "查看收件  →";
        AutomationProperties.SetName(OpenReceiptButton, Heading.Text + "，" + Detail.Text);
        var work = SystemParameters.WorkArea;
        Left = Math.Max(work.Left, work.Right - Width - 14);
        Top = Math.Max(work.Top, work.Bottom - Height - 14);
        if (!IsVisible) Show();
        _dismiss.Stop();
        if (!IsMouseOver) _dismiss.Start();
    }

    private void Open(object sender, RoutedEventArgs e) => _open();
    private void Dismiss(object sender, RoutedEventArgs e) => Close();
}
