using Microsoft.Win32;

namespace HuChuan;

// Opt in for the signed-in user only. No service or elevation is required.
internal static class LoginStartup
{
    private const string RunKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string Name = "HuChuan";
    internal static string Command(string executable) => $"\"{executable}\" --background";

    private static string CurrentCommand => Command(Environment.ProcessPath!);
    internal static bool Enabled
    {
        get
        {
            using var key = Registry.CurrentUser.OpenSubKey(RunKey);
            return string.Equals(key?.GetValue(Name) as string, CurrentCommand, StringComparison.OrdinalIgnoreCase);
        }
        set
        {
            using var key = Registry.CurrentUser.CreateSubKey(RunKey);
            if (value)
            {
                if (CurrentCommand.Length > 260) throw new PathTooLongException();
                key.SetValue(Name, CurrentCommand, RegistryValueKind.String);
            }
            else if (string.Equals(key.GetValue(Name) as string, CurrentCommand, StringComparison.OrdinalIgnoreCase))
                key.DeleteValue(Name, throwOnMissingValue: false);
        }
    }
}
