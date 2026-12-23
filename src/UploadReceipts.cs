namespace HuChuan;

// One ledger per logical session: a trusted resume keeps it; a reset replaces it.
// Only completed operations count toward the FIFO limit. Never evict a writer.
internal sealed class UploadReceipts
{
    internal sealed record Result(string Name, long Size);
    private sealed record Entry(string SourceName, long Size, Result? Saved);

    private const int Capacity = 1024;
    private readonly object _gate = new();
    private readonly Dictionary<Guid, Entry> _items = new();
    private readonly Queue<Guid> _completed = new();

    public int Lookup(Guid operation, out Result? result)
    {
        lock (_gate)
        {
            result = null;
            if (!_items.TryGetValue(operation, out var entry)) return 404;
            result = entry.Saved;
            return result == null ? 409 : 200;
        }
    }

    // A false return with no receipt means another writer is active or the
    // caller reused an operation ID for a different file.
    public bool TryBegin(Guid operation, string name, long size, out Result? previous)
    {
        lock (_gate)
        {
            previous = null;
            if (_items.TryGetValue(operation, out var entry))
            {
                if (entry.SourceName == name && entry.Size == size) previous = entry.Saved;
                return false;
            }
            _items.Add(operation, new(name, size, null));
            return true;
        }
    }

    public void Finish(Guid operation, string? savedPath)
    {
        lock (_gate)
        {
            if (savedPath == null)
            {
                _items.Remove(operation);
                return;
            }
            var entry = _items[operation];
            _items[operation] = entry with { Saved = new Result(Path.GetFileName(savedPath), entry.Size) };
            _completed.Enqueue(operation);
            if (_completed.Count > Capacity) _items.Remove(_completed.Dequeue());
        }
    }
}
