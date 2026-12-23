using Xunit;

namespace HuChuan.Tests;

public class InboxSpaceTests
{
    private const long Headroom = 64L * 1024 * 1024;

    [Fact]
    public async Task OnlyOneCompetingUploadCanClaimTheLastSpace()
    {
        var volume = new InboxSpace(_ => Headroom + 100);
        var start = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        async Task<InboxSpace.Lease?> Compete(int index)
        {
            await start.Task;
            try { return volume.Reserve($"inbox-{index}", 60); }
            catch (IOException) { return null; }
        }
        var pending = Enumerable.Range(0, 16).Select(Compete).ToArray();
        start.SetResult(true);
        var results = await Task.WhenAll(pending);
        using var winner = Assert.Single(results.OfType<InboxSpace.Lease>());
        using var otherVolume = new InboxSpace(_ => Headroom + 100).Reserve("elsewhere", 100);
        using var spare = volume.Reserve("another-folder", 40);
        Assert.Throws<IOException>(() => volume.Reserve("inbox", 1));
    }

    [Fact]
    public void WrittenBytesAreNotCountedTwiceAndDisposeOnlyReleasesTheRemainderOnce()
    {
        long free = Headroom + 100;
        var volume = new InboxSpace(_ => free);
        var first = volume.Reserve("a", 60);
        free -= 30;
        first.Written(30);
        using var second = volume.Reserve("b", 40);
        Assert.Throws<IOException>(() => volume.Reserve("c", 1));
        first.Dispose();
        first.Dispose();
        using var third = volume.Reserve("c", 30);
        Assert.Throws<IOException>(() => volume.Reserve("d", 1));
    }

    [Fact]
    public async Task InterruptedReaderCleansPartialAndReleasesSpaceBeforeRetry()
    {
        var dir = Directory.CreateTempSubdirectory("hc-inbox-read-");
        var volume = new InboxSpace(_ => Headroom + 12);
        try
        {
            long progress = 0;
            using var body = new InterruptedReader();
            await Assert.ThrowsAsync<EndOfStreamException>(() =>
                Inbox.StoreAsync(dir.FullName, "report", 12, body, n => progress = n, default, volume));
            Assert.Equal(3L, progress);
            Assert.Empty(dir.EnumerateFileSystemInfos());
            using var all = volume.Reserve(dir.FullName, 12);
            Assert.Throws<IOException>(() => volume.Reserve(dir.FullName, 1));
        }
        finally { dir.Delete(true); }
    }

    private sealed class InterruptedReader : MemoryStream
    {
        public InterruptedReader() : base([1, 2, 3]) { }
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default) =>
            Position == Length ? ValueTask.FromException<int>(new IOException("Connection lost"))
                : base.ReadAsync(buffer, cancellationToken);
    }

    [Fact]
    public async Task FailedAndCancelledUploadsReturnAllUnwrittenBytes()
    {
        var dir = Directory.CreateTempSubdirectory("hc-inbox-space-");
        var volume = new InboxSpace(_ => Headroom + 12);
        try
        {
            using var cancel = new CancellationTokenSource();
            await Assert.ThrowsAnyAsync<OperationCanceledException>(() =>
                Inbox.StoreAsync(dir.FullName, "cancelled", 12, new MemoryStream([1, 2, 3]),
                    _ => cancel.Cancel(), cancel.Token, volume));
            Assert.Empty(dir.EnumerateFileSystemInfos());
            using (volume.Reserve(dir.FullName, 12)) { }
            await Assert.ThrowsAsync<EndOfStreamException>(() =>
                Inbox.StoreAsync(dir.FullName, "short", 12, new MemoryStream([1, 2, 3]),
                    _ => { }, default, volume));
            Assert.Empty(dir.EnumerateFiles());
            string saved = await Inbox.StoreAsync(dir.FullName, "complete", 12, new MemoryStream(new byte[12]),
                _ => { }, default, volume);
            Assert.Equal(12L, new FileInfo(saved).Length);
            using var another = volume.Reserve(dir.FullName, 12);
            Assert.Throws<IOException>(() => volume.Reserve(dir.FullName, 1));
        }
        finally { dir.Delete(true); }
    }
}
