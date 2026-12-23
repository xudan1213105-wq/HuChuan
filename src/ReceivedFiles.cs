using System.Collections.Specialized;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Media.Imaging;

namespace HuChuan;

internal static class ReceivedFiles
{
    private static readonly SemaphoreSlim Decoders = new(2);
    public static bool IsPicture(string path) => Path.GetExtension(path).ToLowerInvariant() is
        ".jpg" or ".jpeg" or ".png" or ".bmp" or ".webp" or ".gif" or ".heic" or ".heif" or ".tif" or ".tiff" or ".avif";

    public static bool Exists(string path)
    {
        var file = new FileInfo(path);
        return file.Exists && !file.Attributes.HasFlag(FileAttributes.ReparsePoint);
    }

    public static DataObject AsFiles(IEnumerable<string> paths)
    {
        var list = new StringCollection();
        list.AddRange(paths.ToArray());
        var data = new DataObject();
        data.SetFileDropList(list);
        return data;
    }

    // Decode off the UI thread. OnLoad releases the handle before dragging or renaming.
    public static async Task<BitmapSource?> Decode(string path, int maxEdge = 0)
    {
        await Decoders.WaitAsync().ConfigureAwait(false);
        try
        {
            return await Task.Run<BitmapSource?>(() =>
            {
                if (!IsPicture(path) || !Exists(path)) return null;
                using var file = File.Open(path, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete);
                var frame = BitmapDecoder.Create(file, BitmapCreateOptions.DelayCreation | BitmapCreateOptions.IgnoreColorProfile,
                    BitmapCacheOption.None).Frames[0];
                int w = frame.PixelWidth, h = frame.PixelHeight;
                if (w < 1 || h < 1 || (long)w * h > 100_000_000 || (maxEdge == 0 && (long)w * h > 32_000_000)) return null;
                file.Position = 0;
                var image = new BitmapImage();
                image.BeginInit();
                image.StreamSource = file;
                image.CacheOption = BitmapCacheOption.OnLoad;
                image.CreateOptions = BitmapCreateOptions.IgnoreColorProfile;
                if (maxEdge > 0 && Math.Max(w, h) > maxEdge)
                {
                    if (w >= h) image.DecodePixelWidth = maxEdge;
                    else image.DecodePixelHeight = maxEdge;
                }
                image.EndInit();
                image.Freeze();
                return image;
            }).ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or NotSupportedException or
            ArgumentException or InvalidOperationException or FormatException or ExternalException or OverflowException or OutOfMemoryException)
        { return null; }
        finally { Decoders.Release(); }
    }
}
