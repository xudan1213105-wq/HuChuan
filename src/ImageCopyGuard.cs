using System.Runtime.InteropServices;

namespace HuChuan;

// Called only on the UI thread. A newer image can still be decoding, so the
// system clipboard sequence alone cannot tell which request should win.
internal sealed class ImageCopyGuard(Func<uint> readSequence)
{
    [DllImport("user32.dll", ExactSpelling = true)]
    private static extern uint GetClipboardSequenceNumber();

    public ImageCopyGuard() : this(GetClipboardSequenceNumber) { }

    private long _latest;

    public Func<bool>? Begin()
    {
        long request = ++_latest;
        uint sequence = readSequence();
        if (sequence == 0) return null;
        return () => request == _latest && sequence == readSequence();
    }
}
