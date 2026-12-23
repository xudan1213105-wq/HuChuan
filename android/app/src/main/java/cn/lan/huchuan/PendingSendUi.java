package cn.lan.huchuan;

import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static cn.lan.huchuan.MainActivity.*;

/** Review is not a transfer. Only an explicit tap for the displayed session can enqueue files. */
final class PendingSendUi {
    private static final int CAUTION=0xff963f24, PAGE=8;
    private static final String KEY="reviewState";
    private final MainActivity ui;
    private final ExecutorService metadata=Executors.newSingleThreadExecutor();
    private final Map<Uri,Info> info=new HashMap<>();
    private final ArrayDeque<Batch> incoming=new ArrayDeque<>();
    private final String stateKey=UUID.randomUUID().toString();
    private String shared="";
    private WeakReference<Lan> expected;
    private boolean showWhenReady, returnAfterConnect, destroyed;
    private int offset;
    private AlertDialog dialog;
    private CancellationSignal scan;
    private TextView receiver, warning, totals;
    private LinearLayout rows;
    private Button primary, reread;
    private Lan displayed;
    private boolean recheck;

    private static final class Batch {
        final ArrayList<Uri> files;
        final String text;
        final WeakReference<Lan> target;
        Batch(Collection<Uri> files,String text,WeakReference<Lan> target){
            this.files=new ArrayList<>(new LinkedHashSet<>(files));
            this.text=text;this.target=target;
        }
    }

    private static final class Saved {
        final Batch batch;
        final ArrayDeque<Batch> incoming;
        final boolean open, waiting;
        Saved(PendingSendUi p){
            batch=new Batch(p.ui.pending,p.shared,p.expected);
            incoming=new ArrayDeque<>(p.incoming);
            open=p.showWhenReady || p.dialog!=null && p.dialog.isShowing();
            waiting=p.returnAfterConnect;
        }
    }

    // No URI lists, shared text, credentials or live session objects in saved instance state.
    private static final LinkedHashMap<String,Saved> saved=new LinkedHashMap<>();
    void save(Bundle state){
        if(!hasPending()){saved.remove(stateKey);return;}
        saved.put(stateKey,new Saved(this));
        while(saved.size()>4)saved.remove(saved.keySet().iterator().next());
        state.putString(KEY,stateKey);
    }
    void restore(Bundle state){
        if(state==null || !state.containsKey(KEY))return;
        Saved snapshot=saved.remove(state.getString(KEY));
        if(snapshot==null){ui.toast("待发内容已失效，请重新选择或分享");return;}
        ui.pending.clear();ui.pending.addAll(snapshot.batch.files);
        shared=snapshot.batch.text;expected=snapshot.batch.target;
        incoming.addAll(snapshot.incoming);
        showWhenReady=snapshot.open;returnAfterConnect=snapshot.waiting;
    }

    PendingSendUi(MainActivity ui){this.ui=ui;}
    boolean hasPending(){return !ui.pending.isEmpty() || !shared.isEmpty() || !incoming.isEmpty();}
    String summary(){
        return "核对待发 · "+describe(ui.pending.size(),shared)+(incoming.isEmpty()?"":" · 有新选择");
    }
    private static String describe(int count,String text){
        if(count==0)return text.isEmpty()?"暂无内容":"分享文字";
        return count+" 个文件"+(text.isEmpty()?"":"和分享文字");
    }
    private static WeakReference<Lan> bind(Lan target){return target==null?null:new WeakReference<>(target);}
    private Lan current(){
        Lan target=ui.app.session;
        return target!=null && !target.control.stopped()?target:null;
    }

    boolean handleShare(Intent intent){
        if(intent==null || !(Intent.ACTION_SEND.equals(intent.getAction()) || Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())))return false;
        ArrayList<Uri> files;
        String text;
        try {
            files=ui.uris(intent);
            CharSequence extra=intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            text=extra==null?"":extra.toString();
        }catch(RuntimeException badShare){ui.toast("无法读取这次分享，原待发内容已保留");return true;}
        if(files.isEmpty() && text.isEmpty()){ui.toast("未找到可用的分享内容");return true;}
        accept(new Batch(files,text,bind(current())));
        return true;
    }
    void picked(ArrayList<Uri> selected,Lan originalTarget){
        if(selected==null || selected.isEmpty()){if(hasPending())review();return;}
        accept(new Batch(selected,"",bind(originalTarget)));
    }
    private void accept(Batch next){
        if(hasPending())incoming.addLast(next);
        else {ui.pending.addAll(next.files);shared=next.text;expected=next.target;}
        changed();
    }
    private void merge(boolean replace){
        Batch add=incoming.removeFirst();
        if(replace){ui.pending.clear();info.clear();shared="";expected=add.target;}
        LinkedHashSet<Uri> unique=new LinkedHashSet<>(ui.pending);
        unique.addAll(add.files);
        ui.pending.clear();ui.pending.addAll(unique);
        if(!add.text.isEmpty())shared=shared.isEmpty()?add.text:shared+"\n"+add.text;
        if(expected==null)expected=add.target;
        else if(add.target!=null && expected.get()!=add.target.get())expected=new WeakReference<>(null);
        offset=0;changed();
    }

    void review(){
        if(!hasPending() || destroyed)return;
        returnAfterConnect=false;showWhenReady=true;
        onConnectionChanged(ui.app.session);
    }
    private void changed(){
        close();
        if(!hasPending()){expected=null;returnAfterConnect=false;offset=0;info.clear();}
        ui.render();
        if(hasPending())review();
    }
    void onConnectionChanged(Lan ignored){
        if(destroyed || ui.isFinishing() || ui.isDestroyed() || ui.app.screen!=ui)return;
        if(returnAfterConnect){
            if(ui.page!=2)returnAfterConnect=false;
            else if(current()!=null){
                returnAfterConnect=false;showWhenReady=true;ui.navigate(0);
            }
        }
        if(showWhenReady && hasPending() && ui.page==0){
            showWhenReady=false;
            if(dialog==null || !dialog.isShowing())show();
        }
        if(dialog!=null && dialog.isShowing() && primary!=null)refreshReceiver();
    }

    private void close(){
        AlertDialog old=dialog;dialog=null;
        primary=null;displayed=null;
        if(old!=null)old.dismiss();
        if(scan!=null){scan.cancel();scan=null;}
    }
    void destroy(){
        destroyed=true;close();metadata.shutdownNow();
        if(ui.isFinishing())saved.remove(stateKey);
    }

    private void show(){
        ScrollView scroll=new ScrollView(ui);
        LinearLayout box=ui.column(null);scroll.addView(box);
        ui.pad(box,ui.compact()?14:22,12);
        if(!incoming.isEmpty()){
            Batch next=incoming.peekFirst();
            ui.label(box,"已有待发："+describe(ui.pending.size(),shared),15);
            ui.bold(ui.label(box,"本次新增："+describe(next.files.size(),next.text),16));
            ui.label(box,"追加会合并相同文件。替换只影响待发内容，不改原文字草稿。",14).setTextColor(MUTED);
            Button append=ui.action(box,"追加到待发",()->merge(false));ui.tint(append,BLUE,WHITE);
            ui.gap(ui.action(box,"替换待发",()->merge(true)),8);
            ui.gap(ui.action(box,"不添加",()->{incoming.removeFirst();changed();}),8);
        }else{
            LinearLayout target=ui.column(box);ui.pad(target,14,9);target.setBackground(ui.shape(PALE,14));
            receiver=ui.label(target,"",16);ui.bold(receiver);receiver.setAccessibilityHeading(true);
            warning=ui.label(target,"",14);warning.setTextColor(CAUTION);
            warning.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            if(!ui.pending.isEmpty()){
                totals=ui.label(box,"",15);ui.bold(totals);ui.gap(totals,10);
                rows=ui.column(box);
                reread=ui.action(box,"重新读取文件信息",()->{info.clear();load();});
                populate();
            }
            if(!shared.isEmpty()){
                TextView text=ui.label(box,"分享文字 · 不会随文件发送",15);ui.bold(text);ui.gap(text,10);
                String preview=shared.length()>220?shared.substring(0,220)+"…":shared;
                TextView body=ui.label(box,preview,14);body.setMaxLines(4);body.setEllipsize(TextUtils.TruncateAt.END);
                ui.action(box,ui.draft.length()==0?"加入文字草稿":"追加到草稿",this::appendText);
                ui.gap(ui.action(box,"移除分享文字",()->{shared="";changed();}),6);
            }
            ui.gap(ui.action(box,"继续选择文件",ui::choose),8);
            primary=ui.action(box,"",this::confirm);ui.gap(primary,12);
            ui.gap(ui.action(box,"稍后再发",this::close),6);
            refreshReceiver();
        }
        dialog=new AlertDialog.Builder(ui).setTitle(incoming.isEmpty()?"核对后发送":"如何处理新选择？").setView(scroll).create();
        dialog.setOnDismissListener(d->{if(dialog==d)close();});
        dialog.show();
        if(incoming.isEmpty() && !ui.pending.isEmpty())load();
    }

    private void appendText(){
        if(shared.isEmpty())return;
        if(ui.draft.length()!=0)ui.draft.append("\n");
        ui.draft.append(shared);shared="";
        ui.toast("已加入文字草稿，需单独发送");
        changed();
        if(!hasPending())ui.draft.requestFocus();
    }

    private void refreshReceiver(){
        displayed=current();
        if(expected==null && displayed!=null)expected=bind(displayed);
        recheck=displayed!=null && expected!=null && expected.get()!=displayed;
        String status=ui.app.status, prefix="已连接 · ";
        String name=status.startsWith(prefix)?status.substring(prefix.length()).trim():"";
        String address=displayed==null?"":displayed.base;
        String label=displayed==null?"未连接电脑":(name.isEmpty()?"接收电脑":name)+"\n"+address;
        if(!label.contentEquals(receiver.getText()))receiver.setText(label);
        String caution=displayed==null?"待发内容已保留。连接后请再核对，不会自动发送。":
                recheck?"连接已变化，请重新核对电脑名称和地址。":"";
        warning.setVisibility(caution.isEmpty()?View.GONE:View.VISIBLE);
        if(!caution.contentEquals(warning.getText()))warning.setText(caution);
        primary.setVisibility(ui.pending.isEmpty()?View.GONE:View.VISIBLE);
        boolean loading=false,invalid=false;
        for(Uri file:ui.pending){
            Info item=info.get(file);
            if(item==null)loading=true;
            else if(item.issue!=null)invalid=true;
        }
        boolean enabled=displayed==null || recheck || (!invalid && !loading);
        String action=displayed==null?"去连接电脑":recheck?"重新核对接收电脑":
            invalid?"请先处理不可用的文件":loading?"正在核对文件…":"确认发送 "+ui.pending.size()+" 个文件";
        if(!action.contentEquals(primary.getText()) || enabled!=primary.isEnabled()){
            primary.setText(action);primary.setEnabled(enabled);
            ui.tint(primary,enabled?BLUE:BG,enabled?WHITE:MUTED);
        }
    }
    private void confirm(){
        Lan target=current();
        if(target!=displayed){refreshReceiver();return;}
        if(target==null){close();ui.navigate(2);returnAfterConnect=true;return;}
        if(recheck){expected=bind(target);refreshReceiver();return;}
        if(expected==null || expected.get()!=target || !primary.isEnabled() || ui.pending.isEmpty())return;
        primary.setEnabled(false);
        if(!ui.app.upload(target,new ArrayList<>(ui.pending))){
            ui.toast("未加入发送队列，待发文件已保留");refreshReceiver();return;
        }
        ui.pending.clear();info.clear();expected=null;
        ui.toast("文件已加入发送队列");
        changed();
    }

    private static final class Info {
        final String name, issue;
        final long size;
        Info(String name,long size,String issue){this.name=name;this.size=size;this.issue=issue;}
        static Info read(ContentResolver resolver,Uri file,CancellationSignal stop){
            String name="未命名文件";
            try(Cursor c=resolver.query(file,new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE},null,null,null,stop)){
                if(c!=null && c.moveToFirst()){
                    int n=c.getColumnIndex(OpenableColumns.DISPLAY_NAME),s=c.getColumnIndex(OpenableColumns.SIZE);
                    if(n>=0 && !c.isNull(n) && !TextUtils.isEmpty(c.getString(n)))name=c.getString(n);
                    long size=s<0 || c.isNull(s)?-1:c.getLong(s);
                    return new Info(name,size,size<0?"大小未知，请先保存到本机":size>(64L<<30)?"文件超过 64 GiB 上限":null);
                }
            }catch(RuntimeException ignored){}
            return new Info(name,-1,"无法读取，请重新选择");
        }
    }

    private void load(){
        if(scan!=null)scan.cancel();
        CancellationSignal token=scan=new CancellationSignal();
        List<Uri> missing=new ArrayList<>();
        for(Uri entry:ui.pending)if(!info.containsKey(entry))missing.add(entry);
        populate();refreshReceiver();
        if(missing.isEmpty())return;
        ContentResolver resolver=ui.getApplicationContext().getContentResolver();
        metadata.execute(()->{
            Map<Uri,Info> found=new HashMap<>();
            for(Uri file:missing){
                if(token.isCanceled())return;
                found.put(file,Info.read(resolver,file,token));
                if(found.size()==PAGE || file.equals(missing.get(missing.size()-1))){
                    Map<Uri,Info> part=found;found=new HashMap<>();
                    ui.runOnUiThread(()->{
                        if(destroyed || token!=scan || token.isCanceled() || primary==null)return;
                        info.putAll(part);populate();refreshReceiver();
                    });
                }
            }
        });
    }
    private void populate(){
        rows.removeAllViews();
        long bytes=0;int unknown=0,invalid=0;
        for(Uri uri:ui.pending){
            Info file=info.get(uri);
            if(file==null || file.size<0)unknown++;
            else if(Long.MAX_VALUE-bytes>=file.size)bytes+=file.size;
            else unknown++;
            if(file!=null && file.issue!=null)invalid++;
        }
        totals.setText(ui.pending.size()+" 个文件 · "+(unknown==0?"共 "+FileHistory.size(bytes):"已知 "+FileHistory.size(bytes)+"，"+unknown+" 项待核实"));
        reread.setVisibility(invalid==0?View.GONE:View.VISIBLE);
        if(offset>=ui.pending.size())offset=Math.max(0,offset-PAGE);
        int end=Math.min(offset+PAGE,ui.pending.size());
        for(int i=offset;i<end;i++){
            Uri uri=ui.pending.get(i);Info file=info.get(uri);
            LinearLayout row=ui.row(rows);ui.pad(row,0,4);
            LinearLayout details=ui.column(row);ui.flex(details);
            String name=file==null?"文件 "+(i+1):file.name;
            TextView title=ui.label(details,name,15);title.setMaxLines(2);title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            boolean error=file!=null && file.issue!=null;
            ui.label(details,file==null?"读取信息中…":error?file.issue:FileHistory.size(file.size),13).setTextColor(error?CAUTION:MUTED);
            Button remove=ui.action(row,"移除",()->{ui.pending.remove(uri);info.remove(uri);changed();});
            remove.setContentDescription("移除第 "+(i+1)+" 项，"+name);
        }
        if(ui.pending.size()>PAGE){
            LinearLayout nav=ui.row(rows);
            if(offset>0)ui.flex(ui.action(nav,"上一页",()->{offset-=PAGE;populate();}));
            if(end<ui.pending.size())ui.flex(ui.action(nav,"下一页",()->{offset+=PAGE;populate();}));
        }
    }
}
