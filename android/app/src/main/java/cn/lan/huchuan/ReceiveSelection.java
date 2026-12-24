package cn.lan.huchuan;

import android.app.AlertDialog;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import static cn.lan.huchuan.MainActivity.*;

/** Shared selection and confirmation for the home feed and history. */
final class ReceiveSelection {
    private static final int DANGER=0xffa83d26;
    private final MainActivity ui;
    private final Runnable redraw;
    private final Consumer<Set<Long>> removed;
    private final LinkedHashMap<Long,FileHistory.Entry> selected=new LinkedHashMap<>();
    private final LinearLayout bar;
    final Button manage,all,delete;
    private final TextView count;
    private boolean active,loading,deleting,hasReceived;
    private int request;

    ReceiveSelection(MainActivity ui,LinearLayout top,LinearLayout bottom,Runnable redraw,
                     Runnable selectAll,Consumer<Set<Long>> removed){
        this.ui=ui;this.redraw=redraw;this.removed=removed;
        manage=ui.action(top,"管理",()->{if(!deleting && !close()){active=true;update();}});
        ui.tint(manage,BG,BLUE);
        bar=ui.row(bottom);ui.pad(bar,10,4);bar.setBackground(ui.shape(WHITE,12));
        count=ui.label(bar,"",13);ui.flex(count);
        count.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        all=ui.action(bar,"全选",selectAll);ui.tint(all,BG,BLUE);
        delete=ui.action(bar,"删除文件",this::deleteSelected);ui.tint(delete,0xffffeee9,DANGER);
        ((LinearLayout.LayoutParams)delete.getLayoutParams()).setMarginStart(ui.dp(8));
        manage.setEnabled(false);bar.setVisibility(View.GONE);
    }

    boolean active(){return active;}
    void available(boolean hasReceived){
        this.hasReceived=hasReceived;
        manage.setEnabled(!deleting && (active || hasReceived));
    }
    boolean close(){
        // Scope/navigation changes abandon the old selection, not the already confirmed delete.
        // Keep deleting set until the I/O callback, so a new selection cannot start prematurely.
        if(!active)return false;
        request++;active=false;loading=false;selected.clear();update();return true;
    }

    void bind(CheckBox check,FileHistory.Entry entry){
        check.setVisibility(active && entry.receivedDownload()?View.VISIBLE:View.GONE);
        check.setChecked(selected.containsKey(entry.id));
        check.jumpDrawablesToCurrentState();
        check.setEnabled(!loading && !deleting);
        check.setContentDescription("选择文件："+entry.name);
        check.setOnClickListener(v->toggle(entry));
    }

    void toggle(FileHistory.Entry entry){
        if(!active || loading || deleting || !entry.receivedDownload())return;
        if(selected.remove(entry.id)==null)selected.put(entry.id,entry);
        update();
    }

    int beginSelectAll(){loading=true;update();return ++request;}
    void finishSelectAll(int token,List<FileHistory.Entry> entries){
        if(!active || token!=request)return;
        loading=false;
        if(entries!=null){
            selected.clear();
            for(var entry:entries)if(entry.receivedDownload())selected.put(entry.id,entry);
        }else ui.toast("未能全选，请重试");
        update();
    }

    private void update(){
        manage.setText(active?"完成":"管理");
        available(hasReceived);
        bar.setVisibility(active || deleting?View.VISIBLE:View.GONE);
        all.setEnabled(active && !loading && !deleting);
        delete.setEnabled(active && !loading && !deleting && !selected.isEmpty());
        long bytes=0;for(var entry:selected.values())if(entry.bytes>=0)bytes+=entry.bytes;
        count.setText(deleting?"正在删除…":loading?"正在选择…":"已选 "+selected.size()+" 项"+
                (bytes==0?"":" · "+FileHistory.size(bytes)));
        redraw.run();
        ui.updateBackHandling();
    }

    private void deleteSelected(){
        if(!active || selected.isEmpty() || loading || deleting)return;
        int confirmedScope=request;
        confirm(ui,new ArrayList<>(selected.values()),entries->{
            // Ignore a confirmation from a selection that was closed or replaced while the dialog was open.
            if(!active || loading || deleting || confirmedScope!=request)return;
            deleting=true;update();
            ui.app.deleteReceivedFiles(entries,ids->{
                if(ui.isDestroyed() || ui.isFinishing())return;
                deleting=false;
                ids.forEach(selected::remove);
                removed.accept(ids);
                if(selected.isEmpty() && close())return;
                update();
            });
        });
    }

    static void confirm(MainActivity ui,List<FileHistory.Entry> entries,Consumer<List<FileHistory.Entry>> action){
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
