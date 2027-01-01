package cn.lan.huchuan;

import android.app.*;
import android.os.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.Uri;
import android.view.*;
import android.view.accessibility.AccessibilityManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import android.text.TextUtils;
import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import org.json.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

public class MainActivity extends ComponentActivity {
    static final int INK=0xff172844, MUTED=0xff586984, BLUE=0xff2459dc, PALE=0xffe8efff, BG=0xfff4f7fc, WHITE=Color.WHITE;
    Transfers app;
    LinearLayout root,home,feed,pair,tools,settings;
    HistoryPage history;
    final FileOpener opener=new FileOpener(this);
    View[] pages;
    Button[] tabs=new Button[3];
    int page;
    EditText draft,address,pin;
    TextView status,event,workEvent,connection,device,title;
    Button files,background,latest,forget,find,connect,openInbox;
    Button receivedBanner;
    private long[] receivedIds;
    private final Runnable expireBanner=this::hideReceived;
    JSONArray previous;
    List<FileHistory.Entry> previousFiles;
    ScrollView timeline;
    ArrayList<Uri> pending=new ArrayList<>();
    PendingSendUi pendingUi;
    ConnectionSettingsUi connectionSettings;
    ScrollView settingsScroll;
    Button failures,addFile,addPhoto,addVideo,sendText,scanNow,manualNow,reconnect;
    private LinearLayout header,navigation,offline,notesSection,noteRows,fileActions;
    private LinearLayout recentHeader,homeTray;
    ReceiveSelection homeSelection;
    private List<FileHistory.Entry> selectionFeed;
    private TextView offlineTitle,offlineHint,historyNote;
    private Button allNotes,otherFailures;
    private boolean imeShown,expanded;
    private Lan shownPeer;
    private final OnBackPressedCallback localBack=new OnBackPressedCallback(false){
        @Override public void handleOnBackPressed(){
            if((page==0 && homeSelection.close()) ||
                    (page==1 && (history.selection.close() || history.exitReceived()))){
                updateBackHandling();
                return;
            }
            // An operation may temporarily prevent closing a selection. Give the next
            // dispatcher callback (or the system default) the back event, never recurse.
            setEnabled(false);
            try{getOnBackPressedDispatcher().onBackPressed();}
            finally{updateBackHandling();}
        }
    };
    private static final int OK=0xff11664e, ALERT=0xffa53624, ALERT_BG=0xffffeee9;
    boolean compact(){
        android.content.res.Configuration config=getResources().getConfiguration();
        return config.screenWidthDp<360 || config.fontScale>=1.25f;
    }
    // A paused MainActivity is not evidence that the app has left the screen:
    // the scanner can be on top, or another app can have focus in split screen.
    private static final class VisibleActivities implements Application.ActivityLifecycleCallbacks {
        final Set<Activity> started=Collections.newSetFromMap(new WeakHashMap<>());
        volatile boolean visible;
        long[] afterScan;
        public void onActivityStarted(Activity a){started.add(a);visible=true;}
        public void onActivityStopped(Activity a){
            boolean wasVisible=visible;
            started.remove(a);visible=!started.isEmpty();
            if(wasVisible && !visible && !a.isChangingConfigurations())
                ((Transfers)a.getApplication()).alerts.appHidden();
        }
        public void onActivityDestroyed(Activity a){onActivityStopped(a);}
        public void onActivityCreated(Activity a,Bundle b){}
        public void onActivityResumed(Activity a){}
        public void onActivityPaused(Activity a){}
        public void onActivitySaveInstanceState(Activity a,Bundle b){}
        boolean scanning(){
            for(Activity a:started)if(a instanceof ScanActivity && !a.isFinishing())return true;
            return false;
        }
    }
    private static final VisibleActivities visibleActivities=new VisibleActivities();
    private static java.lang.ref.WeakReference<Application> observed=new java.lang.ref.WeakReference<>(null);
    static boolean isAppVisible(){return visibleActivities.visible;}
    private void observeActivities(){
        if(observed.get()==app)return;
        visibleActivities.started.clear();visibleActivities.visible=false;visibleActivities.afterScan=null;
        observed=new java.lang.ref.WeakReference<>(app);
        app.registerActivityLifecycleCallbacks(visibleActivities);
    }
    private Lan pickerTarget;
    private Transfers.TextSend draftSend;
    // Keep large/possibly private text in process only. Never put the text or a session into the Binder parcel.
    private static final class DraftState {
        final String body;
        final Transfers.TextSend send;
        final int selection;
        final java.lang.ref.WeakReference<Lan> picker;
        final long[] banner;
        DraftState(EditText editor,Transfers.TextSend send,Lan target,long[] banner){
            this.send=send;
            this.banner=banner;
            body=editor.getText().toString();selection=editor.getSelectionStart();
            picker=new java.lang.ref.WeakReference<>(target);
        }
    }
    private static final LinkedHashMap<String,DraftState> drafts=new LinkedHashMap<>();
    private final String stateKey=UUID.randomUUID().toString();
    int dp(int x){return Math.round(x*getResources().getDisplayMetrics().density);}
    GradientDrawable shape(int color,int radius){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;
    }
    LinearLayout column(LinearLayout parent){
        LinearLayout v=new LinearLayout(this);v.setOrientation(LinearLayout.VERTICAL);
        if(parent!=null)parent.addView(v,-1,-2);return v;
    }
    LinearLayout row(LinearLayout parent){
        LinearLayout v=column(parent);v.setOrientation(LinearLayout.HORIZONTAL);v.setGravity(Gravity.CENTER_VERTICAL);return v;
    }
    void stretch(View v,int height){v.setLayoutParams(new LinearLayout.LayoutParams(-1,height,1));}
    void flex(View v){v.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));}
    void pad(View v,int x,int y){v.setPadding(dp(x),dp(y),dp(x),dp(y));}
    void gap(View v,int top){((ViewGroup.MarginLayoutParams)v.getLayoutParams()).topMargin=dp(top);}
    TextView label(LinearLayout parent,String s,int size){
        TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(INK);pad(t,0,5);parent.addView(t,-1,-2);return t;
    }
    void bold(TextView t){t.setTypeface(Typeface.DEFAULT_BOLD);}
    void tint(Button b,int bg,int fg){
        b.setTextColor(fg);b.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x223056b0),shape(bg,12),null));pad(b,12,6);
    }
    Button action(LinearLayout parent,String s,Runnable run){
        Button b=new Button(this);b.setAllCaps(false);b.setText(s);b.setTextSize(14);b.setStateListAnimator(null);
        b.setMinWidth(0);b.setMinimumWidth(0);b.setMinHeight(dp(48));tint(b,PALE,BLUE);
        b.setOnClickListener(v->run.run());parent.addView(b,parent.getOrientation()==LinearLayout.HORIZONTAL?-2:-1,-2);return b;
    }
    EditText input(LinearLayout parent,String hint){
        EditText e=new EditText(this);e.setHint(hint);e.setTextColor(INK);e.setHintTextColor(MUTED);e.setTextSize(15);e.setSingleLine();
        e.setBackground(shape(BG,12));e.setMinHeight(dp(48));pad(e,12,9);parent.addView(e,-1,-2);return e;
    }
    void toast(String text){Toast.makeText(this,text,Toast.LENGTH_SHORT).show();}
    @Override public void onCreate(Bundle state){
        super.onCreate(state);app=(Transfers)getApplication();observeActivities();
        root=column(null);root.setBackgroundColor(BG);root.setFocusableInTouchMode(true);
        if(Build.VERSION.SDK_INT>=30)getWindow().setDecorFitsSystemWindows(false);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        if(Build.VERSION.SDK_INT>=30)root.setOnApplyWindowInsetsListener((v,i)->{
            Insets bars=i.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
            v.setPadding(bars.left,bars.top,bars.right,bars.bottom);
            imeShown=i.isVisible(WindowInsets.Type.ime());
            if(navigation!=null)updateChrome();
            return i;
        });
        setContentView(root);
        header=row(root);header.setBackgroundColor(WHITE);pad(header,compact()?12:18,6);
        LinearLayout heading=column(header);flex(heading);pad(heading,2,0);
        title=label(heading,"互传",22);bold(title);title.setAccessibilityHeading(true);pad(title,0,1);
        status=label(heading,"",14);pad(status,0,2);
        status.setMaxLines(2);status.setEllipsize(TextUtils.TruncateAt.END);
        connect=action(header,"连接设置",()->{navigate(2);settingsScroll.scrollTo(0,0);});connect.setMaxLines(2);
        openInbox=action(header,"打开收件夹",()->openReceivedLocation(false));
        openInbox.setContentDescription("打开收件夹，下载目录下的互传文件夹");
        heading.setOnClickListener(v->{if(page==0)connect.performClick();});
        // In the layout, never a floating view over an editor or a confirmation panel.
        receivedBanner=action(root,"",()->{if(receivedIds!=null)openReceived(receivedIds);});
        tint(receivedBanner,0xffe3f6ef,OK);receivedBanner.setVisibility(View.GONE);
        receivedBanner.setMaxLines(1);receivedBanner.setEllipsize(TextUtils.TruncateAt.END);
        home=column(root);stretch(home,0);
        buildHome();
        history=new HistoryPage(this);root.addView(history.view);stretch(history.view,0);
        settingsScroll=new ScrollView(this);root.addView(settingsScroll);stretch(settingsScroll,0);
        settings=column(null);settingsScroll.addView(settings);pad(settings,compact()?12:16,12);
        connectionSettings=new ConnectionSettingsUi(this);connectionSettings.build();
        pendingUi=new PendingSendUi(this);
        pages=new View[]{home,history.view,settingsScroll};
        navigation=row(root);navigation.setBackgroundColor(WHITE);pad(navigation,8,5);
        String[] labels={"互传",compact()?"历史":"历史文件","设置"};
        for(int i=0;i<3;i++){
            final int index=i;tabs[i]=action(navigation,labels[i],()->{
                if(index==1 && page==1 && history.exitReceived())return;
                navigate(index);
            });flex(tabs[i]);
            tabs[i].setContentDescription(i==1?"历史文件":labels[i]);
        }
        if(state!=null)history.restore(state);
        navigate(state==null?0:state.getInt("page"));
        if(state==null)dispatchIntent(getIntent(),true);
        else {
            DraftState savedDraft=drafts.remove(state.getString("draftKey"));
            if(savedDraft!=null){
                draft.setText(savedDraft.body);
                draftSend=savedDraft.send;
                draft.setSelection(Math.max(0,Math.min(savedDraft.selection,draft.length())));
                pickerTarget=savedDraft.picker.get();
                if(savedDraft.banner!=null)showReceived(savedDraft.banner);
            }
            pendingUi.restore(state);
        }
        getOnBackPressedDispatcher().addCallback(this,localBack);
        updateBackHandling();
    }
    @Override protected void onSaveInstanceState(Bundle state){
        super.onSaveInstanceState(state);state.putInt("page",page);
        drafts.put(stateKey,new DraftState(draft,draftSend,pickerTarget,receivedIds));
        while(drafts.size()>4)drafts.remove(drafts.keySet().iterator().next());
        state.putString("draftKey",stateKey);
        history.save(state);
        pendingUi.save(state);
    }
    void navigate(int to){
        if(page!=to){
            if(page==0)homeSelection.close();
            if(page==1)history.selection.close();
        }
        page=to;root.requestFocus();
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(),0);
        for(int i=0;i<3;i++){
            pages[i].setVisibility(i==page?View.VISIBLE:View.GONE);tabs[i].setSelected(i==page);
            tint(tabs[i],WHITE,i==page?BLUE:MUTED);
            tabs[i].setTypeface(i==page?Typeface.DEFAULT_BOLD:Typeface.DEFAULT);
            GradientDrawable marker=shape(i==page?BLUE:Color.TRANSPARENT,2);
            marker.setBounds(0,0,dp(24),dp(3));
            tabs[i].setCompoundDrawables(null,null,null,marker);
            tabs[i].setCompoundDrawablePadding(dp(4));
            pad(tabs[i],4,3);
        }
        title.setText(page==1?"历史文件":tabs[page].getText());
        connect.setVisibility(page==0?View.VISIBLE:View.GONE);
        openInbox.setVisibility(page==1?View.VISIBLE:View.GONE);
        status.setVisibility(page==0?View.VISIBLE:View.GONE);
        updateChrome();
        if(page==1)history.refresh();
        if(page==2)connectionSettings.renderAlerts();
        updateBackHandling();
    }
    void updateBackHandling(){
        if(homeSelection==null || history==null)return;
        // Only intercept Back when this visible page has a local state to dismiss.
        // Otherwise allow the inherited dispatcher/system to deliver normal Back.
        localBack.setEnabled((page==0 && homeSelection.active()) ||
                (page==1 && (history.selection.active() || history.receivedScoped())));
    }
    void selectionChanged(){
        updateBackHandling();
        updateChrome();
    }
    private void updateChrome(){
        boolean editing=imeShown && page==0;
        boolean selecting=(page==0 && homeSelection.active()) || (page==1 && history.selection.active());
        navigation.setVisibility(imeShown || selecting?View.GONE:View.VISIBLE);
        fileActions.setVisibility(editing?View.GONE:View.VISIBLE);
        header.setVisibility(editing && getResources().getConfiguration().screenHeightDp<500?View.GONE:View.VISIBLE);
        draft.setMaxLines(editing?2:4);
        updateBanner();
    }
    private TextView groupTitle(LinearLayout parent,String text){
        TextView heading=label(parent,text,17);bold(heading);heading.setAccessibilityHeading(true);
        if(parent.getOrientation()==LinearLayout.HORIZONTAL)flex(heading);
        return heading;
    }
    private void buildWorkspace(){
        timeline=new ScrollView(this);home.addView(timeline);stretch(timeline,0);
        LinearLayout work=column(null);timeline.addView(work);pad(work,compact()?12:16,12);
        // This is outside the file list: previous transfers must never displace the pairing actions.
        offline=column(work);offline.setBackground(shape(WHITE,18));pad(offline,16,14);
        offlineTitle=groupTitle(offline,"连接电脑");
        offlineHint=label(offline,"",14);offlineHint.setTextColor(MUTED);offlineHint.setLineSpacing(dp(2),1);
        reconnect=action(offline,"立即重连",app::search);gap(reconnect,8);tint(reconnect,BLUE,WHITE);
        LinearLayout options=row(offline);gap(options,8);
        scanNow=action(options,"扫码连接",this::scan);
        manualNow=action(options,"手动输入",()->connectionSettings.manual());
        flex(scanNow);flex(manualNow);
        ((LinearLayout.LayoutParams)manualNow.getLayoutParams()).setMarginStart(dp(8));
        // If the tray is occupied by a pending selection or a recovery action, keep
        // live feedback in the scrollable workspace instead of pushing the editor up.
        workEvent=label(work,"",14);workEvent.setTextColor(BLUE);
        workEvent.setBackground(shape(PALE,12));pad(workEvent,12,9);
        otherFailures=action(work,"",this::showUploadFailures);gap(otherFailures,8);
        tint(otherFailures,ALERT_BG,ALERT);otherFailures.setVisibility(View.GONE);
        notesSection=column(work);
        LinearLayout notesHeader=row(notesSection);groupTitle(notesHeader,"文字互传");
        latest=action(notesHeader,"复制电脑最新",()->{if(!app.latestText.isEmpty())copy(app.latestText);});
        latest.setContentDescription("复制电脑发来的最新文字");tint(latest,BG,BLUE);
        noteRows=column(notesSection);
        allNotes=action(notesSection,"",()->{expanded=!expanded;renderNotes(app.notes);});tint(allNotes,BG,BLUE);

        recentHeader=row(work);gap(recentHeader,8);
        groupTitle(recentHeader,"最近文件").setContentDescription("本机最近文件，包含所有设备的收发记录");
        Button historyButton=action(recentHeader,"全部 ›",()->navigate(1));tint(historyButton,BG,BLUE);
        historyButton.setContentDescription("查看全部历史文件");
        historyNote=label(work,"",13);historyNote.setTextColor(ALERT);pad(historyNote,0,3);
        historyNote.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        feed=column(work);feed.setBackground(shape(WHITE,16));gap(feed,6);
    }
    void buildHome(){
        buildWorkspace();
        homeSelection=new ReceiveSelection(this,recentHeader,home,this::redrawHomeSelection,
                ()->homeSelection.finishSelectAll(homeSelection.beginSelectAll(),selectionFeed),
                ids->{if(selectionFeed!=null)selectionFeed.removeIf(entry->ids.contains(entry.id));});
        homeSelection.all.setContentDescription("全选首页最近文件");
        LinearLayout tray=homeTray=column(home);tray.setBackgroundColor(WHITE);pad(tray,compact()?10:12,7);
        // One actionable line, never a nested scrolling tray. Concurrent failures remain accessible above.
        files=action(tray,"待发内容",()->pendingUi.review());
        failures=action(tray,"",this::showUploadFailures);tint(failures,ALERT_BG,ALERT);
        event=label(tray,"",13);event.setTextColor(MUTED);
        for(TextView notice:new TextView[]{files,failures,event,workEvent}){
            notice.setVisibility(View.GONE);
            notice.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            notice.setMaxLines(2);notice.setEllipsize(TextUtils.TruncateAt.END);
            notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        }
        gap(files,6);gap(failures,6);
        fileActions=row(tray);
        addFile=pickerAction("选文件","*/*");
        addPhoto=pickerAction("选图片","image/*");
        addVideo=pickerAction("选视频","video/*");
        LinearLayout composer=row(tray);gap(composer,6);
        draft=input(composer,"输入或粘贴文字");draft.setSingleLine(false);
        draft.setMinLines(1);draft.setMaxLines(4);draft.setGravity(Gravity.CENTER_VERTICAL);draft.setSaveEnabled(false);
        draft.setContentDescription("待发送文字，最多 1 MiB");
        flex(draft);((LinearLayout.LayoutParams)draft.getLayoutParams()).setMarginEnd(dp(8));
        sendText=action(composer,"发文字",()->{
            if(app.textBusy())return;
            String text=draft.getText().toString();
            if(app.session==null){toast("请先连接电脑");navigate(2);}
            else if(text.trim().isEmpty())toast("请输入要发送的文字");
            else if(text.getBytes(UTF_8).length>1048576)toast("文字超过 1 MiB，请拆分发送");
            else {
                draftSend=app.text(text);
                updateTextAction();
            }
        });tint(sendText,BLUE,WHITE);sendText.setContentDescription("发送文字");
        draft.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(android.text.Editable text){
                // Editing invalidates the send even if the new text ends up identical.
                draftSend=null;
                updateTextAction();
            }
        });
        updateTextAction();
    }
    void updateTextAction(){
        if(draftSend!=null && draftSend.sent){
            draftSend=null;
            draft.setText("");
            return;
        }
        boolean enabled=draft.length()>0 && !app.textBusy();
        sendText.setEnabled(enabled);
        sendText.setAlpha(enabled?1f:.5f);
    }
    private Button pickerAction(String label,String mime){
        Button button=action(fileActions,label,()->pickDocuments(mime,app.session));
        flex(button);pad(button,4,6);
        if(fileActions.getChildCount()>1)
            ((LinearLayout.LayoutParams)button.getLayoutParams()).setMarginStart(dp(8));
        button.setContentDescription(label+"，核对后再发送");
        return button;
    }
    private static String recoveryStatus(Transfers.UploadFailure item){
        return item.receiptOnly?"回执未确认":item.recordOnly?"已送达，待补记录":"发送失败";
    }
    private static String recoverySummary(List<Transfers.UploadFailure> items,boolean actions){
        int receipts=0,records=0,failed=0;
        for(Transfers.UploadFailure item:items){
            if(item.receiptOnly)receipts++;
            else if(item.recordOnly)records++;
            else failed++;
        }
        StringJoiner parts=new StringJoiner(actions?"\n":" · ");
        if(receipts>0)parts.add(actions?"仅查询 "+receipts+" 项回执，不重发":"回执未确认 "+receipts+" 项");
        if(failed>0)parts.add(actions?"重试发送 "+failed+" 个失败的文件":"发送失败 "+failed+" 项");
        if(records>0)parts.add(actions?"仅补记 "+records+" 项已送达的历史":"待补记录 "+records+" 项");
        return parts.toString();
    }
    private void recover(Lan target,List<Transfers.UploadFailure> snapshot,Transfers.UploadFailure item){
        if(item!=null && !item.recordOnly && (target==null || !item.item.peer.equals(target.peer))){
            toast("请先连接发送时的电脑");return;
        }
        if(!app.outgoing.retrySnapshot(target,snapshot,item==null?null:item.id))
            toast("发送状态或连接已更新，请重新查看");
    }
    void showUploadFailures(){
        // Keep the original immutable list: the dialog must not act on arrivals it never showed.
        List<Transfers.UploadFailure> snapshot=app.uploadFailures;
        if(snapshot.isEmpty()){toast("没有待处理的发送任务");return;}
        Lan target=app.session;
        ArrayAdapter<Transfers.UploadFailure> rows=new ArrayAdapter<Transfers.UploadFailure>(this,0,snapshot){
            @Override public View getView(int position,View recycled,ViewGroup parent){
                Transfers.UploadFailure item=getItem(position);
                LinearLayout detail=column(null);pad(detail,22,10);
                TextView name=label(detail,item.name,15);bold(name);
                name.setMaxLines(2);name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                label(detail,recoveryStatus(item)+" · "+item.reason,14)
                        .setTextColor(item.receiptOnly||item.recordOnly?BLUE:ALERT);
                return detail;
            }
        };
        AlertDialog.Builder list=new AlertDialog.Builder(this).setTitle("发送结果 · 选择文件查看")
            .setAdapter(rows,(dialog,index)->{
                Transfers.UploadFailure item=snapshot.get(index);
                String action=item.receiptOnly?"查询回执":item.recordOnly?"补记历史":"重试发送";
                String detail=item.name+"\n\n"+item.reason;
                if(item.receiptOnly)detail+="\n\n仅查询电脑是否已保存，不会再次发送。";
                new AlertDialog.Builder(this).setTitle(recoveryStatus(item)).setMessage(detail)
                    .setPositiveButton(action,(d,w)->recover(target,snapshot,item))
                    .setNeutralButton("移除记录",(d,w)->app.dismissUpload(item.id))
                    .setNegativeButton("取消",null).show();
            })
            .setNegativeButton("关闭",null);
        List<Transfers.UploadFailure> current=new ArrayList<>();
        for(Transfers.UploadFailure item:snapshot)
            if(item.recordOnly || (target!=null && item.item.peer.equals(target.peer)))current.add(item);
        if(current.size()>1)list.setPositiveButton("批量处理",(dialog,index)->
            new AlertDialog.Builder(this).setTitle("仅处理以下任务")
                .setMessage(recoverySummary(current,true))
                .setPositiveButton("确认处理",(d,w)->recover(target,snapshot,null))
                .setNegativeButton("取消",null).show());
        list.show();
    }
    void choose(){
        Lan target=app.session;
        new AlertDialog.Builder(this).setTitle("选择待发内容").setItems(new String[]{"文件","图片","视频"},(d,i)->{
            pickDocuments(new String[]{"*/*","image/*","video/*"}[i],target);
        }).show();
    }
    private void pickDocuments(String mime,Lan target){
        pickerTarget=target;
        try{
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType(mime).addCategory(Intent.CATEGORY_OPENABLE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION).putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true),2);
        }catch(ActivityNotFoundException|SecurityException unavailable){
            pickerTarget=null;
            Toast.makeText(this,"无法打开系统选择器，请在文件管理器中选中文件，再分享给互传",Toast.LENGTH_LONG).show();
        }
    }
    // Device management and manual pairing live in ConnectionSettingsUi.
    void downloads(){
        try{startActivity(new Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS));}
        catch(ActivityNotFoundException|SecurityException e){Toast.makeText(this,"请用文件管理器打开 下载/互传",Toast.LENGTH_LONG).show();}
    }
    private static Intent receivedFolderIntent(){
        String directory=Received.DIRECTORY.substring(0,Received.DIRECTORY.length()-1);
        Uri folder=android.provider.DocumentsContract.buildDocumentUri("com.android.externalstorage.documents","primary:"+directory);
        return new Intent(Intent.ACTION_VIEW).setDataAndType(folder,android.provider.DocumentsContract.Document.MIME_TYPE_DIR);
    }
    boolean canChooseReceivedLocation(){
        return !getPackageManager().queryIntentActivities(receivedFolderIntent(),android.content.pm.PackageManager.MATCH_DEFAULT_ONLY).isEmpty();
    }
    void openReceivedLocation(boolean choose){
        Intent folder=receivedFolderIntent();
        var viewer=getPackageManager().resolveActivity(folder,android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
        boolean systemViewer=viewer!=null && viewer.activityInfo!=null && !"android".equals(viewer.activityInfo.packageName) &&
                (viewer.activityInfo.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM)!=0;
        if(choose || systemViewer){
            try{
                startActivity(choose?Intent.createChooser(folder,"选择文件管理器"):folder);
                return;
            }catch(ActivityNotFoundException|SecurityException unavailable){/* Fall back to the system file browser. */}
        }
        try{
            Intent browse=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                    .putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,folder.getData());
            startActivity(browse);
            toast("保存位置：下载/互传");
        }catch(ActivityNotFoundException|SecurityException noBrowser){downloads();}
    }
    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results){
        super.onRequestPermissionsResult(code,permissions,results);
        if(code==11)render(); // Only a user action in settings requests notification permission.
    }
    void scan(){startActivityForResult(new Intent(this,ScanActivity.class),1);}
    // ScanActivity explains and requests camera permission; manual pairing needs no camera.
    @Override protected void onResume(){
        super.onResume();app.screen=this;updateTextAction();app.foreground();history.checkAgain();render();
        if(visibleActivities.afterScan!=null && !visibleActivities.scanning()){
            long[] ids=visibleActivities.afterScan;visibleActivities.afterScan=null;
            showReceived(ids);
        }
        app.alerts.resume(this);opener.resume();scheduleBannerExpiry();
    }
    @Override protected void onDestroy(){
        receivedBanner.removeCallbacks(expireBanner);
        if(isFinishing())drafts.remove(stateKey);
        pendingUi.destroy();history.destroy();opener.destroy();super.onDestroy();
    }
    @Override protected void onPause(){
        if(app.screen==this){
            // Pairing can finish before the render posted by the worker reaches us.
            app.ensureBackground(this);
            app.screen=null;app.stopBackgroundIfIdle();
        }
        receivedBanner.removeCallbacks(expireBanner);
        super.onPause();
    }
    @Override protected void onNewIntent(Intent i){
        super.onNewIntent(i);dispatchIntent(i,false);render();
    }
    private void dispatchIntent(Intent i,boolean creating){
        if(i==null)return;
        if(!ReceiveAlerts.isOpen(i)){shared(i);return;}
        // Never replay notification taps on recreation. Only consume locally resolved IDs.
        setIntent(new Intent(this,MainActivity.class));
        long[] ids=app.alerts.consume(i);
        if(visibleActivities.scanning()){
            if(ids.length>0)visibleActivities.afterScan=ids;
            if(creating)finish(); // leave the existing scanner and its caller intact
            return;
        }
        if(ids.length==0)return;
        boolean typing=getCurrentFocus() instanceof EditText && (imeShown ||
                Build.VERSION.SDK_INT<30 && getSystemService(InputMethodManager.class).isActive());
        if(typing)showReceived(ids);else openReceived(ids);
    }
    private void openReceived(long[] ids){
        hideReceived();navigate(1);history.showReceived(ids);
    }
    void showReceived(long[] ids){
        if(ids==null || ids.length==0 || isFinishing() || isDestroyed())return;
        receivedIds=ids.clone();
        receivedBanner.setAccessibilityLiveRegion(receivedBanner.getVisibility()==View.VISIBLE?
                View.ACCESSIBILITY_LIVE_REGION_NONE:View.ACCESSIBILITY_LIVE_REGION_POLITE);
        receivedBanner.setText(ids.length>=500?"最近收到的 500 个文件　查看 ›":"已收到 "+ids.length+" 个文件　查看 ›");
        updateBanner();scheduleBannerExpiry();
    }
    private void hideReceived(){receivedIds=null;updateBanner();}
    private void updateBanner(){
        // On a short screen give the keyboard all the space it needs. The timeout
        // starts only when the button is actually available to the user.
        boolean fits=!imeShown || getResources().getConfiguration().screenHeightDp>=600;
        int visibility=receivedIds!=null && fits?View.VISIBLE:View.GONE;
        if(receivedBanner.getVisibility()==visibility)return;
        receivedBanner.setVisibility(visibility);
        scheduleBannerExpiry();renderNotice();
    }
    @Override public void onWindowFocusChanged(boolean focus){
        super.onWindowFocusChanged(focus);
        if(receivedBanner!=null)scheduleBannerExpiry();
    }
    private void scheduleBannerExpiry(){
        receivedBanner.removeCallbacks(expireBanner);
        if(receivedIds==null || receivedBanner.getVisibility()!=View.VISIBLE || app.screen!=this || !hasWindowFocus())return;
        AccessibilityManager manager=getSystemService(AccessibilityManager.class);
        int flags=AccessibilityManager.FLAG_CONTENT_TEXT|AccessibilityManager.FLAG_CONTENT_CONTROLS;
        receivedBanner.postDelayed(expireBanner,manager.getRecommendedTimeoutMillis(6000,flags));
    }
    void shared(Intent i){
        if(!Intent.ACTION_SEND.equals(i.getAction()) && !Intent.ACTION_SEND_MULTIPLE.equals(i.getAction()))return;
        navigate(0);pendingUi.handleShare(i);
    }
    ArrayList<Uri> uris(Intent i){
        ArrayList<Uri> result=new ArrayList<>();ClipData clip=i.getClipData();
        if(clip!=null){for(int n=0;n<clip.getItemCount();n++) result.add(clip.getItemAt(n).getUri());}
        else if(i.getData()!=null)result.add(i.getData());
        else if(Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())){
            ArrayList<Uri> list=i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);if(list!=null)result.addAll(list);
        }else result.add(i.getParcelableExtra(Intent.EXTRA_STREAM));
        result.removeIf(u->u==null || !"content".equals(u.getScheme()));return result;
    }
    protected void onActivityResult(int code,int result,Intent data){
        super.onActivityResult(code,result,data);
        if(code==FileOpener.INSTALL_PERMISSION){opener.afterSettings();return;}
        Lan chosenFor=pickerTarget;
        if(code==2)pickerTarget=null;
        if(code==1 && data!=null && data.getBooleanExtra("manual",false)){
            connectionSettings.manual();return;
        }
        if(result!=RESULT_OK || data==null){
            if(code==2)pendingUi.picked(new ArrayList<>(),chosenFor);
            return;
        }
        if(code==1){
            String qr=data.getStringExtra("qr");
            if(qr==null)return;
            String[] parts=qr.split("#",2);if(parts.length==2)app.connect(parts[0],parts[1]);
        }
        if(code==2){
            ArrayList<Uri> selected=uris(data);
            if((data.getFlags()&Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)!=0){
                for(Uri uri:selected)try{getContentResolver().takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION);}catch(SecurityException ignored){}
            }
            pendingUi.picked(selected,chosenFor);
        }
    }
    void copy(String text){
                try{((ClipboardManager)getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("互传",text));Toast.makeText(this,"已复制",Toast.LENGTH_SHORT).show();}
                catch(RuntimeException e){Toast.makeText(this,"复制失败，长日志请改传文件",Toast.LENGTH_LONG).show();}
    }
    private void renderNotes(JSONArray notes){
        noteRows.removeAllViews();
        int count=notes.length();
        // The protocol puts newest notes first. Show a compact excerpt, but always copy the full body.
        for(int i=0;i<(expanded?count:Math.min(count,2));i++){
            JSONObject note=notes.optJSONObject(i);if(note==null)continue;
            boolean sent=note.optBoolean("fromPhone");String text=note.optString("text");
            LinearLayout card=column(noteRows);card.setBackground(shape(sent?PALE:WHITE,14));pad(card,12,6);
            if(i>0)gap(card,8);
            LinearLayout caption=row(card);
            TextView source=label(caption,sent?"来自手机":"来自电脑",13);source.setTextColor(sent?BLUE:MUTED);flex(source);
            Button copy=action(caption,"复制全文",()->copy(text));tint(copy,sent?PALE:WHITE,BLUE);pad(copy,6,4);
            String preview=text.length()>500?text.substring(0,500)+"…":text;
            TextView body=label(card,preview,15);body.setTextIsSelectable(true);
            body.setMaxLines(4);body.setEllipsize(TextUtils.TruncateAt.END);
            body.setOnClickListener(v->body.setMaxLines(body.getMaxLines()==4?Integer.MAX_VALUE:4));
        }
        allNotes.setVisibility(count>2?View.VISIBLE:View.GONE);
        allNotes.setText(expanded?"收起较早文字":"查看较早的 "+Math.max(0,count-2)+" 条文字");
    }
    private void redrawHomeSelection(){
        if(homeSelection.active() && selectionFeed==null)selectionFeed=new ArrayList<>(app.records);
        if(!homeSelection.active())selectionFeed=null;
        homeTray.setVisibility(homeSelection.active()?View.GONE:View.VISIBLE);
        renderFiles(selectionFeed==null?app.records:selectionFeed);
    }
    private void renderFiles(List<FileHistory.Entry> records){
        feed.removeAllViews();
        homeSelection.available(!records.isEmpty());
        if(records.isEmpty()){
            TextView empty=label(feed,"选择文件、图片或视频，核对后发送",14);
            empty.setTextColor(MUTED);empty.setGravity(Gravity.CENTER);pad(empty,14,24);return;
        }
        for(int index=0;index<Math.min(8,records.size());index++){
            FileHistory.Entry file=records.get(index);
            LinearLayout line=row(feed);pad(line,compact()?10:12,9);
            line.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x202459dc),shape(WHITE,12),null));
            if(index>0)gap(line,2);
            if(!compact())fileBadge(line).setText(HistoryPage.fileFormat(file));
            LinearLayout info=column(line);flex(info);pad(info,0,2);
            if(!compact())((LinearLayout.LayoutParams)info.getLayoutParams()).setMarginStart(dp(12));
            TextView name=label(info,file.name,15);bold(name);pad(name,0,2);
            name.setMaxLines(2);name.setEllipsize(TextUtils.TruncateAt.END);
            String meta=file.direction()+" · "+(compact()?HistoryPage.fileFormat(file)+" · ":"")+FileHistory.size(file.bytes);
            TextView details=label(info,meta,13);details.setTextColor(MUTED);pad(details,0,2);
            line.setContentDescription(file.name+"，"+meta+"，点按打开，长按选择");line.setFocusable(true);
            line.setOnClickListener(v->{if(homeSelection.active())homeSelection.toggle(file);else opener.open(file);});
            line.setOnLongClickListener(v->{homeSelection.select(file);return true;});
            if(homeSelection.active()){
                line.setContentDescription(file.name+"，"+meta);
                if(homeSelection.contains(file))line.setBackground(shape(PALE,12));
                CheckBox check=new CheckBox(this);check.setMinWidth(dp(48));check.setMinHeight(dp(48));line.addView(check);
                homeSelection.bind(check,file);
                continue;
            }
            Button more=action(line,"⋮",()->homeSelection.select(file));tint(more,WHITE,MUTED);pad(more,0,0);more.setTextSize(22);
            more.setMinWidth(dp(48));more.setContentDescription("管理文件："+file.name);
            ((LinearLayout.LayoutParams)more.getLayoutParams()).leftMargin=dp(8);
        }
    }
    TextView fileBadge(LinearLayout parent){
        TextView kind=label(parent,"",12);
        kind.setLayoutParams(new LinearLayout.LayoutParams(-2,-2));
        kind.setMinWidth(dp(48));kind.setMinHeight(dp(44));pad(kind,7,6);
        kind.setGravity(Gravity.CENTER);kind.setBackground(shape(PALE,10));kind.setTextColor(BLUE);bold(kind);
        return kind;
    }
    private void updateFeed(Lan target){
        List<FileHistory.Entry> records=app.records;JSONArray notes=app.notes;
        if(shownPeer!=target){
            shownPeer=target;expanded=false;previous=null;
            if(page==0)timeline.post(()->timeline.scrollTo(0,0));
        }
        if(previous!=notes){previous=notes;renderNotes(notes);}
        if(previousFiles!=records){previousFiles=records;renderFiles(selectionFeed==null?records:selectionFeed);}
        String problem=app.historyError;
        if(!TextUtils.equals(historyNote.getText(),problem))historyNote.setText(problem);
        historyNote.setVisibility(problem.isEmpty()?View.GONE:View.VISIBLE);
    }
    private void renderDevice(Lan target){
        boolean active=target!=null && !target.control.stopped();
        String detail=app.status;
        boolean ready=active && (detail.startsWith("已连接") || detail.equals("已自动连接") || detail.equals("已配对"));
        String headline=detail;
        if(target==null){
            headline=app.paused?"已断开":app.remembered?"电脑离线":"未连接电脑";
        }else if(ready && !detail.contains(" · "))headline=detail+" · "+target.base;
        if(!TextUtils.equals(status.getText(),headline))status.setText(headline);
        status.setTextColor(ready?OK:MUTED);
        status.setContentDescription(target==null?headline+"，"+detail:headline+"，"+target.base);
        connect.setText(target==null?"连接设置":"设备详情");
        connect.setContentDescription(target==null?"查找电脑和连接设置":"查看电脑地址和连接设置："+target.base);
        offline.setVisibility(target==null?View.VISIBLE:View.GONE);
        boolean hasNotes=app.notes.length()!=0 || !app.latestText.isEmpty();
        notesSection.setVisibility(target!=null && hasNotes?View.VISIBLE:View.GONE);
        if(target==null){
            boolean known=app.remembered;
            offlineTitle.setText(known?(app.paused?"已暂停自动重连":"重新连接电脑"):"打开电脑端互传");
            offlineHint.setText(detail.equals("请连接同一 Wi-Fi，仅在可信网络使用")?
                "连接同一可信局域网，扫描电脑上的二维码。":detail);
            reconnect.setVisibility(known?View.VISIBLE:View.GONE);
            if(!Objects.equals(scanNow.getTag(),known)){
                scanNow.setTag(known);tint(scanNow,known?PALE:BLUE,known?BLUE:WHITE);
            }
        }
        JSONObject first=app.notes.optJSONObject(0);
        boolean latestOnTop=first!=null && !first.optBoolean("fromPhone");
        latest.setVisibility(target==null || app.latestText.isEmpty() || latestOnTop?View.GONE:View.VISIBLE);
    }
    private void renderNotice(){
        boolean waiting=pendingUi.hasPending();
        List<Transfers.UploadFailure> failed=app.uploadFailures;
        files.setVisibility(waiting?View.VISIBLE:View.GONE);
        if(waiting){
            String summary=pendingUi.summary();
            if(!TextUtils.equals(files.getText(),summary))files.setText(summary);
        }
        failures.setVisibility(!waiting && !failed.isEmpty()?View.VISIBLE:View.GONE);
        otherFailures.setVisibility(waiting && !failed.isEmpty()?View.VISIBLE:View.GONE);
        if(failures.getTag()!=failed){
            failures.setTag(failed);
            if(!failed.isEmpty()){
                String summary=recoverySummary(failed,false)+" · 查看 ›";
                boolean error=false;
                for(Transfers.UploadFailure item:failed)if(!item.receiptOnly && !item.recordOnly){error=true;break;}
                for(Button button:new Button[]{failures,otherFailures}){
                    tint(button,error?ALERT_BG:PALE,error?ALERT:BLUE);
                    button.setText(summary);
                }
            }
        }
        String message=app.event;
        boolean duplicate=receivedBanner.getVisibility()==View.VISIBLE && message.startsWith("已保存到 下载/互传 · ");
        boolean visible=!message.isEmpty() && !duplicate;
        boolean inWorkspace=waiting || !failed.isEmpty();
        event.setVisibility(visible && !inWorkspace?View.VISIBLE:View.GONE);
        workEvent.setVisibility(visible && inWorkspace?View.VISIBLE:View.GONE);
        TextView active=inWorkspace?workEvent:event;
        if(visible && !TextUtils.equals(active.getText(),message))active.setText(message);
    }
    void render(){
        Lan target=app.session;
        connectionSettings.render(target);
        renderDevice(target);
        pendingUi.onConnectionChanged(target);
        renderNotice();
        if(page==1)history.refresh();
        updateFeed(target);
        if(app.screen==this)app.ensureBackground(this);
    }
}

