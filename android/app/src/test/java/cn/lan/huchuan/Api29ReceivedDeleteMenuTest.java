package cn.lan.huchuan;

import android.app.AlertDialog;
import android.content.*;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Build;
import android.os.Looper;
import android.widget.ListView;
import java.util.*;
import java.util.concurrent.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Real history menu/confirmation on the minimum supported Android API, with fake downloads. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=29,manifest=Config.NONE,application=Transfers.class)
public class Api29ReceivedDeleteMenuTest {
    private final CountDownLatch hold=new CountDownLatch(1);
    private Transfers app;
    private final Uri selected=Uri.parse("content://media/external/downloads/41");
    private final Uri untouched=Uri.parse("content://media/external/downloads/42");
    private final Set<Uri> deleted=new HashSet<>();

    @Before public void setup(){
        app=(Transfers)RuntimeEnvironment.getApplication();app.paused=true;
        app.getSharedPreferences("settings",0).edit().putBoolean("background",false).apply();
        app.worker.execute(()->{try{hold.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});
        ContentProvider provider=new ContentProvider(){
            @Override public boolean onCreate(){return true;}
            @Override public Cursor query(Uri u,String[] columns,String where,String[] args,String order){
                MatrixCursor cursor=new MatrixCursor(columns);
                if(!selected.equals(u) || deleted.contains(u))return cursor;
                Object[] values=new Object[columns.length];
                for(int i=0;i<columns.length;i++){
                    switch(columns[i]){
                        case "relative_path":values[i]=Received.DIRECTORY;break;
                        case "_display_name":values[i]="supplied.txt";break;
                        case "is_pending":values[i]=0;break;
                        case "_size":values[i]=21;break;
                        default:throw new AssertionError(columns[i]);
                    }
                }
                cursor.addRow(values);return cursor;
            }
            @Override public int delete(Uri u,String where,String[] args){
                assertEquals(selected,u);
                assertArrayEquals(new String[]{Received.DIRECTORY,"supplied.txt","21"},args);
                return deleted.add(u)?1:0;
            }
            @Override public Uri insert(Uri u,ContentValues v){throw new AssertionError();}
            @Override public int update(Uri u,ContentValues v,String where,String[] args){throw new AssertionError();}
            @Override public String getType(Uri u){return "text/plain";}
        };
        ProviderInfo info=new ProviderInfo();info.authority="media";provider.attachInfo(app,info);
        ShadowContentResolver.registerProviderInternal(info.authority,provider);
    }

    @After public void cleanup(){
        app.worker.shutdownNow();app.outgoing.lane.shutdownNow();hold.countDown();
    }

    private void settle()throws Exception{
        app.media.submit(()->{}).get(5,TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
    }

    private AlertDialog deletionDialog(MainActivity ui,FileHistory.Entry file){
        ui.history.options(file);
        ListView list=ShadowAlertDialog.getLatestAlertDialog().getListView();
        for(int n=0;n<list.getAdapter().getCount();n++){
            if("删除文件".equals(list.getAdapter().getItem(n).toString())){
                assertTrue(list.performItemClick(list.getAdapter().getView(n,null,list),n,
                        list.getAdapter().getItemId(n)));
                AlertDialog confirm=ShadowAlertDialog.getLatestAlertDialog();
                assertTrue(confirm.isShowing());
                assertNotNull(confirm.getButton(AlertDialog.BUTTON_POSITIVE));
                return confirm;
            }
        }
        throw new AssertionError("Single received-file delete action missing");
    }

    @Test public void singleReceivedDeleteOnMinimumSdkConfirmsAndLeavesOtherFile()throws Exception{
        assertEquals(29,Build.VERSION.SDK_INT);
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();settle();
            long id=app.database.add(selected,"supplied.txt",21,1,false);
            long otherId=app.database.add(untouched,"untouched.txt",10,2,false);
            assertTrue(id>0 && otherId>0);
            FileHistory.Entry entry=new FileHistory.Entry(id,selected,"supplied.txt",21,1,false);
            FileHistory.Entry other=new FileHistory.Entry(otherId,untouched,"untouched.txt",10,2,false);
            ui.navigate(1);settle();

            deletionDialog(ui,entry).getButton(AlertDialog.BUTTON_NEGATIVE).performClick();settle();
            assertTrue(deleted.isEmpty());
            assertTrue(app.database.containsReceived(entry));

            deletionDialog(ui,entry).getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();settle();
            assertEquals(Collections.singleton(selected),deleted);
            assertFalse(app.database.containsReceived(entry));
            assertTrue(app.database.containsReceived(other));
        }
    }
}
