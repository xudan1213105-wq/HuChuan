using System.Net;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using Xunit;

namespace HuChuan.Tests;

public partial class TransferTests
{
    private async Task<(string Id, byte[] Bytes)> OfferRangeFixture()
    {
        Assert.Equal(HttpStatusCode.NoContent, await Pair(_session.View().Key));
        _client.DefaultRequestHeaders.Add("X-HuChuan", "1");
        var bytes = new byte[2 * 65536 + 37];
        new Random(173).NextBytes(bytes);
        string path = Path.Combine(_root, "range.bin");
        await File.WriteAllBytesAsync(path, bytes);
        Assert.True(_session.Add(path));
        return (Assert.Single(_session.Lists().Sent).Id, bytes);
    }

    // The body can reach the client just before Download's finally block commits the state.
    private async Task WaitForDownloadEnd()
    {
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        while (_session.View().Active > 0) await Task.Delay(10, timeout.Token);
    }

    private async Task<byte[]> ReadRange(string id, int size, int first, int? last)
    {
        using var request = new HttpRequestMessage(HttpMethod.Get, "/api/get/" + id);
        request.Headers.Range = new RangeHeaderValue(first, last);
        using var response = await _client.SendAsync(request);
        Assert.Equal(HttpStatusCode.PartialContent, response.StatusCode);
        var range = response.Content.Headers.ContentRange;
        Assert.NotNull(range);
        int end = last ?? (size - 1);
        Assert.Equal("bytes", range.Unit);
        Assert.Equal((long?)first, range.From);
        Assert.Equal((long?)end, range.To);
        Assert.Equal((long?)size, range.Length);
        Assert.Equal((long?)(end - first + 1), response.Content.Headers.ContentLength);
        byte[] bytes = await response.Content.ReadAsByteArrayAsync();
        Assert.Equal(end - first + 1, bytes.Length);
        await WaitForDownloadEnd();
        Assert.Equal("部分发送", Assert.Single(_session.Lists().Sent).State);
        return bytes;
    }

    [Fact]
    public async Task ResumeCompatibility_AdjacentRangesRebuildFileWithoutMarkingSaved()
    {
        var (id, bytes) = await OfferRangeFixture();
        const int split = 65537; // Deliberately not on a buffer boundary.
        var prefix = await ReadRange(id, bytes.Length, 0, split - 1);
        var suffix = await ReadRange(id, bytes.Length, split, null);
        byte[] joined = [.. prefix, .. suffix];
        Assert.Equal(SHA256.HashData(bytes), SHA256.HashData(joined));

        // The legacy protocol has no receipt for a file assembled from multiple 206s.
        using var ack = await _client.PostAsync("/api/saved/" + id, null);
        Assert.Equal(HttpStatusCode.Conflict, ack.StatusCode);
        var item = Assert.Single((await FileSnapshot()).GetProperty("files").EnumerateArray());
        Assert.False(item.GetProperty("saved").GetBoolean());
        Assert.False(item.GetProperty("unavailable").GetBoolean());
    }

    [Fact]
    public async Task ResumeCompatibility_WholeRetryWaitsForSavedReceipt()
    {
        var (id, bytes) = await OfferRangeFixture();
        await ReadRange(id, bytes.Length, 0, 8191);
        using var full = await _client.GetAsync("/api/get/" + id);
        Assert.Equal(HttpStatusCode.OK, full.StatusCode);
        Assert.Null(full.Content.Headers.ContentRange);
        byte[] downloaded = await full.Content.ReadAsByteArrayAsync();
        Assert.Equal(bytes.Length, downloaded.Length);
        Assert.Equal(SHA256.HashData(bytes), SHA256.HashData(downloaded));
        await WaitForDownloadEnd();
        Assert.Equal("已发出", Assert.Single(_session.Lists().Sent).State);
        Assert.False((await FileSnapshot()).GetProperty("files")[0].GetProperty("saved").GetBoolean());

        // A lost response may cause the same receipt to be sent twice.
        for (int i = 0; i < 2; i++)
        {
            using var ack = await _client.PostAsync("/api/saved/" + id, null);
            Assert.Equal(HttpStatusCode.NoContent, ack.StatusCode);
            Assert.Equal("手机已保存", Assert.Single(_session.Lists().Sent).State);
            var item = Assert.Single((await FileSnapshot()).GetProperty("files").EnumerateArray());
            Assert.True(item.GetProperty("saved").GetBoolean());
        }
    }
}
