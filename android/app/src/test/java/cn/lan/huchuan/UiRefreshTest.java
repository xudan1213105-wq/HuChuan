package cn.lan.huchuan;

import android.app.Activity;
import android.app.AlertDialog;
import org.robolectric.shadows.ShadowAlertDialog;
import android.content.Intent;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Looper;
import android.view.View;
import java.util.*;
import java.util.concurrent.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Exercise the real Activity at compact widths, without discovery, a camera or a live peer. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w360dp-h720dp-mdpi",manifest=Config.NONE,application=Transfers.class)
public class UiRefreshTest {
    private Transfers app;
    private final CountDownLatch hold=new CountDownLatch(1);

    @Before public void setup(){
        app=(Transfers)RuntimeEnvironment.getApplication();
        app.paused=true;
        app.getSharedPreferences("settings",0).edit().putBoolean("background",false).apply();
        app.worker.execute(()->{try{hold.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});
        RuntimeEnvironment.setFontScale(1.3f);
    }
    @After public void cleanup(){
        app.worker.shutdownNow();hold.countDown();
        RuntimeEnvironment.setFontScale(1f);
    }

    private void layout(MainActivity ui,int widthDp){
        int w=ui.dp(widthDp),h=ui.dp(720);
        ui.root.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));
        ui.root.layout(0,0,w,h);
    }
    private Rect visible(MainActivity ui,View view){
        assertTrue(view.isShown());
        Rect bounds=new Rect();view.getDrawingRect(bounds);
        ui.root.offsetDescendantRectToMyCoords(view,bounds);
        assertTrue("Zero-size "+view,bounds.width()>0 && bounds.height()>0);
        assertTrue("Clipped "+view+" "+bounds,bounds.left>=0 && bounds.top>=0
                && bounds.right<=ui.root.getWidth() && bounds.bottom<=ui.root.getHeight());
        return bounds;
    }
    @Test public void compactHomeKeepsComposerAndNavigationReachable()throws Exception{
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();
            app.media.submit(()->{}).get(5,TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(app.records.isEmpty());
            assertTrue(ui.feed.getChildCount()>0);
            for(int width:new int[]{360,320}){
                layout(ui,width);
                Rect draft=visible(ui,ui.draft);
                assertTrue("No room to type",draft.width()>=ui.dp(84));
                visible(ui,ui.connect);
                for(View tab:ui.tabs)assertTrue(draft.bottom<=visible(ui,tab).top);
            }
            ui.draft.setText("切换页面后仍保留");
            ui.connect.performClick();assertEquals(2,ui.page);
            assertEquals(View.VISIBLE,ui.pair.getVisibility());
            ui.onActivityResult(1,Activity.RESULT_CANCELED,new Intent().putExtra("manual",true));
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(ui.address.hasFocus());
            ui.tabs[0].performClick();
            assertEquals("切换页面后仍保留",ui.draft.getText().toString());
        }
    }
    @Test public void connectionChangesUpdateBothHomeAndDeviceControls()throws Exception{
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();
            app.session=new Lan("192.168.1.8");app.status="已连接 · MY-PC";
            app.latestText="文字";ui.render();layout(ui,360);
            assertTrue(ui.status.getText().toString().contains("MY-PC"));
            assertTrue(ui.device.getText().toString().contains(app.session.base));
            assertEquals(View.GONE,ui.pair.getVisibility());
            assertEquals(View.VISIBLE,ui.tools.getVisibility());
            visible(ui,ui.draft);visible(ui,ui.latest);
            ui.tabs[2].performClick();assertEquals(2,ui.page);
            app.session=null;app.latestText="";app.status="已断开";ui.render();
            assertEquals(View.VISIBLE,ui.pair.getVisibility());
            assertEquals(View.GONE,ui.tools.getVisibility());
            assertEquals(View.GONE,ui.latest.getVisibility());
        }
    }
    @Test public void historyKeepsCombinedFiltersAcrossNavigation()throws Exception{
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();
            app.media.submit(()->{}).get(5,TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
            Uri uri=Uri.parse("content://media/external/downloads/1");
            app.records=Arrays.asList(
                new FileHistory.Entry(1,uri,"测试报告.pdf",25,4,false),
                new FileHistory.Entry(2,uri,"测试截图.png",32,3,false),
                new FileHistory.Entry(3,uri,"测试文档.txt",12,2,true),
                new FileHistory.Entry(4,uri,"无关文档.pdf",6,1,false));
            ui.tabs[1].performClick();
            ui.history.directions[1].performClick();ui.history.filters.performClick();
            ui.history.types[3].performClick();
            AlertDialog filters=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(filters.isShowing());
            filters.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            ui.history.query.setText("测试");
            ui.tabs[0].performClick();ui.tabs[1].performClick();layout(ui,360);
            assertEquals("测试",ui.history.query.getText().toString());
            assertEquals(2,ui.history.adapter.getCount());
            assertEquals("测试报告.pdf",((FileHistory.Entry)ui.history.adapter.getItem(1)).name);
            visible(ui,ui.history.query);visible(ui,ui.history.list);
        }
    }
    @Test public void offlineShareRemainsPendingUntilTheUserCanSend(){
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();ui.tabs[2].performClick();
            Uri file=Uri.parse("content://media/external/downloads/9");
            ui.onNewIntent(new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM,file)
                           .putExtra(Intent.EXTRA_TEXT,"发送说明"));
            assertEquals(0,ui.page);
            // Shared text now requires an explicit draft action, even with an empty composer.
            assertEquals("",ui.draft.getText().toString());
            assertEquals(View.VISIBLE,ui.files.getVisibility());
            layout(ui,360);visible(ui,ui.files);visible(ui,ui.draft);
            ui.files.performClick();assertEquals(Collections.singletonList(file),ui.pending);
        }
    }
}
