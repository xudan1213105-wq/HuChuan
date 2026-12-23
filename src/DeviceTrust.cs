using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
namespace HuChuan;

// Only the derived pairing key survives a restart. Never persist the HTTP cookie.
internal sealed class DeviceTrust(string? path)
{
    private byte[]? key = Load(path);
    public bool Remembered => key != null;
    private static byte[]? Load(string? path)
    {
        if(path==null || !File.Exists(path)) return null;
        try {
            var value=ProtectedData.Unprotect(File.ReadAllBytes(path),null,DataProtectionScope.CurrentUser);
            return value.Length==32 ? value : null;
        } catch(Exception e) when(e is IOException or CryptographicException or UnauthorizedAccessException){return null;}
    }
    public void Forget()
    {
        if(path!=null) File.Delete(path);
        key=null;
    }
    public string Enroll(string phone)
    {
        using var remote=ECDiffieHellman.Create();
        remote.ImportSubjectPublicKeyInfo(Convert.FromBase64String(phone),out _);
        using var local=ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256);
        var value=local.DeriveKeyFromHash(remote.PublicKey,HashAlgorithmName.SHA256);
        var result=Convert.ToBase64String(local.ExportSubjectPublicKeyInfo());
        if(path!=null){
            Directory.CreateDirectory(Path.GetDirectoryName(path)!);
            File.WriteAllBytes(path+".tmp",ProtectedData.Protect(value,null,DataProtectionScope.CurrentUser));
            File.Move(path+".tmp",path,true);
        }
        key=value;
        return result;
    }
    public string Sign(string data)=>Convert.ToHexString(HMACSHA256.HashData(key!,Encoding.ASCII.GetBytes(data)));
    public bool Matches(string data,string signature)=>key!=null && CryptographicOperations.FixedTimeEquals(Encoding.ASCII.GetBytes(Sign(data)),Encoding.ASCII.GetBytes(signature));
}

internal sealed class Discovery : IDisposable
{
    private readonly UdpClient socket;
    public Discovery(LanAddress lan,int httpPort,int port=52880)
    {
        socket=new UdpClient(new IPEndPoint(IPAddress.Any,port));
        _=Serve(lan,httpPort);
    }
    public int Port=>((IPEndPoint)socket.Client.LocalEndPoint!).Port;
    private async Task Serve(LanAddress lan,int port)
    {
        while(true){
            try{
                var packet=await socket.ReceiveAsync();
                if(!lan.Contains(packet.RemoteEndPoint.Address) || !packet.Buffer.AsSpan().SequenceEqual("HUCHUAN/2 FIND"u8))continue;
                var reply=Encoding.ASCII.GetBytes($"HUCHUAN/2 {lan.Address}:{port}");
                await socket.SendAsync(reply,reply.Length,packet.RemoteEndPoint);
            }catch(ObjectDisposedException){break;}
            catch(SocketException){await Task.Delay(250);}
        }
    }
    public void Dispose()=>socket.Dispose();
}
