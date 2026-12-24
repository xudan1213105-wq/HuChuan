package cn.lan.huchuan;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** A fresh selection gets a new operation ID. Only explicit retries reuse that ID. */
final class UploadQueue {
    static final class Item {
        final Uri uri;
        final String id=UUID.randomUUID().toString().replace("-","");
        final String peer;
        String name;
        long bytes=-1,deliveredAt;
        boolean attempted,uncertain;
        String savedAs;
        Item(Uri uri,String peer){
            this.uri=uri;this.peer=peer;
            name=uri.getLastPathSegment();
            if(name==null || name.isEmpty())name="未命名文件";
        }
    }
    private static final class SourceProblem extends IOException {
        SourceProblem(String message){super(message);}
    }
    private final Transfers app;
    private final Map<String,Transfers.UploadFailure> failures=new LinkedHashMap<>();
    final ExecutorService lane=Executors.newSingleThreadExecutor();
    UploadQueue(Transfers app){this.app=app;}
    void submit(List<Uri> selection){
        if(!submit(app.session,selection))app.report("请先连接电脑");
    }
    // Keep the exact connection the person confirmed, not just the same address or pairing.
    boolean submit(Lan expected,List<Uri> selection){
        if(expected==null || expected!=app.session || expected.control.stopped() || selection.isEmpty())return false;
        List<Item> batch=new ArrayList<>(selection.size());
        for(Uri uri:selection)batch.add(new Item(uri,expected.peer));
        if(expected!=app.session || expected.control.stopped() || expected.sending.stopped())return false;
        lane.execute(()->run(expected,batch));
        return true;
    }
    private void publish(){
        app.uploadFailures=Collections.unmodifiableList(new ArrayList<>(failures.values()));
        app.render();
    }
    synchronized void dismiss(String id){
        if(failures.remove(id)!=null)publish();
    }
    // publish() replaces the entire list under this same lock. A stale "check receipts"
    // dialog must never pick up a later failure that would send the file again.
    synchronized boolean retrySnapshot(Lan target,List<Transfers.UploadFailure> shown,String id){
        if(shown!=app.uploadFailures || shown.size()!=failures.size())return false;
        boolean matched=false;
        for(Transfers.UploadFailure row:shown){
            if(id!=null && !id.equals(row.id))continue;
            Item item=row.item;
            if(!row.recordOnly){
                if(target==null || !item.peer.equals(target.peer))continue;
                if(target!=app.session || target.control.stopped())return false;
            }
            if(failures.get(row.id)!=row || row.recordOnly!=(item.savedAs!=null)
                    || row.receiptOnly!=(!row.recordOnly && item.uncertain))return false;
            matched=true;
        }
        if(matched)retry(id,target);
        return matched;
    }
    synchronized void retry(String id){retry(id,app.session);}
    private void retry(String id,Lan target){
        boolean connected=target!=null && target==app.session && !target.control.stopped();
        List<Item> batch=new ArrayList<>();
        Iterator<Transfers.UploadFailure> it=failures.values().iterator();
        boolean mismatch=false,disconnected=false;
        while(it.hasNext()){
            Item file=it.next().item;
            if(id!=null && !file.id.equals(id))continue;
            if(file.savedAs==null){
                if(!connected){disconnected=true;continue;}
                if(!file.peer.equals(target.peer)){mismatch=true;continue;}
            }
            batch.add(file);it.remove();
        }
        if(disconnected)app.report("请先连接电脑");
        if(mismatch)app.report("连接的电脑已更换，原任务未发送；如需发送请重新选文件");
        if(batch.isEmpty())return;
        publish();
        lane.execute(()->run(target,batch));
    }
    private void run(Lan target,List<Item> batch){
        List<Transfers.UploadFailure> rejected=new ArrayList<>();
        boolean networkWork=false;
        for(Item item:batch){
            String reason;
            boolean repair=item.savedAs!=null;
            if(!repair)networkWork=true;
            if(!repair && (target==null || app.session!=target || target.sending.stopped()))reason=item.uncertain
                    ?"连接已断开，上次结果待确认；重试仅查询回执":"连接已断开，未发送";
            else try{
                if(!repair)send(target,item);
                record(item,repair);
                continue;
            }catch(Exception e){
                boolean unauthorized=e instanceof Lan.Status && ((Lan.Status)e).code==401;
                if(unauthorized)app.unauthorized(target);
                if(item.savedAs!=null)reason="电脑已接收，本地记录失败；重试只补记录";
                else if(unauthorized)reason=item.uncertain?"连接已失效，重连后仅查询上次回执":"连接已失效，请重连后重试";
                else if(target.sending.stopped())reason=item.uncertain?"传输已取消，电脑可能已保存；重试只查询回执":"传输已取消，未发送完成";
                else if(item.uncertain)reason=unconfirmed(e);
                else reason=reason(e);
            }
            rejected.add(new Transfers.UploadFailure(item,reason));
        }
        int confirmed=0;
        for(Item item:batch)if(item.savedAs!=null)confirmed++;
        if(!rejected.isEmpty())synchronized(this){
            for(Transfers.UploadFailure f:rejected)failures.put(f.id,f);
            publish();
        }
        if(networkWork && target!=null && app.session==target && !target.control.stopped())
            app.message(batch.size()==1 && rejected.isEmpty()?"电脑已接收 · "+batch.get(0).savedAs:
                "本批确认送达 "+confirmed+" / "+batch.size());
    }
    private void record(Item item,boolean repair){
        if(item.deliveredAt==0)item.deliveredAt=System.currentTimeMillis();
        app.record(item.uri,item.name,item.bytes,item.deliveredAt,true,saved->{
            if(saved){
                if(repair)app.report("已补记历史 · "+item.name);
            }else synchronized(this){
                // An asynchronous failure must keep the original, already delivered operation.
                failures.put(item.id,new Transfers.UploadFailure(item,"电脑已接收，本地记录失败；重试只补记录"));
                publish();
            }
        });
    }
    private void send(Lan target,Item item) throws Exception {
        if(item.savedAs!=null)return;
        // A missing receipt may mean an old desktop, a reset, or a rotated ledger.
        // Once delivery is possible, every retry is a lookup, never another POST.
        if(item.uncertain){
            app.message("正在核对上次发送结果 · "+item.name);
            String response=target.uploadStatus(item.id);
            item.savedAs=Lan.receiptName(response,item.bytes);
            item.uncertain=false;
            return;
        }
        ContentResolver resolver=app.getContentResolver();
        try(Cursor row=resolver.query(item.uri,new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE},null,null,null)){
            if(row==null || !row.moveToFirst())throw new FileNotFoundException();
            String sourceName=!row.isNull(0) && !row.getString(0).isEmpty()?row.getString(0):item.name;
            if(row.isNull(1) || row.getLong(1)<0)throw new SourceProblem("大小未知，请先保存到本机再选择");
            long size=row.getLong(1);
            if(item.attempted && (item.bytes!=size || !sourceName.equals(item.name)))
                throw new SourceProblem("原文件已变化，请重新选择");
            item.name=sourceName;item.bytes=size;
        }
        target.sending.check();
        app.message("发送中 · "+item.name);
        try(InputStream in=resolver.openInputStream(item.uri)){
            if(in==null)throw new FileNotFoundException();
            Lan.UploadWatch watch=new Lan.UploadWatch(Lan.now(),()->{
                if(app.session==target && !target.sending.stopped())app.message("等待电脑保存 · "+item.name);
            });
            item.attempted=true;
            try{
                item.savedAs=target.upload(item.id,item.name,in,item.bytes,watch);
            }catch(Lan.Status e){
                // A conflict is also returned for an operation that is still being written.
                item.uncertain=e.code==409 || (watch.possible && e.code!=400 && e.code!=401 && e.code!=413 && e.code!=507);
                throw e;
            }catch(IOException|RuntimeException e){
                item.uncertain=watch.possible;
                throw e;
            }
        }catch(IOException|RuntimeException e){
            // A content provider may fail on close after the desktop already confirmed the write.
            if(item.savedAs==null)throw e;
        }
    }
    private static String unconfirmed(Exception e){
        if(e instanceof Lan.Status && ((Lan.Status)e).code==409)return "电脑仍在处理，请稍后重试查询回执";
        if(e instanceof Lan.Stalled)return e.getMessage()+"，结果待确认；重试只查询回执";
        return "无法确认电脑是否保存；重试只查询回执。重新选文件发送可能重复";
    }
    private static String reason(Exception e){
        if(e instanceof Lan.Stalled)return "上传长时间无进展，已停止，可重试";
        if(e instanceof java.net.ConnectException)return "无法连接电脑，请检查网络后重试";
        if(e instanceof SourceProblem)return e.getMessage();
        if(e instanceof SecurityException)return "读取权限失效，请重新选择文件";
        if(e instanceof FileNotFoundException)return "找不到文件，请重新选择";
        if(e instanceof Lan.Status){
            switch(((Lan.Status)e).code){
                case 401:return "连接已失效，请重连后重试";
                case 409:return "电脑仍在处理，请稍后重试";
                case 413:return "文件超过电脑接收上限";
                case 507:return "请检查电脑磁盘空间和保存目录";
            }
        }
        return "发送中断，请核对电脑接收记录后重试";
    }
}
