package cn.lan.huchuan;
import java.net.*;
import java.security.*;
import java.security.spec.*;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.SecretKeySpec;
import static java.nio.charset.StandardCharsets.US_ASCII;

final class Reconnect {
    static KeyPair create() throws Exception {
        KeyPairGenerator gen=KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));return gen.generateKeyPair();
    }
    static SecretKey derive(PrivateKey local,String remote) throws Exception {
        KeyAgreement agreement=KeyAgreement.getInstance("ECDH");agreement.init(local);
        agreement.doPhase(KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(remote))),true);
        return new SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(agreement.generateSecret()),"HmacSHA256");
    }
    static String sign(SecretKey key,String value)throws Exception{
        Mac mac=Mac.getInstance("HmacSHA256");mac.init(key);
        StringBuilder out=new StringBuilder();
        for(byte b:mac.doFinal(value.getBytes(US_ASCII)))out.append("0123456789ABCDEF".charAt((b&255)>>4)).append("0123456789ABCDEF".charAt(b&15));
        return out.toString();
    }
    static boolean verify(SecretKey key,String data,String tag)throws Exception{
        return tag!=null && MessageDigest.isEqual(sign(key,data).getBytes(US_ASCII),tag.getBytes(US_ASCII));
    }
    static Lan resume(String address,SecretKey key)throws Exception{
        Lan next=new Lan(address);
        String nonce=UUID.randomUUID().toString().replace("-","");
        next.call("challenge",nonce,new byte[0]);
        if(next.trust==null)return null;
        String[] answer=next.trust.split(":");
        if(answer.length!=2 || !answer[0].matches("[A-F0-9]{48}"))return null;
        String binding=next.base.substring(7)+":"+nonce+":"+answer[0];
        if(!verify(key,"pc:"+binding,answer[1]))return null;
        next.call("resume",answer[0]+":"+sign(key,"phone:"+binding),new byte[0]);
        return verify(key,"ok:"+binding+":"+next.cookie.substring("hc_device=".length()),next.trust)?next:null;
    }
    static Set<String> find() throws Exception {
        Set<String> found=new LinkedHashSet<>();
        try(DatagramSocket socket=new DatagramSocket()){
            socket.setBroadcast(true);socket.setSoTimeout(650);
            byte[] data="HUCHUAN/2 FIND".getBytes(US_ASCII);
            Set<InetAddress> targets=new LinkedHashSet<>();
            targets.add(InetAddress.getByName("255.255.255.255"));
            try {
                Enumeration<NetworkInterface> interfaces=NetworkInterface.getNetworkInterfaces();
                while(interfaces!=null && interfaces.hasMoreElements()){
                    NetworkInterface net=interfaces.nextElement();
                    if(!net.isUp() || net.isLoopback() || net.isPointToPoint())continue;
                    for(InterfaceAddress a:net.getInterfaceAddresses())
                        if(a.getAddress().isSiteLocalAddress() && a.getBroadcast()!=null)targets.add(a.getBroadcast());
                }
            }catch(SocketException|SecurityException ignored){}
            boolean sent=false;
            for(InetAddress target:targets)try{
                socket.send(new DatagramPacket(data,data.length,target,52880));sent=true;
            }catch(java.io.IOException ignored){}
            if(!sent)throw new SocketException("Broadcast unavailable");
            long until=System.nanoTime()+650000000L;
            while(System.nanoTime()<until && found.size()<6){
                DatagramPacket p=new DatagramPacket(new byte[96],96);
                try{socket.receive(p);}catch(SocketTimeoutException done){break;}
                String reply=new String(p.getData(),0,p.getLength(),US_ASCII);
                String prefix="HUCHUAN/2 "+p.getAddress().getHostAddress()+":";
                if(reply.startsWith(prefix) && reply.substring(prefix.length()).matches("[1-9][0-9]{0,4}")){
                    try{found.add(new Lan(reply.substring(10)).base);}catch(java.io.IOException ignored){}
                }
            }
        }
        return found;
    }
}
