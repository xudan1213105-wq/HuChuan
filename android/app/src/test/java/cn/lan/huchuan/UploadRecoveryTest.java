package cn.lan.huchuan;

import android.app.AlertDialog;
import android.content.*;
import android.content.pm.ProviderInfo;
import android.database.*;
import android.net.Uri;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.widget.ListView;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowContentResolver;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE,application=UploadRecoveryTest.TestApp.class)
public class UploadRecoveryTest {
    private static final String SAVED="{\"name\":\"report (1).txt\",\"size\":3}";
    private static final byte[] CONTENT={1,2,3};
    private static final Uri FILE=Uri.parse("content://upload-test/report.txt");
    public static final class TestApp extends Transfers {
        int recorded;
        @Override void tick(){} // Activity tests drive the upload queue only, not polling.
        @Override void record(Uri uri,String name,long bytes,long at,boolean sent,java.util.function.Consumer<Boolean> completed){
            // Exercise production asynchronous writes; count actual successful inserts.
            super.record(uri,name,bytes,at,sent,saved->{
                if(saved)recorded++;
                completed.accept(saved);
            });
        }
    }
    private TestApp app;
    private Lan target;
    private int queries,opens;
    private int status=200;
    private String result=SAVED;
    private boolean cancelAfterWrite;
    private final List<Request> requests=new ArrayList<>();

    /** In-memory HTTP replies, with the real upload queue, URI source and streaming code. */
    private final class Request extends HttpURLConnection {
        final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        Request(URL url){super(url);}
        @Override public void connect(){}
        @Override public boolean usingProxy(){return false;}
        @Override public void disconnect(){}
        @Override public OutputStream getOutputStream(){return bytes;}
        @Override public int getResponseCode() throws IOException {
            if(cancelAfterWrite)target.stop(Runnable::run);
            if(status==0)throw new SocketTimeoutException();
            return status;
        }
        @Override public InputStream getInputStream(){return new ByteArrayInputStream(result.getBytes(UTF_8));}
    }

    @Before public void setUp() throws Exception {
        app=(TestApp)RuntimeEnvironment.getApplication();
        app.getSharedPreferences("settings",0).edit().putBoolean("background",false).commit();
        target=new Lan("192.168.1.8",url->{
            Request r=new Request(url);requests.add(r);return r;
        });
        app.session=target;
        File local=File.createTempFile("upload",".txt",app.getCacheDir());
        try(FileOutputStream out=new FileOutputStream(local)){out.write(CONTENT);}
        ContentProvider provider=new ContentProvider(){
            public boolean onCreate(){return true;}
            public Cursor query(Uri uri,String[] columns,String s,String[] args,String order){
                queries++;
                MatrixCursor row=new MatrixCursor(columns);
                row.addRow(new Object[]{uri.getLastPathSegment(),local.length()});
                return row;
            }
            public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException{
                opens++;
                return ParcelFileDescriptor.open(local,ParcelFileDescriptor.MODE_READ_ONLY);
            }
            public Uri insert(Uri u,ContentValues v){throw new AssertionError();}
            public int update(Uri u,ContentValues v,String s,String[] a){throw new AssertionError();}
            public int delete(Uri u,String s,String[] a){throw new AssertionError();}
            public String getType(Uri u){return "text/plain";}
        };
        ProviderInfo info=new ProviderInfo();info.authority=FILE.getAuthority();
        provider.attachInfo(app,info);
        ShadowContentResolver.registerProviderInternal(info.authority,provider);
    }
    @After public void tearDown(){
        app.worker.shutdownNow();app.downloads.shutdownNow();
        app.outgoing.lane.shutdownNow();app.media.shutdownNow();app.database.close();
    }
    private void drain() throws Exception {
        app.outgoing.lane.submit(()->{}).get(5,TimeUnit.SECONDS);
        app.media.submit(()->{}).get(5,TimeUnit.SECONDS);
        assertFalse(target.sending.active());
    }
    private void failHistory(){
        // SQLite CONFLICT_IGNORE can return -1 rather than throw.
        app.database.getWritableDatabase().execSQL("CREATE TRIGGER fail_sent BEFORE INSERT ON files WHEN NEW.sent=1 BEGIN SELECT RAISE(IGNORE); END");
    }
    private void allowHistory(){app.database.getWritableDatabase().execSQL("DROP TRIGGER fail_sent");}

    @Test public void slowProgressRenewsOnlyTheInactivityDeadline(){
        long idle=Lan.UploadWatch.IDLE_MS,save=Lan.UploadWatch.SAVE_MS,now=0;
        Lan.UploadWatch w=new Lan.UploadWatch(now);
        for(int i=0;i<10;i++){
            now+=idle-1;
            assertFalse(w.expired(now));
            w.progress(now);
        }
        assertTrue(w.expired(now+idle));
        w.saving(now);
        assertFalse(w.expired(now+save-1));
        w.progress(now+save-1);
        w.saving(now+save-1);
        assertTrue(w.expired(now+save));
    }

    @Test public void matchingSizeAndSavedNameAreRequired() throws Exception {
        assertEquals("report (1).txt",Lan.receiptName(SAVED,3));
        assertEquals("empty",Lan.receiptName("{\"name\":\"empty\",\"size\":0}",0));
        assertEquals("large",Lan.receiptName("{\"name\":\"large\",\"size\":4294967296}",1L<<32));
        for(String reply:new String[]{null,"","{}","{\"name\":\"\",\"size\":3}",
                "{\"name\":\"report\",\"size\":\"3\"}","{\"name\":\"report\",\"size\":3.5}",SAVED+" extra"})
            assertThrows(IOException.class,()->Lan.receiptName(reply,3));
        assertThrows(IOException.class,()->Lan.receiptName(SAVED,4));
    }

    @Test public void lostResponseOnlyLooksUpTheOriginalOperationUntilConfirmed() throws Exception {
        status=0;
        app.upload(Collections.singletonList(FILE));drain();
        assertEquals(1,app.uploadFailures.size());
        String id=app.uploadFailures.get(0).id;
        assertTrue(app.uploadFailures.get(0).item.uncertain);
        assertEquals(1,requests.size());
        Request upload=requests.get(0);
        assertEquals(id,upload.getRequestProperty("X-Transfer-Id"));
        assertArrayEquals(CONTENT,upload.bytes.toByteArray());
        assertEquals(Lan.UploadWatch.SAVE_MS,upload.getReadTimeout());
        for(int lookup:new int[]{409,404,204,200}){
            status=lookup;
            result="{\"name\":\"report.txt\",\"size\":4}";
            app.retryUpload(id);drain();
            assertEquals(1,app.uploadFailures.size());
            assertTrue(app.uploadFailures.get(0).item.uncertain);
            assertEquals(0,app.recorded);
        }
        result=SAVED;
        app.retryUpload(id);drain();
        assertTrue(app.uploadFailures.isEmpty());
        assertEquals(1,app.recorded);
        assertTrue(app.event.contains("report (1).txt"));
        assertEquals(1,queries);assertEquals(1,opens);
        assertEquals(6,requests.size());
        for(Request query:requests.subList(1,requests.size())){
            assertEquals("/api/upload/"+id,query.getURL().getPath());
            assertFalse(query.getDoOutput());
            assertEquals(0,query.bytes.size());
        }
    }

    @Test public void definiteStorageFailureAllowsManualResendOnOlderComputer() throws Exception {
        status=507;
        app.upload(Collections.singletonList(FILE));drain();
        assertEquals(1,app.uploadFailures.size());
        assertFalse(app.uploadFailures.get(0).item.uncertain);
        String id=app.uploadFailures.get(0).id;
        status=200;
        app.retryUpload(id);drain();
        assertTrue(app.uploadFailures.isEmpty());
        assertEquals(1,app.recorded);
        assertEquals(2,requests.size());
        for(Request req:requests){
            assertEquals("/api/upload",req.getURL().getPath());
            assertEquals(id,req.getRequestProperty("X-Transfer-Id"));
            assertArrayEquals(CONTENT,req.bytes.toByteArray());
        }
    }

    // Use the actual picker and retry pipeline, but never perform LAN discovery or real HTTP.
    private MainActivity ready(MainActivity ui) throws Exception {
        app.media.submit(()->{}).get(5,TimeUnit.SECONDS);
        idle();
        ui.render();
        return ui;
    }
    private void idle(){Shadows.shadowOf(Looper.getMainLooper()).idle();}
    private AlertDialog detail(MainActivity ui,String summary,String action){
        assertTrue(ui.failures.isShown());
        String label=ui.failures.getText().toString();
        assertTrue(label,label.contains(summary));
        assertTrue(ui.failures.performClick());idle();
        AlertDialog chooser=ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(chooser.isShowing());
        ListView list=chooser.getListView();
        assertEquals(1,list.getCount());
        assertTrue(list.performItemClick(list.getAdapter().getView(0,null,list),0,list.getItemIdAtPosition(0)));
        idle();
        AlertDialog confirm=ShadowAlertDialog.getLatestAlertDialog();
        assertNotSame(chooser,confirm);
        assertTrue(confirm.isShowing());
        assertEquals(action,confirm.getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
        return confirm;
    }
    private void accept(AlertDialog confirm) throws Exception {
        assertTrue(confirm.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled());
        assertTrue(confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick());
        idle();drain();idle();
    }
    private void oneFailure(int code) throws Exception {
        status=code;
        app.upload(Collections.singletonList(FILE));drain();
        assertEquals(1,app.uploadFailures.size());
        assertEquals(1,requests.size());
        status=200;
    }

    @Test public void receiptButtonOnlyQueriesTheOriginalUpload() throws Exception {
        oneFailure(0);
        String id=app.uploadFailures.get(0).id;
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ready(activity.get());
            AlertDialog dialog=detail(ui,"回执未确认","查询回执");
            assertEquals(1,requests.size());
            accept(dialog);
            assertEquals(2,requests.size());
            Request lookup=requests.get(1);
            assertEquals("/api/upload/"+id,lookup.getURL().getPath());
            assertFalse(lookup.getDoOutput());assertEquals(0,lookup.bytes.size());
            assertEquals(1,opens);assertEquals(1,app.recorded);
            assertTrue(app.uploadFailures.isEmpty());
            assertFalse(ui.failures.isShown());
        }
    }

    @Test public void retryButtonResendsOnlyAfterDefiniteFailureAndUserConfirmation() throws Exception {
        oneFailure(507);
        String id=app.uploadFailures.get(0).id;
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            AlertDialog dialog=detail(ready(activity.get()),"发送失败","重试发送");
            assertEquals(1,requests.size());
            accept(dialog);
            assertEquals(2,requests.size());
            Request retry=requests.get(1);
            assertEquals("/api/upload",retry.getURL().getPath());
            assertEquals(id,retry.getRequestProperty("X-Transfer-Id"));
            assertArrayEquals(CONTENT,retry.bytes.toByteArray());
            assertTrue(app.uploadFailures.isEmpty());assertEquals(1,app.recorded);
        }
    }

    @Test public void historyRepairButtonDoesNotReadOrSendTheFileAgain() throws Exception {
        failHistory();
        oneFailure(200);
        Transfers.UploadFailure failed=app.uploadFailures.get(0);
        assertTrue(failed.recordOnly);
        assertEquals("report (1).txt",failed.item.savedAs);
        assertTrue(app.database.list().isEmpty());
        allowHistory();
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            accept(detail(ready(activity.get()),"待补记录","补记历史"));
            assertEquals(1,requests.size());
            assertEquals(1,opens);assertEquals(1,app.recorded);
            assertTrue(app.uploadFailures.isEmpty());
            List<FileHistory.Entry> records=app.database.list();
            assertEquals(1,records.size());
            assertEquals(failed.item.deliveredAt,records.get(0).time);
            assertTrue(records.get(0).sent);
        }
    }

    @Test public void asynchronousDatabaseExceptionDoesNotBlockTheUploadLane() throws Exception {
        app.database.getWritableDatabase().execSQL("CREATE TRIGGER fail_sent BEFORE INSERT ON files WHEN NEW.sent=1 BEGIN SELECT RAISE(ABORT,'history write failed'); END");
        CountDownLatch held=new CountDownLatch(1),release=new CountDownLatch(1);
        app.media.execute(()->{
            held.countDown();
            try{release.await();}
            catch(InterruptedException e){Thread.currentThread().interrupt();}
        });
        try{
            assertTrue(held.await(5,TimeUnit.SECONDS));
            app.upload(Collections.singletonList(FILE));
            app.outgoing.lane.submit(()->{}).get(5,TimeUnit.SECONDS);
            assertEquals(1,requests.size());assertEquals(0,app.recorded);
            assertTrue(app.event.contains("report (1).txt"));
            assertTrue(app.uploadFailures.isEmpty());
        }finally{release.countDown();}
        drain();
        assertEquals(1,app.uploadFailures.size());
        assertTrue(app.uploadFailures.get(0).recordOnly);
        assertTrue(app.database.list().isEmpty());
        allowHistory();
        app.retryUploads();drain();
        assertTrue(app.uploadFailures.isEmpty());
        assertEquals(1,requests.size());assertEquals(1,opens);
        assertEquals(1,app.database.list().size());
    }

    @Test public void failedHistoryCanBeRetriedWithoutAConnectionAndNeverResends() throws Exception {
        failHistory();
        oneFailure(200);
        String id=app.uploadFailures.get(0).id;
        app.session=null;app.paused=true;
        app.retryUpload(id);drain();
        assertEquals(1,app.uploadFailures.size());
        assertTrue(app.uploadFailures.get(0).recordOnly);
        assertEquals(id,app.uploadFailures.get(0).id);
        assertEquals(1,requests.size());assertEquals(1,opens);assertEquals(0,app.recorded);
        allowHistory();
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            accept(detail(ready(activity.get()),"待补记录","补记历史"));
            assertTrue(app.uploadFailures.isEmpty());
            assertEquals(1,app.database.list().size());
            assertEquals(1,requests.size());assertEquals(1,opens);assertEquals(1,app.recorded);
        }
    }

    @Test public void oldConfirmationCannotRetryAfterAnotherFailureArrives() throws Exception {
        oneFailure(507);
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            AlertDialog dialog=detail(ready(activity.get()),"发送失败","重试发送");
            status=507;
            app.upload(Collections.singletonList(Uri.parse("content://upload-test/next.txt")));
            drain();idle();
            assertEquals(2,requests.size());assertEquals(2,app.uploadFailures.size());
            status=200;
            accept(dialog);
            assertEquals(2,requests.size());assertEquals(2,app.uploadFailures.size());
            assertEquals(0,app.recorded);
        }
    }

    @Test public void mixedBatchKeepsReceiptLookupsResendsAndHistoryRepairsSeparate() throws Exception {
        oneFailure(0);
        status=507;
        app.upload(Collections.singletonList(Uri.parse("content://upload-test/second.txt")));drain();
        status=200;failHistory();
        app.upload(Collections.singletonList(Uri.parse("content://upload-test/third.txt")));drain();
        allowHistory();
        assertEquals(3,app.uploadFailures.size());
        String uncertain=app.uploadFailures.get(0).id,failed=app.uploadFailures.get(1).id;
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ready(activity.get());
            String label=ui.failures.getText().toString();
            for(String category:new String[]{"回执未确认","发送失败","待补记录"})
                assertTrue(label,label.contains(category));
            assertTrue(ui.failures.performClick());idle();
            AlertDialog chooser=ShadowAlertDialog.getLatestAlertDialog();
            assertEquals(3,chooser.getListView().getCount());
            assertEquals("批量处理",chooser.getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
            chooser.getButton(AlertDialog.BUTTON_POSITIVE).performClick();idle();
            AlertDialog confirm=ShadowAlertDialog.getLatestAlertDialog();
            assertEquals("确认处理",confirm.getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
            assertEquals(3,requests.size());assertEquals(0,app.recorded);
            accept(confirm);
            assertEquals(5,requests.size());
            assertEquals("/api/upload/"+uncertain,requests.get(3).getURL().getPath());
            assertEquals(0,requests.get(3).bytes.size());
            assertEquals(failed,requests.get(4).getRequestProperty("X-Transfer-Id"));
            assertArrayEquals(CONTENT,requests.get(4).bytes.toByteArray());
            assertEquals(4,opens);assertEquals(3,app.recorded);
            assertTrue(app.uploadFailures.isEmpty());
        }
    }

    @Test public void savingStatusStaysVisibleAlongsideAnOlderFailure() throws Exception {
        oneFailure(0);
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ready(activity.get());
            app.event="等待电脑保存 · next.txt";ui.render();
            assertTrue(ui.failures.isShown());
            assertTrue(ui.workEvent.isShown());
            assertEquals(app.event,ui.workEvent.getText().toString());
            app.dismissUpload(app.uploadFailures.get(0).id);idle();
            assertFalse(ui.workEvent.isShown());
            assertTrue(ui.event.isShown());
            assertEquals(app.event,ui.event.getText().toString());
        }
    }

    @Test public void cancellationDoesNotOpenOrStartTheNextItem() throws Exception {
        cancelAfterWrite=true;
        app.upload(Arrays.asList(FILE,Uri.parse("content://upload-test/next.txt")));drain();
        assertTrue(target.sending.stopped());
        assertEquals(1,requests.size());
        assertArrayEquals(CONTENT,requests.get(0).bytes.toByteArray());
        assertEquals(1,queries);assertEquals(1,opens);
        assertEquals(0,app.recorded);
        assertEquals(2,app.uploadFailures.size());
        assertTrue(app.uploadFailures.get(0).item.uncertain);
        assertFalse(app.uploadFailures.get(1).item.attempted);
    }
}
