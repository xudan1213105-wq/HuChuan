using System.Collections.Concurrent;
using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;

namespace HuChuan;

// One admission lock per destination volume, shared by all sessions in this process.
internal sealed class InboxSpace(Func<string, long> availableBytes)
{
    private static readonly ConcurrentDictionary<string, InboxSpace> Volumes = new(StringComparer.OrdinalIgnoreCase);
    private const long Headroom = 64L * 1024 * 1024;
    private readonly object _gate = new();
    private long _reserved;

    public static InboxSpace ForFolder(string folder)
    {
        // A mounted folder can be on a different volume than its drive letter suggests.
        // Prefer the volume GUID, falling back to a mount path or UNC share root.
        var mount = new StringBuilder(Math.Max(512, folder.Length + 2));
        var guid = new StringBuilder(128);
        string key = GetVolumePathNameW(folder, mount, mount.Capacity)
            ? GetVolumeNameForVolumeMountPointW(mount.ToString(), guid, guid.Capacity) ? guid.ToString() : mount.ToString()
            : Path.GetPathRoot(folder) ?? throw new IOException("无法确定接收目录所在卷");
        return Volumes.GetOrAdd(key, static _ => new InboxSpace(Available));
    }

    public Lease Reserve(string folder, long size)
    {
        ArgumentOutOfRangeException.ThrowIfNegative(size);
        lock (_gate)
        {
            // Sample inside the lock: another admission or completed write must not
            // be paired with a free-space reading taken before that change.
            long free = availableBytes(folder);
            if (free < Headroom || size > free - Headroom - _reserved)
                throw new IOException("接收磁盘空间不足");
            _reserved += size;
            return new Lease(this, size);
        }
    }

    internal sealed class Lease(InboxSpace volume, long size) : IDisposable
    {
        private long _remaining = size;

        public void Written(int count)
        {
            lock (volume._gate)
            {
                if (count < 0 || count > _remaining) throw new ArgumentOutOfRangeException(nameof(count));
                volume._reserved -= count;
                _remaining -= count;
            }
        }

        public void Dispose()
        {
            lock (volume._gate)
            {
                volume._reserved -= _remaining;
                _remaining = 0;
            }
        }
    }

    private static long Available(string folder)
    {
        if (!Path.EndsInDirectorySeparator(folder)) folder += Path.DirectorySeparatorChar;
        if (!GetDiskFreeSpaceExW(folder, out ulong free, IntPtr.Zero, IntPtr.Zero))
            throw new IOException("无法查询接收目录可用空间", new Win32Exception(Marshal.GetLastWin32Error()));
        return free > long.MaxValue ? long.MaxValue : (long)free;
    }

    [DllImport("kernel32.dll", ExactSpelling = true, CharSet = CharSet.Unicode)]
    private static extern bool GetVolumePathNameW(string path, StringBuilder mount, int capacity);

    [DllImport("kernel32.dll", ExactSpelling = true, CharSet = CharSet.Unicode)]
    private static extern bool GetVolumeNameForVolumeMountPointW(string mount, StringBuilder guid, int capacity);

    [DllImport("kernel32.dll", ExactSpelling = true, CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool GetDiskFreeSpaceExW(string folder, out ulong available, IntPtr total, IntPtr free);
}
