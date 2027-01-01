using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Xunit;

namespace HuChuan.Tests;

public class PasteTests
{
    [Fact]
    public void NewImageSupersedesOlderDecodeEvenBeforeEitherWrites()
    {
        var guard = new ImageCopyGuard(() => 12);
        var first = guard.Begin()!;
        var second = guard.Begin()!;
        Assert.False(first());
        Assert.True(second());
    }

    [Fact]
    public void ClipboardChangeDuringDecodeOrEncodingCancelsImage()
    {
        uint sequence = 10;
        var guard = new ImageCopyGuard(() => sequence);
        var decoding = guard.Begin()!;
        sequence++;
        Assert.False(decoding());
        var encoding = guard.Begin()!;
        Assert.True(encoding());
        sequence++;
        Assert.False(encoding());
        Assert.True(guard.Begin()!());
    }

    [Fact]
    public void UnavailableClipboardNeverAuthorizesAnOldWrite()
    {
        uint sequence = 7;
        var guard = new ImageCopyGuard(() => sequence);
        var old = guard.Begin()!;
        sequence = 0;
        Assert.Null(guard.Begin());
        sequence = 7;
        Assert.False(old());
    }

    [Theory]
    [InlineData("PNG")]
    [InlineData("image/png")]
    [InlineData("Bitmap")]
    public async Task ScreenshotRoundTripsAcrossThreads(string format)
    {
        var tcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        var thread = new Thread(() =>
        {
            try
            {
                var data = new DataObject();
                var pixels = new byte[400 * 200 * 4];
                pixels[0] = 25; pixels[1] = 55; pixels[2] = 201; pixels[3] = 255;
                var bmp = BitmapSource.Create(400, 200, 96, 96, PixelFormats.Bgra32, null, pixels, 1600);
                if (format == "Bitmap") data.SetImage(bmp);
                else
                {
                    var png = new PngBitmapEncoder();
                    png.Frames.Add(BitmapFrame.Create(bmp));
                    var stream = new MemoryStream();
                    png.Save(stream);
                    data.SetData(format, stream);
                }
                var source = PastedPicture.Read(data);
                Assert.NotNull(source);
                var output = Task.Run(() => PastedPicture.Encode(source)).GetAwaiter().GetResult();
                Assert.True(output.Thumbnail.IsFrozen);
                Assert.Equal(160, output.Thumbnail.PixelWidth);
                using var received = new MemoryStream(output.Png);
                var frame = new PngBitmapDecoder(received, BitmapCreateOptions.None, BitmapCacheOption.OnLoad).Frames[0];
                Assert.Equal(400, frame.PixelWidth);
                Assert.Equal(200, frame.PixelHeight);
                var pixel = new byte[4];
                new FormatConvertedBitmap(frame, PixelFormats.Bgra32, null, 0).CopyPixels(new Int32Rect(0, 0, 1, 1), pixel, 4, 0);
                Assert.Equal(pixels[..4], pixel);
                tcs.SetResult();
            }
            catch (Exception ex) { tcs.SetException(ex); }
        });
        thread.SetApartmentState(ApartmentState.STA);
        thread.Start();
        await tcs.Task.WaitAsync(TimeSpan.FromSeconds(10));
    }
}
