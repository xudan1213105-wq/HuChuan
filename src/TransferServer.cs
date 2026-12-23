using System.Reflection;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Server.Kestrel.Core;
using Microsoft.Extensions.Logging;

namespace HuChuan;

internal sealed class TransferServer(TransferSession session) : IAsyncDisposable
{
    private Discovery? discovery;
    public bool Discoverable=>discovery!=null;
    private WebApplication? _app;
    public string Url { get; private set; } = "";
    private const string Cookie = "hc_device";
    private static readonly CookieOptions Options = new() { HttpOnly = true, SameSite = SameSiteMode.Strict, Path = "/api" };
    private static string? Ticket(HttpContext c) => c.Request.Cookies[Cookie];

    public async Task StartAsync(LanAddress lan, int port = 52879)
    {
        await DisposeAsync();
        try { await Bind(lan, port); }
        catch (IOException) when (port != 0) { await Bind(lan, 0); }
    }

    private async Task Bind(LanAddress lan, int port)
    {
        var builder = WebApplication.CreateSlimBuilder(new WebApplicationOptions { Args = [], ContentRootPath = AppContext.BaseDirectory });
        builder.Logging.ClearProviders();
        builder.WebHost.ConfigureKestrel(options =>
        {
            options.AddServerHeader = false;
            options.Limits.MaxRequestBodySize = TransferSession.MaxUpload;
            options.Limits.MaxConcurrentConnections = 48;
            options.Listen(lan.Address, port, l => l.Protocols = HttpProtocols.Http1);
        });
        var app = builder.Build();
        try
        {
            app.Use(async (ctx, next) =>
            {
                var remote = ctx.Connection.RemoteIpAddress;
                var expected = $"{lan.Address}:{ctx.Connection.LocalPort}";
                var req = ctx.Request;
                if (remote == null || !lan.Contains(remote) || req.Host.Value != expected ||
                    req.Headers.Origin.Count > 0 && req.Headers.Origin.ToString() != $"http://{expected}" ||
                    req.Method == "POST" && req.Headers["X-HuChuan"] != "1")
                {
                    ctx.Response.StatusCode = 403;
                    return;
                }
                var h = ctx.Response.Headers;
                h.CacheControl = "no-store";
                h.XContentTypeOptions = "nosniff";
                h["Referrer-Policy"] = "no-referrer";
                h.ContentSecurityPolicy = "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; object-src 'none'; form-action 'self'; img-src 'self' data:";
                await next(ctx);
            });
            foreach (var (route, file, type) in new[] { ("/", "index.html", "text/html"), ("/app.js", "app.js", "text/javascript"), ("/app.css", "app.css", "text/css") })
            {
                using var resource = Assembly.GetExecutingAssembly().GetManifestResourceStream("HuChuan.Web." + file)!;
                using var reader = new StreamReader(resource);
                var page = reader.ReadToEnd();
                app.MapGet(route, () => Results.Text(page, type + "; charset=utf-8"));
            }
            app.MapPost("/api/pair", Pair);
            app.MapPost("/api/challenge",(HttpContext c)=>{
                var signed=session.Challenge(c.Request.Headers["X-Pair"].ToString(),c.Request.Host.Value);
                if(signed==null)return session.Paused ? Results.StatusCode(423) : Results.Unauthorized();
                c.Response.Headers["X-Trust"]=signed;return Results.NoContent();
            });
            app.MapPost("/api/resume",(HttpContext c)=>{
                var signed=session.Resume(c.Request.Headers["X-Pair"].ToString(),c.Request.Host.Value,$"安卓 App  ·  {c.Connection.RemoteIpAddress}",out var cookie);
                if(signed==null)return Results.Unauthorized();
                c.Response.Headers["X-Trust"]=signed;
                c.Response.Cookies.Append(Cookie,cookie!,Options);return Results.NoContent();
            });
            app.MapPost("/api/leave", (HttpContext c) =>
            {
                session.Disconnect(Ticket(c));
                c.Response.Cookies.Delete(Cookie, Options);
                return Results.NoContent();
            });
            app.MapGet("/api/files", (HttpContext c) =>
            {
                int status = session.FilesIfChanged(Ticket(c), c.Request.Query["known"].ToString(), out var version, out var items);
                if (status != 200) return Results.StatusCode(status);
                return Results.Json(new
                {
                    computer = Environment.MachineName,
                    protocol = 2,
                    version,
                    files = items.Select(x => new { x.Id, x.Name, x.Size, saved = x.State == "手机已保存", unavailable = x.State is "文件有变动" or "文件不可用" })
                });
            });
            app.MapPost("/api/saved/{id}", (HttpContext c, string id) => Results.StatusCode(session.Saved(Ticket(c), id)));
            app.MapGet("/api/text", (HttpContext c) =>
            {
                var notes = session.ReadNotes(Ticket(c));
                if (notes != null && c.Request.Query.TryGetValue("known", out var known) && known.ToString() == (notes.FirstOrDefault()?.Id ?? "")) return Results.NoContent();
                return notes == null ? Results.Unauthorized() : Results.Json(notes);
            });
            app.MapPost("/api/text", (Delegate)ReceiveText);
            app.MapPost("/api/upload", (Delegate)Upload);
            app.MapGet("/api/upload/{id}", (HttpContext c, string id) =>
            {
                var receipts = session.CurrentReceipts(Ticket(c));
                if (receipts == null) return Results.Unauthorized();
                if (!TryOperation(id, out var operation)) return Results.BadRequest();
                int status = receipts.Lookup(operation, out var result);
                return result == null ? Results.StatusCode(status) : Results.Json(result);
            });
            app.MapGet("/api/get/{id}", Download);
            await app.StartAsync();
            _app = app;
            Url = app.Urls.Single();
            if(!System.Net.IPAddress.IsLoopback(lan.Address)){
                try{discovery=new Discovery(lan,new Uri(Url).Port);}
                catch(System.Net.Sockets.SocketException){ /* Continue with direct address pairing. */ }
            }
        }
        catch { await app.DisposeAsync(); throw; }
    }

    private async Task<IResult> ReceiveText(HttpContext c)
    {
        if (session.ForPhone(Ticket(c)) == null) return Results.Unauthorized();
        if (c.Request.ContentLength is not long n || n > TransferSession.TextLimit) return Results.StatusCode(413);
        byte[] body = new byte[(int)n];
        await c.Request.Body.ReadExactlyAsync(body, c.RequestAborted);
        try { return Results.StatusCode(session.PostText(new System.Text.UTF8Encoding(false, true).GetString(body), true, Ticket(c))); }
        catch (System.Text.DecoderFallbackException) { return Results.BadRequest(); }
    }

    private IResult Pair(HttpContext ctx)
    {
        string agent = ctx.Request.Headers.UserAgent.ToString();
        string kind = agent.StartsWith("HuChuan/") ? "安卓 App" : agent.Contains("Android") ? "Android" : agent.Contains("iPhone") ? "iPhone" : agent.Contains("iPad") ? "iPad" : "浏览器";
        var result = session.Pair(ctx.Request.Headers["X-Pair"].ToString(), $"{kind}  ·  {ctx.Connection.RemoteIpAddress}", out string? cookie,ctx.Request.Headers["X-Device-Key"].ToString(),out var desktop);
        if (result != PairResult.Ok) return Results.StatusCode(result switch { PairResult.Busy => 409, PairResult.Limited => 429, _ => 401 });
        if(desktop!=null)ctx.Response.Headers["X-Trust"]=desktop;
        ctx.Response.Cookies.Append(Cookie, cookie!, Options);
        return Results.NoContent();
    }

    private static bool TryOperation(string text, out Guid id) =>
        Guid.TryParseExact(text, "N", out id) || Guid.TryParseExact(text, "D", out id);

    private async Task<IResult> Upload(HttpContext c)
    {
        var req = c.Request;
        if (req.ContentLength is not long size || size > TransferSession.MaxUpload) return Results.StatusCode(413);
        string raw = req.Headers["X-File-Name"].ToString();
        if (raw.Length is 0 or > 4096) return Results.BadRequest();
        string name = Inbox.SafeName(Uri.UnescapeDataString(raw));
        string? ticket = Ticket(c);
        UploadReceipts? receipts = null;
        Guid operation = default;
        if (req.Headers.TryGetValue("X-Transfer-Id", out var header))
        {
            if (!TryOperation(header.ToString(), out operation)) return Results.BadRequest();
            receipts = session.CurrentReceipts(ticket);
            if (receipts == null) return Results.Unauthorized();
            if (!receipts.TryBegin(operation, name, size, out var prior))
                return prior == null ? Results.Conflict() : Results.Json(prior);
        }
        string? started = null;
        string? saved = null;
        CancellationToken token = default;
        string state = "已中断";
        try
        {
            int status = session.Begin(ticket, null, name, size, c.RequestAborted, out string id, out _, out token);
            if (status != 200) return Results.StatusCode(status);
            started = id;
            saved = await Inbox.StoreAsync(session.FolderFor(id), name, size, req.Body, n => session.Progress(id, n), token);
            state = "已接收";
            return Results.Json(new { name = Path.GetFileName(saved), size });
        }
        catch (Exception ex) when (ex is OperationCanceledException or EndOfStreamException or Microsoft.AspNetCore.Http.BadHttpRequestException || token.IsCancellationRequested) { return Results.StatusCode(409); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
        {
            state = "保存失败";
            return Results.StatusCode(507);
        }
        finally
        {
            // Finalize before Kestrel writes the response: a lost response must
            // not create another file, and a failed write must remain retryable.
            receipts?.Finish(operation, saved);
            if (started != null) session.End(started, state, saved);
        }
    }

    private async Task Download(HttpContext c, string id)
    {
        int status = session.Begin(Ticket(c), id, "", 0, c.RequestAborted, out _, out var offer, out var token);
        if (status != 200) { c.Response.StatusCode = status; return; }
        string state = "已中断";
        DownloadStream? sending = null;
        try
        {
            if (offer!.Png is { } png)
            {
                using var registration = token.Register(c.Abort);
                await Results.File(png, "image/png", offer.Name, enableRangeProcessing: true).ExecuteAsync(c);
                if (!token.IsCancellationRequested)
                {
                    state = c.Response.StatusCode == 200 ? "已发出" : "部分发送";
                    if (c.Response.StatusCode == 200) session.Progress(id, png.Length);
                }
                return;
            }
            await using var stream = new DownloadStream(offer.Path, n => session.Progress(id, n));
            if (stream.Length != offer.Size || File.GetLastWriteTimeUtc(offer.Path) != offer.Modified || File.GetAttributes(offer.Path).HasFlag(FileAttributes.ReparsePoint))
            {
                state = "文件有变动";
                c.Response.StatusCode = 410;
                return;
            }
            using var cancel = token.Register(c.Abort);
            sending = stream;
            await Results.File(stream, "application/octet-stream", offer.Name, enableRangeProcessing: true).ExecuteAsync(c);
            if (!token.IsCancellationRequested) state = c.Response.StatusCode == 200 ? "已发出" : "部分发送";
        }
        catch (OperationCanceledException) { c.Abort(); }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            // Only a failed source open/stat/read should invalidate an offer.
            // Socket writes can fail even before the response headers are sent.
            bool unavailable = offer!.Png == null && !token.IsCancellationRequested && (sending == null || sending.ReadFailed);
            if (unavailable) state = "文件不可用";
            if (unavailable && !c.Response.HasStarted) c.Response.StatusCode = 410;
            else c.Abort();
        }
        finally { session.End(id, state); }
    }

    private sealed class DownloadStream(string path, Action<long> progress) : FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 65536, FileOptions.Asynchronous | FileOptions.SequentialScan)
    {
        public bool ReadFailed { get; private set; }

        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken token = default)
        {
            int count;
            try { count = await base.ReadAsync(buffer, token); }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException)
            {
                ReadFailed = true;
                throw;
            }
            progress(Position);
            return count;
        }
    }

    public async ValueTask DisposeAsync()
    {
        if (_app is not { } app) return;
        discovery?.Dispose();discovery=null;
        _app = null;
        Url = "";
        session.Reset();
        using var stop = new CancellationTokenSource(TimeSpan.FromSeconds(3));
        try { await app.StopAsync(stop.Token); }
        finally { await app.DisposeAsync(); }
    }
}
