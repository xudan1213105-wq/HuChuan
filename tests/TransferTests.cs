using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text.Json;
using Xunit;

namespace HuChuan.Tests;

public partial class TransferTests : IAsyncLifetime
{
    private readonly string _root = Path.Combine(Path.GetTempPath(), "hc-test-" + Guid.NewGuid().ToString("N"));
    private string? _destination;
    private readonly TransferSession _session;
    private readonly TransferServer _server;
    private readonly HttpClient _client = new(new HttpClientHandler { UseProxy = false });
    public TransferTests()
    {
        _session = new(() => _destination ?? _root);
        _server = new(_session);
    }
    public async Task InitializeAsync()
    {
        Directory.CreateDirectory(_root);
        await _server.StartAsync(new("test", IPAddress.Loopback, 8), 0);
        _client.BaseAddress = new(_server.Url);
    }
    public async Task DisposeAsync()
    {
        _client.Dispose();
        await _server.DisposeAsync();
        foreach (string path in Directory.EnumerateFiles(_root)) File.Delete(path);
        Directory.Delete(_root);
    }
    private async Task<HttpStatusCode> Pair(string proof)
    {
        using var req = new HttpRequestMessage(HttpMethod.Post, "/api/pair");
        req.Headers.Add("X-Pair", proof);
        req.Headers.Add("X-HuChuan", "1");
        using var response = await _client.SendAsync(req);
        return response.StatusCode;
    }
    private async Task<HttpResponseMessage> Upload(string name, byte[] data, string? transferId = null)
    {
        using var req = new HttpRequestMessage(HttpMethod.Post, "/api/upload") { Content = new ByteArrayContent(data) };
        req.Headers.Add("X-HuChuan", "1");
        req.Headers.Add("X-File-Name", Uri.EscapeDataString(name));
        if (transferId != null) req.Headers.Add("X-Transfer-Id", transferId);
        return await _client.SendAsync(req);
    }
    [Fact]
    public async Task PasteBatchIsAtomicAndDownloadableWithoutTempFiles()
    {
        string key = _session.View().Key;
        byte[] png = Convert.FromBase64String("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
        Assert.Equal(401, _session.SendPictures([png], "", key));
        Assert.Equal(HttpStatusCode.NoContent, await Pair(key));
        _client.DefaultRequestHeaders.Add("X-HuChuan", "1");
        Assert.Equal(409, _session.SendPictures([png], "wrong device", "old"));
        Assert.Equal(413, _session.SendPictures([png], new string('x', TransferSession.TextLimit + 1), key));
        Assert.Equal(400, _session.SendPictures(Enumerable.Repeat(png, 9).ToArray(), "too many", key));
        Assert.Empty(_session.Lists().Sent);
        Assert.Empty(_session.Notes());
        Assert.Equal(204, _session.SendPictures([png, png], "看这两张截图", key));
        Assert.Equal("看这两张截图", Assert.Single(_session.Notes()).Text);
        var items = _session.Lists().Sent;
        Assert.Equal(2, items.Length);
        Assert.NotEqual(items[0].Name, items[1].Name);
        foreach (var item in items)
        {
            Assert.EndsWith(".png", item.Name);
            using var result = await _client.GetAsync("/api/get/" + item.Id);
            Assert.Equal("image/png", result.Content.Headers.ContentType!.MediaType);
            Assert.Equal(png, await result.Content.ReadAsByteArrayAsync());
        }
        Assert.Empty(Directory.EnumerateFiles(_root));
        _session.Remove(items[0].Id);
        Assert.Equal(HttpStatusCode.NotFound, (await _client.GetAsync("/api/get/" + items[0].Id)).StatusCode);
        _session.Reset();
        Assert.Empty(_session.Lists().Sent);
        Assert.Empty(_session.Notes());
    }

    [Fact]
    public void QuickSendRejectsChangedDevice()
    {
        var key=_session.View().Key;
        Assert.Equal(PairResult.Ok,_session.Pair(key,"first",out _));
        Assert.Equal(204,_session.PostText("first",false,expectedKey:key));
        _session.Reset();
        Assert.Equal(PairResult.Ok,_session.Pair(_session.View().Key,"next",out _));
        Assert.Equal(409,_session.PostText("old draft",false,expectedKey:key));
        Assert.Empty(_session.Notes());
    }
    [Fact]
    public async Task NotesPreserveLogsAndReset()
    {
        _client.DefaultRequestHeaders.Add("X-HuChuan","1");
        Assert.Equal(HttpStatusCode.Unauthorized,(await _client.GetAsync("/api/text")).StatusCode);
        Assert.Equal(HttpStatusCode.NoContent,await Pair(_session.View().Key));
        string text=string.Concat(Enumerable.Repeat("  提示词🚀\r\n\t<script>日志</script>  \n",14000));
        Assert.Equal(HttpStatusCode.NoContent,(await _client.PostAsync("/api/text",new StringContent(text))).StatusCode);
        Assert.Equal(text,Assert.Single(_session.Notes()).Text);
        Assert.Equal(204,_session.PostText(text,false));
        var data=await _client.GetFromJsonAsync<JsonElement>("/api/text");
        Assert.False(data[0].GetProperty("fromPhone").GetBoolean());
        Assert.True(data[1].GetProperty("fromPhone").GetBoolean());
        Assert.Equal(text,data[0].GetProperty("text").GetString());
        string query="/api/text?known="+data[0].GetProperty("id").GetString();
        Assert.Equal(HttpStatusCode.NoContent,(await _client.GetAsync(query)).StatusCode);
        _session.ClearNotes();
        Assert.Equal("[]",await _client.GetStringAsync(query));
        Assert.Equal(204,_session.PostText("test",false));
        _session.Reset();
        Assert.Empty(_session.Notes());
        Assert.Equal(HttpStatusCode.Unauthorized,(await _client.GetAsync(query)).StatusCode);
    }
    [Fact]
    public async Task NotesValidateUtf8AndSize()
    {
        Assert.Equal(HttpStatusCode.NoContent,await Pair(_session.View().Key));
        _client.DefaultRequestHeaders.Add("X-HuChuan","1");
        Assert.Equal(413,(int)(await _client.PostAsync("/api/text",new StringContent(new string('中',350000)))).StatusCode);
        Assert.Equal(400,(int)(await _client.PostAsync("/api/text",new ByteArrayContent([255]))).StatusCode);
        Assert.Empty(_session.Notes());
    }
    [Fact]
    public async Task OnlyCompletedFileCanBeAcknowledged()
    {
        Assert.Equal(HttpStatusCode.NoContent,await Pair(_session.View().Key));
        _client.DefaultRequestHeaders.Add("X-HuChuan","1");
        string path=Path.Combine(_root,"test.txt");File.WriteAllText(path,"test");
        Assert.True(_session.Add(path));
        string id=_session.Lists().Sent.Single().Id;
        Assert.Equal(409,(int)(await _client.PostAsync("/api/saved/"+id,null)).StatusCode);
        Assert.Equal("test",await _client.GetStringAsync("/api/get/"+id));
        for(int i=0;i<100 && _session.View().Active>0;i++)await Task.Delay(10);
        Assert.Equal(204,(int)(await _client.PostAsync("/api/saved/"+id,null)).StatusCode);
        Assert.Equal("手机已保存",_session.Lists().Sent.Single().State);
        Assert.True(_session.Add(path));
        Assert.NotEqual(id,_session.Lists().Sent.Single().Id);
    }
    [Fact]
    public async Task PairUploadThenDownloadWithMatchingSha256()
    {
        const string name = "互传 安装包 + 版本 #2 🚀.apk";
        byte[] data = RandomNumberGenerator.GetBytes(35 * 1024 * 1024 + 369);
        Assert.Equal(HttpStatusCode.NoContent, await Pair(_session.View().Key));
        using var result = await Upload(name, data);
        Assert.Equal(HttpStatusCode.OK, result.StatusCode);
        Assert.Equal(name, (await result.Content.ReadFromJsonAsync<JsonElement>()).GetProperty("name").GetString());
        Assert.Equal(SHA256.HashData(data), SHA256.HashData(await File.ReadAllBytesAsync(Path.Combine(_root, name))));
        var before = await _client.GetFromJsonAsync<JsonElement>("/api/files");
        Assert.Empty(before.GetProperty("files").EnumerateArray());
        Assert.True(_session.Add(Path.Combine(_root, name)));
        Assert.False(_session.Add(Path.Combine(_root, name)));
        var files = await _client.GetFromJsonAsync<JsonElement>("/api/files");
        var item = files.GetProperty("files")[0];
        Assert.False(item.TryGetProperty("path", out _));
        Assert.Equal(name, item.GetProperty("name").GetString());
        var url = "/api/get/" + item.GetProperty("id").GetString();
        using var response = await _client.GetAsync(url);
        Assert.Equal(name, response.Content.Headers.ContentDisposition!.FileNameStar);
        Assert.Equal(SHA256.HashData(data), SHA256.HashData(await response.Content.ReadAsByteArrayAsync()));
        Assert.Equal(data.Length, _session.Lists().Sent.Single().Done);
        using var partial = new HttpRequestMessage(HttpMethod.Get, url);
        partial.Headers.Range = new RangeHeaderValue(123, 901);
        using var range = await _client.SendAsync(partial);
        Assert.Equal(HttpStatusCode.PartialContent, range.StatusCode);
        Assert.Equal(data[123..902], await range.Content.ReadAsByteArrayAsync());
        _session.Clear(true);
        Assert.Equal(HttpStatusCode.NotFound, (await _client.GetAsync(url)).StatusCode);
    }
    [Fact]
    public async Task PairingIsExclusiveAndResetRevokesFiles()
    {
        var page = await _client.GetStringAsync("/");
        Assert.Contains("id=\"pin\"", page);
        Assert.Contains("type=\"file\"", page);
        Assert.Contains("/api/files", await _client.GetStringAsync("/app.js"));
        Assert.Equal(HttpStatusCode.Unauthorized, (await _client.GetAsync("/api/files")).StatusCode);
        Assert.Equal(HttpStatusCode.Unauthorized, (await Upload("test.txt", [1])).StatusCode);
        Assert.Equal(HttpStatusCode.Unauthorized, (await _client.GetAsync("/api/get/abc")).StatusCode);
        Assert.Equal(HttpStatusCode.Forbidden, (await _client.PostAsync("/api/leave", null)).StatusCode);
        var view = _session.View();
        Assert.Equal(HttpStatusCode.Unauthorized, await Pair("bad"));
        Assert.Equal(HttpStatusCode.NoContent, await Pair(view.Pin));
        Assert.Equal(HttpStatusCode.Conflict, await Pair(view.Key));
        Assert.Equal(HttpStatusCode.OK, (await Upload("file", [])).StatusCode);
        Assert.True(_session.Add(Path.Combine(_root, "file")));
        _session.Reset();
        Assert.Empty(_session.Lists().Sent);
        Assert.Equal(HttpStatusCode.Unauthorized, (await _client.GetAsync("/api/files")).StatusCode);
        Assert.Equal(HttpStatusCode.Unauthorized, await Pair(view.Key));
        Assert.True(File.Exists(Path.Combine(_root,"file")));
    }
    [Fact]
    public async Task SameNameAndZeroLengthArePreserved()
    {
        Assert.Equal(HttpStatusCode.NoContent, await Pair(_session.View().Key));
        var results = await Task.WhenAll(Upload("照片.jpg", []), Upload("照片.jpg", [1,2,3]), Upload("照片.jpg", [4]));
        Assert.All(results, r => Assert.Equal(HttpStatusCode.OK, r.StatusCode));
        Assert.Equal(new long[]{0,1,3}, Directory.GetFiles(_root).Select(p => new FileInfo(p).Length).OrderBy(x=>x));
        Assert.True(File.Exists(Path.Combine(_root, "照片 (2).jpg")));
    }
    [Fact]
    public async Task StaleSourceDoesNotSendAReplacement()
    {
        Assert.Equal(HttpStatusCode.NoContent, await Pair(_session.View().Key));
        var path = Path.Combine(_root,"doc.txt");
        File.WriteAllText(path, "a");
        Assert.True(_session.Add(path));
        File.WriteAllText(path,"changed");
        Assert.Equal(HttpStatusCode.Gone, (await _client.GetAsync("/api/get/" + _session.Lists().Sent.Single().Id)).StatusCode);
        var files = (await _client.GetFromJsonAsync<JsonElement>("/api/files")).GetProperty("files");
        Assert.True(files[0].GetProperty("unavailable").GetBoolean());
    }
    [Fact]
    public async Task DisconnectWhileReceivingStopsWritingAndCleansUp()
    {
        Assert.Equal(HttpStatusCode.NoContent, await Pair(_session.View().Key));
        using var pause = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        using var request = new HttpRequestMessage(HttpMethod.Post, "/api/upload") { Content = new PausedFile(pause.Token) };
        request.Headers.Add("X-HuChuan", "1");
        request.Headers.Add("X-File-Name", "unfinished.bin");
        var sending = _client.SendAsync(request, pause.Token);
        while (_session.Lists().Received.FirstOrDefault()?.Done is not > 0) await Task.Delay(20, pause.Token);
        Assert.Single(Directory.GetFiles(_root, "*.partial"));
        _session.Reset();
        while (_session.View().Active != 0) await Task.Delay(20, pause.Token);
        Assert.Empty(Directory.GetFiles(_root));
        Assert.Equal("已中断", _session.Lists().Received.Single().State);
        pause.Cancel();
        try { using var result = await sending; Assert.False(result.IsSuccessStatusCode); }
        catch (Exception ex) when (ex is OperationCanceledException or HttpRequestException) { }
    }
    private sealed class PausedFile(CancellationToken token) : HttpContent
    {
        protected override bool TryComputeLength(out long length) { length = 8 * 1024 * 1024; return true; }
        protected override async Task SerializeToStreamAsync(Stream stream, TransportContext? context)
        {
            await stream.WriteAsync(new byte[256 * 1024], token);
            await stream.FlushAsync(token);
            await Task.Delay(Timeout.Infinite, token);
        }
    }
    [Fact]
    public async Task AbortedOrIncompleteUploadsLeaveNoPartial()
    {
        using var cts = new CancellationTokenSource();
        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => Inbox.StoreAsync(_root, "a.png", 2048, new MemoryStream(new byte[2048]), _ => cts.Cancel(), cts.Token));
        await Assert.ThrowsAsync<EndOfStreamException>(() => Inbox.StoreAsync(_root, "b.jpg", 12, new MemoryStream([1,2,3]), _ => {}, default));
        Assert.Empty(Directory.EnumerateFiles(_root));
    }
}

public class SessionTests
{
    [Theory]
    [InlineData("..\\..\\dir/evil.txt")]
    [InlineData("con.txt")]
    [InlineData("COM1 .tar.gz")]
    [InlineData("../.\\..")]
    [InlineData("file:stream")]
    [InlineData("a\u202Egpj.exe")]
    [InlineData("LPT9")]
    [InlineData("...")]
    public void NameIsSafeComponent(string name)
    {
        var safe = Inbox.SafeName(name);
        Assert.NotEqual(name, safe);
        Assert.NotEmpty(safe);
        Assert.Equal(safe, Path.GetFileName(safe));
        Assert.DoesNotContain(':', safe);
        Assert.False(safe.EndsWith('.'));
    }
    [Theory]
    [InlineData("192.168.3.12", true)]
    [InlineData("192.168.3.132", false)]
    [InlineData("192.168.4.1", false)]
    [InlineData("127.0.0.1", false)]
    public void RequireSameSubnet(string ip, bool expected)
    {
        Assert.Equal(expected, new LanAddress("Ethernet", IPAddress.Parse("192.168.3.50"), 25).Contains(IPAddress.Parse(ip)));
    }
    private sealed class Clock : TimeProvider
    {
        public DateTimeOffset Now = DateTimeOffset.UtcNow;
        public override DateTimeOffset GetUtcNow() => Now;
    }
    [Fact]
    public void FinishingOldTransferDoesNotExtendNewPhonesIdleDeadline()
    {
        var clock = new Clock();
        var session = new TransferSession(() => "", clock);
        Assert.Equal(PairResult.Ok, session.Pair(session.View().Key, "first", out var first));
        Assert.Equal(200, session.Begin(first, null, "a", 1, default, out var id, out _, out var token));
        session.Reset();
        Assert.True(token.IsCancellationRequested);
        Assert.Equal(PairResult.Ok, session.Pair(session.View().Key, "next", out var next));
        var deadline = session.View().Expires;
        Assert.Equal(1, session.View().Active);
        clock.Now = clock.Now.AddMinutes(25);
        session.End(id, "已中断");
        Assert.Equal(0, session.View().Active);
        Assert.Equal(deadline, session.View().Expires);
        clock.Now = clock.Now.AddMinutes(6);
        Assert.Null(session.ForPhone(next));
    }

    [Fact]
    public void RotationIdleTimeoutAndCancel()
    {
        var clock = new Clock();
        var s = new TransferSession(() => "", clock);
        var key = s.View().Key;
        clock.Now = clock.Now.AddMinutes(11);
        Assert.Equal(PairResult.Invalid, s.Pair(key, "phone", out _));
        for (int i=0;i<5;i++) s.Pair("-", "phone", out _);
        Assert.Equal(PairResult.Limited, s.Pair(s.View().Pin, "phone", out _));
        Assert.Equal(PairResult.Ok, s.Pair(s.View().Key, "phone", out var cookie));
        clock.Now = clock.Now.AddMinutes(31);
        Assert.Null(s.ForPhone(cookie));
        Assert.Equal(PairResult.Ok, s.Pair(s.View().Pin, "phone", out cookie));
        Assert.Equal(200, s.Begin(cookie, null, "a", 1, default, out var id, out _, out var token));
        s.Reset();
        Assert.True(token.IsCancellationRequested);
        s.End(id,"已中断");
        Assert.Null(s.ForPhone(cookie));
    }
}
