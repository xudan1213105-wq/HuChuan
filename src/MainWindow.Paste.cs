using System.Collections.ObjectModel;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace HuChuan;

internal sealed record PastedPicture(byte[] Png, BitmapSource Thumbnail, string Label)
{
    internal static BitmapSource? Read(IDataObject data)
    {
        // Prefer PNG: native clipboard bitmaps often discard transparency.
        foreach (string format in new[] { "PNG", "image/png" })
        {
            if (!data.GetDataPresent(format, false)) continue;
            try
            {
                if (data.GetData(format, false) is not Stream stream || !stream.CanSeek) continue;
                stream.Position = 0;
                var frame = new PngBitmapDecoder(stream, BitmapCreateOptions.IgnoreColorProfile, BitmapCacheOption.OnLoad).Frames[0];
                // BitmapFrame keeps its decoder's dispatcher even when frozen. Transfer pixels only.
                var pixels = new FormatConvertedBitmap(frame, PixelFormats.Bgra32, null, 0);
                pixels.Freeze();
                return pixels;
            }
            catch (Exception ex) when (ex is IOException or FormatException or NotSupportedException or ArgumentException or ExternalException) { }
        }
        // Windows synthesizes CF_BITMAP from a DIB/DIBV5 for screenshot tools.
        if (data.GetData(DataFormats.Bitmap) is not BitmapSource source) return null;
        BitmapSource bitmap = new FormatConvertedBitmap(source, PixelFormats.Bgr32, null, 0);
        bitmap.Freeze();
        return bitmap;
    }

    internal static PastedPicture Encode(BitmapSource image)
    {
        int width = image.PixelWidth, height = image.PixelHeight;
        if ((long)width * height > 32_000_000) throw new InvalidDataException("截图太大，请分段截图或直接发送原文件");
        using var output = new MemoryStream();
        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(image));
        encoder.Save(output);
        if (output.Length > TransferSession.MaxPasteBytes) throw new InvalidDataException("截图超过 64 MiB，请分段截图");
        output.Position = 0;
        var thumb = new BitmapImage();
        thumb.BeginInit();
        thumb.CacheOption = BitmapCacheOption.OnLoad;
        thumb.StreamSource = output;
        if (width >= height) thumb.DecodePixelWidth = Math.Min(160, width);
        else thumb.DecodePixelHeight = Math.Min(160, height);
        thumb.EndInit();
        thumb.Freeze();
        return new(output.ToArray(), thumb, $"待发截图 · {width} × {height}");
    }
}

public partial class MainWindow
{
    private readonly ObservableCollection<PastedPicture> _pictures = [];
    private bool _encodingPicture;
    private string? _sendAfterPaste;

    private async void PasteClipboard()
    {
        if (_encodingPicture) { Notify("正在处理上一张截图，请稍后再粘贴"); return; }
        var target = _session.View();
        string? queuedKey = null;
        try
        {
            if (Clipboard.GetDataObject() is not { } data) return;
            if (data.GetDataPresent(DataFormats.FileDrop) && data.GetData(DataFormats.FileDrop) is string[] files && files.Length > 0)
            {
                AddFiles(files, target);
                return;
            }
            Draft.Focus();
            var image = PastedPicture.Read(data);
            if (image == null)
            {
                if (data.GetData(DataFormats.UnicodeText) is string text)
                {
                    int start = Draft.SelectionStart;
                    _draftOrigin ??= target;
                    Draft.SelectedText = text;
                    Draft.Select(Math.Min(start + text.Length, Draft.Text.Length), 0);
                    int line = Draft.GetLineIndexFromCharacterIndex(Draft.CaretIndex);
                    if (line >= 0) Draft.ScrollToLine(line);
                }
                else Notify("请先复制截图、文字或文件");
                return;
            }
            if (_pictures.Count >= TransferSession.MaxPasteCount) { Notify("一次最多发送 8 张截图"); return; }
            _draftOrigin ??= target;
            _encodingPicture = true;
            TrackDraft();
            SendText.Content = "处理中";
            var picture = await Task.Run(() => PastedPicture.Encode(image));
            if (_stopping) return;
            if (_pictures.Sum(p => (long)p.Png.Length) + picture.Png.Length > TransferSession.MaxPasteBytes)
            { Notify("截图合计超过 64 MiB，请分批发送"); return; }
            _pictures.Add(picture);
            UpdatePictures();
            PicturesBar.ScrollToRightEnd();
        }
        catch (InvalidDataException ex) { Notify(ex.Message); return; }
        catch (Exception ex) when (ex is ExternalException or InvalidOperationException or NotSupportedException or
            ArgumentException or IOException or FormatException or OutOfMemoryException or OverflowException)
        { Notify("粘贴失败，请重新复制或缩小截图后再试"); return; }
        finally
        {
            queuedKey = _sendAfterPaste;
            _sendAfterPaste = null;
            _encodingPicture = false;
            SendText.Content = "发送";
            Draft.IsReadOnly = false;
            TrackDraft();
        }
        if (queuedKey != null) SendPictures(queuedKey);
    }

    private void RemovePictureClick(object sender, RoutedEventArgs e)
    {
        if (sender is Button { DataContext: PastedPicture picture }) _pictures.Remove(picture);
        _sendAfterPaste = null;
        UpdatePictures();
        TrackDraft();
        Draft.Focus();
    }

    private void UpdatePictures() => PicturesBar.Visibility = _pictures.Count == 0 ? Visibility.Collapsed : Visibility.Visible;
}
