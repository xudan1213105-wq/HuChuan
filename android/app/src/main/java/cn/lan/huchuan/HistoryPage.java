package cn.lan.huchuan;

import android.app.AlertDialog;
import android.content.*;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.Bundle;
import android.text.*;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.io.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import static cn.lan.huchuan.MainActivity.*;
import cn.lan.huchuan.FileHistory.Entry;

final class HistoryPage {
    private final MainActivity ui;
    final LinearLayout view;
    final EditText query;
    private static final String[] DIRECTIONS={"全部","已接收","已发送"};
    private static final int WARNING=0xffa83d26;
    private static final java.util.regex.Pattern SHORT_EXT=java.util.regex.Pattern.compile("[a-zA-Z0-9]{1,5}");
    private int styledDirection=-1,styledCategory=-1;
    final Button[] directions=new Button[DIRECTIONS.length], types=new Button[FileHistory.TYPES.length];
    final TextView empty,summary;
    final Button filters,clearQuery,clearType,reset,packages;
    private final Button emptyReset;
    private final LinearLayout controls,search,arrivalBar;
    final TextView notice;
    private long[] receivedIds; // null = regular history; empty = safe received-only fallback.
    private Bundle previousFilters;
    private final HorizontalScrollView activeBar;
    private final boolean narrow;
    private boolean restoring;
    private Anchor pendingAnchor;
    final Rows adapter=new Rows();
    final ListView list;
    final ReceiveSelection selection;
    private List<Entry> source;
    private String error;
    private int direction,category,generation,shown;
    private static final int PAGE=60;
    private volatile int searchToken;
    private Runnable queued;
    private Entry tail;
    final Button more;
    private LocalDate today;
    private final Map<Uri,String> availability=new HashMap<>();
    private final Set<Uri> checking=new HashSet<>();
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("HH:mm");
    HistoryPage(MainActivity activity){
        ui=activity;
        narrow=ui.compact();
        view=ui.column(null);ui.pad(view,narrow?12:16,12);
        arrivalBar=ui.row(view);arrivalBar.setBackground(ui.shape(PALE,14));ui.pad(arrivalBar,10,6);
        notice=ui.label(arrivalBar,"",14);ui.bold(notice);ui.flex(notice);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        Button back=ui.action(arrivalBar,"返回原列表",this::exitReceived);
        ui.tint(back,WHITE,BLUE);ui.pad(back,8,5);arrivalBar.setVisibility(View.GONE);
        search=ui.row(view);
        LinearLayout field=ui.row(search);ui.flex(field);field.setBackground(ui.shape(WHITE,12));
        query=ui.input(field,"搜索文件名");ui.flex(query);query.setBackground(null);ui.pad(query,12,8);
        query.setMinHeight(ui.dp(48));query.setSaveEnabled(false);
        clearQuery=ui.action(field,"×",()->query.setText(""));
        clearQuery.setContentDescription("清空搜索词");clearQuery.setTextSize(22);
        ui.tint(clearQuery,WHITE,MUTED);ui.pad(clearQuery,0,0);
        clearQuery.setMinWidth(ui.dp(48));clearQuery.setVisibility(View.GONE);
        query.setImeOptions(EditorInfo.IME_ACTION_SEARCH|EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        query.setOnEditorActionListener((v,action,event)->{
            if(action!=EditorInfo.IME_ACTION_SEARCH)return false;
            ui.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(query.getWindowToken(),0);
            query.clearFocus();return true;
        });
        filters=ui.action(search,"筛选",this::chooseFilters);filters.setMinWidth(ui.dp(48));
        ((LinearLayout.LayoutParams)filters.getLayoutParams()).setMarginStart(ui.dp(8));
        controls=ui.column(view);
        LinearLayout segment=ui.row(controls);segment.setBackground(ui.shape(WHITE,14));
        ui.gap(segment,8);ui.pad(segment,3,3);
        for(int i=0;i<directions.length;i++){
            int index=i;
            Button b=ui.action(segment,DIRECTIONS[i],()->{
                if(direction!=index){direction=index;filter();}
            });
            b.setContentDescription("传输方向，"+DIRECTIONS[i]);
            b.setTextSize(14);ui.flex(b);directions[i]=b;
        }
        activeBar=new HorizontalScrollView(ui);activeBar.setHorizontalScrollBarEnabled(false);
        controls.addView(activeBar,-1,-2);ui.gap(activeBar,8);
        LinearLayout tags=ui.row(null);activeBar.addView(tags);
        clearType=ui.action(tags,"",()->{category=0;filter();});
        reset=ui.action(tags,"重置",this::resetFilters);
        reset.setContentDescription("清除搜索和全部筛选");ui.tint(reset,BG,MUTED);
        for(Button b:new Button[]{clearType,reset}){
            b.setTextSize(13);b.setMinWidth(ui.dp(48));ui.pad(b,10,5);
            ((LinearLayout.LayoutParams)b.getLayoutParams()).setMarginEnd(ui.dp(6));
        }
        LinearLayout summaryRow=ui.row(view);
        summaryRow.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        summary=ui.label(summaryRow,"",13);ui.flex(summary);summary.setTextColor(MUTED);ui.pad(summary,2,4);
        packages=ui.action(summaryRow,"安装包",()->{direction=1;category=5;filter();});
        ui.tint(packages,BG,BLUE);
        // The same filter sheet also carries direction when the keyboard leaves little height.
        view.addOnLayoutChangeListener((v,l,t,r,b,oldL,oldT,oldR,oldB)->{
            if(b<=t)return;
            boolean compactHeight=b-t<ui.dp(narrow?344:300);
            controls.setVisibility(compactHeight || receivedIds!=null?View.GONE:View.VISIBLE);
            updateSummaryVisibility();
        });
        summary.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        list=new ListView(ui);list.setAdapter(adapter);list.setDivider(null);list.setDividerHeight(ui.dp(8));
        view.addView(list);ui.stretch(list,0);
        ScrollView placeholder=new ScrollView(ui);placeholder.setFillViewport(true);
        LinearLayout message=ui.column(null);message.setGravity(Gravity.CENTER);placeholder.addView(message);
        empty=ui.label(message,"",15);empty.setGravity(Gravity.CENTER);empty.setTextColor(MUTED);
        empty.setLineSpacing(ui.dp(5),1f);ui.pad(empty,8,12);
        emptyReset=ui.action(message,"清除搜索和筛选",this::resetFilters);
        ui.tint(emptyReset,BLUE,WHITE);emptyReset.setVisibility(View.GONE);
        view.addView(placeholder);ui.stretch(placeholder,0);list.setEmptyView(placeholder);
        more=ui.action(view,"加载更多",()->loadPage(searchToken,tail));more.setVisibility(View.GONE);
        more.setMinHeight(ui.dp(48));ui.gap(more,8);
        selection=new ReceiveSelection(ui,summaryRow,view,adapter::notifyDataSetChanged,this::selectAllReceived,
                ids->{if(!ids.isEmpty())filter(anchor());});
        selection.all.setContentDescription("全选当前筛选的收件");
        list.setOnItemClickListener((p,v,i,id)->{
            Entry entry=(Entry)adapter.getItem(i);
            if(selection.active())selection.toggle(entry);else ui.opener.open(entry);
        });
        list.setOnItemLongClickListener((p,v,i,id)->{
            if(!selection.active())options((Entry)adapter.getItem(i));return true;
        });
        query.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(Editable s){if(!restoring)filter();}
        });
    }
    private void updateChoices(){
        clearQuery.setVisibility(query.length()>0?View.VISIBLE:View.GONE);
        if(styledDirection==direction && styledCategory==category)return;
        styledDirection=direction;styledCategory=category;
        for(int i=0;i<directions.length;i++){
            boolean active=i==direction;
            Button b=directions[i];b.setSelected(active);
            String label=narrow && i!=0?DIRECTIONS[i].substring(1):DIRECTIONS[i];
            b.setText((active?"✓ ":"")+label);
            ui.tint(b,active?BLUE:WHITE,active?WHITE:MUTED);ui.pad(b,3,5);
        }
        int count=(direction!=0?1:0)+(category!=0?1:0);
        filters.setSelected(count>0);filters.setText(count==0?"筛选":"筛选 "+count);
        filters.setContentDescription("筛选，"+DIRECTIONS[direction]+"，"+FileHistory.TYPES[category]);
        ui.tint(filters,count>0?BLUE:PALE,count>0?WHITE:BLUE);ui.pad(filters,narrow?7:12,5);
        // The segmented control already shows direction; “全部” clears just that choice.
        activeBar.setVisibility(category==0?View.GONE:View.VISIBLE);
        clearType.setText(FileHistory.TYPES[category]+" ×");
        clearType.setContentDescription("移除类型筛选："+FileHistory.TYPES[category]);
        activeBar.scrollTo(0,0);
    }
    private void resetFilters(){
        direction=category=0;
        if(query.length()>0)query.setText("");else filter();
    }
    private RadioGroup radioChoices(LinearLayout parent,String title,String[] labels,int selected,Button[] bindings){
        TextView heading=ui.label(parent,title,14);ui.bold(heading);heading.setAccessibilityHeading(true);
        RadioGroup group=new RadioGroup(ui);parent.addView(group,-1,-2);
        for(int i=0;i<labels.length;i++){
            RadioButton option=new RadioButton(ui);option.setId(View.generateViewId());
            option.setText(labels[i]);option.setTextColor(INK);option.setMinHeight(ui.dp(48));
            group.addView(option,-1,-2);
            if(bindings!=null)bindings[i]=option;
            if(i==selected)group.check(option.getId());
        }
        return group;
    }
    private static int selected(RadioGroup group){
        return group.indexOfChild(group.findViewById(group.getCheckedRadioButtonId()));
    }
    private void chooseFilters(){
        ui.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(query.getWindowToken(),0);
        query.clearFocus();
        ScrollView scroll=new ScrollView(ui);LinearLayout panel=ui.column(null);scroll.addView(panel);ui.pad(panel,20,6);
        RadioGroup dirs=radioChoices(panel,"传输方向",DIRECTIONS,direction,null);
        RadioGroup kinds=radioChoices(panel,"文件类型",FileHistory.TYPES,category,types);
        // Only Apply commits the draft choices; Back and Cancel preserve the current page.
        AlertDialog sheet=new AlertDialog.Builder(ui).setTitle("筛选文件").setView(scroll)
            .setPositiveButton("应用",(dialog,which)->{
                int dir=selected(dirs),type=selected(kinds);
                if(dir<0 || type<0 || (dir==direction && type==category))return;
                direction=dir;category=type;filter();
            }).setNegativeButton("取消",null)
            .setNeutralButton("重置",null).create();
        sheet.show();
        sheet.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v->{
            dirs.check(dirs.getChildAt(0).getId());kinds.check(kinds.getChildAt(0).getId());
        });
        if(sheet.getWindow()!=null)sheet.getWindow().setGravity(Gravity.BOTTOM);
    }
    // A provider refresh on return from another app must not jump to page one.
    // Save only a small cursor, not file URIs, loaded entries, or preview contents.
    private static final class Anchor {
        final long id;
        final int position,top,loaded;
        Anchor(long id,int position,int top,int loaded){
            this.id=id;this.position=position;this.top=top;this.loaded=loaded;
        }
    }
    private Anchor anchor(){
        if(pendingAnchor!=null)return pendingAnchor;
        int pos=list.getFirstVisiblePosition();
        if(pos<0 || pos>=adapter.getCount() || list.getChildCount()==0)return null;
        int child=0;
        // A group heading is not stable if date labels change at midnight.
        if(pos>0 && !adapter.isEnabled(pos) && list.getChildCount()>1 && pos+1<adapter.getCount()){
            pos++;child++;
        }
        Object item=adapter.getItem(pos);
        return new Anchor(item instanceof Entry e?e.id:-1,pos,
                list.getChildAt(child).getTop()-list.getPaddingTop(),shown);
    }
    private Bundle captureFilters(){
        Bundle snapshot=new Bundle();
        snapshot.putInt("direction",direction);snapshot.putInt("category",category);
        snapshot.putString("query",query.getText().toString());
        Anchor a=anchor();
        if(a!=null){
            snapshot.putLong("id",a.id);snapshot.putInt("position",a.position);
            snapshot.putInt("top",a.top);snapshot.putInt("loaded",a.loaded);
        }
        return snapshot;
    }
    private static Bundle bounded(Bundle snapshot){
        // Do not amplify a pasted log into an oversized saved-instance parcel.
        Bundle copy=new Bundle(snapshot);
        if(copy.getString("query","").length()>512)copy.remove("query");
        return copy;
    }
    void save(Bundle state){
        state.putBundle("history.filters",bounded(captureFilters()));
        if(receivedIds!=null){
            state.putLongArray("history.received",receivedIds.clone());
            state.putBundle("history.previous",bounded(previousFilters));
        }
    }
    void restore(Bundle state){
        Bundle saved=state.getBundle("history.filters");if(saved==null)return;
        previousFilters=state.getBundle("history.previous");
        if(previousFilters!=null)receivedIds=validIds(state.getLongArray("history.received"));
        applyFilters(saved);
        updateMode();
    }
    private void applyFilters(Bundle saved){
        pendingAnchor=null;
        direction=Math.max(0,Math.min(directions.length-1,saved.getInt("direction")));
        category=Math.max(0,Math.min(types.length-1,saved.getInt("category")));
        restoring=true;
        try{query.setText(saved.getString("query",""));query.setSelection(query.length());}
        finally{restoring=false;}
        if(saved.containsKey("id"))pendingAnchor=new Anchor(saved.getLong("id"),saved.getInt("position"),
                saved.getInt("top"),saved.getInt("loaded"));
        source=null;updateChoices();
    }
    private static long[] validIds(long[] ids){
        if(ids==null || ids.length>FileHistory.BATCH_LIMIT)return new long[0];
        return Arrays.stream(ids).filter(id->id>0).distinct().toArray();
    }
    boolean receivedScoped(){return receivedIds!=null;}
    private void updateMode(){
        boolean scoped=receivedIds!=null;
        arrivalBar.setVisibility(scoped?View.VISIBLE:View.GONE);
        search.setVisibility(scoped?View.GONE:View.VISIBLE);
        packages.setVisibility(scoped?View.GONE:View.VISIBLE);
        boolean shortView=view.getHeight()>0 && view.getHeight()<ui.dp(narrow?344:300);
        controls.setVisibility(scoped || shortView?View.GONE:View.VISIBLE);
        if(scoped)notice.setText(receivedIds.length==0?"提醒已失效或记录已移除，已显示全部已接收文件":"正在定位本批收件…");
        ui.updateBackHandling();
    }
    void showReceived(long[] ids){
        selection.close();
        if(receivedIds==null)previousFilters=captureFilters();
        receivedIds=validIds(ids);
        Bundle incoming=new Bundle();incoming.putInt("direction",1);
        applyFilters(incoming);updateMode();
        source=ui.app.records;error=ui.app.historyError;
        filter(null);
    }
    boolean exitReceived(){
        if(receivedIds==null)return false;
        selection.close();
        receivedIds=null;
        applyFilters(previousFilters);previousFilters=null;updateMode();
        adapter.items.clear();tail=null;shown=0;adapter.notifyDataSetChanged();
        source=ui.app.records;error=ui.app.historyError;
        filter(pendingAnchor);
        return true;
    }
    private void restorePosition(){
        Anchor a=pendingAnchor;
        if(a==null){list.setSelection(0);return;}
        if(adapter.getCount()==0)return; // The initial database snapshot may still be in flight.
        pendingAnchor=null;
        int pos=Math.max(0,Math.min(a.position,adapter.getCount()-1));
        if(a.id>=0)for(int i=0;i<adapter.getCount();i++){
            if(adapter.getItem(i) instanceof Entry e && e.id==a.id){pos=i;break;}
        }
        list.setSelectionFromTop(pos,a.top);
    }
    void refresh(){
        if(source==ui.app.records && Objects.equals(error,ui.app.historyError) && LocalDate.now().equals(today))return;
        Anchor current=anchor();
        error=ui.app.historyError;source=ui.app.records;filter(current);
    }
    void checkAgain(){generation++;checking.clear();availability.clear();adapter.notifyDataSetChanged();}
    private void filter(){selection.close();filter(null);}
    private void selectAllReceived(){
        int request=selection.beginSelectAll();
        int kind=category;String term=query.getText().toString();long[] batch=receivedIds;
        long selectedAt=System.currentTimeMillis();
        ui.app.media.execute(()->{
            List<Entry> matching=null;
            try{
                matching=batch==null?ui.app.database.page(1,kind,term,null,Integer.MAX_VALUE):
                        ui.app.database.receivedPage(batch,null,FileHistory.BATCH_LIMIT);
                matching.removeIf(entry->entry.time>selectedAt);
            }catch(RuntimeException failure){matching=null;}
            List<Entry> result=matching;
            ui.runOnUiThread(()->{
                if(!ui.isDestroyed() && !ui.isFinishing())selection.finishSelectAll(request,result);
            });
        });
    }
    private void filter(Anchor keep){
        pendingAnchor=keep;updateChoices();
        today=LocalDate.now();
        String keyword=query.getText().toString();
        int current=++searchToken;
        if(queued!=null)ui.app.main.removeCallbacks(queued);
        List<Entry> recent=ui.app.records;
        more.setVisibility(View.GONE);
        if(receivedIds!=null){
            // The home feed contains just eight rows and may be cold on process start.
            // Always resolve notification targets against the durable history instead.
            if(keep==null){adapter.items.clear();tail=null;shown=0;adapter.notifyDataSetChanged();}
            updateSummary(true);loadPage(current,null);return;
        }
        // Preserve visible rows during refresh; only new filter requests jump to the top.
        if(keep==null || recent.size()<8){
            adapter.items.clear();tail=null;shown=0;
            for(Entry entry:recent)if(entry.matches(direction,category,keyword))append(entry);
            adapter.notifyDataSetChanged();restorePosition();
        }
        updateSummary(recent.size()>=8);
        if(recent.size()>=8){
            queued=()->loadPage(current,null);
            ui.app.main.postDelayed(queued,keyword.isEmpty() || keep!=null?0:180);
        }
    }
    private void append(Entry entry){
        LocalDate day=entry.date().toLocalDate();
        if(tail==null || !tail.date().toLocalDate().equals(day))adapter.items.add(FileHistory.day(day,today));
        adapter.items.add(entry);tail=entry;shown++;
    }
    private void updateSummaryVisibility(){
        boolean shortView=view.getHeight()>0 && view.getHeight()<ui.dp(174);
        boolean visible=summary.length()!=0 && (!shortView || summary.getCurrentTextColor()==WARNING);
        summary.setVisibility(visible?View.VISIBLE:View.GONE);
    }
    private void updateSummary(boolean searching){
        selection.available(direction!=2 && (receivedIds==null || receivedIds.length>0) &&
                adapter.items.stream().anyMatch(item->item instanceof Entry entry && entry.receivedDownload()));
        boolean failure=!ui.app.historyError.isEmpty();
        summary.setTextColor(failure?WARNING:MUTED);
        String count=(more.getVisibility()==View.VISIBLE?"已显示 ":"共 ")+shown+" 条";
        // Empty state and the notification banner each supply their own status.
        summary.setText(failure?ui.app.historyError:shown==0 || receivedIds!=null?"":
                searching?"正在查找…":count);
        updateSummaryVisibility();
        boolean noHistory=ui.app.records.isEmpty();
        empty.setText(searching?"正在查找文件…":failure && noHistory?"暂时无法读取历史记录":
                noHistory?"暂无文件记录":"没有匹配的文件");
        emptyReset.setVisibility(!searching && !noHistory && shown==0 &&
                (direction!=0 || category!=0 || query.length()>0)?View.VISIBLE:View.GONE);
        if(receivedIds!=null){
            emptyReset.setVisibility(View.GONE);
            if(!searching){
                if(shown==0)empty.setText("暂无已接收文件");
                if(receivedIds.length>0){
                    boolean next=more.getVisibility()==View.VISIBLE;
                    int missing=next?0:Math.max(0,receivedIds.length-shown);
                    notice.setText("本批收件 · "+(next?"已显示 ":"")+shown+" 个文件"+
                            (missing==0?"":"，另 "+missing+" 条记录已失效"));
                }
            }
        }
    }
    private void loadPage(int request,Entry cursor){
        if(request!=searchToken || ui.isDestroyed() || ui.isFinishing())return;
        int dir=direction,kind=category;
        // Ordinary requests remain 60 rows plus a lookahead; a refresh restores at most
        // the window the user already loaded, so further pagination has the correct tail.
        int limit=cursor==null && pendingAnchor!=null?Math.max(PAGE,pendingAnchor.loaded):PAGE;
        String term=query.getText().toString();
        long[] batch=receivedIds;
        more.setEnabled(false);more.setText("正在加载…");
        ui.app.media.execute(()->{
            if(request!=searchToken)return;
            List<Entry> page;
            boolean fallback;
            try{
                FileHistory db=ui.app.database;
                if(batch==null){
                    fallback=false;page=db.page(dir,kind,term,cursor,limit+1);
                }else if(batch.length==0){
                    fallback=false;page=db.page(1,0,"",cursor,limit+1);
                }else{
                    List<Entry> matches=db.receivedPage(batch,cursor,limit+1);
                    fallback=cursor==null && matches.isEmpty();
                    page=fallback?db.page(1,0,"",null,limit+1):matches;
                }
            }
            catch(RuntimeException error){
                ui.runOnUiThread(()->{
                    if(request!=searchToken || ui.isDestroyed() || ui.isFinishing())return;
                    summary.setTextColor(WARNING);summary.setText("未能加载历史文件");
                    updateSummaryVisibility();
                    empty.setText("请点下方的「重试」重新加载");emptyReset.setVisibility(View.GONE);
                    more.setEnabled(true);more.setVisibility(View.VISIBLE);more.setText("重试");
                    more.setOnClickListener(v->loadPage(request,cursor));
                });
                return;
            }
            ui.runOnUiThread(()->{
                if(request!=searchToken || ui.isDestroyed() || ui.isFinishing())return;
                if(fallback){selection.close();receivedIds=new long[0];updateMode();}
                if(cursor==null){adapter.items.clear();tail=null;shown=0;}
                for(int i=0;i<Math.min(limit,page.size());i++)append(page.get(i));
                more.setEnabled(true);more.setText("加载更多");
                more.setVisibility(page.size()>limit?View.VISIBLE:View.GONE);
                more.setOnClickListener(v->loadPage(request,tail));
                updateSummary(false);adapter.notifyDataSetChanged();
                if(cursor==null)restorePosition();
            });
        });
    }
    void destroy(){
        searchToken++;generation++;
        if(queued!=null)ui.app.main.removeCallbacks(queued);
    }
    private String probe(Entry entry){
        try(AssetFileDescriptor fd=ui.getContentResolver().openAssetFileDescriptor(entry.uri,"r")){
            return fd==null?"暂不可用":"";
        }catch(SecurityException e){return "读取权限已失效";}
        catch(FileNotFoundException e){return "文件不存在或已移动";}
        catch(IOException|RuntimeException e){return "暂不可用";}
    }
    private void check(Entry entry,Runnable action){
        if(action==null && (availability.containsKey(entry.uri)||!checking.add(entry.uri)))return;
        int token=generation;
        ui.app.media.execute(()->{
            String reason=probe(entry);
            ui.runOnUiThread(()->{
                if(ui.isDestroyed() || ui.isFinishing() || token!=generation)return;
                checking.remove(entry.uri);
                String previous=availability.put(entry.uri,reason);
                if(!reason.equals(previous==null?"":previous))adapter.notifyDataSetChanged();
                if(action==null)return;
                if(!reason.isEmpty()){ui.toast(reason+"，请重新选择原文件");return;}
                try{action.run();}catch(ActivityNotFoundException|SecurityException|IllegalArgumentException e){
                    new AlertDialog.Builder(ui).setMessage("没有能打开此文件的应用，或文件已移走。")
                        .setPositiveButton("系统下载",(d,w)->ui.downloads()).setNegativeButton("关闭",null).show();
                }
            });
        });
    }
    void options(Entry file){
        if(!file.sent){
            List<String> actions=new ArrayList<>();
            List<Runnable> run=new ArrayList<>();
            actions.add("打开文件位置");run.add(()->ui.openReceivedLocation(false));
            if(ui.canChooseReceivedLocation()){
                actions.add("选择文件管理器");run.add(()->ui.openReceivedLocation(true));
            }
            if(file.receivedDownload()){
                actions.add("删除文件");run.add(()->ReceiveSelection.confirm(ui,Collections.singletonList(file),
                        entries->ui.app.deleteReceivedFiles(entries,ids->{if(!ui.isDestroyed())filter(anchor());})));
            }
            new AlertDialog.Builder(ui).setTitle(file.name).setItems(actions.toArray(new String[0]),
                    (dialog,index)->run.get(index).run()).setNegativeButton("关闭",null).show();
            return;
        }
        Lan target=ui.app.session;
        List<CharSequence> items=new ArrayList<>(Arrays.asList("打开","分享原文件",
                target==null?"去连接电脑":"重新发送","文件详情","仅移除记录"));
        new AlertDialog.Builder(ui).setTitle(file.name).setItems(items.toArray(new CharSequence[0]),(dialog,index)->{
            switch(index){
                case 0:ui.opener.open(file);break;
                case 1:check(file,()->{
                    Intent share=new Intent(Intent.ACTION_SEND).setType(file.type(ui.getContentResolver()))
                        .putExtra(Intent.EXTRA_STREAM,file.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    share.setClipData(ClipData.newRawUri(file.name,file.uri));ui.startActivity(Intent.createChooser(share,"分享原文件"));
                });break;
                case 2:
                    if(target==null){ui.navigate(2);return;}
                    if(target!=ui.app.session || target.control.stopped()){ui.toast("连接已更换，请重新选择目标");return;}
                    check(file,()->{
                        if(target!=ui.app.session || target.control.stopped()){ui.toast("连接已更换，文件未发送");return;}
                        // Use the same explicit destination review as a fresh file selection.
                        ui.navigate(0);
                        ui.pendingUi.picked(new ArrayList<>(Collections.singletonList(file.uri)),target);
                    });break;
                case 3:
                    String details="文件名："+file.name+"\n"+file.direction()+" · "+FileHistory.TYPES[FileHistory.type(file.name)]+"\n"+
                        FileHistory.size(file.bytes)+"\n"+file.date().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))+
                        "\n"+(file.sent?"来源：手机选择的文件":"保存位置：下载/互传")+"\n"+availability.getOrDefault(file.uri,"");
                    new AlertDialog.Builder(ui).setTitle("文件详情").setMessage(details).setPositiveButton("关闭",null).show();break;
                case 4:confirmSentRemoval(file);break;
            }
        }).setNegativeButton("关闭",null).show();
    }
    private void confirmSentRemoval(Entry file){
        new AlertDialog.Builder(ui).setTitle("仅移除这条记录？")
            .setMessage("「"+file.name+"」\n只移除这条历史记录，手机和电脑上的文件都保留。")
            .setNegativeButton("取消",null).setPositiveButton("仅移除记录",(d,w)->ui.app.forgetSentFile(file)).show();
    }
    final class Rows extends BaseAdapter {
        final ArrayList<Object> items=new ArrayList<>();
        public int getCount(){return items.size();}
        public Object getItem(int position){return items.get(position);}
        public long getItemId(int position){return position;}
        public boolean areAllItemsEnabled(){return false;}
        public boolean isEnabled(int position){return getItem(position) instanceof Entry;}
        public int getViewTypeCount(){return 2;}
        public int getItemViewType(int position){return isEnabled(position)?1:0;}
        public View getView(int position,View recycled,ViewGroup parent){
            if(!isEnabled(position)){
                TextView header=recycled==null?new TextView(ui):(TextView)recycled;
                header.setAccessibilityHeading(true);header.setTextColor(MUTED);header.setTextSize(13);
                header.setText((String)getItem(position));ui.pad(header,2,4);ui.bold(header);return header;
            }
            Entry entry=(Entry)getItem(position);
            Row row=recycled==null?new Row():(Row)recycled.getTag();
            String categoryName=FileHistory.TYPES[FileHistory.type(entry.name)];
            // Keep the extension visible even when a long name takes up both lines.
            int dot=entry.name.lastIndexOf('.');
            String suffix=dot>=0?entry.name.substring(dot+1):"";
            String format=SHORT_EXT.matcher(suffix).matches()?suffix.toUpperCase(Locale.ROOT):categoryName;
            String clock=TIME.format(entry.date()),size=FileHistory.size(entry.bytes);
            row.kind.setText(format);row.name.setText(entry.name);
            row.detail.setText(entry.direction()+"  ·  "+(narrow?format+"  ·  ":"")+size+"  ·  "+clock);
            String state=availability.getOrDefault(entry.uri,"");
            row.problem.setVisibility(state.isEmpty()?View.GONE:View.VISIBLE);row.problem.setText(state);
            row.card.setContentDescription(entry.name+"，"+categoryName+"，"+entry.direction()+"，"+size+"，"+clock+
                    (state.isEmpty()?"":"，"+state)+"，点击打开，长按管理");
            row.menu.setContentDescription("更多操作："+entry.name);
            row.menu.setOnClickListener(v->options(entry));
            row.menu.setVisibility(selection.active()?View.GONE:View.VISIBLE);
            selection.bind(row.check,entry);
            if(selection.active())row.card.setContentDescription(entry.name+"，"+size);
            // A notification opens a list only, not a URI/descriptor or an installer.
            if(receivedIds==null)check(entry,null);
            return row.card;
        }
    }
    final class Row {
        final LinearLayout card=ui.row(null);
        final TextView kind,name,detail,problem;
        final Button menu;
        final CheckBox check;
        Row(){
            card.setTag(this);card.setMinimumHeight(ui.dp(76));card.setScreenReaderFocusable(true);
            card.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x202459dc),ui.shape(WHITE,14),null));
            ui.pad(card,12,12);
            kind=ui.label(card,"",12);kind.setLayoutParams(new LinearLayout.LayoutParams(-2,-2));
            kind.setMinWidth(ui.dp(48));kind.setMinHeight(ui.dp(44));ui.pad(kind,7,6);
            kind.setGravity(Gravity.CENTER);kind.setBackground(ui.shape(PALE,10));kind.setTextColor(BLUE);ui.bold(kind);
            if(narrow)kind.setVisibility(View.GONE);
            LinearLayout info=ui.column(card);ui.flex(info);
            if(!narrow)((LinearLayout.LayoutParams)info.getLayoutParams()).setMarginStart(ui.dp(12));
            name=ui.label(info,"",16);ui.pad(name,0,1);ui.bold(name);
            name.setMaxLines(2);name.setEllipsize(TextUtils.TruncateAt.END);
            detail=ui.label(info,"",13);ui.pad(detail,0,1);detail.setTextColor(MUTED);
            problem=ui.label(info,"",13);ui.pad(problem,0,1);problem.setTextColor(WARNING);
            menu=ui.action(card,"⋮",()->{});
            ui.tint(menu,WHITE,MUTED);ui.pad(menu,0,0);menu.setTextSize(22);
            menu.setMinWidth(ui.dp(48));menu.setMinHeight(ui.dp(48));
            // Keep ListView's tap/long press on the rest of the row while exposing a
            // separate, independently named accessibility action on the trailing button.
            menu.setFocusable(false);menu.setFocusableInTouchMode(false);
            menu.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            check=new CheckBox(ui);check.setMinWidth(ui.dp(48));check.setMinHeight(ui.dp(48));
            check.setFocusable(false);check.setVisibility(View.GONE);card.addView(check);
        }
    }
}
