package cn.lan.huchuan;

import android.content.*;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE,application=Transfers.class)
public class TransferLanesTest {
    Transfers app;
    Lan target;

    @Before public void setup() throws Exception {
        app=(Transfers)RuntimeEnvironment.getApplication();
        app.paused=true;
        target=new Lan("192.168.1.8");
        app.session=target;
    }
    @After public void cleanup(){
        app.worker.shutdownNow();app.outgoing.lane.shutdownNow();app.downloads.shutdownNow();
    }
    @Test public void cancelDuringReadDoesNotWriteNextChunk(){
        Lan.Cancel job=new Lan.Cancel();
        InputStream in=new ByteArrayInputStream(new byte[12]){
            @Override public int read(byte[] data,int start,int length){
                int n=super.read(data,start,length);job.cancel(Runnable::run);return n;
            }
        };
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        assertThrows(InterruptedIOException.class,()->Lan.copy(in,out,12,job));
        assertEquals(0,out.size());
    }
    @Test public void leavingSignalsBothLanesBeforeControlIsAvailable() throws Exception {
        CountDownLatch hold=new CountDownLatch(1);
        app.worker.execute(()->{try{hold.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});
        app.leave();
        assertTrue(target.control.stopped());assertTrue(target.sending.stopped());
        assertThrows(InterruptedIOException.class,()->target.sending.check());
        // Discard the queued leave before it can contact a device.
        app.worker.shutdownNow();hold.countDown();
    }
    @Test public void unchangedFilesPreserveUnconfirmedWorkAndResetPerConnection() throws Exception {
        RemoteOffers files=new RemoteOffers();
        String id="0123456789abcdef0123456789abcdef";
        String json="{\"computer\":\"pc\",\"files\":[{\"id\":\""+id+"\",\"name\":\"a\",\"size\":0}]}";
        files.update(target,json);
        assertEquals("files",files.query(target)); // legacy host
        files.update(target,json.replace("{\"computer\"","{\"version\":\"abc\",\"computer\""));
        assertEquals("files?known=abc",files.query(target));
        files.failed.add(id);files.update(target,null);assertNull(files.next());
        files.failed.clear();assertEquals(id,files.next().id);
        files.saved.add(id);files.update(target,null);assertNull(files.next());assertTrue(files.saved.contains(id));
        files.acknowledged(id);files.update(target,null);assertNull(files.next());
        assertEquals("files",files.query(new Lan("192.168.1.8")));
        assertThrows(IOException.class,()->files.update(target,null));
    }
    @Test public void retryOnlySelectedFailureAndKeepItsId() throws Exception {
        AtomicInteger lookedUp=new AtomicInteger();
        ShadowContentResolver.registerProviderInternal("queue-test",new ContentProvider(){
            public boolean onCreate(){return true;}
            public Cursor query(Uri uri,String[] projection,String where,String[] args,String order){
                lookedUp.incrementAndGet();
                if("private".equals(uri.getLastPathSegment()))throw new SecurityException();
                MatrixCursor c=new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE});
                c.addRow(new Object[]{"云端.txt",null});return c;
            }
            public Uri insert(Uri u,ContentValues v){throw new AssertionError();}
            public int update(Uri u,ContentValues v,String s,String[] a){throw new AssertionError();}
            public int delete(Uri u,String s,String[] a){throw new AssertionError();}
            public String getType(Uri u){return null;}
        });
        app.upload(Arrays.asList(Uri.parse("content://queue-test/cloud"),Uri.parse("content://queue-test/private")));
        drain();
        assertEquals(2,app.uploadFailures.size());
        Transfers.UploadFailure first=app.uploadFailures.get(0),second=app.uploadFailures.get(1);
        assertTrue(first.reason.contains("大小未知"));assertTrue(second.reason.contains("权限"));
        app.retryUpload(first.id);drain();
        assertEquals(3,lookedUp.get());assertEquals(first.id,app.uploadFailures.get(1).id);
        app.dismissUpload(second.id);assertEquals(1,app.uploadFailures.size());
        app.session=new Lan("192.168.1.8");app.retryUploads();drain();
        assertEquals(3,lookedUp.get()); // same IP, different pairing
        assertEquals(1,app.uploadFailures.size());
    }
    private void drain() throws Exception {app.outgoing.lane.submit(()->{}).get(5,TimeUnit.SECONDS);}
}
