using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using Xunit;
namespace HuChuan.Tests;
public class ReconnectTests
{
    [Fact]
    public async Task DiscoveryRepliesWithCurrentAddressOnly()
    {
        using var server=new Discovery(new("test",IPAddress.Loopback,8),54321,0);
        using var client=new UdpClient(AddressFamily.InterNetwork);
        await client.SendAsync("HUCHUAN/2 FIND"u8.ToArray(),new IPEndPoint(IPAddress.Loopback,server.Port));
        var reply=await client.ReceiveAsync().WaitAsync(TimeSpan.FromSeconds(3));
        Assert.Equal("HUCHUAN/2 127.0.0.1:54321",Encoding.ASCII.GetString(reply.Buffer));
    }
    [Fact]
    public void TrustSurvivesRestartAndRevokes()
    {
        var file=Path.Combine(Path.GetTempPath(),Guid.NewGuid()+".dat");
        try{
            var session=new TransferSession(()=>"",trustPath:file);
            using var phone=ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256);
            Assert.Equal(PairResult.Ok,session.Pair(session.View().Pin,"phone",out _,Convert.ToBase64String(phone.ExportSubjectPublicKeyInfo()),out var desktop));
            using var pc=ECDiffieHellman.Create();pc.ImportSubjectPublicKeyInfo(Convert.FromBase64String(desktop!),out _);
            var key=phone.DeriveKeyFromHash(pc.PublicKey,HashAlgorithmName.SHA256);
            string Sign(string s)=>Convert.ToHexString(HMACSHA256.HashData(key,Encoding.ASCII.GetBytes(s)));
            session=new TransferSession(()=>"",trustPath:file);
            string nonce=Guid.NewGuid().ToString("N"),host="192.168.2.1:12345";
            var challenge=session.Challenge(nonce,host)!.Split(':');
            var binding=host+":"+nonce+":"+challenge[0];
            Assert.Equal(Sign("pc:"+binding),challenge[1]);
            var answer=challenge[0]+":"+Sign("phone:"+binding);
            Assert.Equal(session.Resume(answer,host,"phone",out var ticket),Sign("ok:"+binding+":"+ticket));
            Assert.NotNull(session.ForPhone(ticket));
            Assert.Null(session.Resume(answer,host,"phone",out _));
            // A normal reconnect rotates the ticket, not the logical session's receipts.
            var receipts = session.CurrentReceipts(ticket)!;
            var id = Guid.NewGuid();
            Assert.True(receipts.TryBegin(id, "report.txt", 3, out _));
            receipts.Finish(id, "report (1).txt");
            nonce = Guid.NewGuid().ToString("N");
            challenge = session.Challenge(nonce, host)!.Split(':');
            binding = host + ":" + nonce + ":" + challenge[0];
            answer = challenge[0] + ":" + Sign("phone:" + binding);
            Assert.NotNull(session.Resume(answer, host, "phone", out var renewed));
            Assert.NotEqual(ticket, renewed);
            var current = session.CurrentReceipts(renewed)!;
            Assert.Equal(200, current.Lookup(id, out var saved));
            Assert.Equal("report (1).txt", saved!.Name);
            Assert.Equal(3L, saved.Size);
            session.Pause(true);Assert.Null(session.Challenge(nonce,host));
            session.Pause(false);Assert.NotNull(session.Challenge(nonce,host));
            session.Forget();Assert.False(new TransferSession(()=>"",trustPath:file).Remembered);
            Assert.Null(session.Challenge(nonce,host));
        }finally{File.Delete(file);}
    }
}
