package cn.lan.huchuan;

import android.app.AlertDialog;
import android.content.*;
import android.net.Uri;
import android.os.Looper;
import android.widget.*;
import java.io.*;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE,application=Transfers.class)
public class OpenAndReceiveTest {
    Transfers app;
    final java.util.concurrent.CountDownLatch hold=new java.util.concurrent.CountDownLatch(1);
    @After public void cleanup(){
        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(false);
        app.worker.shutdownNow();hold.countDown();
    }
    final Uri uri=Uri.parse("content://media/external/downloads/99");
    @Before public void setup(){
        app=(Transfers)RuntimeEnvironment.getApplication();
        // Robolectric's package-install toggle can outlive the preceding Activity/test.
        shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(false);
        app.paused=true;
        app.worker.execute(()->{try{hold.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});
    }
    MainActivity load(MainActivity ui,String name)throws Exception{
        app.media.submit(()->{}).get(5,TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
        app.records=Collections.singletonList(new FileHistory.Entry(1,uri,name,6,9,false));
        ui.render();
        shadowOf(app.getContentResolver()).registerInputStreamSupplier(uri,()->new ByteArrayInputStream("日志".getBytes(UTF_8)));
        return ui;
    }
    void finishOpen()throws Exception{
        app.opener.submit(()->{}).get(5,TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
    }
    @Test public void homeOpensLogAfterPauseAndResume()throws Exception{
        // Use the real activity lifecycle but disable LAN discovery via paused.
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=load(ctl.get(),"诊断.LOG");
            assertTrue(ui.feed.getChildAt(0).performClick());
            ctl.pause();finishOpen();ctl.resume();
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(dialog.isShowing());
            ScrollView scroll=(ScrollView)shadowOf(dialog).getView();
            assertEquals("日志",((TextView)scroll.getChildAt(0)).getText().toString());
            dialog.dismiss();
        }
    }
    @Test public void historyRequestsReadOnlyViewWithUri()throws Exception{
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=load(ctl.get(),"报告.PDF");ui.navigate(1);
            HistoryPage history=ui.history;
            assertTrue(history.list.performItemClick(history.adapter.getView(1,null,history.list),1,1));
            history.checkAgain();finishOpen();
            Intent view=shadowOf(ui).getNextStartedActivity();
            assertEquals(Intent.ACTION_VIEW,view.getAction());assertEquals(uri,view.getData());
            assertEquals("application/pdf",view.getType());assertEquals(uri,view.getClipData().getItemAt(0).getUri());
            assertNotEquals(0,view.getFlags()&Intent.FLAG_GRANT_READ_URI_PERMISSION);
            assertEquals(0,view.getFlags()&Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        }
    }
    @Test public void bottomOpenButtonUsesTheCheckedFile()throws Exception{
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=load(ctl.get(),"报告.PDF");
            assertTrue(ui.feed.getChildAt(0).performLongClick());
            assertNull(shadowOf(ui).getNextStartedActivity());
            ui.homeSelection.open.performClick();finishOpen();
            Intent view=shadowOf(ui).getNextStartedActivity();
            assertEquals(Intent.ACTION_VIEW,view.getAction());
            assertEquals(uri,view.getData());
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    view.getFlags()&(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        }
    }
    @Test public void failedReadShowsReason()throws Exception{
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=load(ctl.get(),"日志.txt");
            shadowOf(app.getContentResolver()).registerInputStreamSupplier(uri,()->{throw new SecurityException();});
            ui.feed.getChildAt(0).performClick();finishOpen();
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(shadowOf(dialog).getMessage().toString().contains("权限"));
            assertNull(shadowOf(ui).getNextStartedActivity());dialog.dismiss();
        }
    }
    @Test public void apkRequiresUserActionAndLongLogsAreBounded()throws Exception{
        assertEquals(Received.APK,new Received(uri,"互传.APK").view(app.getContentResolver()).getType());
        String preview=FileOpener.readPreview(new ByteArrayInputStream("a".repeat(100000).getBytes(UTF_8)));
        assertTrue(preview.contains("仅预览"));assertTrue(preview.length()<33000);
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=load(ctl.get(),"互传.APK");
            assertNull(shadowOf(ui).getNextStartedActivity());
            ui.feed.getChildAt(0).performClick();finishOpen();
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            assertEquals("去设置",dialog.getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
            assertNull(shadowOf(ui).getNextStartedActivity());dialog.dismiss();
        }
    }
    private Button scanButton(ScanActivity ui,String text){
        java.util.ArrayList<android.view.View> found=new java.util.ArrayList<>();
        ui.getWindow().getDecorView().findViewsWithText(found,text,android.view.View.FIND_VIEWS_WITH_TEXT);
        for(android.view.View view:found)
            if(view instanceof Button button && button.isShown() && text.contentEquals(button.getText()))return button;
        throw new AssertionError("No visible scanner button: "+text);
    }

    @Test public void cameraDialogDismissalStillAllowsRetryOrManualPairing(){
        shadowOf(app).denyPermissions(android.Manifest.permission.CAMERA);
        try(var ctl=Robolectric.buildActivity(ScanActivity.class).setup()){
            ScanActivity ui=ctl.get();
            assertNull(shadowOf(ui).getLastRequestedPermission());
            scanButton(ui,"允许使用相机").performClick();
            assertNotNull(shadowOf(ui).getLastRequestedPermission());
            ui.onRequestPermissionsResult(10,new String[0],new int[0]);
            assertTrue(scanButton(ui,"允许使用相机").isEnabled());
            scanButton(ui,"手动连接").performClick();
            assertTrue(ui.isFinishing());
            assertEquals(android.app.Activity.RESULT_CANCELED,shadowOf(ui).getResultCode());
            assertTrue(shadowOf(ui).getResultIntent().getBooleanExtra("manual",false));
        }
    }

    @Test public void cameraDenialWithoutRationaleOffersSettingsButDoesNotLaunchItAutomatically(){
        String camera=android.Manifest.permission.CAMERA;
        shadowOf(app).denyPermissions(camera);
        shadowOf(app.getPackageManager()).setShouldShowRequestPermissionRationale(camera,false);
        try(var ctl=Robolectric.buildActivity(ScanActivity.class).setup()){
            ScanActivity ui=ctl.get();
            scanButton(ui,"允许使用相机").performClick();
            // The permission controller itself is a launched Activity, not an app-settings redirect.
            Intent prompt=shadowOf(ui).getNextStartedActivity();
            assertNotNull(prompt);
            assertEquals("android.content.pm.action.REQUEST_PERMISSIONS",prompt.getAction());
            ui.onRequestPermissionsResult(10,new String[]{camera},new int[]{android.content.pm.PackageManager.PERMISSION_DENIED});
            assertTrue(scanButton(ui,"手动连接").isEnabled());
            assertNull(shadowOf(ui).getNextStartedActivity());
            scanButton(ui,"打开应用设置").performClick();
            Intent details=shadowOf(ui).getNextStartedActivity();
            assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,details.getAction());
            assertEquals("package:"+ui.getPackageName(),details.getDataString());
        }
    }

    private void requestInstallSettings(MainActivity ui)throws Exception{
        shadowOf(ui.getPackageManager()).setCanRequestPackageInstalls(false);
        load(ui,"示例.APK").feed.getChildAt(0).performClick();finishOpen();
        AlertDialog question=ShadowAlertDialog.getLatestAlertDialog();
        assertEquals("去设置",question.getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
        assertNull(shadowOf(ui).getNextStartedActivity());
        question.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        Intent settings=shadowOf(ui).getNextStartedActivity();
        assertEquals(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,settings.getAction());
        assertEquals("package:"+ui.getPackageName(),settings.getDataString());
    }

    @Test public void successResultWithoutInstallPermissionNeverOpensTheApk()throws Exception{
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();
            requestInstallSettings(ui);
            ui.onActivityResult(FileOpener.INSTALL_PERMISSION,android.app.Activity.RESULT_OK,null);
            assertNull(shadowOf(ui).getNextStartedActivity());
            assertFalse(ShadowAlertDialog.getLatestAlertDialog().isShowing());
            // A stale callback must not reuse the cancelled file.
            shadowOf(ui.getPackageManager()).setCanRequestPackageInstalls(true);
            ui.onActivityResult(FileOpener.INSTALL_PERMISSION,android.app.Activity.RESULT_OK,null);
            assertNull(shadowOf(ui).getNextStartedActivity());
            assertFalse(ShadowAlertDialog.getLatestAlertDialog().isShowing());
        }
    }

    @Test public void installPermissionReturnStillNeedsAnExplicitUserChoice()throws Exception{
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();
            requestInstallSettings(ui);
            shadowOf(ui.getPackageManager()).setCanRequestPackageInstalls(true);
            ui.onActivityResult(FileOpener.INSTALL_PERMISSION,android.app.Activity.RESULT_OK,null);
            AlertDialog confirm=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(confirm.isShowing());
            assertEquals("继续打开",confirm.getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
            assertNull(shadowOf(ui).getNextStartedActivity());
            confirm.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertNull(shadowOf(ui).getNextStartedActivity());
        }
    }

    @Test public void alternateReaderOnlyReceivesReadAccessToTheOriginalDocument(){
        Intent pdf=new Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/pdf");
        Intent alternate=FileOpener.alternateViewer(pdf);
        assertEquals(Intent.ACTION_VIEW,alternate.getAction());
        assertEquals("*/*",alternate.getType());
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION,alternate.getFlags());
        assertEquals(uri,alternate.getData());
        assertEquals(1,alternate.getClipData().getItemCount());
        assertEquals(uri,alternate.getClipData().getItemAt(0).getUri());
        assertNull(FileOpener.alternateViewer(alternate));
        assertNull(FileOpener.alternateViewer(new Intent(Intent.ACTION_VIEW).setDataAndType(uri,Received.APK)));
        assertNull(FileOpener.alternateViewer(new Intent(Intent.ACTION_VIEW).setData(uri)));
        assertNull(FileOpener.alternateViewer(new Intent(Intent.ACTION_VIEW)
            .setDataAndType(Uri.parse("file:///example.pdf"),"application/pdf")));
        assertNull(FileOpener.alternateViewer(Intent.createChooser(pdf,"选择")));
    }

    @Test public void automaticStartOnceAndRememberOptOut()throws Exception{
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();assertTrue(app.backgroundEnabled());
            assertNull(shadowOf(ui).getNextStartedService());
            app.session=new Lan("192.168.1.9");ui.render();
            // setup() simulates an explicit pause. A stale session must not override it.
            assertNull(shadowOf(ui).getNextStartedService());
            app.paused=false;ui.render();ui.render();
            Intent requested=shadowOf(ui).getNextStartedService();
            assertNotNull(requested);
            assertEquals(LiveService.class.getName(),requested.getComponent().getClassName());
            assertNull(shadowOf(ui).getNextStartedService());
            var running=Robolectric.buildService(LiveService.class).create();
            running.get().onStartCommand(requested,0,1);
            assertSame(running.get(),app.live);
            ui.background.performClick();assertFalse(app.backgroundEnabled());
            assertTrue(shadowOf(running.get()).isStoppedBySelf());
            assertNull(app.live);
            running.destroy();
        }
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();assertFalse(app.backgroundEnabled());
            assertNull(shadowOf(ui).getNextStartedService());
            ui.background.performClick();assertNotNull(shadowOf(ui).getNextStartedService());
        }
    }
    @Test public void notificationStopDoesNotRestart()throws Exception{
        app.paused=false;
        app.session=new Lan("192.168.1.9");
        var ctl=Robolectric.buildService(LiveService.class).create();
        LiveService service=ctl.get();
        service.onStartCommand(new Intent(),0,1);assertSame(service,app.live);
        service.onStartCommand(new Intent().setAction("stop"),0,2);
        assertTrue(shadowOf(service).isStoppedBySelf());
        assertEquals(android.app.Service.START_NOT_STICKY,service.onStartCommand(new Intent(),0,3));
        ctl.destroy();
        assertFalse(app.backgroundEnabled());assertNull(app.live);
    }
}


