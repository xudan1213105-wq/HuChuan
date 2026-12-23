using System.IO.Pipes;
using System.Security.Principal;
using System.Windows.Threading;
using System.Windows;

namespace HuChuan;
public partial class App : Application
{
    internal static readonly bool LocalTest = Environment.GetCommandLineArgs().Skip(1).Contains("--local-test");
    internal static readonly bool ForceReplace = Environment.GetCommandLineArgs().Skip(1).Contains("--force-replace");
    private static readonly string Channel = "HuChuan.Native." + WindowsIdentity.GetCurrent().User!.Value + (LocalTest ? ".Test" : "");
    private readonly Mutex _mutex = new(false, @"Local\" + Channel);
    private readonly CancellationTokenSource _stop = new();
    private bool _owner;
    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        bool background = InstanceHandoff.BackgroundLaunch(e.Args);
        var files = e.Args.Where(a => a is not ("--local-test" or "--background" or "--force-replace") && (Path.IsPathFullyQualified(a) || File.Exists(a)))
            .Select(Path.GetFullPath).ToArray();
        var result = StartOrForward(InstanceHandoff.ExplicitLaunch(e.Args), files, background);
        if (result == InstanceHandoff.Result.Started) return;
        if (!background && result != InstanceHandoff.Result.Forwarded)
        {
            string message = result switch
            {
                InstanceHandoff.Result.Busy => "互传正在传输或有未发送内容。请处理完成后重试，或从原窗口正常退出。",
                InstanceHandoff.Result.Declined => "无法安全接替正在运行的版本。请先从原窗口或托盘正常退出，再打开此版本。",
                _ when files.Length != 0 => "未能确认文件已交给正在运行的互传，请检查原窗口的文件列表。",
                _ => "未能确认原互传已退出。请检查原窗口或托盘，正常退出后重试。"
            };
            MessageBox.Show(message, files.Length == 0 ? "互传 · 未切换版本" : "互传 · 文件转交");
        }
        Shutdown();
    }

    private InstanceHandoff.Result StartOrForward(bool replace, string[] files, bool background)
    {
        // Serialize launchers separately from the lifetime mutex. Concurrent double
        // clicks join the first launch instead of replacing its successor in a loop.
        using var gate = new Mutex(false, @"Local\" + Channel + ".Launch");
        if (!InstanceHandoff.Take(gate, background ? 0 : 18000))
            return background ? InstanceHandoff.Result.Forwarded : InstanceHandoff.Result.Failed;
        try
        {
            _owner = InstanceHandoff.Take(_mutex, 0);
            if (!_owner)
            {
                // A logon task must never open or replace an existing window.
                if (background) return InstanceHandoff.Result.Forwarded;
                var result = InstanceHandoff.Contact(Channel, replace, files, () =>
                    MessageBox.Show("将正常关闭旧版互传，再打开此版本。旧版无法检查未发送的文件和草稿，退出后这些内容会丢失。\n\n如有未发送内容，请选“否”先处理。现在接替旧版吗？",
                        "互传 · 接替旧版", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No)
                    == MessageBoxResult.Yes);
                if (result != InstanceHandoff.Result.Exited)
                {
                    if (ForceReplace && InstanceHandoff.ForceCloseExisting(Channel))
                    {
                        _owner = InstanceHandoff.Take(_mutex, 3000);
                        if (_owner) goto StartWindow;
                    }
                    return result;
                }
                // Never contact another process if someone else won the lifetime mutex.
                _owner = InstanceHandoff.Take(_mutex, 1500);
                if (!_owner) return InstanceHandoff.Result.Failed;
            }
        StartWindow:
            var window = new MainWindow();
            MainWindow = window;
            window.Start(background);
            if (files.Length != 0) window.FromExplorer(files);
            _ = Task.Run(() => Listen(window, _stop.Token));
            return InstanceHandoff.Result.Started;
        }
        finally { gate.ReleaseMutex(); }
    }
    private static async Task Listen(MainWindow window, CancellationToken stop)
    {
        while (!stop.IsCancellationRequested)
        {
            try
            {
                using var pipe = new NamedPipeServerStream(Channel, PipeDirection.InOut, 1, PipeTransmissionMode.Byte, PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly);
                await pipe.WaitForConnectionAsync(stop);
                using var timeout = CancellationTokenSource.CreateLinkedTokenSource(stop);
                timeout.CancelAfter(8000);
                using var registration = timeout.Token.Register(pipe.Dispose);
                using var input = new BinaryReader(pipe);
                int count = input.ReadInt32();
                if (count == InstanceHandoff.CloseRequest)
                {
                    if (!InstanceHandoff.CanAccept(pipe)) { pipe.WriteByte(InstanceHandoff.Refused); continue; }
                    await window.Dispatcher.InvokeAsync(() =>
                    {
                        if (!window.CanHandOff) { pipe.WriteByte(InstanceHandoff.Busy); return; }
                        // If the requester has gone away do not start shutting down.
                        pipe.WriteByte(InstanceHandoff.Accepted);
                        window.ExitApplication();
                    }, DispatcherPriority.Normal, timeout.Token);
                    continue;
                }
                if (count is < 0 or > 500) continue;
                string[] files = new string[count];
                for (int i = 0; i < count; i++) files[i] = input.ReadString();
                await window.Dispatcher.InvokeAsync(() => window.FromExplorer(files));
                pipe.WriteByte(1);
            }
            catch (OperationCanceledException) when (stop.IsCancellationRequested) { break; }
            catch (OperationCanceledException) { /* Request timed out before the UI was ready. */ }
            catch (Exception ex) when (ex is IOException or ObjectDisposedException or FormatException or UnauthorizedAccessException) { await Task.Delay(50); }
        }
    }
    protected override void OnExit(ExitEventArgs e)
    {
        _stop.Cancel();
        if (_owner) _mutex.ReleaseMutex();
        _mutex.Dispose();
        base.OnExit(e);
    }
}
