package cn.lan.huchuan;

import android.app.Service;
import android.content.Intent;
import android.os.Looper;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeUnit;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Test the Android lifecycle and poll decisions, not OEM process or Wi-Fi survival. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE,application=BackgroundSessionTest.TestApp.class)
public class BackgroundSessionTest {
    private static final String PEER="paired-desktop", HOST="http://192.168.1.8:52879";

    public static final class TestApp extends Transfers {
        final SecretKey key=new SecretKeySpec(new byte[32],"HmacSHA256");
        int attempts,lists;
        boolean forgot,offline;
        @Override void tick(){} // Drive the production tick explicitly instead of waiting on a timer.
        void step(){super.tick();}
        @Override SecretKey rememberedKey(){return forgot?null:key;}
        @Override void forgetKey(){forgot=true;}
        @Override boolean restore(String host,SecretKey credential){
            assertEquals(HOST,host);
            assertSame(key,credential);
            attempts++;
            try {
                Lan next=new Lan(host,url->{throw new IOException("No external network in tests");});
                next.peer=prefs.getString("peer","");
                session=next;
                return true;
            }catch(IOException e){throw new AssertionError(e);}
        }
        @Override String callControl(Lan target,String path,byte[] body) throws IOException {
            assertEquals(PEER,target.peer);
            if(offline)throw new SocketTimeoutException();
            if(path.startsWith("files")){
                lists++;
                return "{\"computer\":\"PC\",\"files\":[]}";
            }
            if(path.startsWith("text?"))return null;
            throw new AssertionError(path);
        }
    }

    private TestApp app;
    private LiveService service;
    @Before public void setup(){
        app=(TestApp)RuntimeEnvironment.getApplication();
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
        app.getSharedPreferences("settings",0).edit().putBoolean("background",true).commit();
        app.prefs.edit().putString("peer",PEER).putString("last",HOST).commit();
        app.remembered=true;app.paused=false;
    }
    @After public void cleanup() throws Exception {
        destroyService();
        app.worker.shutdownNow();app.downloads.shutdownNow();app.outgoing.lane.shutdownNow();
        app.media.shutdown();
        assertTrue(app.media.awaitTermination(5,TimeUnit.SECONDS));
        app.database.close();
    }
    private void destroyService(){
        if(service!=null){service.onDestroy();service=null;}
    }
    private int start(Intent intent){
        service=Robolectric.buildService(LiveService.class).create().get();
        return service.onStartCommand(intent,0,1);
    }
    private void waitForWorker() throws Exception {
        app.worker.submit(()->{}).get(5,TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
    }
    private void step() throws Exception {
        app.worker.submit(app::step).get(5,TimeUnit.SECONDS);
        waitForWorker();
    }
    private void active() throws Exception {
        assertEquals(Service.START_STICKY,start(new Intent(app,LiveService.class)));
        assertSame(service,app.live);
        assertEquals(PEER,app.prefs.getString("livePeer",""));
        step();step();
        assertNotNull(app.session);
        assertEquals(PEER,app.session.peer);
        assertTrue(app.lists>0);
    }
    private void cannotResume() throws Exception {
        int lists=app.lists,attempts=app.attempts;
        assertTrue(app.prefs.getString("livePeer","").isEmpty());
        step();
        destroyService();
        assertEquals(Service.START_NOT_STICKY,start(null));
        step();
        assertNull(app.live);
        assertEquals(lists,app.lists);
        assertEquals(attempts,app.attempts);
    }

    @Test public void rememberedButOfflineCanWaitAndRecoverWithoutAVisibleScreen() throws Exception {
        step();
        assertEquals(0,app.attempts);
        assertNull(app.session);
        active();
        Lan original=app.session;
        app.offline=true;
        step();step();step();
        assertTrue(original.control.stopped());
        assertSame(service,app.live);
        app.offline=false;
        int before=app.lists;
        step();step();
        assertNull(app.screen);
        assertNotNull(app.session);
        assertNotSame(original,app.session);
        assertEquals(PEER,app.session.peer);
        assertTrue(app.lists>before);
    }

    @Test public void activityCanStopAndBeDestroyedWithoutStoppingTheService() throws Exception {
        assertTrue(app.restore(HOST,app.key));
        var activity=Robolectric.buildActivity(MainActivity.class).setup();
        waitForWorker();
        Intent requested=shadowOf(app).getNextStartedService();
        assertNotNull(requested);
        assertEquals(LiveService.class.getName(),requested.getComponent().getClassName());
        assertEquals(Service.START_STICKY,start(requested));
        Lan paired=app.session;
        activity.pause().stop().destroy();
        assertNull(app.screen);
        int before=app.lists;
        step();
        assertSame(service,app.live);
        assertSame(paired,app.session);
        assertTrue(app.lists>before);
    }

    @Test public void stickyRestartIsBoundToThePreviouslyActivePeer() throws Exception {
        active();
        destroyService();
        assertEquals(Service.START_STICKY,start(null));
        assertSame(service,app.live);
        destroyService();
        app.prefs.edit().putString("peer","different-desktop").commit();
        assertEquals(Service.START_NOT_STICKY,start(null));
        assertNull(app.live);
    }

    @Test public void notificationStopRevokesBackgroundEvenBeforeServiceDestruction() throws Exception {
        active();
        service.onStartCommand(new Intent(app,LiveService.class).setAction("stop"),0,2);
        assertFalse(app.backgroundEnabled());
        cannotResume();
    }
    @Test public void turningOffBackgroundDoesNotRestartOnLateTicks() throws Exception {
        active();
        app.setBackground(false);
        cannotResume();
    }
    @Test public void explicitLeavePausesReconnectAndClearsRestartPermission() throws Exception {
        active();
        app.leave();waitForWorker();
        assertTrue(app.paused);
        assertTrue(app.prefs.getBoolean("paused",false));
        assertNull(app.session);
        cannotResume();
    }
    @Test public void forgettingRevokesTrustAndBackgroundRestart() throws Exception {
        active();
        app.forget();waitForWorker();
        assertTrue(app.forgot);
        assertFalse(app.remembered);
        assertNull(app.session);
        assertFalse(app.prefs.contains("peer"));
        cannotResume();
    }
    private void expectDiagnostic(String reason){
        String shown=app.backgroundDiagnostic();
        assertTrue("Expected "+reason+" in: "+shown,shown.contains(reason));
        assertFalse(shown.contains(PEER));
        assertFalse(shown.contains("192.168.1.8"));
    }

    @Test public void lastStartFailureIsStillVisibleWhenReturningToSettings() throws Exception {
        assertEquals("",app.backgroundDiagnostic());
        app.liveFailed();
        expectDiagnostic("启动失败");
        // Returning to the app clears the current failure so a retry is possible.
        // The last diagnostic must remain readable independently of the live state.
        app.foreground();waitForWorker();
        assertFalse(app.backgroundStatus().contains("启动失败"));
        expectDiagnostic("启动失败");
    }

    @Test public void lastDiagnosticAppearsInSettingsAndDisappearsOnForget() throws Exception {
        app.liveFailed();
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();
            waitForWorker();
            ui.tabs[2].performClick();
            String diagnostic=app.backgroundDiagnostic();
            assertTrue(diagnostic.contains("启动失败"));
            java.util.ArrayList<android.view.View> matches=new java.util.ArrayList<>();
            ui.settings.findViewsWithText(matches,diagnostic,android.view.View.FIND_VIEWS_WITH_TEXT);
            assertEquals(1,matches.size());
            android.widget.TextView line=(android.widget.TextView)matches.get(0);
            assertTrue(line.isShown());
            assertTrue(line.isTextSelectable());
            app.forget();waitForWorker();
            assertFalse(line.isShown());
            assertEquals("",line.getText().toString());
        }
    }

    @Test public void timeoutReasonSurvivesLateDestroyAndSwitchOff() throws Exception {
        active();
        service.onTimeout(1,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        destroyService();
        app.setBackground(false);
        assertNull(app.live);
        expectDiagnostic("系统时限");
    }

    @Test public void unexpectedServiceEndIsNotReportedAsAUserStop() throws Exception {
        active();
        destroyService();
        expectDiagnostic("服务已停止");
        assertTrue(app.backgroundEnabled());
    }

    @Test public void notificationStopIsNotReportedAsAServiceFailure() throws Exception {
        active();
        service.onStartCommand(new Intent(app,LiveService.class).setAction("stop"),0,2);
        destroyService();
        assertFalse(app.backgroundEnabled());
        expectDiagnostic("手动关闭");
    }

    @Test public void backgroundOutageBecomesRecoveredOnlyAfterReconnectingAndIsForgotten() throws Exception {
        active();
        assertEquals("",app.backgroundDiagnostic());
        app.offline=true;
        step();step();
        assertEquals("",app.backgroundDiagnostic());
        step();
        assertNull(app.session);
        assertSame(service,app.live);
        expectDiagnostic("连接中断");
        app.offline=false;
        step();step();
        assertEquals(PEER,app.session.peer);
        expectDiagnostic("已重连");
        app.forget();waitForWorker();
        assertEquals("",app.backgroundDiagnostic());
    }

    @Test public void foregroundLossWithoutAServiceIsNotABackgroundIncident() throws Exception {
        assertTrue(app.restore(HOST,app.key));
        app.lost();
        assertNull(app.live);
        assertEquals("",app.backgroundDiagnostic());
    }

    @Test public void restrictionStopsThePendingStartWithoutExposingSystemText() throws Exception {
        app.liveFailed(new android.app.ForegroundServiceStartNotAllowedException("unfiltered system message"));
        assertFalse(app.backgroundStarting());
        assertTrue(app.backgroundStatus().contains("系统限制"));
        expectDiagnostic("系统限制");
        assertFalse(app.backgroundStatus().contains("unfiltered"));
        assertFalse(app.backgroundDiagnostic().contains("unfiltered"));
        cannotResume();
    }

    @Test public void deniedNotificationsNeverOverrideExplicitBackgroundStop() throws Exception {
        shadowOf(app).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
        active();
        assertTrue(app.backgroundEnabled());
        assertFalse(app.alerts.canNotify());
        app.setBackground(false);
        assertFalse(app.backgroundStarting());
        expectDiagnostic("手动关闭");
        cannotResume();
    }

    @Test public void systemTimeoutDoesNotImmediatelyRestartTheService() throws Exception {
        active();
        service.onTimeout(1,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        assertTrue(app.backgroundStatus().contains("时限"));
        cannotResume();
    }
}
