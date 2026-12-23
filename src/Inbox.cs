using System.Text;
using System.Text.RegularExpressions;

namespace HuChuan;

internal static class Inbox
{
    private static readonly Regex Device = new(@"^(CON|PRN|AUX|NUL|CLOCK\$|CONIN\$|CONOUT\$|COM[0-9¹²³]|LPT[0-9¹²³])\s*(\.|$)", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
    private static readonly char[] Invalid = Path.GetInvalidFileNameChars();

    public static string SafeName(string input)
    {
        var text = new StringBuilder();
        foreach (char c in input)
            text.Append(Invalid.Contains(c) || char.IsControl(c) || c is >= '\u202a' and <= '\u202e' or >= '\u2066' and <= '\u2069' ? '_' : c);
        string name = text.ToString().Trim().TrimEnd('.', ' ');
        if (name.Length == 0) name = "未命名文件";
        if (Device.IsMatch(name) || name.Equals("desktop.ini", StringComparison.OrdinalIgnoreCase)) name = "_" + name;
        if (name.Length <= 180) return name;
        var ext = Path.GetExtension(name);
        if (ext.Length > 24) ext = "";
        int take = 180 - ext.Length;
        if (char.IsHighSurrogate(name[take - 1])) take--;
        return name[..take].TrimEnd('.', ' ') + ext;
    }

    // The temporary file is in the destination directory so publishing is an atomic,
    // no-overwrite rename even if two senders picked the same name.
    public static async Task<string> StoreAsync(string folder, string name, long size, Stream body,
        Action<long> onBytes, CancellationToken token, InboxSpace? volume = null)
    {
        token.ThrowIfCancellationRequested();
        folder = Directory.CreateDirectory(folder).FullName;
        using var reservation = (volume ?? InboxSpace.ForFolder(folder)).Reserve(folder, size);
        token.ThrowIfCancellationRequested();
        name = SafeName(name);
        string temp = Path.Combine(folder, ".huchuan-" + Guid.NewGuid().ToString("N") + ".partial");
        // Do not release reserved bytes while they are still in a managed write buffer.
        var file = new FileStream(temp, FileMode.CreateNew, FileAccess.Write, FileShare.None, 1, FileOptions.Asynchronous | FileOptions.SequentialScan);
        try
        {
            await using (file)
            {
                await CopyBodyAsync(body, file, size, reservation, onBytes, token);
            }
            token.ThrowIfCancellationRequested();
            // Preserve Windows' downloaded-file prompt on volumes supporting alternate streams.
            try { File.WriteAllText(temp + ":Zone.Identifier", "[ZoneTransfer]\r\nZoneId=3\r\n"); }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException or NotSupportedException) { }
            string stem = Path.GetFileNameWithoutExtension(name), ext = Path.GetExtension(name);
            for (int index = 0; index <= 9999; index++)
            {
                token.ThrowIfCancellationRequested();
                string path = Path.Combine(folder, index == 0 ? name : $"{stem} ({index}){ext}");
                try { File.Move(temp, path, false); return path; }
                catch (IOException) when (File.Exists(path) || Directory.Exists(path)) { }
            }
            throw new IOException("同名文件过多");
        }
        catch
        {
            // The writer is closed. Never touch the destination after a successful move.
            try { File.Delete(temp); } catch (Exception e) when (e is IOException or UnauthorizedAccessException) { }
            throw;
        }
    }

    private static async Task CopyBodyAsync(Stream body, FileStream file, long size, InboxSpace.Lease reservation,
        Action<long> onBytes, CancellationToken token)
    {
        byte[] buffer = System.Buffers.ArrayPool<byte>.Shared.Rent(128 * 1024);
        try
        {
            long written = 0;
            while (written < size)
            {
                int n;
                try
                {
                    n = await body.ReadAsync(buffer.AsMemory(0, (int)Math.Min(buffer.Length, size - written)), token);
                }
                catch (Exception e) when (e is IOException or System.Net.Sockets.SocketException or ObjectDisposedException)
                {
                    // A lost request body is an interrupted transfer, not a disk error.
                    throw new EndOfStreamException("上传连接已中断", e);
                }
                if (n == 0) throw new EndOfStreamException();
                await file.WriteAsync(buffer.AsMemory(0, n), token);
                reservation.Written(n);
                written += n;
                onBytes(written);
            }
            await file.FlushAsync(token);
        }
        finally { System.Buffers.ArrayPool<byte>.Shared.Return(buffer); }
    }
}
