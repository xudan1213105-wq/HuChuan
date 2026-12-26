package cn.lan.huchuan;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import cn.lan.huchuan.FileHistory.Entry;
import static cn.lan.huchuan.MainActivity.*;

/** Shared selection and confirmation for the home feed and history. */
final class ReceiveSelection {
    private static final int DANGER=0xffa83d26;
    private final MainActivity ui;
    private final Runnable redraw;
    private final Consumer<Set<Long>> removed;
    private final LinkedHashMap<Long,Entry> selected=new LinkedHashMap<>();
    final LinearLayout bar;
    private final LinearLayout actions;
    final Button manage,all,done,open,share,send,details,location,delete,remove;
    private final TextView count;
    private boolean active,loading,deleting,hasFiles,allChosen;
    private volatile int request;
    private List<Button> displayed=java.util.Collections.emptyList();

    ReceiveSelection(MainActivity ui,LinearLayout top,LinearLayout bottom,Runnable redraw,
                     Runnable selectAll,Consumer<Set<Long>> removed){
        this.ui=ui;this.redraw=redraw;this.removed=removed;
        manage=ui.action(top,"多选",()->{if(!active && !deleting){begin();update();}});
        ui.tint(manage,BG,BLUE);
        bar=ui.column(bottom);ui.pad(bar,10,4);bar.setBackground(ui.shape(WHITE,12));
        LinearLayout header=ui.row(bar);
        count=ui.label(header,"",13);ui.flex(count);
        count.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        all=ui.action(header,"全选",()->{
            if(!ready())return;
            if(allChosen){selected.clear();allChosen=false;request++;update();}
            else selectAll.run();
        });
        done=ui.action(header,"完成",this::close);
        for(Button b:new Button[]{all,done}){ui.tint(b,WHITE,BLUE);ui.pad(b,8,4);}
        actions=ui.column(bar);
        open=action("打开",()->{if(single())ui.opener.open(first());});
        share=action(ui.compact()?"分享":"分享原文件",this::shareFiles);
        share.setContentDescription("分享原文件");
        send=action("发到电脑",this::sendFiles);
        details=action("文件详情",this::showDetails);
        location=action("文件位置",()->{
            if(ready() && !selected.isEmpty())ui.openReceivedLocation(ui.canChooseReceivedLocation());
        });
        location.setContentDescription("打开文件位置，可选择文件管理器");
        delete=action("删除文件",()->removeSelected(false));
        remove=action("移除记录",()->removeSelected(true));
        ui.tint(delete,0xffffeee9,DANGER);ui.tint(remove,BG,INK);
        manage.setEnabled(false);bar.setVisibility(View.GONE);
    }

    private Button action(String label,Runnable run){
        Button b=ui.action(actions,label,run);
        actions.removeView(b);
        b.setTextSize(13);b.setEnabled(false);
        return b;
    }
    private boolean ready(){return active && !loading && !deleting;}
    private boolean single(){return ready() && selected.size()==1;}
    private Entry first(){return selected.values().iterator().next();}
    boolean active(){return active;}
    boolean contains(Entry file){return selected.containsKey(file.id);}
    void available(boolean hasFiles){
        this.hasFiles=hasFiles;
        manage.setEnabled(!deleting && !active && hasFiles);
        manage.setVisibility(!active && hasFiles?View.VISIBLE:View.GONE);
    }
    private void begin(){
        active=true;
        ui.root.requestFocus();
        ui.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(ui.root.getWindowToken(),0);
    }
    void select(Entry entry){
        if(loading || deleting)return;
        if(!active)begin();
        toggle(entry);
    }
    boolean close(){
        // Do not abandon an already confirmed write when leaving this page.
        if(!active)return false;
        request++;active=false;loading=false;allChosen=false;selected.clear();update();return true;
    }

    void bind(CheckBox check,Entry entry){
        check.setVisibility(active?View.VISIBLE:View.GONE);
        check.setButtonTintList(android.content.res.ColorStateList.valueOf(contains(entry)?BLUE:MUTED));
        check.setChecked(contains(entry));
        check.jumpDrawablesToCurrentState();
        check.setEnabled(ready());
        check.setContentDescription("选择文件："+entry.name);
        check.setOnClickListener(v->toggle(entry));
    }
    void toggle(Entry entry){
        if(!ready())return;
        request++;allChosen=false;
        if(selected.remove(entry.id)==null)selected.put(entry.id,entry);
        update();
    }
    int beginSelectAll(){loading=true;update();return ++request;}
    void finishSelectAll(int token,List<Entry> entries){
        if(!active || token!=request)return;
        loading=false;
        if(entries!=null){
            selected.clear();
            for(var entry:entries)selected.put(entry.id,entry);
            allChosen=!selected.isEmpty();
        }else ui.toast("未能全选，请重试");
        update();
    }

    private void update(){
        available(hasFiles);
        bar.setVisibility(active || deleting?View.VISIBLE:View.GONE);
        all.setEnabled(ready());
        all.setText(allChosen?"取消全选":"全选");
        all.setContentDescription(allChosen?"取消全选":"全选当前列表中的文件");
        done.setEnabled(active && !deleting);
        long bytes=0;
        boolean sent=false,received=false,canDelete=false;
        for(var entry:selected.values()){
            if(entry.bytes>=0)bytes+=entry.bytes;
            sent|=entry.sent;received|=!entry.sent;canDelete|=entry.receivedDownload();
        }
        count.setText(deleting?"正在处理…":loading?"正在选择…":"已选 "+selected.size()+" 项"+
                (bytes==0?"":" · "+FileHistory.size(bytes)));
        List<Button> next=new ArrayList<>();
        if(!selected.isEmpty()){
            if(selected.size()==1)next.add(open);
            next.add(share);next.add(send);next.add(details);
            if(received)next.add(location);
            if(sent)next.add(remove);
            if(canDelete)next.add(delete);
        }
        delete.setText(sent?"删除收件":"删除文件");
        remove.setText(received && !ui.compact()?"移除发送记录":"移除记录");
        remove.setContentDescription("仅移除发送记录，保留原文件");
        send.setText(sent && !received?"重新发送":"发到电脑");
        if(!next.equals(displayed))layoutActions(next);
        for(Button action:displayed)action.setEnabled(ready());
        redraw.run();
        ui.selectionChanged();
    }

    private void layoutActions(List<Button> buttons){
        for(Button old:displayed)old.setEnabled(false);
        for(int i=0;i<actions.getChildCount();i++)((LinearLayout)actions.getChildAt(i)).removeAllViews();
        actions.removeAllViews();
        displayed=buttons;
        int columns=buttons.size()==4?2:3;
        LinearLayout row=null;
        for(int i=0;i<buttons.size();i++){
            if(i%columns==0){row=ui.row(actions);ui.gap(row,4);}
            Button b=buttons.get(i);
            row.addView(b);ui.flex(b);ui.pad(b,2,4);
            if(i%columns!=0)((LinearLayout.LayoutParams)b.getLayoutParams()).setMarginStart(ui.dp(6));
        }
    }

    private void sendFiles(){
        if(!ready() || selected.isEmpty())return;
        Lan target=ui.app.session;
        LinkedHashSet<Uri> uris=new LinkedHashSet<>();
        for(var entry:selected.values())uris.add(entry.uri);
        close();ui.navigate(0);
        // The normal review handles offline use, changed peers and unreadable URIs.
        ui.pendingUi.picked(new ArrayList<>(uris),target);
    }

    private void shareFiles(){
        if(!ready() || selected.isEmpty())return;
        int token=++request;
        List<Entry> snapshot=new ArrayList<>(selected.values());
        share.setEnabled(false);
        ui.app.media.execute(()->{
            LinkedHashSet<Uri> uris=new LinkedHashSet<>();
            String type=null,error="";
            for(var entry:snapshot){
                if(token!=request)return;
                if(!uris.add(entry.uri))continue;
                String reason=HistoryPage.probe(ui,entry);
                if(!reason.isEmpty()){error=entry.name+" "+reason+"，请重新选择";break;}
                String mime=entry.type(ui.getContentResolver());
                type=type==null || type.equals(mime)?mime:"*/*";
            }
            String message=error,mime=type;
            ui.runOnUiThread(()->{
                if(token!=request || !ready() || ui.isDestroyed() || ui.isFinishing())return;
                share.setEnabled(true);
                if(ui.app.screen!=ui)return;
                if(!message.isEmpty()){ui.toast(message);return;}
                try{ui.startActivity(Intent.createChooser(shareIntent(new ArrayList<>(uris),mime),"分享原文件"));}
                catch(RuntimeException e){ui.toast("无法分享，请检查文件权限或减少选择数量");}
            });
        });
    }

    static Intent shareIntent(ArrayList<Uri> uris,String mime){
        boolean many=uris.size()>1;
        Intent intent=new Intent(many?Intent.ACTION_SEND_MULTIPLE:Intent.ACTION_SEND)
                .setType(mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if(many)intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris);
        else intent.putExtra(Intent.EXTRA_STREAM,uris.get(0));
        ClipData clip=ClipData.newRawUri("互传",uris.get(0));
        for(int i=1;i<uris.size();i++)clip.addItem(new ClipData.Item(uris.get(i)));
        intent.setClipData(clip);
        return intent;
    }

    private void showDetails(){
        if(!ready() || selected.isEmpty())return;
        if(single()){ui.history.showDetails(first());return;}
        StringBuilder text=new StringBuilder(count.getText());
        int shown=0;
        for(var entry:selected.values()){
            if(shown++==20){text.append("\n…");break;}
            text.append("\n\n").append(entry.name).append("\n").append(entry.direction())
                    .append(" · ").append(FileHistory.size(entry.bytes));
        }
        new AlertDialog.Builder(ui).setTitle("文件详情").setMessage(text).setPositiveButton("关闭",null).show();
    }

    private void removeSelected(boolean sent){
        if(!ready())return;
        List<Entry> entries=new ArrayList<>();
        for(var file:selected.values())if(sent?file.sent:file.receivedDownload())entries.add(file);
        if(entries.isEmpty())return;
        int token=request;
        Consumer<List<Entry>> perform=files->{
            if(!ready() || token!=request)return;
            deleting=true;update();
            Consumer<Set<Long>> completed=ids->{
                if(ui.isDestroyed() || ui.isFinishing())return;
                deleting=false;
                ids.forEach(selected::remove);
                removed.accept(ids);
                allChosen=false;
                if((selected.isEmpty() || ids.size()==files.size()) && close())return;
                update();
            };
            if(sent)ui.app.forgetSentFiles(files,completed);
            else ui.app.deleteReceivedFiles(files,completed);
        };
        if(!sent){confirm(ui,entries,perform);return;}
        String name=entries.size()==1?"「"+entries.get(0).name+"」\n":"";
        new AlertDialog.Builder(ui).setTitle("移除 "+entries.size()+" 条发送记录？")
                .setMessage(name+"只移除发送记录，手机和电脑上的文件都保留。")
                .setNegativeButton("取消",null).setPositiveButton("仅移除记录",(d,w)->perform.accept(entries)).show();
    }

    static void confirm(MainActivity ui,List<Entry> entries,Consumer<List<Entry>> action){
        long bytes=0;int unknown=0;
        for(var entry:entries){if(entry.bytes<0)unknown++;else bytes+=entry.bytes;}
        String estimate=unknown==entries.size()?"大小未知":FileHistory.size(bytes)+(unknown==0?"":"，另有 "+unknown+" 项大小未知");
        String name=entries.size()==1?"「"+entries.get(0).name+"」\n":"";
        AlertDialog dialog=new AlertDialog.Builder(ui).setTitle("删除 "+entries.size()+" 个手机文件？")
                .setMessage(name+"下载/互传 · 预计释放 "+estimate+"\n删除后无法撤销，对应的历史记录将一并移除。")
                .setNegativeButton("取消",null).setPositiveButton("删除文件",(d,w)->action.accept(entries)).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(DANGER);
    }
}
