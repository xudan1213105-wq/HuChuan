using System.Net;
using System.Net.Http.Json;
using System.Text.Json;
using Xunit;

namespace HuChuan.Tests;

public partial class TransferTests
{
    [Fact]
    public void SelectedFilesStayLocalUntilTheirOriginalConnectionIsConfirmed()
    {
        string first = Path.Combine(_root, "first.txt"), second = Path.Combine(_root, "second.txt");
        File.WriteAllText(first, "first");
        File.WriteAllText(second, "second");
        var key = _session.View().Key;
        Assert.False(_session.Add(first));
        Assert.Equal(401, _session.AddBatch([first], key, out _, out _));
        Assert.Equal(PairResult.Ok, _session.Pair(key, "first phone", out _));
        Assert.Empty(_session.Lists().Sent);

        IEnumerable<string> ChangePhoneDuringSelection()
        {
            yield return first;
            _session.Reset();
            Assert.Equal(PairResult.Ok, _session.Pair(_session.View().Key, "second phone", out _));
            yield return second;
        }

        Assert.Equal(409, _session.AddBatch(ChangePhoneDuringSelection(), key, out var queued, out _));
        Assert.Equal(0, queued);
        Assert.Empty(_session.Lists().Sent);
        Assert.Equal(204, _session.AddBatch([first, second], _session.View().Key, out queued, out var skipped));
        Assert.Equal(2, queued);
        Assert.Equal(0, skipped);
        Assert.Equal(2, _session.Lists().Sent.Length);
    }

    [Fact]
    public void PendingFilesRequireExplicitApprovalForTheCurrentPhone()
    {
        var path = Path.Combine(_root, "pending.txt");
        File.WriteAllText(path, "private draft");
        _session.AddBatch([path], null, out var count, out _, keepPending: true);
        Assert.Equal(1, count);
        var pending = Assert.Single(_session.Lists().Sent);
        Assert.Equal("待确认", pending.State);
        var key = _session.View().Key;
        Assert.Equal(PairResult.Ok, _session.Pair(key, "phone", out var ticket));
        Assert.Empty(_session.ForPhone(ticket)!);
        Assert.Equal(409, _session.PublishPending("previous", [pending.Id]));
        Assert.Empty(_session.ForPhone(ticket)!);
        Assert.Equal(204, _session.PublishPending(key, [pending.Id]));
        Assert.Equal("pending.txt", Assert.Single(_session.ForPhone(ticket)!).Name);
    }

    [Fact]
    public void InFlightUploadHasASingleWriterAndFailureAllowsRetry()
    {
        var receipts = new UploadReceipts();
        var id = Guid.NewGuid();
        Assert.True(receipts.TryBegin(id, "log.txt", 13, out _));
        Assert.Equal(409, receipts.Lookup(id, out _));
        Assert.False(receipts.TryBegin(id, "log.txt", 13, out var inFlight));
        Assert.Null(inFlight);
        receipts.Finish(id, null);
        Assert.Equal(404, receipts.Lookup(id, out _));
        Assert.True(receipts.TryBegin(id, "log.txt", 13, out _));
        receipts.Finish(id, Path.Combine(_root, "log (1).txt"));
        Assert.Equal(200, receipts.Lookup(id, out var receipt));
        Assert.Equal("log (1).txt", receipt!.Name);
    }

    private async Task<JsonElement> FileSnapshot(string? known = null)
    {
        using var result = await _client.GetAsync(known == null ? "/api/files" : "/api/files?known=" + known);
        Assert.Equal(HttpStatusCode.OK, result.StatusCode);
        var snapshot = await result.Content.ReadFromJsonAsync<JsonElement>();
        Assert.False(string.IsNullOrEmpty(snapshot.GetProperty("version").GetString()));
        Assert.NotEqual(known, snapshot.GetProperty("version").GetString());
        return snapshot;
    }

    [Fact]
    public async Task UnchangedFileListSkipsTheBodyButNotTheNextUpdate()
    {
        Assert.Equal(HttpStatusCode.NoContent, await Pair(_session.View().Key));
        _client.DefaultRequestHeaders.Add("X-HuChuan", "1");
        var empty = await FileSnapshot();
        var version = empty.GetProperty("version").GetString()!;
        Assert.Empty(empty.GetProperty("files").EnumerateArray());
        using var noChange = await _client.GetAsync("/api/files?known=" + version);
        Assert.Equal(HttpStatusCode.NoContent, noChange.StatusCode);
        Assert.Empty(await noChange.Content.ReadAsByteArrayAsync());
        // Unconditional requests from older clients still receive the full list.
        Assert.Equal(version, (await FileSnapshot()).GetProperty("version").GetString());

        var path = Path.Combine(_root, "notes.txt");
        File.WriteAllText(path, "abc");
        Assert.True(_session.Add(path));
        var added = await FileSnapshot(version);
        var offer = Assert.Single(added.GetProperty("files").EnumerateArray());
        var id = offer.GetProperty("id").GetString()!;
        Assert.False(offer.GetProperty("saved").GetBoolean());
        Assert.Equal("abc", await _client.GetStringAsync("/api/get/" + id));
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        while (_session.View().Active > 0) await Task.Delay(10, timeout.Token);
        var beforeAck = (await FileSnapshot()).GetProperty("version").GetString()!;
        using var ack = await _client.PostAsync("/api/saved/" + id, null);
        Assert.Equal(HttpStatusCode.NoContent, ack.StatusCode);
        var saved = await FileSnapshot(beforeAck);
        Assert.True(saved.GetProperty("files")[0].GetProperty("saved").GetBoolean());
        _session.Remove(id);
        var removed = await FileSnapshot(saved.GetProperty("version").GetString());
        Assert.Empty(removed.GetProperty("files").EnumerateArray());
        _session.Reset();
        using var disconnected = await _client.GetAsync("/api/files?known=" + removed.GetProperty("version").GetString());
        Assert.Equal(HttpStatusCode.Unauthorized, disconnected.StatusCode);
    }

    [Fact]
    public async Task FailedDestinationDoesNotPublishAReceiptOrPreventSameIdRetry()
    {
        Assert.Equal(HttpStatusCode.NoContent, await Pair(_session.View().Key));
        var id = Guid.NewGuid().ToString("N");
        const string name = "report.txt";
        byte[] body = [1, 2, 3];
        // A regular file where a directory was expected: a deterministic local I/O failure.
        _destination = Path.Combine(_root, "unavailable");
        File.WriteAllText(_destination, "original");
        using var failed = await Upload(name, body, id);
        Assert.Equal(HttpStatusCode.InsufficientStorage, failed.StatusCode);
        Assert.Equal("保存失败", Assert.Single(_session.Lists().Received).State);
        Assert.Equal(0, _session.View().Active);
        Assert.Equal("original", File.ReadAllText(Assert.Single(Directory.GetFiles(_root))));
        using var missing = await _client.GetAsync("/api/upload/" + id);
        Assert.Equal(HttpStatusCode.NotFound, missing.StatusCode);

        _destination = null;
        using var retry = await Upload(name, body, id);
        Assert.Equal(HttpStatusCode.OK, retry.StatusCode);
        var receipt = await _client.GetFromJsonAsync<JsonElement>("/api/upload/" + id);
        Assert.Equal(name, receipt.GetProperty("name").GetString());
        Assert.Equal(body.Length, receipt.GetProperty("size").GetInt32());
        Assert.Equal(body, File.ReadAllBytes(Path.Combine(_root, name)));
        Assert.Equal(2, Directory.GetFiles(_root).Length);
    }

    [Fact]
    public async Task RepeatedTransferIdReusesStoredResultButNewSendKeepsBothFiles()
    {
        Assert.Equal(HttpStatusCode.NoContent, await Pair(_session.View().Key));
        var id = Guid.NewGuid();
        string lookup = "/api/upload/" + id.ToString("N");
        using var missing = await _client.GetAsync(lookup);
        Assert.Equal(HttpStatusCode.NotFound, missing.StatusCode);
        const string name = "photo.png";
        byte[] bytes = [7, 8, 9];
        // The first response is deliberately not used by the simulated sender.
        using (var initial = await Upload(name, bytes, id.ToString("D")))
            Assert.Equal(HttpStatusCode.OK, initial.StatusCode);
        var receipt = await _client.GetFromJsonAsync<JsonElement>(lookup);
        Assert.Equal(name, receipt.GetProperty("name").GetString());
        Assert.Equal(bytes.Length, receipt.GetProperty("size").GetInt32());
        using var retry = await Upload(name, bytes, id.ToString("N"));
        Assert.Equal(HttpStatusCode.OK, retry.StatusCode);
        Assert.Equal(name, (await retry.Content.ReadFromJsonAsync<JsonElement>()).GetProperty("name").GetString());
        using var mismatch = await Upload(name, [7], id.ToString("N"));
        Assert.Equal(HttpStatusCode.Conflict, mismatch.StatusCode);
        Assert.Single(_session.Lists().Received);
        Assert.Equal(bytes, File.ReadAllBytes(Assert.Single(Directory.GetFiles(_root))));

        using var intentional = await Upload(name, bytes, Guid.NewGuid().ToString("N"));
        Assert.Equal(HttpStatusCode.OK, intentional.StatusCode);
        Assert.Equal("photo (1).png", (await intentional.Content.ReadFromJsonAsync<JsonElement>()).GetProperty("name").GetString());
        Assert.Equal(2, Directory.GetFiles(_root).Length);
        _session.Reset();
        Assert.Equal(HttpStatusCode.NoContent, await Pair(_session.View().Key));
        using var afterReset = await _client.GetAsync(lookup);
        Assert.Equal(HttpStatusCode.NotFound, afterReset.StatusCode);
    }
}
