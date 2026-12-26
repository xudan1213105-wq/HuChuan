using System.Security.Cryptography;
using System.Text;
using Xunit;

namespace HuChuan.Tests;

public sealed class TrustedDropTests : IDisposable
{
    private sealed class Clock : TimeProvider
    {
        public DateTimeOffset Now = DateTimeOffset.UtcNow;
        public override DateTimeOffset GetUtcNow() => Now;
    }

    private readonly Clock _clock = new();
    private readonly TransferSession _session;
    private readonly string _dir = Directory.CreateTempSubdirectory("hc-drop-").FullName;

    public TrustedDropTests() => _session = new(() => _dir, _clock);
    public void Dispose() => Directory.Delete(_dir, recursive: true);

    private string FileAt(string name)
    {
        string path = Path.Combine(_dir, name);
        File.WriteAllText(path, name);
        return path;
    }

    // As in ReconnectTests, use only an ephemeral test pairing, never real device state.
    private (string Ticket, Func<string> Return) PairPhone()
    {
        using var phone = ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256);
        string publicKey = Convert.ToBase64String(phone.ExportSubjectPublicKeyInfo());
        Assert.Equal(PairResult.Ok, _session.Pair(_session.View().Pin, "phone", out var ticket, publicKey, out var desktop));
        using var pc = ECDiffieHellman.Create();
        pc.ImportSubjectPublicKeyInfo(Convert.FromBase64String(desktop!), out _);
        var key = phone.DeriveKeyFromHash(pc.PublicKey, HashAlgorithmName.SHA256);
        string Reconnect()
        {
            const string host = "localhost:12345";
            string nonce = Guid.NewGuid().ToString("N");
            string challenge = _session.Challenge(nonce, host)!.Split(':')[0];
            string binding = "phone:" + host + ":" + nonce + ":" + challenge;
            string signature = Convert.ToHexString(HMACSHA256.HashData(key, Encoding.ASCII.GetBytes(binding)));
            Assert.NotNull(_session.Resume(challenge + ":" + signature, host, "phone", out var resumed));
            return resumed!;
        }
        return (ticket!, Reconnect);
    }

    private TransferView[] Poll(string ticket)
    {
        Assert.Equal(200, _session.FilesIfChanged(ticket, null, out _, out var files));
        return files;
    }

    private void Drop(string name)
    {
        Assert.Equal(202, _session.AddDrop([FileAt(name)], _session.View(), out int added, out _));
        Assert.Equal(1, added);
    }

    [Fact]
    public void OriginalPhoneReceivesOnlyDropsOnceAndManualSelectionStaysLocal()
    {
        var phone = PairPhone();
        _session.Reset();
        _session.AddBatch([FileAt("manual.txt")], null, out _, out _, keepPending: true);
        var manual = Assert.Single(_session.Lists().Sent);
        Drop("auto.txt");
        Assert.Equal("待原手机", _session.Lists().Sent[1].State);
        string ticket = phone.Return();
        Assert.Empty(_session.ForPhone(ticket)!); // no list request yet
        Assert.Equal("auto.txt", Assert.Single(Poll(ticket)).Name);
        Assert.Single(Poll(phone.Return()));
        Assert.Equal(204, _session.PublishPending(_session.View().Key, [manual.Id]));
        Assert.Equal(2, _session.Lists().Sent.Length);
    }

    [Fact]
    public void PendingSelectionCanBeSentWithOneClickToTheRememberedPhone()
    {
        var phone = PairPhone();
        _session.Reset();
        var origin = _session.View();
        Assert.NotNull(origin.TrustedPhoneBinding);
        Assert.Equal(401, _session.AddBatch([FileAt("selected.txt")], origin.Target, out _, out _,
            keepPending: true, intendedPhone: origin.TrustedPhoneBinding));
        var draft = Assert.Single(_session.Lists().Sent);
        Assert.Equal("待确认", draft.State);

        var ticket = phone.Return();
        Assert.Empty(Poll(ticket));
        var target = _session.View();
        Assert.True(target.CanSendPendingDirectly);
        Assert.Equal(204, _session.PublishPending(target.Key, [draft.Id], requireBoundPhone: true));
        Assert.Equal("selected.txt", Assert.Single(Poll(ticket)).Name);
    }

    [Fact]
    public void PendingSelectionRequiresRecipientConfirmationAfterPairingAnotherPhone()
    {
        var originalPhone = PairPhone();
        _session.Reset();
        var origin = _session.View();
        _session.AddBatch([FileAt("selected.txt")], origin.Target, out _, out _,
            keepPending: true, intendedPhone: origin.TrustedPhoneBinding);
        var draft = Assert.Single(_session.Lists().Sent);
        originalPhone.Return();
        var originalTarget = _session.View();
        Assert.True(originalTarget.CanSendPendingDirectly);

        _session.Reset(cancelDrops: true);
        var otherPhone = PairPhone();
        var target = _session.View();
        Assert.False(target.CanSendPendingDirectly);
        Assert.Equal(409, _session.PublishPending(originalTarget.Key, [draft.Id], requireBoundPhone: true));
        Assert.Equal(409, _session.PublishPending(target.Key, [draft.Id], requireBoundPhone: true));
        Assert.Empty(Poll(otherPhone.Ticket));
        Assert.Equal(204, _session.PublishPending(target.Key, [draft.Id]));
    }

    [Fact]
    public void ReturningPhonePollWithCachedVersionActivatesOfflineDrop()
    {
        var phone = PairPhone();
        Assert.Equal(204, _session.AddDrop([FileAt("online")], _session.View(), out _, out _));
        Assert.Equal(200, _session.FilesIfChanged(phone.Ticket, null, out var old, out var files));
        Assert.Equal("online", Assert.Single(files).Name);
        _clock.Now = _clock.Now.AddSeconds(20);
        Assert.False(_session.View().Present);
        Drop("offline");
        Assert.Equal(200, _session.FilesIfChanged(phone.Ticket, old, out var current, out files));
        Assert.NotEqual(old, current);
        Assert.Equal(2, files.Length);
        Assert.Equal(204, _session.FilesIfChanged(phone.Ticket, current, out _, out _));
    }

    [Fact]
    public void PauseRequiresResumeAndDoesNotRestoreEarlierCancelledIntent()
    {
        var phone = PairPhone();
        _clock.Now = _clock.Now.AddSeconds(20);
        Drop("before");
        _session.Pause(true);
        Drop("paused");
        _session.Pause(false);
        Assert.Equal("待确认", _session.Lists().Sent[0].State);
        Assert.Equal("待原手机", _session.Lists().Sent[1].State);
        Assert.Equal("paused", Assert.Single(Poll(phone.Return())).Name);
    }

    [Theory]
    [InlineData("browser")]
    [InlineData("new phone")]
    [InlineData("forget")]
    public void PairingChangeDuringDropKeepsBothBatchesManual(string change)
    {
        PairPhone();
        _session.Reset();
        Drop("existing");
        var origin = _session.View();
        string? next = null;
        IEnumerable<string> ChangingSelection()
        {
            yield return FileAt("first");
            if (change == "forget") _session.Forget();
            if (change == "browser")
                Assert.Equal(PairResult.Ok, _session.Pair(_session.View().Pin, "phone", out next));
            else next = PairPhone().Ticket;
            yield return FileAt("second");
        }
        _session.AddDrop(ChangingSelection(), origin, out int added, out _);
        Assert.Equal(2, added);
        Assert.Empty(Poll(next!));
        Assert.Equal(3, _session.Lists().Sent.Length);
        Assert.All(_session.Lists().Sent, x => Assert.Equal("待确认", x.State));
    }

    [Fact]
    public void FirstPairingNeverInheritsUnapprovedSelections()
    {
        SelectManually("manual");
        var phone = PairPhone();
        Assert.Empty(Poll(phone.Ticket));
        Assert.Empty(Poll(phone.Return()));
        Assert.Equal("待确认", Assert.Single(_session.Lists().Sent).State);
    }

    private string[] ManualIds() => _session.Lists().Sent.Where(x => x.State == "待确认").Select(x => x.Id).ToArray();

    private void SelectManually(params string[] names)
    {
        Assert.Equal(401, _session.AddBatch(names.Select(FileAt), null, out int added, out _, keepPending: true));
        Assert.Equal(names.Length, added);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public void FirstPairingGetsEveryDropWithoutApprovingOtherFiles(bool app)
    {
        SelectManually("private");
        Drop("one");
        Drop("two");
        Assert.Equal(new[] { "待确认", "待连接", "待连接" }, _session.Lists().Sent.Select(x => x.State));
        Assert.Equal(PairResult.Invalid, _session.Pair("wrong", "other", out _));
        string? ticket;
        if (app) ticket = PairPhone().Ticket;
        else Assert.Equal(PairResult.Ok, _session.Pair(_session.View().Pin, "web", out ticket));
        var files = Poll(ticket!);
        Assert.Equal(new[] { "one", "two" }, files.Select(x => x.Name));
        Assert.Equal(files.Select(x => x.Id), Poll(ticket!).Select(x => x.Id));
        Assert.Single(ManualIds());
        Assert.True(_session.Disconnect(ticket));
        Assert.Empty(Poll(PairPhone().Ticket));
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public void DroppingAnExistingManualSelectionQueuesOnlyThatPath(bool remembered)
    {
        Func<string>? reconnect = remembered ? PairPhone().Return : null;
        if (remembered) _session.Reset();
        SelectManually("private", "again");
        Drop("again");
        Assert.Single(ManualIds());
        Assert.Equal(202, _session.AddDrop([Path.Combine(_dir, "again")], _session.View(), out int added, out int skipped));
        Assert.Equal((0, 1), (added, skipped));
        var ticket = reconnect?.Invoke() ?? PairPhone().Ticket;
        Assert.Equal("again", Assert.Single(Poll(ticket)).Name);
        Assert.Equal("private", _session.Lists().Sent.Single(x => x.State == "待确认").Name);
    }

    [Fact]
    public void InitialDropCannotCrossARefreshOrPairingDuringInspection()
    {
        var start = _session.View();
        _session.Reset(cancelDrops: true);
        _session.AddDrop([FileAt("stale")], start, out _, out _);
        string? ticket = null;
        IEnumerable<string> PairDuringInspection()
        {
            yield return FileAt("first");
            ticket = PairPhone().Ticket;
            yield return FileAt("second");
        }
        _session.AddDrop(PairDuringInspection(), _session.View(), out _, out _);
        Assert.Empty(Poll(ticket!));
        Assert.Equal(3, ManualIds().Length);
    }

    [Fact]
    public void RemovingOrRefreshingRevokesAutomaticFirstPairDrops()
    {
        Drop("removed");
        Drop("remaining");
        _session.Remove(_session.Lists().Sent.First(x => x.Name == "removed").Id);
        _session.Reset(cancelDrops: true);
        Assert.Empty(Poll(PairPhone().Ticket));
        Assert.Equal("待确认", Assert.Single(_session.Lists().Sent).State);
    }

    [Theory]
    [InlineData(true)]
    [InlineData(false)]
    public void OneClickApprovesOnlyTheExistingBatchForTheFirstSuccessfulPairing(bool app)
    {
        var before = _session.View();
        SelectManually("one", "two");
        var approved = ManualIds();
        Assert.True(_session.SendWhenConnected(before, approved));
        Assert.All(_session.Lists().Sent, f => Assert.Equal("待连接", f.State));
        SelectManually("later");
        Assert.Equal(PairResult.Invalid, _session.Pair("wrong", "other", out _));
        Assert.Equal(401, _session.FilesIfChanged("invalid", null, out _, out _));
        _clock.Now = _clock.Now.AddMinutes(11); // normal PIN rotation
        string? ticket;
        if (app) ticket = PairPhone().Ticket;
        else Assert.Equal(PairResult.Ok, _session.Pair(_session.View().Pin, "web", out ticket));
        Assert.Equal(approved, Poll(ticket!).Select(x => x.Id));
        Assert.Equal(approved, Poll(ticket!).Select(x => x.Id));
        Assert.Single(ManualIds());
        Assert.True(_session.Disconnect(ticket));
        Assert.Empty(Poll(PairPhone().Ticket));
    }

    [Fact]
    public void ChangingSelectionOrPairingDuringApprovalNeverSends()
    {
        var before = _session.View();
        SelectManually("one");
        var original = ManualIds();
        SelectManually("two");
        Assert.False(_session.SendWhenConnected(before, original));
        var both = ManualIds();
        var phone = PairPhone();
        Assert.False(_session.SendWhenConnected(before, both));
        Assert.Empty(Poll(phone.Ticket));
        _clock.Now = _clock.Now.AddSeconds(20);
        Assert.False(_session.SendWhenConnected(before, both));
        Assert.True(_session.SendWhenConnected(_session.View(), both));
        _session.Reset();
        Assert.Empty(Poll(PairPhone().Ticket)); // new enrollment, not a resume
        Assert.Equal(both, ManualIds());
    }

    [Fact]
    public void RemovingOrRefreshingCancelsFirstPairApproval()
    {
        var before = _session.View();
        SelectManually("one", "two");
        var both = ManualIds();
        Assert.True(_session.SendWhenConnected(before, both));
        _session.Remove(both[0]);
        _session.Reset(cancelDrops: true);
        Assert.Empty(Poll(PairPhone().Ticket));
        Assert.Equal(both[1], Assert.Single(ManualIds()));
    }

    [Fact]
    public void AbsentBrowserCanOnlyRetrieveItsApprovedFilesInTheOriginalSession()
    {
        Assert.Equal(PairResult.Ok, _session.Pair(_session.View().Pin, "web", out var old));
        _clock.Now = _clock.Now.AddSeconds(20);
        var view = _session.View();
        SelectManually("one");
        Assert.True(_session.SendWhenConnected(view, ManualIds()));
        Assert.Equal("one", Assert.Single(Poll(old!)).Name);
        _session.Reset();
        Assert.Empty(Poll(PairPhone().Ticket));
    }

    [Fact]
    public void AbsentBrowserGetsDropsWithoutAButtonOnlyInItsOriginalSession()
    {
        Assert.Equal(PairResult.Ok, _session.Pair(_session.View().Pin, "web", out var old));
        _clock.Now = _clock.Now.AddSeconds(20);
        var origin = _session.View();
        Assert.False(origin.Present);
        Assert.Equal(204, _session.AddDrop([FileAt("direct")], origin, out _, out _));
        Assert.Equal("direct", Assert.Single(Poll(old!)).Name);
        Assert.True(_session.Disconnect(old));
        var replacement = PairPhone();
        _session.AddDrop([FileAt("stale")], origin, out _, out _);
        Assert.Empty(Poll(replacement.Ticket));
        Assert.Single(ManualIds());
    }

    [Fact]
    public void AnotherOfflineDropOfASavedFileCreatesOneNewSend()
    {
        var phone = PairPhone();
        string file = FileAt("repeat");
        _session.AddDrop([file], _session.View(), out _, out _);
        var first = Assert.Single(Poll(phone.Ticket));
        Assert.Equal(200, _session.Begin(phone.Ticket, first.Id, "", 0, default, out var id, out _, out _));
        _session.End(id, "已发出");
        Assert.Equal(204, _session.Saved(phone.Ticket, id));
        _clock.Now = _clock.Now.AddSeconds(20);
        Assert.Equal(202, _session.AddDrop([file, file], _session.View(), out int added, out int skipped));
        Assert.Equal((1, 1), (added, skipped));
        Assert.Equal("待原手机", Assert.Single(_session.Lists().Sent).State);
        Assert.NotEqual(first.Id, Assert.Single(Poll(phone.Return())).Id);
    }

    [Fact]
    public void OnlineDragKeepsOnlyItsOriginalPhoneThroughPassiveRebind()
    {
        var phone = PairPhone();
        var origin = _session.View();
        _session.Reset();
        Assert.Equal(202, _session.AddDrop([FileAt("resume")], origin, out _, out _));
        Assert.Equal("resume", Assert.Single(Poll(phone.Return())).Name);
        var next = _session.View();
        _session.Reset(cancelDrops: true);
        var other = PairPhone();
        _session.AddDrop([FileAt("changed")], next, out _, out _);
        Assert.Empty(Poll(other.Ticket));
        Assert.Equal("待确认", Assert.Single(_session.Lists().Sent).State);
    }

    [Fact]
    public void PassiveRebindOrTimeoutRetainsOnlyUnclaimedTrustedDrops()
    {
        var phone = PairPhone();
        _session.AddDrop([FileAt("downloaded"), FileAt("waiting")], _session.View(), out _, out _);
        var files = Poll(phone.Ticket);
        Assert.Equal(200, _session.Begin(phone.Ticket, files[0].Id, "", 0, default, out var id, out _, out _));
        _session.End(id, "已发出");
        Assert.Equal(204, _session.Saved(phone.Ticket, id));
        _clock.Now = _clock.Now.AddMinutes(31);
        Assert.Null(_session.View().Peer);
        Assert.Equal("待原手机", Assert.Single(_session.Lists().Sent).State);
        Assert.Equal(files[1].Id, Assert.Single(Poll(phone.Return())).Id);
        _session.Reset();
        var ticket = phone.Return();
        Assert.Equal(files[1].Id, Assert.Single(Poll(ticket)).Id);
        Assert.True(_session.Disconnect(ticket));
        Assert.Empty(Poll(phone.Return()));
    }

    [Fact]
    public void RemovedOrClearedDropsAreNotRecreatedOnReturn()
    {
        var phone = PairPhone();
        _session.Reset();
        Drop("remove");
        _session.Remove(Assert.Single(_session.Lists().Sent).Id);
        Drop("clear");
        _session.Clear(true);
        Assert.Empty(Poll(phone.Return()));
        Assert.Empty(_session.Lists().Sent);
    }
}
