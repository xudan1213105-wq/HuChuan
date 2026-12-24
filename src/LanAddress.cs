using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text.Json;

namespace HuChuan;

internal sealed record LanAddress(string Adapter, IPAddress Address, int Prefix)
{
    public string Label => $"{Adapter}  ·  {Address}";

    public bool Contains(IPAddress other)
    {
        if (Address.AddressFamily != other.AddressFamily) return false;
        byte[] a = Address.GetAddressBytes(), b = other.GetAddressBytes();
        for (int i = 0; i < a.Length; i++)
        {
            int mask = 0xff << (8 - Math.Clamp(Prefix - i * 8, 0, 8));
            if (((a[i] ^ b[i]) & mask) != 0) return false;
        }
        return true;
    }

    private static bool IsPrivate(IPAddress ip)
    {
        if (ip.AddressFamily != AddressFamily.InterNetwork) return false;
        var b = ip.GetAddressBytes();
        return b[0] == 10 || (b[0] == 192 && b[1] == 168) || (b[0] == 172 && b[1] >= 16 && b[1] <= 31);
    }

    public static List<LanAddress> Detect()
    {
        var found = new List<(int Rank, LanAddress Lan)>();
        foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (nic.OperationalStatus != OperationalStatus.Up || nic.NetworkInterfaceType is NetworkInterfaceType.Loopback or NetworkInterfaceType.Tunnel) continue;
            try
            {
                var props = nic.GetIPProperties();
                bool gateway = props.GatewayAddresses.Any(g => IsPrivate(g.Address));
                var virtualNic = new[] { "Virtual", "VMware", "Hyper-V", "vEthernet", "TAP-", "TUN Adapter", "VPN", "Docker", "WSL", "Mihomo", "ZeroTier" }
                    .Any(w => (nic.Name + " " + nic.Description).Contains(w, StringComparison.OrdinalIgnoreCase));
                int rank = (virtualNic ? 0 : 4) + (gateway ? 2 : 0) + (nic.NetworkInterfaceType == NetworkInterfaceType.Wireless80211 ? 1 : 0);
                foreach (var ip in props.UnicastAddresses)
                    if (IsPrivate(ip.Address) && ip.PrefixLength is > 0 and <= 30 && ip.DuplicateAddressDetectionState == DuplicateAddressDetectionState.Preferred)
                        found.Add((rank, new(nic.Name, ip.Address, ip.PrefixLength)));
            }
            catch (NetworkInformationException) { /* This interface may have gone down. */ }
        }
        return found.OrderByDescending(x => x.Rank).Select(x => x.Lan).ToList();
    }
}

internal sealed class Preferences
{
    private static string PathName => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "HuChuan", "settings.json");
    private string _pathName = PathName;
    private bool _overwriteExisting;
    internal bool SaveBlocked { get; private set; }
    public string Folder { get; set; } = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "互传");
    public string? Adapter { get; set; }

    public static Preferences Load() => Load(PathName);

    internal static Preferences Load(string path)
    {
        try
        {
            var saved = JsonSerializer.Deserialize<Preferences>(File.ReadAllText(path));
            if (saved != null && !string.IsNullOrWhiteSpace(saved.Folder) && Path.IsPathFullyQualified(saved.Folder))
            {
                saved._pathName = path;
                saved._overwriteExisting = true;
                return saved;
            }
        }
        catch (FileNotFoundException) { return new() { _pathName = path }; }
        catch (DirectoryNotFoundException) { return new() { _pathName = path }; }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or JsonException or ArgumentException or System.Security.SecurityException) { }
        // Defaults are usable for this run, but must not overwrite unread or invalid data.
        return new() { _pathName = path, SaveBlocked = true };
    }

    public void Save()
    {
        if (SaveBlocked) throw new IOException("Settings were not loaded successfully.");
        Directory.CreateDirectory(Path.GetDirectoryName(_pathName)!);
        string temporary = _pathName + ".tmp-" + Guid.NewGuid().ToString("N");
        try
        {
            File.WriteAllText(temporary, JsonSerializer.Serialize(this));
            // A first-run file may have appeared after Load. Never replace that unseen file.
            File.Move(temporary, _pathName, _overwriteExisting);
            _overwriteExisting = true;
        }
        finally
        {
            try { File.Delete(temporary); }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException) { }
        }
    }
}
