package cn.lan.huchuan;

import android.app.*;
import android.content.*;
import android.content.pm.ProviderInfo;
import android.database.*;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.view.View;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE,application=ReceiveAlertsTest.TestApp.class)
public class ReceiveAlertsTest {
    private static final String PERMISSION=android.Manifest.permission.POST_NOTIFICATIONS;
    private static final String ID="0123456789abcdef0123456789abcdef";
    public static final class TestApp extends Transfers {
        int acks;
        @Override void tick(){}
        @Override void discover(){}
        @Override String callControl(Lan target,String path,byte[] body) throws IOException {
            if(path.equals("files"))return "{\"computer\":\"PC\",\"version\":\"v1\",\"files\":["+
                "{\"id\":\""+ID+"\",\"name\":\"notes.txt\",\"size\":3}]}";
            if(path.equals("files?known=v1") || path.startsWith("text?"))return null;
            if(path.equals("saved/"+ID)){
                if(++acks==1)throw new Lan.Status(503);
                return null;
            }
            throw new AssertionError(path);
        }
    }

    private TestApp app;
    private NotificationManager manager;
    @Before public void setup(){
        app=(TestApp)RuntimeEnvironment.getApplication();
        manager=app.getSystemService(NotificationManager.class);
        shadowOf(app).grantPermissions(PERMISSION);
        shadowOf(manager).setNotificationsEnabled(true);
    }
    @After public void cleanup() throws Exception {
        manager.cancelAll();
        app.worker.shutdownNow();app.downloads.shutdownNow();app.outgoing.lane.shutdownNow();
        app.media.shutdown();
        assertTrue(app.media.awaitTermination(5,TimeUnit.SECONDS));
        app.database.close();
    }
    private void settle() throws Exception {
        for(int i=0;i<3;i++){
            app.media.submit(()->{}).get(5,TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
        }
    }
    private void flushAlerts() throws Exception {
        settle();
        shadowOf(Looper.getMainLooper()).idleFor(2,TimeUnit.SECONDS);
        settle();
    }
    private Notification notification(){return shadowOf(manager).getNotification(42);}
    private Intent openIntent(){
        Notification n=notification();
        assertNotNull(n);
        assertEquals(ReceiveAlerts.CHANNEL,n.getChannelId());
        assertNotNull(n.contentIntent);
        Intent intent=new Intent(shadowOf(n.contentIntent).getSavedIntent());
        assertEquals(MainActivity.class.getName(),intent.getComponent().getClassName());
        assertTrue(ReceiveAlerts.isOpen(intent));
        assertNull(intent.getData());
        return intent;
    }
    private long published(int index){
        Uri uri=Uri.parse("content://media/external/downloads/"+index);
        String key="offer-"+index;
        app.database.stageReceipt("pc",key,uri,3);
        long id=app.database.publishReceipt("pc",key,"notes.txt");
        assertTrue(id>0);
        assertTrue(app.database.publishReceipt("pc",key,"notes.txt")<=0);
        return id;
    }
    private long[] batch() throws Exception {
        app.alerts.setEnabled(true);
        published(1); // Same name but not part of this batch.
        long first=published(2),second=published(3);
        app.alerts.received(first);app.alerts.received(first);app.alerts.received(second);
        flushAlerts();
        return new long[]{first,second};
    }
    private void assertBatchOnly(MainActivity ui,long[] ids) throws Exception {
        settle();
        assertEquals(1,ui.page);
        Set<Long> actual=new HashSet<>();
        for(int i=0;i<ui.history.adapter.getCount();i++){
            Object row=ui.history.adapter.getItem(i);
            if(row instanceof FileHistory.Entry entry){
                assertFalse(entry.sent);
                assertTrue(actual.add(entry.id));
            }
        }
        assertEquals(ids.length,actual.size());
        for(long id:ids)assertTrue(actual.contains(id));
        app.opener.submit(()->{}).get(5,TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
        assertNull(shadowOf(ui).getNextStartedActivity());
        AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
        assertFalse(dialog!=null && dialog.isShowing());
    }

    @Test public void batchIsBoundToIncomingRowsAcrossPagesAndDeletion(){
        long old=published(1),newer=published(2);
        long sent=app.database.add(Uri.parse("content://media/external/downloads/2"),
                "notes.txt",3,System.currentTimeMillis(),true);
        long[] ids={old,newer,sent};
        List<FileHistory.Entry> first=app.database.receivedPage(ids,null,1);
        assertEquals(1,first.size());
        assertEquals(newer,first.get(0).id);
        List<FileHistory.Entry> second=app.database.receivedPage(ids,first.get(0),10);
        assertEquals(1,second.size());
        assertEquals(old,second.get(0).id);
        app.database.remove(newer);
        app.database.remove(old);
        published(3);
        assertTrue(app.database.receivedPage(ids,null,10).isEmpty());
    }

    @Test public void newRowsOnlyAggregateIntoOneNotificationAndOneConsumableBatch() throws Exception {
        long[] ids=batch();
        assertEquals(1,shadowOf(manager).getAllNotifications().size());
        Intent intent=openIntent();
        assertArrayEquals(ids,app.alerts.consume(intent));
        assertEquals(0,app.alerts.consume(intent).length);
        manager.cancelAll();
        app.alerts.received(ids[0]);
        flushAlerts();
        assertNull(notification());
    }
    @Test public void notificationColdLaunchShowsOnlyItsRowsWithoutOpeningAFile() throws Exception {
        long[] ids=batch();
        try(var activity=Robolectric.buildActivity(MainActivity.class,openIntent()).setup()){
            assertBatchOnly(activity.get(),ids);
        }
    }
    @Test public void notificationHotLaunchDoesNotOpenAFileOrClearTheDraft() throws Exception {
        long[] ids=batch();
        Intent intent=openIntent();
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();
            ui.draft.setText("尚未发出");
            ui.onNewIntent(intent);
            assertBatchOnly(ui,ids);
            assertEquals("尚未发出",ui.draft.getText().toString());
        }
    }
    @Test public void foregroundHintNeedsAnExplicitTapBeforeChangingPages() throws Exception {
        app.alerts.setEnabled(true);
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();
            long id=published(1);
            app.alerts.received(id);flushAlerts();
            assertNull(notification());
            assertEquals(0,ui.page);
            assertEquals(View.VISIBLE,ui.receivedBanner.getVisibility());
            ui.receivedBanner.performClick();
            assertBatchOnly(ui,new long[]{id});
        }
    }

    @Test public void reminderIsOptInEvenWithPermissionAndIndependentOfBackground() throws Exception {
        assertFalse(app.alerts.enabled());
        app.alerts.received(published(1));flushAlerts();
        assertNull(notification());
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();
            ui.navigate(2);
            boolean background=app.backgroundEnabled();
            ui.connectionSettings.completionAlerts.performClick();
            assertTrue(app.alerts.enabled());
            assertTrue(app.alerts.canNotify());
            ui.connectionSettings.completionAlerts.performClick();
            assertFalse(app.alerts.enabled());
            assertEquals(background,app.backgroundEnabled());
        }
    }
    @Test public void decliningPermissionExplanationDoesNotChangeThePreference() throws Exception {
        shadowOf(app).denyPermissions(PERMISSION);
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();ui.navigate(2);
            ui.connectionSettings.completionAlerts.performClick();
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(dialog);assertTrue(dialog.isShowing());
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            settle();
            assertFalse(app.alerts.enabled());
            assertFalse(ui.connectionSettings.completionAlerts.isChecked());
            assertFalse(ui.getPreferences(0).getBoolean("notificationAsked",false));
            ui.getPreferences(0).edit().putBoolean("notificationAsked",true).commit();
            ui.connectionSettings.completionAlerts.performClick();
            assertTrue(app.alerts.enabled());
            assertFalse(app.alerts.canNotify());
            assertFalse(dialog.isShowing());
        }
    }

    // These checks observe Android notifications and activity hand-off, never OEM banner rendering.
    private Notification testNotice(){return shadowOf(manager).getNotification(43);}
    private void seconds(int n){shadowOf(Looper.getMainLooper()).idleFor(n,TimeUnit.SECONDS);}
    private void channel(int importance){
        manager.createNotificationChannel(new NotificationChannel(ReceiveAlerts.CHANNEL,"收件完成提醒",importance));
    }

    @Test public void alreadyDeniedNotificationPermissionOffersSettingsWithoutPromptingAgain() throws Exception {
        shadowOf(app).denyPermissions(PERMISSION);
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();
            ui.getPreferences(0).edit().putBoolean("notificationAsked",true).commit();
            ui.navigate(2);
            ConnectionSettingsUi section=ui.connectionSettings;
            section.completionAlerts.performClick();settle();
            assertTrue(app.alerts.enabled());
            assertFalse(app.alerts.canNotify());
            assertTrue(section.alertState.getText().toString().contains("通知权限"));
            assertFalse(section.testAlert.isEnabled());
            assertTrue(section.notificationSettings.isShown());
            assertNull(shadowOf(ui).getLastRequestedPermission());
            assertNull(shadowOf(ui).getNextStartedActivity());
            assertNull(testNotice());
        }
    }

    @Test public void testButtonNeedsOptInAndCanBeCancelledWithoutAComputer() throws Exception {
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();ui.navigate(2);settle();
            ConnectionSettingsUi section=ui.connectionSettings;
            assertFalse(section.testAlert.isEnabled());
            assertNull(app.session);
            assertNull(testNotice());
            section.completionAlerts.performClick();settle();
            assertTrue(section.testAlert.isEnabled());
            section.testAlert.performClick();settle();
            assertTrue(app.alerts.testPending());
            assertEquals("取消测试",section.testAlert.getText().toString());
            section.testAlert.performClick();settle();
            assertFalse(app.alerts.testPending());
            seconds(4);assertNull(testNotice());
            assertTrue(app.database.list().isEmpty());
        }
    }

    @Test public void testReminderPreservesAnExistingBatchAndDoesNotCreateAFile() throws Exception {
        long[] ids=batch();
        Intent target=openIntent();
        int before=app.database.list().size();
        app.alerts.startTest();
        assertTrue(app.alerts.testPending());
        seconds(2);assertNull(testNotice());
        app.alerts.startTest(); // Repeated requests should not postpone the original timer.
        seconds(1);settle();
        assertFalse(app.alerts.testPending());
        Notification test=testNotice();
        assertNotNull(test);
        assertEquals(ReceiveAlerts.CHANNEL,test.getChannelId());
        assertTrue(test.extras.getCharSequence(Notification.EXTRA_TITLE).toString().contains("测试"));
        assertNull(test.fullScreenIntent);
        if(test.contentIntent!=null)assertFalse(ReceiveAlerts.isOpen(shadowOf(test.contentIntent).getSavedIntent()));
        assertEquals(before,app.database.list().size());
        assertNotNull(notification());
        assertArrayEquals(ids,app.alerts.consume(target));
    }

    @Test public void removingPermissionOrOptingOutDuringCountdownBlocksTestReminder() throws Exception {
        app.alerts.setEnabled(true);
        app.alerts.startTest();assertTrue(app.alerts.testPending());
        shadowOf(app).denyPermissions(PERMISSION);
        seconds(4);settle();
        assertFalse(app.alerts.testPending());assertNull(testNotice());
        shadowOf(app).grantPermissions(PERMISSION);
        app.alerts.startTest();assertTrue(app.alerts.testPending());
        app.alerts.setEnabled(false);
        seconds(4);settle();
        assertFalse(app.alerts.testPending());assertNull(testNotice());
    }

    @Test public void quietChannelIsDistinguishedFromBlockedDelivery() throws Exception {
        channel(NotificationManager.IMPORTANCE_LOW);
        app.alerts.setEnabled(true);
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();ui.navigate(2);settle();
            assertTrue(app.alerts.canNotify());
            assertTrue(ui.connectionSettings.testAlert.isEnabled());
            assertTrue(ui.connectionSettings.alertState.getText().toString().contains("横幅"));
            assertEquals(NotificationManager.IMPORTANCE_LOW,
                manager.getNotificationChannel(ReceiveAlerts.CHANNEL).getImportance());
        }
    }

    @Test public void disabledChannelLeadsToThatChannelNotTheServiceOrALiveTest() throws Exception {
        channel(NotificationManager.IMPORTANCE_NONE);
        app.alerts.setEnabled(true);
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();ui.navigate(2);settle();
            assertTrue(ui.connectionSettings.alertState.getText().toString().contains("渠道已关闭"));
            assertFalse(ui.connectionSettings.testAlert.isEnabled());
            assertNull(shadowOf(ui).getNextStartedActivity());
            ui.connectionSettings.notificationSettings.performClick();
            Intent intent=shadowOf(ui).getNextStartedActivity();
            assertEquals(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS,intent.getAction());
            assertEquals(ReceiveAlerts.CHANNEL,intent.getStringExtra(android.provider.Settings.EXTRA_CHANNEL_ID));
            assertNull(testNotice());
        }
    }

    @Test public void copiedDiagnosticOmitsAddressesFilenamesAndDrafts() throws Exception {
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();ui.navigate(2);settle();
            app.status="已连接 · example-device";
            app.event="已接收 · private-note.txt";
            ui.address.setText("192.168.1.70");
            ui.draft.setText("private draft");
            assertTrue(ui.connectionSettings.copyDiagnostic.performClick());
            ClipData copied=ui.getSystemService(ClipboardManager.class).getPrimaryClip();
            assertNotNull(copied);
            String report=copied.getItemAt(0).getText().toString();
            assertTrue(report.contains("后台接收"));assertTrue(report.contains("收件完成提醒"));
            for(String excluded:new String[]{"example-device","private-note.txt","192.168.1.70","private draft"})
                assertFalse(report.contains(excluded));
            assertNull(shadowOf(ui).getNextStartedActivity());
        }
    }

    @Test public void returningFromAnIncomingBatchRestoresThePreviousEmptyFilter() throws Exception {
        long[] ids=batch();
        Intent intent=openIntent();
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=ctl.get();settle();
            app.records=app.database.list();
            ui.navigate(1);
            HistoryPage history=ui.history;
            history.query.setText("nothing-matches-this");
            assertEquals(0,history.adapter.getCount());
            assertEquals("没有匹配的文件",history.empty.getText().toString());
            assertFalse(history.summary.isShown());
            ui.onNewIntent(intent);assertBatchOnly(ui,ids);
            assertFalse(history.summary.isShown());
            assertTrue(history.notice.getText().toString().contains("本批收件"));
            assertTrue(history.exitReceived());settle();
            assertEquals("nothing-matches-this",history.query.getText().toString());
            assertEquals(0,history.adapter.getCount());
            assertEquals("没有匹配的文件",history.empty.getText().toString());
            assertFalse(history.summary.isShown());
        }
    }

    @Test public void pausedBeforeStopTransfersOnlyUnseenItemsToTheSystemReminder() throws Exception {
        app.alerts.setEnabled(true);
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            app.alerts.received(published(10));flushAlerts();
            assertTrue(ctl.get().receivedBanner.isShown());assertNull(notification());
            ctl.pause();
            long fresh=published(11);
            app.alerts.received(fresh);
            ctl.stop();flushAlerts();
            assertArrayEquals(new long[]{fresh},app.alerts.consume(openIntent()));
        }
    }

    @Test public void goingHomeDoesNotAlertAgainForAnAlreadyShownReceipt() throws Exception {
        app.alerts.setEnabled(true);
        try(var ctl=Robolectric.buildActivity(MainActivity.class).setup()){
            app.alerts.received(published(20));flushAlerts();
            assertTrue(ctl.get().receivedBanner.isShown());
            ctl.pause().stop();flushAlerts();
            assertNull(notification());
        }
    }

    @Test public void notificationSettingsFallBackInOrderWithoutForcingAnUnavailableScreen(){
        String pkg=app.getPackageName();
        Intent[] destinations=ReceiveSettings.destinations(pkg,ReceiveAlerts.CHANNEL);
        assertEquals(3,destinations.length);
        assertEquals(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS,destinations[0].getAction());
        assertEquals(ReceiveAlerts.CHANNEL,destinations[0].getStringExtra(android.provider.Settings.EXTRA_CHANNEL_ID));
        assertEquals(pkg,destinations[0].getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE));
        assertEquals(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS,destinations[1].getAction());
        assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,destinations[2].getAction());
        assertEquals("package:"+pkg,destinations[2].getDataString());
        List<String> attempts=new ArrayList<>();
        assertTrue(ReceiveSettings.open(destinations,intent->{
            attempts.add(intent.getAction());
            if(attempts.size()==1)throw new ActivityNotFoundException();
        }));
        assertEquals(Arrays.asList(destinations[0].getAction(),destinations[1].getAction()),attempts);
        Intent[] withoutChannel=ReceiveSettings.destinations(pkg,null);
        attempts.clear();
        assertFalse(ReceiveSettings.open(withoutChannel,intent->{
            attempts.add(intent.getAction());
            throw new SecurityException();
        }));
        assertEquals(Arrays.asList(destinations[1].getAction(),destinations[2].getAction()),attempts);
    }

    /** A real provider/file and the real Transfers download lane; only the desktop replies are fake. */
    private static final class Store extends ContentProvider {
        final File file;
        int inserts,publishes;
        Store(File file){this.file=file;}
        public boolean onCreate(){return true;}
        public Uri insert(Uri u,ContentValues values){
            assertEquals(1,values.getAsInteger(MediaStore.MediaColumns.IS_PENDING).intValue());
            return ContentUris.withAppendedId(u,++inserts);
        }
        public ParcelFileDescriptor openFile(Uri u,String mode)throws FileNotFoundException{
            return ParcelFileDescriptor.open(file,ParcelFileDescriptor.parseMode(mode));
        }
        public int update(Uri u,ContentValues values,String s,String[] args){
            assertEquals(0,values.getAsInteger(MediaStore.MediaColumns.IS_PENDING).intValue());
            publishes++;return 1;
        }
        public Cursor query(Uri u,String[] columns,String s,String[] args,String order){
            MatrixCursor c=new MatrixCursor(columns);
            c.addRow(new Object[]{"notes.txt"});return c;
        }
        public String getType(Uri u){return "text/plain";}
        public int delete(Uri u,String s,String[] args){throw new AssertionError("Unexpected rollback");}
    }
    private void receiveWithDelayedAck(boolean allowAlerts) throws Exception {
        app.alerts.setEnabled(true);
        assertEquals(allowAlerts,app.alerts.canNotify());
        Store store=new Store(File.createTempFile("received",".txt",app.getCacheDir()));
        ProviderInfo info=new ProviderInfo();info.authority="media";store.attachInfo(app,info);
        ShadowContentResolver.registerProviderInternal("media",store);
        byte[] payload={3,2,1};
        app.session=new Lan("192.168.1.8",url->new HttpURLConnection(url){
            public void connect(){}
            public void disconnect(){}
            public boolean usingProxy(){return false;}
            public int getResponseCode(){return 200;}
            public InputStream getInputStream(){return new ByteArrayInputStream(payload);}
        });
        var service=Robolectric.buildService(LiveService.class).create().get();
        try{
            service.onStartCommand(new Intent(app,LiveService.class),0,1);
            assertSame(service,app.live);
            app.worker.submit(app::poll).get(5,TimeUnit.SECONDS);
            app.downloads.submit(()->{}).get(5,TimeUnit.SECONDS);
            app.worker.submit(()->{}).get(5,TimeUnit.SECONDS);
            flushAlerts();
            assertEquals(1,app.acks);
            assertEquals(1,store.publishes);
            assertArrayEquals(payload,java.nio.file.Files.readAllBytes(store.file.toPath()));
            assertEquals(1,app.database.list().size());
            if(allowAlerts){
                long row=app.database.list().get(0).id;
                assertArrayEquals(new long[]{row},app.alerts.consume(openIntent()));
                manager.cancel(42);
            }else assertNull(notification());
            app.worker.submit(app::poll).get(5,TimeUnit.SECONDS);
            flushAlerts();
            assertEquals(2,app.acks);
            assertEquals(1,store.inserts);
            assertEquals(1,store.publishes);
            assertEquals(1,app.database.list().size());
            assertNull(notification());
        }finally{service.onDestroy();}
    }
    @Test public void retryingAnAckDoesNotRepeatTheSaveOrReminder() throws Exception {
        receiveWithDelayedAck(true);
    }
    @Test public void denyingNotificationsDoesNotPreventSavingAndAcknowledging() throws Exception {
        shadowOf(app).denyPermissions(PERMISSION);
        receiveWithDelayedAck(false);
    }
    @Test public void disabledCompletionChannelDoesNotPreventSavingOrAcknowledging() throws Exception {
        channel(NotificationManager.IMPORTANCE_NONE);
        assertEquals(android.content.pm.PackageManager.PERMISSION_GRANTED,app.checkSelfPermission(PERMISSION));
        assertTrue(manager.areNotificationsEnabled());
        receiveWithDelayedAck(false);
    }
    @Test public void disablingAppNotificationsDoesNotPreventSavingOrAcknowledging() throws Exception {
        shadowOf(manager).setNotificationsEnabled(false);
        receiveWithDelayedAck(false);
    }
}
