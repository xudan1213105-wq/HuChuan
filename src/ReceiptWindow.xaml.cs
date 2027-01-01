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
        // Stay quiet for fullscreen, presentation, quiet or inaccessible desktops.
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

    internal void ShowLatest(string heading, string detail, string action, bool receipt)
    {
        Title = receipt ? "互传 · 收件提醒" : "互传 · 操作提醒";
        Heading.Text = "互传 · " + heading;
        Detail.Text = detail;
        ActionLabel.Text = action + "  →";
        AutomationProperties.SetName(OpenReceiptButton, Heading.Text + "，" + Detail.Text);
        var work = SystemParameters.WorkArea;
        Left = Math.Max(work.Left, work.Right - Width - 14);
        // Leave room for a floating input-method toolbar just above the taskbar.
        Top = Math.Max(work.Top, work.Bottom - Height - 40);
        if (!IsVisible) Show();
        _dismiss.Stop();
        _dismiss.Interval = TimeSpan.FromSeconds(receipt ? 8 : 5);
        if (!IsMouseOver) _dismiss.Start();
    }

    private void Open(object sender, RoutedEventArgs e) => _open();
    private void Dismiss(object sender, RoutedEventArgs e) => Close();
}
