using System.ComponentModel;
using System.Diagnostics;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Security.Principal;
using Microsoft.Win32.SafeHandles;

namespace HuChuan;

// Keep the 1.6 pipe and mutex names so an older installation is still a single instance.
// Never search the process list or act on a name supplied in a pipe message.
internal static class InstanceHandoff
{
    internal enum Route { Forward, LegacyClose, RequestClose, Decline }
    internal enum Result { Started, Forwarded, Exited, Busy, Declined, Failed }
    internal const int CloseRequest = -163;
    internal const byte Accepted = 3, Busy = 2, Refused = 0;
    private static readonly Version Current = typeof(App).Assembly.GetName().Version!;
    private static readonly Version Cooperative = new(1, 6, 3, 0);

    internal static bool ExplicitLaunch(string[] args) =>
        args.All(a => a is "--local-test" or "--force-replace");
    internal static bool BackgroundLaunch(string[] args) =>
        args.Contains("--background") && args.All(a => a is "--local-test" or "--background" or "--force-replace");

    internal static Route Choose(bool replace, Version running, Version starting)
    {
        if (!replace || (running == starting && running >= new Version(1, 7, 0, 0))) return Route.Forward;
        if (running > starting || running < new Version(1, 6, 0, 0)) return Route.Decline;
        return running < Cooperative ? Route.LegacyClose : Route.RequestClose;
    }

    internal static bool IsOurApp(string? product, string? original, int session, int peerSession) =>
        session == peerSession && product == "互传" &&
        string.Equals(original, "HuChuan.dll", StringComparison.OrdinalIgnoreCase);

    internal static bool Take(Mutex mutex, int milliseconds)
    {
        try { return mutex.WaitOne(milliseconds); }
        catch (AbandonedMutexException) { return true; }
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetNamedPipeServerProcessId(SafePipeHandle pipe, out uint pid);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetNamedPipeClientProcessId(SafePipeHandle pipe, out uint pid);
    [DllImport("user32.dll")]
    private static extern bool AllowSetForegroundWindow(uint processId);

    // Both endpoints use PipeOptions.CurrentUserOnly. Verify the Windows session and
    // embedded product metadata as well; distribution copies have versioned filenames.
    private static Process Peer(PipeStream pipe, out Version version)
    {
        uint pid;
        bool found = pipe is NamedPipeClientStream
            ? GetNamedPipeServerProcessId(pipe.SafePipeHandle, out pid)
            : GetNamedPipeClientProcessId(pipe.SafePipeHandle, out pid);
        if (!found || pid == 0 || pid > int.MaxValue || pid == Environment.ProcessId)
            throw new IOException();
        var peer = Process.GetProcessById((int)pid);
        try
        {
            using var self = Process.GetCurrentProcess();
            var info = peer.MainModule?.FileVersionInfo;
            if (info == null || !IsOurApp(info.ProductName, info.OriginalFilename, self.SessionId, peer.SessionId)
                || peer.HasExited) throw new IOException();
            version = new Version(info.FileMajorPart, info.FileMinorPart, info.FileBuildPart, info.FilePrivatePart);
            return peer;
        }
        catch { peer.Dispose(); throw; }
    }

    private static bool Unavailable(Exception ex) => ex is IOException or TimeoutException or Win32Exception
        or UnauthorizedAccessException or InvalidOperationException or ArgumentException or NotSupportedException;

    internal static bool CanAccept(NamedPipeServerStream pipe)
    {
        try
        {
            using var peer = Peer(pipe, out var starting);
            return starting >= Current;
        }
        catch (Exception ex) when (Unavailable(ex)) { return false; }
    }

    private static int Exchange(NamedPipeClientStream pipe, Route route, string[] files)
    {
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(9));
        using var registration = deadline.Token.Register(pipe.Dispose);
        using var output = new BinaryWriter(pipe, System.Text.Encoding.UTF8, leaveOpen: true);
        if (route == Route.RequestClose) output.Write(CloseRequest);
        else
        {
            // Zero files asks a legacy tray instance to restore its own main window.
            output.Write(files.Length);
            foreach (string file in files) output.Write(file);
        }
        output.Flush();
        return pipe.ReadByte();
    }

    internal static Result Contact(string channel, bool replace, string[] files, Func<bool> confirmLegacy)
    {
        try
        {
            using var pipe = new NamedPipeClientStream(".", channel, PipeDirection.InOut,
                PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly, TokenImpersonationLevel.Identification);
            pipe.Connect(8000);
            using var peer = Peer(pipe, out var running);
            Route route = Choose(replace && files.Length == 0, running, Current);
            if (route == Route.Decline) return Result.Declined;
            // A user reopening the desktop shortcut can pass activation to the
            // verified owner. A background file send must not take focus.
            if (route == Route.Forward && replace && files.Length == 0)
                AllowSetForegroundWindow((uint)peer.Id);
            int response = Exchange(pipe, route, files);
            if (route == Route.Forward) return response == 1 ? Result.Forwarded : Result.Failed;
            if (route == Route.RequestClose)
            {
                if (response == Busy) return Result.Busy;
                if (response != Accepted) return Result.Declined;
            }
            else
            {
                // 1.6.0–1.6.2: only the verified pipe owner's normal window close.
                // Its own active-transfer prompt decides; never dismiss it or force exit.
                if (response != 1) return Result.Failed;
                peer.Refresh();
                var handle = peer.MainWindowHandle;
                if (handle == IntPtr.Zero || peer.MainWindowTitle != "互传") return Result.Declined;
                var started = peer.StartTime;
                // Old releases cannot report local drafts. A refusal leaves the restored
                // window untouched; never retarget a different window after the prompt.
                if (!confirmLegacy()) return Result.Forwarded;
                peer.Refresh();
                if (!peer.HasExited && (peer.StartTime != started || peer.MainWindowHandle != handle ||
                    peer.MainWindowTitle != "互传" || !peer.CloseMainWindow())) return Result.Declined;
            }
            return peer.WaitForExit(15000) ? Result.Exited : Result.Failed;
        }
        catch (Exception ex) when (Unavailable(ex)) { return Result.Failed; }
    }

    internal static bool ForceCloseExisting(string channel, int waitMilliseconds = 5000)
    {
        try
        {
            using var pipe = new NamedPipeClientStream(".", channel, PipeDirection.InOut,
                PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly, TokenImpersonationLevel.Identification);
            pipe.Connect(2000);
            using var peer = Peer(pipe, out _);
            if (peer.HasExited) return true;
            peer.Kill(entireProcessTree: true);
            return peer.WaitForExit(waitMilliseconds);
        }
        catch (Exception ex) when (Unavailable(ex))
        {
            return true;
        }
    }
}
