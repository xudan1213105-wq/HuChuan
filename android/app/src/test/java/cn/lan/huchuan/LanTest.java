package cn.lan.huchuan;
import org.junit.Test;
import static org.junit.Assert.*;
import java.io.*;
public class LanTest {
    @Test public void addresses()throws Exception{
        assertEquals("http://192.168.1.1:52879",new Lan("192.168.1.1").base);
        assertEquals("http://10.1.2.3:9876",new Lan("http://10.1.2.3:9876/").base);
        for(String bad:new String[]{"example.com","127.0.0.1","192.168.1.7@host","10.0.0.1:65536","192.168.0.1/abc"})assertThrows(IOException.class,()->new Lan(bad));
    }
    @Test public void exact()throws Exception{
        byte[] data="提示词\r\n\t🧩".getBytes("UTF-8");ByteArrayOutputStream out=new ByteArrayOutputStream();
        Lan.copy(new ByteArrayInputStream(data),out,data.length);assertArrayEquals(data,out.toByteArray());
        for(int n:new int[]{data.length-1,data.length+1})assertThrows(IOException.class,()->Lan.copy(new ByteArrayInputStream(data),out,n));
    }
}
