using System.Security.Cryptography;

namespace HuChuan;

internal sealed record Note(string Id, string Text, bool FromPhone) { public string Label => FromPhone ? "手机" : "电脑"; }
internal sealed record SessionView(string Key, string Pin, string? Peer, bool Present, int Active, DateTimeOffset Expires)
{
    // A pairing code can outlive the transition from "unpaired" to "paired".
    // A null target means this operation started without an intended recipient.
    public string? Target => Peer == null ? null : Key;
    // Captured at drag entry, never derived from a device name, address or pairing code.
    internal Guid? DropBinding { get; init; }
    internal Guid? FirstPairingBinding { get; init; }
    internal Guid? TrustedPhoneBinding { get; init; }
    internal bool CanSendPendingDirectly { get; init; }
}
internal sealed record TransferView(string Id, string Name, long Size, long Done, string State, string Path);
internal sealed record Offer(string Id, string Path, string Name, long Size, DateTime Modified, byte[]? Png = null)
{
    internal Guid? DropBinding { get; init; }
}
internal enum PairResult { Ok, Busy, Invalid, Limited }

internal sealed class TransferSession(Func<string> destination, TimeProvider? clock = null, string? trustPath = null)
{
    private readonly DeviceTrust trust=new(trustPath);
    private readonly Dictionary<string,(string Binding, DateTimeOffset Until)> challenges=new();
    private bool trustedSession, paused;
    public bool Remembered { get { lock(_gate)return trust.Remembered; } }
    public bool Paused { get { lock(_gate)return paused; } }
    public void Pause(bool value)
    {
        lock (_gate)
        {
            paused = value;
            challenges.Clear();
            if (value) { CancelAutoDropsLocked(); ResetLocked(); }
        }
    }

    public void Forget()
    {
        lock (_gate)
        {
            CancelAutoDropsLocked();
            trust.Forget();
            paused = false;
            challenges.Clear();
            if (trustedSession) ResetLocked();
        }
    }
    public string? Challenge(string nonce,string host)
    {
        lock(_gate){
            CheckExpiry();
            if(!trust.Remembered || paused || nonce.Length!=32 || !nonce.All(Uri.IsHexDigit))return null;
            var now=_clock.GetUtcNow();
            foreach(var expired in challenges.Where(x=>x.Value.Until<=now).Select(x=>x.Key).ToArray())challenges.Remove(expired);
            if(challenges.Count>=64)return null;
            string challenge=Secret(), binding=host+":"+nonce+":"+challenge;
            challenges[challenge]=(binding,now.AddSeconds(15));
            return challenge+":"+trust.Sign("pc:"+binding);
        }
    }
    public string? Resume(string proof,string host,string peer,out string? cookie)
    {
        lock(_gate){
            CheckExpiry();cookie=null;
            var parts=proof.Split(':');
            if(paused || parts.Length!=2 || !challenges.Remove(parts[0],out var item) || item.Until<=_clock.GetUtcNow() ||
               !item.Binding.StartsWith(host+":",StringComparison.Ordinal) || !trust.Matches("phone:"+item.Binding,parts[1]) || (_cookie!=null && !trustedSession))return null;
            trustedSession=true;_peer=peer;Touch();cookie=_cookie=Secret();
            return trust.Sign("ok:"+item.Binding+":"+cookie);
        }
    }
    public const long MaxUpload = 64L * 1024 * 1024 * 1024;
    private readonly TimeProvider _clock = clock ?? TimeProvider.System;
    private readonly object _gate = new();
    private readonly Dictionary<string, Offer> _offers = new();
    private readonly Dictionary<string, TransferView> _sent = new();
    // Only an explicit drop or a batch approved with "连接即发送" gets a binding.
    // Changing recipients invalidates the binding, even if the PIN stays the same.
    private sealed record Draft(Offer File, Guid? Binding, Guid? IntendedPhone = null);
    private readonly Dictionary<string, Draft> _pending = new();
    private Guid _dropBinding = Guid.NewGuid();
    private void CancelAutoDropsLocked() => _dropBinding = Guid.NewGuid();
    private bool WaitingForPhone(Draft draft) => draft.Binding == _dropBinding;
    private Offer[] WaitingFiles() => _pending.Values.Where(WaitingForPhone).Select(x => x.File).ToArray();
    private UploadReceipts _receipts = new();
    private string _fileVersion = Id();
    private readonly List<TransferView> _received = new();
    // Reset cancels the old work, but it still occupies a slot until cleanup.
    // A trusted resume rotates the cookie without changing the logical session key.
    private readonly Dictionary<string, (string Key, CancellationTokenSource Cancel)> _active = new();
    private readonly List<Note> _notes = new();
    public const int TextLimit = 1024 * 1024;
    public Note[] Notes() { lock (_gate) return _notes.ToArray(); }
    public void ClearNotes() { lock (_gate) _notes.Clear(); }
    public int PostText(string text, bool phone, string? ticket = null, string? expectedKey = null)
    {
        lock (_gate)
        {
            CheckExpiry();
            if (expectedKey != null && expectedKey != _key) return 409;
            if (phone ? !Authorized(ticket) : _cookie == null) return 401;
            if (string.IsNullOrWhiteSpace(text)) return 400;
            if (System.Text.Encoding.UTF8.GetByteCount(text) > TextLimit) return 413;
            _notes.Insert(0, new(Id(), text, phone));
            while (_notes.Count > 30 || _notes.Sum(x => x.Text.Length) > 2097152) _notes.RemoveAt(_notes.Count - 1);
            return 204;
        }
    }
    public Note[]? ReadNotes(string? ticket)
    {
        lock (_gate)
        {
            if (!Authorized(ticket)) return null;
            return _notes.ToArray();
        }
    }
    public int Saved(string? ticket, string id)
    {
        lock (_gate)
        {
            if (!Authorized(ticket)) return 401;
            if (!_sent.TryGetValue(id, out var item)) return 404;
            if (item.State is not ("已发出" or "手机已保存")) return 409;
            SetStateLocked(item, "手机已保存");
            return 204;
        }
    }
    private readonly Queue<DateTimeOffset> _misses = new();
    private string _key = Secret();
    private string _pin = Pin();
    private string? _cookie, _peer;
    private DateTimeOffset _lastSeen, _expires = (clock ?? TimeProvider.System).GetUtcNow().AddMinutes(10);
    private static string Secret() => Convert.ToHexString(RandomNumberGenerator.GetBytes(24));
    private static string Pin() => RandomNumberGenerator.GetInt32(1_000_000).ToString("D6");
    private static string Id() => Guid.NewGuid().ToString("N");

    // Both HTTP traffic and the desktop timer check expiry. A suspended PC must
    // never briefly accept a stale code or resume an expired browser session.
    private void CheckExpiry()
    {
        if (_clock.GetUtcNow() >= _expires && !HasCurrentTransfer()) ResetLocked();
    }

    private bool HasCurrentTransfer() => _active.Values.Any(op => op.Key == _key);

    private void ResetLocked()
    {
        // The phone can disappear just after a poll, while still shown as online.
        // Retain only unclaimed drops on passive expiry / network rebind. Explicit
        // disconnect, pause and forget invalidate the binding before resetting.
        foreach (var file in _offers.Values)
            if (file.DropBinding == _dropBinding && _sent[file.Id].State == "待下载")
                _pending.Add(file.Id, new(file, _dropBinding));
        _offers.Clear();
        _sent.Clear();
        _notes.Clear();
        _receipts = new();
        _fileVersion = Id();
        foreach (var op in _active.Values) _ = op.Cancel.CancelAsync();
        trustedSession=false;challenges.Clear();
        _cookie = _peer = null;
        string old = _pin;
        do { _pin = Pin(); } while (_pin == old);
        _key = Secret();
        _expires = _clock.GetUtcNow().AddMinutes(10);
        _misses.Clear();
    }

    public void Reset(bool cancelDrops = false)
    {
        lock (_gate)
        {
            if (cancelDrops) CancelAutoDropsLocked();
            ResetLocked();
        }
    }

    public SessionView View()
    {
        lock (_gate)
        {
            CheckExpiry();
            bool present = _peer != null && ((_clock.GetUtcNow() - _lastSeen).TotalSeconds < 12 || HasCurrentTransfer());
            Guid? rememberedPhone = trust.Remembered && (_peer == null || trustedSession) ? _dropBinding : null;
            return new(_key, _pin, _peer, present, _active.Count, _expires)
            {
                DropBinding = present ? null : rememberedPhone,
                FirstPairingBinding = _peer == null && !trust.Remembered && !paused ? _dropBinding : null,
                TrustedPhoneBinding = paused ? null : rememberedPhone,
                CanSendPendingDirectly = present && PendingBoundToCurrentPhone()
            };
        }
    }

    public PairResult Pair(string proof, string peer, out string? cookie)=>Pair(proof,peer,out cookie,"",out _);
    public PairResult Pair(string proof, string peer, out string? cookie,string phone,out string? desktop)
    {
        lock (_gate)
        {
            CheckExpiry();
            cookie = null;desktop=null;
            if (_cookie != null) return PairResult.Busy;
            var now = _clock.GetUtcNow();
            if (proof != _key)
            {
                while (_misses.TryPeek(out var time) && now - time >= TimeSpan.FromMinutes(1)) _misses.Dequeue();
                if (_misses.Count >= 5) return PairResult.Limited;
                if (proof != _pin) { _misses.Enqueue(now); return PairResult.Invalid; }
            }
            bool firstPairing = !trust.Remembered && !paused;
            if(phone.Length>0){
                try {desktop=trust.Enroll(phone);trustedSession=true;paused=false;}
                catch(Exception e) when(e is IOException or UnauthorizedAccessException or CryptographicException or FormatException or ArgumentException){return PairResult.Invalid;}
            }
            challenges.Clear();
            _peer = peer;
            cookie = _cookie = Secret();
            Touch();
            // A fresh pairing must never inherit files bound to a previous phone.
            var approved = firstPairing ? WaitingFiles() : [];
            CancelAutoDropsLocked();
            PublishDraftsLocked(approved, keepForReconnect: true);
            return PairResult.Ok;
        }
    }

    private void Touch()
    {
        _lastSeen = _clock.GetUtcNow();
        _expires = _lastSeen.AddMinutes(30);
    }

    private bool Authorized(string? cookie)
    {
        CheckExpiry();
        if (_cookie == null || cookie != _cookie) return false;
        Touch();
        return true;
    }

    public bool Disconnect(string? cookie)
    {
        lock (_gate)
        {
            if (!Authorized(cookie)) return false;
            CancelAutoDropsLocked();
            ResetLocked();
            return true;
        }
    }

    public TransferView[]? ForPhone(string? cookie)
    {
        lock (_gate) return Authorized(cookie) ? _sent.Values.ToArray() : null;
    }

    internal UploadReceipts? CurrentReceipts(string? cookie)
    {
        lock (_gate) return Authorized(cookie) ? _receipts : null;
    }

    public int FilesIfChanged(string? cookie, string? known, out string version, out TransferView[] items)
    {
        lock (_gate)
        {
            items = [];
            version = "";
            if (!Authorized(cookie)) return 401;
            // Wait for an authenticated file poll, not a timer or a non-null peer.
            // Promote before comparing known: a returning app may have the old version.
            if (trustedSession && !paused && trust.Remembered && _pending.Count != 0)
                PublishDraftsLocked(WaitingFiles(), keepForReconnect: true);
            version = _fileVersion;
            if (known == version) return 204;
            items = _sent.Values.ToArray();
            return 200;
        }
    }

    // Only the saved/unavailable state flags are present in /api/files.
    private static int VisibleState(string state) => state switch
    {
        "手机已保存" => 1, "文件有变动" or "文件不可用" => 2, _ => 0
    };

    private void SetStateLocked(TransferView item, string state)
    {
        if (VisibleState(item.State) != VisibleState(state)) _fileVersion = Id();
        _sent[item.Id] = item with { State = state };
    }

    public (TransferView[] Sent, TransferView[] Received) Lists()
    {
        lock (_gate)
        {
            if (_pending.Count == 0) return (_sent.Values.ToArray(), _received.ToArray());
            var drafts = _pending.Values.Select(x => new TransferView(x.File.Id, x.File.Name, x.File.Size, 0,
                !WaitingForPhone(x) ? "待确认" : trust.Remembered ? "待原手机" : "待连接", x.File.Path));
            return (_sent.Values.Concat(drafts).ToArray(), _received.ToArray());
        }
    }

    public bool Add(string path) => AddBatch([path], View().Target, out int added, out _) == 204 && added == 1;

    private static Offer? Inspect(string path)
    {
        if (!Path.IsPathFullyQualified(path) || path.StartsWith(@"\\") || new DriveInfo(Path.GetPathRoot(path)!).DriveType == DriveType.Network) return null;
        var file = new FileInfo(path);
        if (!file.Exists || file.Attributes.HasFlag(FileAttributes.ReparsePoint)) return null;
        return new Offer(Id(), file.FullName, file.Name, file.Length, file.LastWriteTimeUtc);
    }

    private void PublishLocked(Offer item, bool keepForReconnect = false)
    {
        item = item with { DropBinding = keepForReconnect && trustedSession ? _dropBinding : null };
        _offers.Add(item.Id, item);
        _sent.Add(item.Id, new(item.Id, item.Name, item.Size, 0, "待下载", item.Path));
    }

    public int AddBatch(IEnumerable<string> paths, string? expectedKey, out int added, out int skipped,
        bool keepPending = false, Guid? intendedPhone = null) =>
        AddFiles(paths, expectedKey, null, keepPending, out added, out skipped, intendedPhone: intendedPhone);

    public int AddDrop(IEnumerable<string> paths, SessionView origin, out int added, out int skipped)
    {
        // An idle browser can still use its original session. A remembered phone
        // instead waits for an authenticated poll when it comes back online.
        var target = origin.DropBinding == null ? origin.Target : null;
        var binding = origin.DropBinding ?? origin.TrustedPhoneBinding ?? origin.FirstPairingBinding;
        return AddFiles(paths, target, binding, true, out added, out skipped,
            drop: true, intendedPhone: origin.TrustedPhoneBinding);
    }

    private int AddFiles(IEnumerable<string> paths, string? expectedKey, Guid? binding, bool keepPending,
        out int added, out int skipped, bool drop = false, Guid? intendedPhone = null)
    {
        // Inspect outside the session lock; commit the whole selection to just one recipient.
        var prepared = new List<Offer>();
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        int count = 0;
        var initial = View().Target;
        foreach (string path in paths)
        {
            count++;
            if (prepared.Count >= 500) continue;
            try
            {
                if (Inspect(path) is { } item && seen.Add(item.Path)) prepared.Add(item);
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException) { }
        }
        lock (_gate)
        {
            CheckExpiry();
            added = 0;
            skipped = count;
            int status = expectedKey == null ? 401 :
                expectedKey != _key ? 409 : initial == null || _cookie == null ? 401 : 204;
            if (status != 204 && !keepPending) return status;
            // Recheck after file inspection: a pairing may have changed mid-drop.
            if (status != 204 && binding == _dropBinding && (trust.Remembered || (_cookie == null && !paused)))
                status = 202;
            foreach (var item in prepared)
            {
                var prior = _offers.Values.FirstOrDefault(x => string.Equals(item.Path, x.Path, StringComparison.OrdinalIgnoreCase));
                var draft = _pending.Values.FirstOrDefault(x => string.Equals(item.Path, x.File.Path, StringComparison.OrdinalIgnoreCase));
                if (prior != null)
                {
                    // Re-dropping a completed file is a new send, including when the
                    // original phone is offline. Never revoke a different peer's offer.
                    if (status is not (204 or 202) || _active.ContainsKey(prior.Id) || _sent[prior.Id].State == "待下载") continue;
                    Remove(prior.Id);
                }
                if (status != 204)
                {
                    // Re-dropping a manual selection authorizes only this path.
                    if (draft != null)
                    {
                        if (status != 202 || WaitingForPhone(draft)) continue;
                        _pending.Remove(draft.File.Id);
                    }
                    if (_offers.Count + _pending.Count >= 500) continue;
                    _pending.Add(item.Id, new(item, status == 202 ? binding : null, intendedPhone));
                }
                else
                {
                    if (draft != null) _pending.Remove(draft.File.Id);
                    if (_offers.Count + _pending.Count >= 500) continue;
                    PublishLocked(item, keepForReconnect: drop);
                }
                added++;
                skipped--;
            }
            if (status == 204 && added > 0) _fileVersion = Id();
            return status;
        }
    }

    private void PublishDraftsLocked(Offer[] files, bool keepForReconnect = false)
    {
        if (files.Length == 0) return;
        foreach (var file in files)
        {
            _pending.Remove(file.Id);
            PublishLocked(file, keepForReconnect);
        }
        _fileVersion = Id();
    }

    private Offer[] ManualFiles() => _pending.Values.Where(x => !WaitingForPhone(x)).Select(x => x.File).ToArray();

    private bool PendingBoundToCurrentPhone() => trustedSession && trust.Remembered && !paused &&
        _pending.Values.Where(x => !WaitingForPhone(x)).All(x => x.IntendedPhone == _dropBinding);

    public bool SendWhenConnected(SessionView expected, string[] ids)
    {
        lock (_gate)
        {
            var current = View();
            // Pairing can complete without rotating the pairing code. A stale click
            // must not approve a new recipient or files added since the last render.
            if (expected.Present || current.Present || expected.Key != current.Key ||
                expected.Peer != current.Peer || expected.DropBinding != current.DropBinding ||
                ids.Length == 0) return false;
            var files = ManualFiles();
            if (!files.Select(x => x.Id).SequenceEqual(ids)) return false;
            if (_cookie != null && !trustedSession)
            {
                // A temporarily absent browser can only return to this same session.
                PublishDraftsLocked(files);
            }
            else
            {
                foreach (var file in files) _pending[file.Id] = new(file, _dropBinding);
            }
            return true;
        }
    }

    public int PublishPending(string expectedKey, string[] ids, bool requireBoundPhone = false)
    {
        lock (_gate)
        {
            CheckExpiry();
            if (_cookie == null) return 401;
            // A rendered button or dialog may name a recipient or batch that has since changed.
            var manual = ManualFiles();
            if (_key != expectedKey || ids.Length == 0 || !manual.Select(x => x.Id).SequenceEqual(ids) ||
                requireBoundPhone && !PendingBoundToCurrentPhone()) return 409;
            PublishDraftsLocked(manual);
            return 204;
        }
    }

    // A paste is a draft until Send. Publish the complete batch to one paired session,
    // without writing screenshots to the user's disk or exposing them in /api/files JSON.
    public const int MaxPasteBytes = 64 * 1024 * 1024;
    public const int MaxPasteCount = 8;
    public int SendPictures(IReadOnlyList<byte[]> pictures, string text, string expectedKey)
    {
        lock (_gate)
        {
            CheckExpiry();
            if (_cookie == null) return 401;
            if (expectedKey != _key) return 409;
            if (pictures.Count is 0 or > MaxPasteCount || pictures.Any(p => p.Length == 0)) return 400;
            long size = pictures.Sum(p => (long)p.Length);
            if (size > MaxPasteBytes) return 422;
            if (_offers.Count + _pending.Count + pictures.Count > 500 ||
                _offers.Values.Sum(o => (long)(o.Png?.Length ?? 0)) + size > 2L * MaxPasteBytes) return 507;
            if (!string.IsNullOrWhiteSpace(text))
            {
                int code = PostText(text, false, expectedKey: expectedKey);
                if (code != 204) return code;
            }
            foreach (var png in pictures)
            {
                var id = Id();
                string name = $"截图_{DateTime.Now:yyyyMMdd_HHmmss}_{id[..6]}.png";
                _offers.Add(id, new(id, "", name, png.Length, default, png));
                _sent.Add(id, new(id, name, png.Length, 0, "待下载", ""));
            }
            _fileVersion = Id();
            return 204;
        }
    }

    public void Remove(string id)
    {
        lock (_gate)
        {
            _offers.Remove(id);
            _pending.Remove(id);
            if (_sent.Remove(id)) _fileVersion = Id();
            if (_active.TryGetValue(id, out var op)) _ = op.Cancel.CancelAsync();
            else _received.RemoveAll(x => x.Id == id);
        }
    }

    public void Clear(bool sent)
    {
        lock (_gate)
        {
            if (sent)
            {
                _pending.Clear();
                foreach (string id in _sent.Keys.Where(id => !_active.ContainsKey(id)).ToArray()) Remove(id);
            }
            else _received.RemoveAll(x => !_active.ContainsKey(x.Id));
        }
    }

    // Claim the operation under the same lock as authorization. Revocation
    // cannot slip between checking a cookie and registering cancellation.
    public int Begin(string? cookie, string? offerId, string name, long size, CancellationToken aborted,
        out string id, out Offer? offer, out CancellationToken token)
    {
        id = offerId ?? Id();
        token = default;
        offer = null;
        lock (_gate)
        {
            if (!Authorized(cookie)) return 401;
            if (_active.Count >= 4 || _active.ContainsKey(id)) return 409;
            if (offerId != null)
            {
                if (!_offers.TryGetValue(id, out offer)) return 404;
                SetStateLocked(_sent[id] with { Done = 0 }, "发送中");
            }
            else _received.Insert(0, new(id, name, size, 0, "接收中", destination()));
            var op = CancellationTokenSource.CreateLinkedTokenSource(aborted);
            _active.Add(id, (_key, op));
            token = op.Token;
            return 200;
        }
    }

    public string FolderFor(string id) { lock (_gate) return _received.First(x => x.Id == id).Path; }

    public void Progress(string id, long bytes)
    {
        lock (_gate)
        {
            if (_sent.TryGetValue(id, out var item)) _sent[id] = item with { Done = bytes };
            else if (_received.FindIndex(x => x.Id == id) is int i && i >= 0) _received[i] = _received[i] with { Done = bytes };
        }
    }

    public void End(string id, string state, string? savedPath = null)
    {
        lock (_gate)
        {
            if (!_active.Remove(id, out var op)) return;
            op.Cancel.Dispose();
            if (op.Key == _key && _cookie != null) Touch();
            if (_sent.TryGetValue(id, out var item)) SetStateLocked(item, state);
            else if (_received.FindIndex(x => x.Id == id) is int i && i >= 0)
            {
                var r = _received[i];
                _received[i] = r with { Name = savedPath == null ? r.Name : Path.GetFileName(savedPath), Path = savedPath ?? "", State = state };
                while (_received.Count > 100) _received.RemoveAt(_received.FindLastIndex(x => !_active.ContainsKey(x.Id)));
            }
        }
    }
}
