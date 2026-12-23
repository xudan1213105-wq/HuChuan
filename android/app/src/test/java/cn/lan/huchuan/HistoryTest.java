package cn.lan.huchuan;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import android.content.Context;
import android.net.Uri;
import java.time.LocalDate;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE,application=Transfers.class)
public class HistoryTest {
    @Test public void restartFilterAndRemove(){
        Context ctx=RuntimeEnvironment.getApplication();FileHistory db=new FileHistory(ctx);
        Uri file=Uri.parse("content://media/external/downloads/42");
        db.add(file,"示例.PDF",55,1,false);db.add(file,"示例.PDF",55,1,false);
        db.add(file,"示例.PDF",55,2,true);db.add(file,"示例.PDF",55,3,true);db.close();
        db=new FileHistory(ctx);assertEquals(3,db.list().size());
        FileHistory.Entry first=db.list().get(0);assertEquals(3L,first.time);
        assertTrue(first.matches(2,3,"例.pd"));assertFalse(first.matches(1,0,""));assertFalse(first.matches(0,4,""));
        db.remove(first.id);assertEquals(2,db.list().size());db.close();
    }
    @Test public void groupsAndSizes(){
        LocalDate today=LocalDate.of(2026,1,1);assertEquals("昨天",FileHistory.day(today.minusDays(1),today));
        assertEquals("今天",FileHistory.day(today,today));assertEquals(5,FileHistory.type("互传.APK"));
        assertEquals(4,FileHistory.type("archive.tar.gz"));assertEquals("0 B",FileHistory.size(0));
    }
    @Test public void importOnceBeyondOldLimit(){
        Context ctx=RuntimeEnvironment.getApplication();FileHistory db=new FileHistory(ctx);
        android.database.MatrixCursor rows=new android.database.MatrixCursor(new String[]{"_id","_display_name","_size","date_added"});
        for(int i=0;i<46;i++)rows.addRow(new Object[]{i+1,"文件"+i+".zip",99,1000+i});
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("media",new android.content.ContentProvider(){
            public boolean onCreate(){return true;}
            public android.database.Cursor query(Uri u,String[] p,String s,String[] args,String o){return rows;}
            public Uri insert(Uri u,android.content.ContentValues v){throw new UnsupportedOperationException();}
            public int update(Uri u,android.content.ContentValues v,String s,String[] args){throw new UnsupportedOperationException();}
            public int delete(Uri u,String s,String[] args){throw new AssertionError("Unexpected local deletion");}
            public String getType(Uri u){return null;}
        });
        db.importExisting(ctx.getContentResolver());assertEquals(46,db.list().size());
        db.remove(db.list().get(0).id);db.close();db=new FileHistory(ctx);
        db.importExisting(ctx.getContentResolver());assertEquals(45,db.list().size());db.close();
    }
    @Test public void navigateAndSearch(){
        Transfers app=(Transfers)RuntimeEnvironment.getApplication();app.paused=true;
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();
            assertEquals(0,ui.page);ui.draft.setText("日志草稿");
            Uri uri=Uri.parse("content://media/external/downloads/123");
            app.records=java.util.Arrays.asList(new FileHistory.Entry(1,uri,"示例.txt",50,5,true),new FileHistory.Entry(2,uri,"报告.pdf",99,3,false));
            ui.tabs[1].performClick();assertEquals(1,ui.page);assertEquals(3,ui.history.adapter.getCount());
            ui.history.directions[1].performClick();assertEquals(2,ui.history.adapter.getCount());
            ui.history.query.setText("示例");assertEquals(0,ui.history.adapter.getCount());
            ui.history.directions[0].performClick();assertEquals(2,ui.history.adapter.getCount());
            assertNotNull(ui.history.adapter.getView(1,null,ui.history.list));
            ui.tabs[2].performClick();assertEquals(2,ui.page);ui.tabs[0].performClick();
            assertEquals("日志草稿",ui.draft.getText().toString());
        }
    }
}
