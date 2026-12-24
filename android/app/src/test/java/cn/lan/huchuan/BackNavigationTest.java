package cn.lan.huchuan;

import android.net.Uri;
import android.os.Build;
import android.os.Looper;
import java.util.concurrent.TimeUnit;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Verify the same local Back ordering for the legacy key and Android 16 dispatcher.
 * Actual system gesture animation and IME behavior still need an on-device check. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk={29,36},manifest=Config.NONE,application=BackNavigationTest.NoNetworkApp.class)
public class BackNavigationTest {
    public static final class NoNetworkApp extends Transfers {
        @Override void tick(){}
        @Override void discover(){}
    }
    private NoNetworkApp app;
    private long incoming;
    @Before public void setup(){
        app=(NoNetworkApp)RuntimeEnvironment.getApplication();app.paused=true;
        app.getSharedPreferences("settings",0).edit().putBoolean("background",false).apply();
        incoming=app.database.add(Uri.parse("content://media/external/downloads/42"),
                "sample.txt",21,System.currentTimeMillis(),false);
        assertTrue(incoming>0);
        app.records=app.database.recent(8);
    }
    @After public void cleanup()throws Exception{
        app.worker.shutdownNow();app.downloads.shutdownNow();app.outgoing.lane.shutdownNow();
        app.media.shutdown();
        assertTrue(app.media.awaitTermination(5,TimeUnit.SECONDS));
        app.database.close();
    }
    private void settle()throws Exception{
        for(int i=0;i<3;i++){
            app.media.submit(()->{}).get(5,TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
        }
    }
    private boolean localBack(MainActivity ui){
        return ui.getOnBackPressedDispatcher().hasEnabledCallbacks();
    }
    @SuppressWarnings("deprecation") // Exercise the actual pre-33 Activity compatibility bridge.
    private void back(MainActivity ui){
        if(Build.VERSION.SDK_INT<33)ui.onBackPressed();
        else ui.getOnBackPressedDispatcher().onBackPressed();
    }
    @Test public void homeSelectionConsumesOneBackThenLeavesTheSystemInCharge()throws Exception{
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();settle();ui.render();
            assertFalse(localBack(ui));
            assertTrue(ui.homeSelection.manage.isEnabled());
            assertTrue(ui.homeSelection.manage.performClick());
            assertTrue(ui.homeSelection.active());
            assertTrue(localBack(ui));
            back(ui);
            assertFalse(ui.homeSelection.active());
            assertFalse(localBack(ui));
            assertFalse(ui.isFinishing());
        }
    }
    @Test public void historySelectionHasPriorityOverBatchReturnAndRestoresFilter()throws Exception{
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();settle();ui.render();
            ui.navigate(1);ui.history.query.setText("sample");settle();
            assertFalse(localBack(ui));
            ui.history.showReceived(new long[]{incoming});settle();
            assertTrue(ui.history.receivedScoped());
            assertTrue(localBack(ui));
            assertTrue(ui.history.selection.manage.isEnabled());
            assertTrue(ui.history.selection.manage.performClick());
            assertTrue(localBack(ui));
            back(ui);
            assertFalse(ui.history.selection.active());
            assertTrue(ui.history.receivedScoped());
            assertTrue(localBack(ui));
            back(ui);settle();
            assertFalse(ui.history.receivedScoped());
            assertEquals("sample",ui.history.query.getText().toString());
            assertFalse(localBack(ui));
            assertFalse(ui.isFinishing());
        }
    }
    @Test public void hiddenBatchCannotInterceptBackAndRecreatedVisibleBatchCan()throws Exception{
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();settle();ui.render();
            ui.navigate(1);ui.history.showReceived(new long[]{incoming});settle();
            assertTrue(localBack(ui));
            ui.navigate(2);
            assertFalse(localBack(ui));
            ui.navigate(1);
            assertTrue(localBack(ui));
            ctl.recreate();ui=ctl.get();settle();
            assertEquals(1,ui.page);
            assertTrue(ui.history.receivedScoped());
            assertTrue(localBack(ui));
            back(ui);settle();
            assertFalse(localBack(ui));
        }
    }
}
