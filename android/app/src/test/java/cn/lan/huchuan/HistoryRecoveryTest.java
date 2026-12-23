package cn.lan.huchuan;

import android.content.*;
import android.content.pm.ProviderInfo;
import android.database.*;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import java.io.*;
import java.util.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE,application=Transfers.class)
public class HistoryRecoveryTest {
    @Test public void deletedReceiptStillAcknowledgesRetryUntilComputerConfirms() {
        Context app=RuntimeEnvironment.getApplication();
        Uri uri=Uri.parse("content://media/external/downloads/77");
        try(FileHistory db=new FileHistory(app)){
            db.stageReceipt("pc","offer",uri,21);
            db.publishReceipt("pc","offer","old.apk");
            db.removeReceived(db.list().get(0));
            assertTrue(db.list().isEmpty());
            assertTrue(db.received(app.getContentResolver(),"pc","offer",21));
            db.ackReceipt("pc","offer");
            assertFalse(db.received(app.getContentResolver(),"pc","offer",21));
        }
    }
    private Transfers app;
    private final Uri uri=Uri.parse("content://media/external/downloads/55");
    @Before public void setup(){
        app=(Transfers)RuntimeEnvironment.getApplication();app.paused=true;
    }
    @After public void stop(){app.worker.shutdownNow();}

    @Test public void migrationPreservesIdsAndSearchIsLiteral(){
        try(SQLiteDatabase v1=app.openOrCreateDatabase("history.db",Context.MODE_PRIVATE,null)){
            v1.execSQL("CREATE TABLE files(id INTEGER PRIMARY KEY AUTOINCREMENT,uri TEXT NOT NULL,name TEXT NOT NULL,bytes INTEGER NOT NULL,at_ms INTEGER NOT NULL,sent INTEGER NOT NULL)");
            v1.execSQL("CREATE TABLE migrations(name TEXT PRIMARY KEY)");
            v1.execSQL("INSERT INTO migrations VALUES('downloads')");
            v1.execSQL("INSERT INTO files VALUES(77,'content://media/external/downloads/55','日志%_A.TXT',7,23,0)");
            v1.setVersion(1);
        }
        try(FileHistory db=new FileHistory(app)){
            assertEquals(77,db.page(1,3,"%_a",null,8).get(0).id);
            assertTrue(db.page(2,3,"%_a",null,8).isEmpty());
            assertTrue(db.hasUri(uri));db.remove(77);assertFalse(db.hasUri(uri));
            try(Cursor c=db.getReadableDatabase().rawQuery("SELECT name FROM migrations",null)){
                assertTrue(c.moveToFirst());assertEquals("downloads",c.getString(0));
            }
        }
    }
    @Test public void pagesDoNotRepeatWhenNewRowsArriveAtSameTime(){
        try(FileHistory db=new FileHistory(app)){
            for(int i=0;i<14;i++)db.add(uri,"report"+i+".pdf",1,20,true);
            assertEquals(8,db.recent(8).size());
            List<FileHistory.Entry> page=db.page(2,3,"report",null,7);
            assertEquals("report13.pdf",page.get(0).name);
            db.add(uri,"report-new.pdf",1,20,true);
            List<FileHistory.Entry> next=db.page(2,3,"report",page.get(page.size()-1),7);
            assertEquals(7,next.size());assertEquals("report6.pdf",next.get(0).name);
            assertEquals("report0.pdf",next.get(6).name);
        }
    }
    @Test public void longDraftSurvivesRecreateWithoutBinderPayload(){
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            for(int length:new int[]{63999,64000,96000}){
                String body="正文\n".repeat(length/3)+"x".repeat(length%3);
                ctl.get().draft.setText(body);
                Bundle state=new Bundle();ctl.get().onSaveInstanceState(state);
                assertFalse(state.containsKey("draft"));assertNotNull(state.getString("draftKey"));
                ctl.recreate();assertEquals(body,ctl.get().draft.getText().toString());
            }
        }
    }

    private static final class Store extends ContentProvider {
        final File file;
        boolean pending,missing,unavailable;
        int publishes;
        Store(File file){this.file=file;}
        public boolean onCreate(){return true;}
        public Cursor query(Uri u,String[] projection,String s,String[] args,String o){
            if(unavailable)return null;
            MatrixCursor c=new MatrixCursor(projection);
            if(!missing)c.addRow(new Object[]{pending?1:0,file.length(),"恢复.txt"});
            return c;
        }
        public ParcelFileDescriptor openFile(Uri u,String mode)throws FileNotFoundException{
            return ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY);
        }
        public Uri insert(Uri u,ContentValues v){throw new AssertionError("Unexpected second download");}
        public int update(Uri u,ContentValues v,String s,String[] args){
            assertEquals(0,v.getAsInteger(MediaStore.MediaColumns.IS_PENDING).intValue());
            pending=false;publishes++;return 1;
        }
        public int delete(Uri u,String s,String[] args){throw new AssertionError("Unexpected deletion");}
        public String getType(Uri u){return null;}
    }
    @Test public void stagedAndPublishedReceiptsSurviveRestartWithoutDuplicates()throws Exception{
        File file=File.createTempFile("received",".txt",app.getCacheDir());
        try(FileOutputStream stream=new FileOutputStream(file)){stream.write(new byte[]{1,2,3});}
        Store provider=new Store(file);provider.pending=true;
        ProviderInfo info=new ProviderInfo();info.authority="media";
        provider.attachInfo(app,info);
        ShadowContentResolver.registerProviderInternal("media",provider);
        ContentResolver resolver=app.getContentResolver();
        try(FileHistory db=new FileHistory(app)){db.stageReceipt("pc-a","1",uri,3);}
        try(FileHistory db=new FileHistory(app)){
            assertFalse(db.received(resolver,"pc-b","1",3));
            assertTrue(db.received(resolver,"pc-a","1",3));
            assertEquals(1,provider.publishes);assertEquals(1,db.list().size());
        }
        try(FileHistory db=new FileHistory(app)){
            assertTrue(db.received(resolver,"pc-a","1",3));
            assertEquals(1,provider.publishes);assertEquals(1,db.list().size());
            db.ackReceipt("pc-a","1");assertFalse(db.received(resolver,"pc-a","1",3));
            db.stageReceipt("pc-a","2",uri,3);
            provider.unavailable=true;
            assertThrows(IllegalStateException.class,()->db.received(resolver,"pc-a","2",3));
            provider.unavailable=false;
            assertTrue(db.received(resolver,"pc-a","2",3));
            assertEquals(1,provider.publishes);
            provider.missing=true;assertFalse(db.received(resolver,"pc-a","2",3));
        }
    }
}
