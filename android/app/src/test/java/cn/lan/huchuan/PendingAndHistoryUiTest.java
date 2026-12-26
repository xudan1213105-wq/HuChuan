package cn.lan.huchuan;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.content.pm.ProviderInfo;
import android.database.*;
import org.robolectric.shadows.ShadowContentResolver;
import android.net.Uri;
import android.os.Looper;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** No camera or LAN: block discovery, use fake content URIs and never confirm an actual send. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w320dp-h680dp-mdpi",manifest=Config.NONE,application=Transfers.class)
public class PendingAndHistoryUiTest {
    private final CountDownLatch hold=new CountDownLatch(1);
    private final Uri file=Uri.parse("content://media/external/downloads/42");
    private Transfers app;
    @Before public void setup(){
        app=(Transfers)RuntimeEnvironment.getApplication();app.paused=true;
        app.getSharedPreferences("settings",0).edit().putBoolean("background",false).apply();
        app.worker.execute(()->{try{hold.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});
        RuntimeEnvironment.setFontScale(1.4f);
    }
    @After public void cleanup(){
        app.worker.shutdownNow();app.outgoing.lane.shutdownNow();hold.countDown();
        RuntimeEnvironment.setFontScale(1f);
    }
    private void settle()throws Exception{
        app.media.submit(()->{}).get(5,TimeUnit.SECONDS);
        app.outgoing.lane.submit(()->{}).get(5,TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
    }
    private void connect(MainActivity ui,String host)throws Exception{
        app.session=new Lan(host);app.status="已连接 · "+host;
        ui.render();settle();
    }
    private TextView button(View node,String caption){
        if(node==null || node.getVisibility()!=View.VISIBLE)return null;
        if(node instanceof TextView && ((TextView)node).getText().toString().equals(caption))
            return (TextView)node;
        if(node instanceof ViewGroup){
            ViewGroup group=(ViewGroup)node;
            for(int i=0;i<group.getChildCount();i++){
                TextView found=button(group.getChildAt(i),caption);
                if(found!=null)return found;
            }
        }
        return null;
    }
    private TextView dialogAction(String caption)throws Exception{
        AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(dialog);assertTrue(dialog.isShowing());
        View root=shadowOf(dialog).getView();
        TextView action=button(root,caption);
        // The review loads metadata on a dedicated thread, not on Transfers.media.
        for(int n=0;action==null && n<150;n++){
            Thread.sleep(10);
            shadowOf(Looper.getMainLooper()).idle();
            action=button(root,caption);
        }
        assertNotNull("Missing dialog action: "+caption,action);
        assertTrue(action.isEnabled());return action;
    }
    @Test public void offlinePickerDoesNotSendOnPairOrSwitch()throws Exception{
        Uri file=Uri.parse("content://pending-ui/42");
        ContentProvider provider=new ContentProvider(){
            public boolean onCreate(){return true;}
            public Cursor query(Uri u,String[] columns,String s,String[] args,String o){
                MatrixCursor row=new MatrixCursor(columns);row.addRow(new Object[]{"资料.txt",52L});return row;
            }
            public Uri insert(Uri u,ContentValues v){throw new AssertionError();}
            public int update(Uri u,ContentValues v,String s,String[] a){throw new AssertionError();}
            public int delete(Uri u,String s,String[] a){throw new AssertionError();}
            public String getType(Uri u){return "text/plain";}
        };
        ProviderInfo info=new ProviderInfo();info.authority=file.getAuthority();provider.attachInfo(app,info);
        ShadowContentResolver.registerProviderInternal(info.authority,provider);
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();
            ui.onActivityResult(2,Activity.RESULT_OK,new Intent().setData(file));
            settle();
            assertEquals(Collections.singletonList(file),ui.pending);
            assertTrue(ui.pendingUi.hasPending());
            connect(ui,"192.168.1.18");
            assertEquals(Collections.singletonList(file),ui.pending);
            assertTrue(app.uploadFailures.isEmpty());
            ui.files.performClick();settle();
            dialogAction("确认发送 1 个文件");
            connect(ui,"192.168.1.19");
            TextView review=dialogAction("重新核对接收电脑");
            assertEquals(Collections.singletonList(file),ui.pending);
            review.performClick();settle();
            dialogAction("确认发送 1 个文件");
            assertTrue(app.uploadFailures.isEmpty());
            assertEquals(Collections.singletonList(file),ui.pending);
        }
    }
    @Test public void shareAndRecreatePreserveBothDraftAndPendingTextUntilExplicitAppend()throws Exception{
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();
            ui.draft.setText("原有说明");
            ui.onNewIntent(new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT,"新增说明")
                    .putExtra(Intent.EXTRA_STREAM,file));
            settle();
            assertEquals("原有说明",ui.draft.getText().toString());
            activity.recreate();ui=activity.get();settle();
            assertEquals("原有说明",ui.draft.getText().toString());
            assertEquals(Collections.singletonList(file),ui.pending);
            ui.files.performClick();settle();
            dialogAction("去连接电脑");
            dialogAction("追加到草稿").performClick();settle();
            String draft=ui.draft.getText().toString();
            assertTrue(draft.startsWith("原有说明"));assertTrue(draft.endsWith("新增说明"));
            assertEquals(Collections.singletonList(file),ui.pending);
            assertTrue(app.uploadFailures.isEmpty());
        }
    }
    @Test public void newShareRequiresAChoiceBeforeMergingWithPendingFiles()throws Exception{
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();
            Uri other=Uri.parse("content://media/external/downloads/87");
            ui.onNewIntent(new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM,file));
            ui.onNewIntent(new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM,other));
            settle();
            assertEquals(Collections.singletonList(file),ui.pending);
            dialogAction("不添加").performClick();settle();
            assertEquals(Collections.singletonList(file),ui.pending);
            ui.onNewIntent(new Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM,other));settle();
            dialogAction("追加到待发").performClick();settle();
            assertEquals(Arrays.asList(file,other),ui.pending);
            assertTrue(app.uploadFailures.isEmpty());
        }
    }
    @Test public void confirmedUploadCannotMoveToAnotherConnectionAtSameAddress()throws Exception{
        Lan first=new Lan("192.168.1.22"),next=new Lan("192.168.1.22");
        next.peer=first.peer;
        app.session=next;
        List<Uri> files=Collections.singletonList(file);
        assertFalse(app.upload(first,files));
        assertFalse(app.upload(null,files));
        assertFalse(app.upload(next,Collections.emptyList()));
        // Freeze file I/O, accept while valid, then switch before the worker can see the item.
        CountDownLatch stop=new CountDownLatch(1);
        app.outgoing.lane.execute(()->{try{stop.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});
        try{assertTrue(app.upload(next,files));app.session=first;}
        finally{stop.countDown();}
        settle();
        assertEquals(1,app.uploadFailures.size());
        assertTrue(app.uploadFailures.get(0).reason.contains("未发送"));
        first.stop(Runnable::run);assertFalse(app.upload(first,files));
    }
    @Test public void historyLongPressSelectsOneAndTapsToggleBothDirectionsAtLargeFont()throws Exception{
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();settle();
            var incoming=new FileHistory.Entry(1,file,"收到的资料.pdf",21,3,false);
            var sent=new FileHistory.Entry(2,file,"发出的资料.pdf",21,2,true);
            app.records=Arrays.asList(incoming,sent);
            ui.navigate(1);
            HistoryPage history=ui.history;
            var selection=history.selection;
            assertFalse(history.adapter.isEnabled(0));
            View card=history.adapter.getView(1,null,history.list);
            assertTrue(history.list.getOnItemLongClickListener().onItemLongClick(history.list,card,1,1));
            assertTrue(selection.active());assertTrue(selection.contains(incoming));assertFalse(selection.contains(sent));
            card=history.adapter.getView(1,card,history.list);
            HistoryPage.Row row=(HistoryPage.Row)card.getTag();
            assertTrue(row.check.isChecked());assertEquals(View.GONE,row.menu.getVisibility());
            assertTrue(selection.open.isEnabled());assertTrue(selection.share.isEnabled());
            assertTrue(selection.delete.isEnabled());assertTrue(selection.location.isEnabled());
            assertFalse(selection.remove.isEnabled());
            assertTrue(history.list.performItemClick(history.adapter.getView(2,null,history.list),2,2));
            assertTrue(selection.contains(incoming));assertTrue(selection.contains(sent));
            assertFalse(selection.open.isEnabled());assertTrue(selection.send.isEnabled());
            assertTrue(selection.remove.isEnabled());assertTrue(selection.delete.isEnabled());
            assertTrue(row.check.performClick());
            assertFalse(selection.contains(incoming));assertTrue(selection.contains(sent));
            assertTrue(selection.open.isEnabled());assertFalse(selection.location.isEnabled());
            assertTrue(selection.remove.isEnabled());assertFalse(selection.delete.isEnabled());
            assertEquals("重新发送",selection.send.getText().toString());
            selection.done.performClick();
            assertFalse(selection.active());
            card=history.adapter.getView(2,card,history.list);
            row=(HistoryPage.Row)card.getTag();
            assertTrue(row.menu.getContentDescription().toString().contains(sent.name));
            assertTrue(row.menu.performClick());
            assertTrue(selection.contains(sent));
        }
    }

    @Test public void homeLongPressAndMultiSendUseReviewAndPreserveDraft()throws Exception{
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();settle();
            var one=new FileHistory.Entry(1,file,"资料.pdf",21,3,false);
            var two=new FileHistory.Entry(2,Uri.parse("content://media/external/downloads/43"),"照片.jpg",22,2,true);
            app.records=Arrays.asList(one,two);
            ui.draft.setText("原来的草稿");ui.render();
            assertTrue(ui.feed.getChildAt(0).performLongClick());
            var pick=ui.homeSelection;
            assertTrue(pick.contains(one));assertFalse(pick.contains(two));
            assertFalse(ui.draft.isShown());
            assertTrue(ui.feed.getChildAt(1).performClick());
            assertTrue(pick.contains(two));assertFalse(pick.open.isEnabled());
            assertTrue(pick.send.performClick());
            assertEquals(Arrays.asList(file,two.uri),ui.pending);
            assertEquals("原来的草稿",ui.draft.getText().toString());
            assertFalse(pick.active());assertTrue(ui.draft.isShown());
            assertTrue(ShadowAlertDialog.getLatestAlertDialog().isShowing());
        }
    }

    @Test public void sharesOriginalUrisWithReadOnlyGrants(){
        var two=Uri.parse("content://media/external/downloads/43");
        var uris=new ArrayList<>(Arrays.asList(file,two));
        Intent many=ReceiveSelection.shareIntent(uris,"*/*");
        assertEquals(Intent.ACTION_SEND_MULTIPLE,many.getAction());
        assertEquals(uris,many.getParcelableArrayListExtra(Intent.EXTRA_STREAM));
        assertEquals(2,many.getClipData().getItemCount());
        assertEquals(two,many.getClipData().getItemAt(1).getUri());
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION,many.getFlags());
        Intent single=ReceiveSelection.shareIntent(new ArrayList<>(Collections.singletonList(file)),"application/pdf");
        assertEquals(Intent.ACTION_SEND,single.getAction());
        assertEquals(file,(Uri)single.getParcelableExtra(Intent.EXTRA_STREAM));
        assertEquals("application/pdf",single.getType());
    }

    private class Downloads extends ContentProvider {
        final Map<Uri,String> names=new LinkedHashMap<>();
        final Set<Uri> moved=new HashSet<>();
        final Set<Uri> deleted=new HashSet<>();
        @Override public boolean onCreate(){return true;}
        @Override public android.os.ParcelFileDescriptor openFile(Uri uri,String mode)throws java.io.FileNotFoundException{
            if(!names.containsKey(uri) || deleted.contains(uri))throw new java.io.FileNotFoundException();
            return android.os.ParcelFileDescriptor.open(new java.io.File(app.getCacheDir(),"share-test"),
                    android.os.ParcelFileDescriptor.MODE_CREATE|android.os.ParcelFileDescriptor.MODE_READ_WRITE);
        }
        @Override public Cursor query(Uri uri,String[] columns,String s,String[] a,String o){
            MatrixCursor cursor=new MatrixCursor(columns);
            String name=names.get(uri);
            if(name==null || deleted.contains(uri))return cursor;
            Object[] values=new Object[columns.length];
            for(int i=0;i<columns.length;i++){
                switch(columns[i]){
                    case "relative_path":values[i]=moved.contains(uri)?"Download/Other/":Received.DIRECTORY;break;
                    case "_display_name":values[i]=name;break;
                    case "is_pending":values[i]=0;break;
                    case "_size":values[i]=21;break;
                    default:throw new AssertionError(columns[i]);
                }
            }
            cursor.addRow(values);return cursor;
        }
        @Override public int delete(Uri uri,String where,String[] args){
            assertEquals(Received.DIRECTORY,args[0]);assertEquals(names.get(uri),args[1]);
            assertEquals("21",args[2]);assertFalse(moved.contains(uri));
            return deleted.add(uri)?1:0;
        }
        @Override public Uri insert(Uri uri,ContentValues values){throw new AssertionError();}
        @Override public int update(Uri uri,ContentValues values,String s,String[] args){throw new AssertionError();}
        @Override public String getType(Uri uri){return Received.APK;}
        Uri add(int id,String name,boolean sent){
            Uri uri=Uri.parse("content://media/external/downloads/"+id);
            names.put(uri,name);app.database.add(uri,name,21,id,sent);return uri;
        }
    }

    private Downloads downloads(){
        Downloads provider=new Downloads();
        ProviderInfo info=new ProviderInfo();info.authority="media";provider.attachInfo(app,info);
        ShadowContentResolver.registerProviderInternal(info.authority,provider);
        return provider;
    }

    @Test public void sharingUsesTheCurrentCheckedFilesAndNeverLaunchesFromAnOldSelection()throws Exception{
        Downloads files=downloads();
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();settle();
            Uri one=files.add(1,"one.pdf",false),two=files.add(2,"two.png",true);
            app.records=app.database.recent(8);ui.render();
            var pick=ui.homeSelection;
            pick.select(app.records.get(0));pick.share.performClick();
            pick.toggle(app.records.get(1));settle();
            assertNull(shadowOf(ui).getNextStartedActivity());
            assertTrue(pick.share.performClick());settle();
            Intent chooser=shadowOf(ui).getNextStartedActivity();
            assertEquals(Intent.ACTION_CHOOSER,chooser.getAction());
            Intent share=chooser.getParcelableExtra(Intent.EXTRA_INTENT);
            assertEquals(Intent.ACTION_SEND_MULTIPLE,share.getAction());
            assertEquals(Arrays.asList(two,one),share.getParcelableArrayListExtra(Intent.EXTRA_STREAM));
            assertEquals("*/*",share.getType());
            files.deleted.add(one);
            pick.share.performClick();settle();
            assertNull(shadowOf(ui).getNextStartedActivity());
            assertTrue(pick.share.isEnabled());
        }
    }

    @Test public void homeSelectAllKeepsOutgoingOlderAndNewArrivalsOutOfDelete()throws Exception{
        Downloads files=downloads();
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();settle();
            Uri old=files.add(1,"older.apk",false);
            Set<Uri> recent=new HashSet<>();
            for(int i=2;i<=8;i++)recent.add(files.add(i,"incoming-"+i+".apk",false));
            Uri sent=files.add(9,"outgoing.apk",true);
            app.records=app.database.recent(8);ui.render();
            assertTrue(ui.homeSelection.manage.performClick());
            assertTrue(ui.homeSelection.all.performClick());
            Uri newest=files.add(10,"arrived-later.apk",false);
            app.records=app.database.recent(8);ui.render();
            assertTrue(ui.homeSelection.delete.performClick());
            AlertDialog confirm=ShadowAlertDialog.getLatestAlertDialog();
            confirm.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();settle();
            assertTrue(files.deleted.isEmpty());
            assertTrue(ui.homeSelection.delete.performClick());
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();settle();
            assertEquals(recent,files.deleted);
            assertEquals(Set.of(old,sent,newest),new HashSet<>(app.database.list().stream().map(entry->entry.uri).toList()));
            assertFalse(ui.homeSelection.active());
        }
    }

    @Test public void mixedSelectionOnlyRemovesSentRecordsAfterCurrentConfirmation()throws Exception{
        Downloads files=downloads();
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();settle();
            Uri received=files.add(10,"received.apk",false);
            files.add(11,"sent-1.apk",true);files.add(12,"sent-2.apk",true);
            app.records=app.database.recent(8);ui.render();
            ReceiveSelection pick=ui.homeSelection;
            pick.select(app.records.get(0));
            pick.remove.performClick();
            AlertDialog stale=ShadowAlertDialog.getLatestAlertDialog();
            pick.toggle(app.records.get(1));
            stale.getButton(AlertDialog.BUTTON_POSITIVE).performClick();settle();
            assertEquals(3,app.database.list().size());
            pick.toggle(app.records.get(2));
            assertTrue(pick.remove.performClick());
            AlertDialog confirm=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(shadowOf(confirm).getTitle().toString().contains("2 条发送记录"));
            confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();settle();
            assertEquals(1,app.database.list().size());
            assertEquals(received,app.database.list().get(0).uri);
            assertTrue(files.deleted.isEmpty());
            assertFalse(pick.active());
        }
    }

    @Test public void historySelectAllRespectsSentFilterAndToggleOff()throws Exception{
        Downloads files=downloads();
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();settle();
            files.add(1,"received.apk",false);
            for(int i=2;i<66;i++)files.add(i,"sent-"+i+".apk",true);
            app.records=app.database.recent(8);ui.render();ui.navigate(1);settle();
            ui.history.directions[2].performClick();settle();
            var pick=ui.history.selection;
            pick.manage.performClick();pick.all.performClick();settle();
            for(var entry:app.database.list())assertEquals(entry.sent,pick.contains(entry));
            assertTrue(pick.share.isEnabled());assertFalse(pick.delete.isEnabled());
            pick.all.performClick();settle();
            for(var entry:app.database.list())assertFalse(pick.contains(entry));
            assertFalse(pick.remove.isEnabled());assertFalse(pick.share.isEnabled());
        }
    }

    @Test public void historySelectAllCoversUnloadedApksAndKeepsFailedRecord()throws Exception{
        Downloads files=downloads();
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();settle();
            Set<Uri> willDelete=new HashSet<>();
            for(int i=1;i<=63;i++)willDelete.add(files.add(i,"app-"+i+".apk",false));
            Uri moved=files.add(64,"moved.apk",false);files.moved.add(moved);
            Uri photo=files.add(65,"photo.png",false);
            Uri sent=files.add(66,"outgoing.apk",true);
            app.records=app.database.recent(8);ui.render();ui.navigate(1);settle();
            assertTrue(ui.history.packages.performClick());settle();
            assertTrue(ui.history.selection.manage.performClick());
            assertTrue(ui.history.selection.all.performClick());settle();
            assertTrue(ui.history.selection.delete.performClick());
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();settle();
            assertEquals(willDelete,files.deleted);
            assertEquals(Set.of(moved,photo,sent),new HashSet<>(app.database.list().stream().map(entry->entry.uri).toList()));
            assertTrue(ui.history.selection.active());
        }
    }

    @Test public void historyFilterChangeDuringDeleteDiscardsOldFailedSelection()throws Exception{
        Downloads files=downloads();
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();settle();
            Uri success=files.add(1,"delete-ok.apk",false);
            Uri moved=files.add(2,"delete-moved.apk",false);files.moved.add(moved);
            Uri unrelated=files.add(3,"unrelated.apk",false);
            app.records=app.database.recent(8);ui.render();ui.navigate(1);settle();
            HistoryPage history=ui.history;
            history.query.setText("delete-");settle();
            assertTrue(history.selection.manage.performClick());
            assertTrue(history.selection.all.performClick());settle();
            assertTrue(history.selection.delete.isEnabled());

            // Keep the confirmed deletion in its queue while the visible search scope changes.
            CountDownLatch resume=new CountDownLatch(1);
            app.media.execute(()->{try{resume.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});
            try{
                assertTrue(history.selection.delete.performClick());
                ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
                shadowOf(Looper.getMainLooper()).idle();
                assertFalse(history.selection.manage.isEnabled());
                history.query.setText("unrelated");
                assertFalse(history.selection.active());
                assertFalse(history.selection.manage.isEnabled());
                assertFalse(history.selection.delete.isEnabled());
            }finally{resume.countDown();}
            settle();
            assertEquals(Collections.singleton(success),files.deleted);
            assertEquals(Set.of(moved,unrelated),new HashSet<>(app.database.list().stream().map(entry->entry.uri).toList()));
            assertFalse(history.selection.active());
            assertTrue(history.selection.manage.isEnabled());
            assertTrue(history.selection.manage.performClick());
            assertFalse(history.selection.delete.isEnabled());
            // Re-entering management in the new filter must not carry the failed old record.
            assertTrue(history.selection.all.performClick());settle();
            assertTrue(history.selection.delete.performClick());
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();settle();
            assertEquals(Set.of(success,unrelated),files.deleted);
            assertEquals(Collections.singleton(moved),new HashSet<>(app.database.list().stream().map(entry->entry.uri).toList()));
        }
    }

    @Test public void staleDeleteConfirmationCannotApplyAfterHistoryScopeChanges()throws Exception{
        Downloads files=downloads();
        try(var activity=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity ui=activity.get();settle();
            Uri first=files.add(1,"first.apk",false),second=files.add(2,"second.apk",false);
            app.records=app.database.recent(8);ui.render();ui.navigate(1);settle();
            HistoryPage history=ui.history;
            history.query.setText("first");settle();
            assertTrue(history.selection.manage.performClick());
            assertTrue(history.selection.all.performClick());settle();
            assertTrue(history.selection.delete.performClick());
            AlertDialog confirm=ShadowAlertDialog.getLatestAlertDialog();
            history.query.setText("second");
            assertFalse(history.selection.active());
            confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();settle();
            assertTrue(files.deleted.isEmpty());
            assertEquals(Set.of(first,second),new HashSet<>(app.database.list().stream().map(entry->entry.uri).toList()));
        }
    }
}
