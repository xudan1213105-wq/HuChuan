package cn.lan.huchuan;

import android.content.*;
import android.content.pm.ProviderInfo;
import android.database.*;
import android.net.Uri;
import android.os.Looper;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE,application=ReceivedDeletionRecoveryTest.TestApp.class)
public class ReceivedDeletionRecoveryTest {
    public static final class TestApp extends Transfers {
        volatile String report;
        @Override void tick(){}
        @Override void report(String text){report=text;}
    }
    private static final Uri FILE=Uri.parse("content://media/external/downloads/71");
    private static final String NAME="synthetic.txt";
    private TestApp app;
    private Store store;
    private FileHistory.Entry file;

    private static final class Store extends ContentProvider {
        boolean present=true,unavailable,moved,refuse;
        int queries,deleteCalls;
        @Override public boolean onCreate(){return true;}
        @Override public Cursor query(Uri uri,String[] columns,String selection,String[] args,String order){
            queries++;
            assertEquals(FILE,uri);
            if(unavailable)return null;
            MatrixCursor row=new MatrixCursor(columns);
            if(present)row.addRow(new Object[]{moved?"Download/other/":Received.DIRECTORY,NAME,0,21L});
            return row;
        }
        @Override public int delete(Uri uri,String where,String[] args){
            deleteCalls++;
            assertEquals(FILE,uri);
            assertArrayEquals(new String[]{Received.DIRECTORY,NAME,"21"},args);
            if(refuse || !present)return 0;
            assertFalse(moved);
            present=false;
            return 1;
        }
        @Override public Uri insert(Uri uri,ContentValues values){throw new AssertionError("Unexpected media creation");}
        @Override public int update(Uri uri,ContentValues values,String selection,String[] args){throw new AssertionError("Unexpected media update");}
        @Override public String getType(Uri uri){return "text/plain";}
    }

    @Before public void setup(){
        app=(TestApp)RuntimeEnvironment.getApplication();
        store=new Store();
        ProviderInfo info=new ProviderInfo();info.authority="media";
        store.attachInfo(app,info);
        ShadowContentResolver.registerProviderInternal("media",store);
        app.database.stageReceipt("pc","sample",FILE,21);
        app.database.publishReceipt("pc","sample",NAME);
        file=app.database.list().get(0);
    }
    @After public void cleanup(){
        app.worker.shutdownNow();app.downloads.shutdownNow();
        app.outgoing.lane.shutdownNow();app.media.shutdownNow();
        app.opener.shutdownNow();app.database.close();
    }

    private Set<Long> delete()throws Exception {
        AtomicReference<Set<Long>> result=new AtomicReference<>();
        app.deleteReceivedFiles(Collections.singletonList(file),result::set);
        app.media.submit(()->{}).get(5,TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
        assertNotNull(result.get());
        return result.get();
    }

    @Test public void confirmedDeletionSurvivesHistoryFailureAndRetryNeverDeletesReusedUri()throws Exception {
        app.database.getWritableDatabase().execSQL(
                "CREATE TRIGGER fail_history_cleanup BEFORE DELETE ON files BEGIN SELECT RAISE(ABORT,'test'); END");
        assertTrue(delete().isEmpty());
        assertFalse(store.present);
        assertEquals(1,store.deleteCalls);
        assertEquals(1,app.database.list().size());
        assertTrue(app.report.contains("已删除文件 1 项"));
        assertTrue(app.report.contains("1 项文件已删除，历史清理失败"));
        assertFalse(app.report.contains("项未删除"));
        assertTrue(app.database.received(app.getContentResolver(),"pc","sample",21));
        assertTrue(app.getSharedPreferences("receivedDeletionProofs",0).contains(Long.toString(file.id)));

        app.database.getWritableDatabase().execSQL("DROP TRIGGER fail_history_cleanup");
        // Lose the volatile evidence to exercise the independent persisted proof on retry.
        java.lang.reflect.Field memory=Transfers.class.getDeclaredField("pendingDeletedHistory");
        memory.setAccessible(true);
        ((Map<?,?>)memory.get(app)).clear();
        store.present=true; // Same URI/name/size has been reused; it must not be deleted again.
        app.database.stageReceipt("pc","replacement",FILE,21);
        app.database.publishReceipt("pc","replacement",NAME);
        int queries=store.queries;
        assertEquals(Collections.singleton(file.id),delete());
        assertEquals(1,store.deleteCalls);
        assertEquals(queries,store.queries);
        assertTrue(store.present);
        assertTrue(app.database.list().isEmpty());
        try(Cursor row=app.database.getReadableDatabase().rawQuery(
                "SELECT published FROM receipts WHERE peer='pc' AND remote_id='replacement'",null)){
            assertTrue(row.moveToFirst());assertEquals(1,row.getInt(0));
        }
        assertTrue(app.report.contains("已删除文件 0 项"));
        assertTrue(app.report.contains("补清历史 1 项"));
        assertFalse(app.getSharedPreferences("receivedDeletionProofs",0).contains(Long.toString(file.id)));
    }

    @Test public void unverifiedAbsenceOrChangedLocationNeverClearsHistory()throws Exception {
        store.present=false;
        assertTrue(delete().isEmpty());
        assertEquals(1,app.database.list().size());
        store.present=true;store.unavailable=true;
        assertTrue(delete().isEmpty());
        store.unavailable=false;store.moved=true;
        assertTrue(delete().isEmpty());
        assertEquals(0,store.deleteCalls);
        assertEquals(1,app.database.list().size());
        assertTrue(app.report.contains("1 项未删除，记录已保留"));
    }

    @Test public void databaseFailureBeforeMediaDeletionDoesNotRemoveFile()throws Exception {
        app.database.getWritableDatabase().execSQL(
                "CREATE TRIGGER fail_deletion_decision BEFORE UPDATE ON receipts BEGIN SELECT RAISE(ABORT,'test'); END");
        assertTrue(delete().isEmpty());
        assertTrue(store.present);
        assertEquals(0,store.deleteCalls);
        assertEquals(1,app.database.list().size());
        app.database.getWritableDatabase().execSQL("DROP TRIGGER fail_deletion_decision");
        assertEquals(Collections.singleton(file.id),delete());
        assertFalse(store.present);
        assertTrue(app.database.list().isEmpty());
    }

    @Test public void failedProviderDeleteKeepsRecordAndAllowsExplicitRetry()throws Exception {
        store.refuse=true;
        assertTrue(delete().isEmpty());
        assertTrue(store.present);
        assertEquals(1,app.database.list().size());
        assertFalse(app.getSharedPreferences("receivedDeletionProofs",0).contains(Long.toString(file.id)));
        store.refuse=false;
        assertEquals(Collections.singleton(file.id),delete());
        assertFalse(store.present);
        assertEquals(2,store.deleteCalls);
        assertTrue(app.database.list().isEmpty());
    }
}
