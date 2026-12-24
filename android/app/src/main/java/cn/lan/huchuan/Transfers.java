package cn.lan.huchuan;
import android.app.Application;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.*;
import cn.lan.huchuan.BackgroundDiagnostics.Event;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;

public class Transfers extends Application {
    // Only session state, polling, text and acknowledgements run on worker.
    final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor();
    final ExecutorService downloads=Executors.newSingleThreadExecutor();
    private final ExecutorService closer=Executors.newFixedThreadPool(3);
    final RemoteOffers offers=new RemoteOffers();
    private int unreachablePolls;
    private volatile Lan.Cancel receiving;
    final UploadQueue outgoing=new UploadQueue(this);
    static final class UploadFailure {
        final String id,name,reason;
        final boolean receiptOnly,recordOnly;
        final UploadQueue.Item item;
        UploadFailure(UploadQueue.Item item,String reason){
            this.item=item;this.id=item.id;this.name=item.name;this.reason=reason;
            this.recordOnly=item.savedAs!=null;
            this.receiptOnly=!recordOnly && item.uncertain;
        }
    }
    volatile List<UploadFailure> uploadFailures=Collections.emptyList();
    void upload(List<Uri> files){outgoing.submit(files);}
    boolean upload(Lan expected,List<Uri> files){return outgoing.submit(expected,files);}
    void retryUpload(String id){outgoing.retry(id);}
    void retryUploads(){outgoing.retry(null);}
    void dismissUpload(String id){outgoing.dismiss(id);}
    final Handler main=new Handler(Looper.getMainLooper());
    volatile MainActivity screen;
    volatile LiveService live;
    final ReceiveAlerts alerts=new ReceiveAlerts(this);
    private volatile boolean startingLive;
    private volatile String liveIssue="";
    private volatile long disconnectEpoch;
    boolean backgroundEnabled(){return getSharedPreferences("settings",0).getBoolean("background",true);}
    void setBackground(boolean enabled){
        getSharedPreferences("settings",0).edit().putBoolean("background",enabled).apply();
        if(!enabled){
            BackgroundDiagnostics.record(prefs,Event.DISABLED);
            stopLive("");
        }
        else liveIssue="";
        render();
    }
    private String trustedPeer(){
        String peer=prefs.getString("peer","");
        Lan target=session;
        return remembered && (target==null || target.peer.equals(peer))?peer:"";
    }
    boolean allowLive(boolean restart){
        if(paused || !backgroundEnabled() || !liveIssue.isEmpty())return false;
        String peer=trustedPeer();
        // A sticky restart is an OS request, not permission to resume any other pairing.
        if(restart)return !peer.isEmpty() && peer.equals(prefs.getString("livePeer",""));
        Lan target=session;
        return target==null?!peer.isEmpty():!target.control.stopped();
    }
    // Only a visible Activity may request a service. Never start one from a poll/receiver.
    void ensureBackground(MainActivity ui){
        if(ui==null || screen!=ui || ui.isFinishing() || ui.isDestroyed()
                || live!=null || startingLive || !allowLive(false))return;
        startingLive=true;
        ComponentName requested;
        try{requested=ui.startForegroundService(new Intent(ui,LiveService.class));}
        catch(RuntimeException e){liveFailed(e);return;}
        // A null result has no onStartCommand callback to finish the Activity hand-off.
        if(requested==null)liveFailed();
    }
    boolean liveStarted(LiveService service){
        live=service;startingLive=false;
        String peer=trustedPeer();
        prefs.edit().putString("livePeer",peer).apply();
        render();
        return !peer.isEmpty();
    }
    void liveFailed(){liveFailed(null);}
    void liveFailed(RuntimeException cause){
        if(Build.VERSION.SDK_INT>=31 && cause instanceof android.app.ForegroundServiceStartNotAllowedException){
            BackgroundDiagnostics.record(prefs,Event.START_RESTRICTED);
            stopLive("系统限制了后台接收启动，请回到互传前台重试");
            return;
        }
        BackgroundDiagnostics.record(prefs,Event.START_FAILED);
        stopLive("后台接收启动失败，请回到前台重试");
    }
    void liveTimedOut(){
        BackgroundDiagnostics.record(prefs,Event.TIMEOUT);
        stopLive("后台接收已达系统时限，请回到前台继续");
    }
    private void stopLive(String issue){
        liveIssue=issue;
        startingLive=false;
        prefs.edit().remove("livePeer").apply();
        LiveService active=live;live=null;
        if(active!=null)active.stopSelf();
        stopBackgroundIfIdle();
        render();
    }
    void liveEnded(LiveService service){
        if(live!=service)return;
        BackgroundDiagnostics.record(prefs,Event.STOPPED);
        live=null;stopBackgroundIfIdle();render();
    }
    void liveDeclined(){startingLive=false;stopBackgroundIfIdle();}
    boolean backgroundStarting(){return startingLive && live==null;}
    String backgroundDiagnostic(){return BackgroundDiagnostics.summary(prefs);}
    String backgroundStatus(){
        if(!backgroundEnabled())return "后台接收已关闭，仅在前台接收";
        if(paused)return "自动重连已暂停，请先连接电脑";
        if(!liveIssue.isEmpty())return liveIssue;
        if(live!=null)return session==null?"后台接收已开启，正在等待已配对电脑重连":"后台接收服务运行中，系统省电策略可能暂停接收";
        if(startingLive)return "正在启动后台接收";
        return session==null && !remembered?"连接电脑后可在后台接收":"后台接收未运行，请保持互传在前台";
    }
    private boolean mayReceive(){return screen!=null || live!=null && !paused && backgroundEnabled();}
    void stopBackgroundIfIdle(){
        Lan.Cancel active=receiving;
        // Keep an in-flight file during the short Activity -> foreground service hand-off.
        if(active!=null && !startingLive && !mayReceive())active.cancel(closer);
    }
    volatile String latestText="";
    void backgroundNotice(String text){
        main.post(()->{LiveService service=live;if(service!=null && screen==null)service.update(text);});
    }
    volatile Lan session;
    volatile JSONArray notes=new JSONArray();
    volatile String status="请连接同一 Wi-Fi，仅在可信网络使用", event="";
    String known="";
    final byte[] empty=new byte[0];
    volatile boolean remembered,paused;
    volatile String nearby="";
    SharedPreferences prefs;
    long nextTry;
    String reconnectProblem="";
    volatile List<FileHistory.Entry> records=Collections.emptyList();
    volatile String historyError="";
    FileHistory database;
    final ScheduledExecutorService media=Executors.newSingleThreadScheduledExecutor();
    private ScheduledFuture<?> refresh;
    // Never queue a user tap behind history import or offscreen availability checks.
    final ExecutorService opener=Executors.newSingleThreadExecutor();
    void reloadFiles(){
        media.execute(()->{
            try {database.importExisting(getContentResolver());historyError="";}
            catch(RuntimeException e){historyError="旧文件导入失败，下次打开时重试";}
            publishHistory();
        });
    }
    private void refreshSoon(){
        // Combine short bursts without starving the UI during a large batch.
        media.execute(()->{
            if(refresh==null || refresh.isDone())
                refresh=media.schedule(this::publishHistory,150,TimeUnit.MILLISECONDS);
        });
    }
    private void publishHistory(){
        try {records=database.recent(8);}
        catch(RuntimeException e){historyError="无法读取历史记录";}
        render();
    }
    void forgetSentFile(FileHistory.Entry file){
        if(!file.sent)return;
        media.execute(()->{
            try {
                database.remove(file.id);
                if(!database.hasUri(file.uri)){
                    try{getContentResolver().releasePersistableUriPermission(file.uri,Intent.FLAG_GRANT_READ_URI_PERMISSION);}catch(SecurityException ignored){}
                }
                report("仅删除了记录");
            }catch(RuntimeException e){report("删除失败，请刷新后重试");}
            publishHistory();
        });
    }
    // A positive MediaStore deletion and its history transaction are separate operations.
    // Keep proof tied to the exact history row so retry never deletes a reused media URI.
    private final Map<Long,String> pendingDeletedHistory=new HashMap<>();
    private SharedPreferences deletionProofs(){return getSharedPreferences("receivedDeletionProofs",0);}
    private static String deletionProof(FileHistory.Entry file){
        return file.time+"\n"+file.bytes+"\n"+file.uri+"\n"+file.name;
    }
    private boolean mediaAlreadyDeleted(FileHistory.Entry file){
        String proof=deletionProof(file);
        if(proof.equals(pendingDeletedHistory.get(file.id)))return true;
        try{return proof.equals(deletionProofs().getString(Long.toString(file.id),null));}
        catch(RuntimeException ignored){return false;}
    }
    private void rememberMediaDeletion(FileHistory.Entry file){
        String proof=deletionProof(file);
        pendingDeletedHistory.put(file.id,proof);
        // A separate private store normally survives history DB failures and process restarts.
        // If its write fails too, retain the positive result in memory for this session.
        try{deletionProofs().edit().putString(Long.toString(file.id),proof).commit();}
        catch(RuntimeException ignored){}
    }
    private void forgetMediaDeletion(FileHistory.Entry file){
        pendingDeletedHistory.remove(file.id);
        try{deletionProofs().edit().remove(Long.toString(file.id)).commit();}
        catch(RuntimeException ignored){}
    }
    void deleteReceivedFiles(List<FileHistory.Entry> selected,java.util.function.Consumer<Set<Long>> completed){
        List<FileHistory.Entry> snapshot=new ArrayList<>(selected);
        media.execute(()->{
            Set<Long> seen=new HashSet<>(),cleaned=new HashSet<>();
            long bytes=0;
            int removed=0,recovered=0,pending=0;
            for(FileHistory.Entry file:snapshot){
                if(!seen.add(file.id))continue;
                boolean fileDeleted=false;
                try{
                    if(!file.receivedDownload())continue;
                    boolean retry=mediaAlreadyDeleted(file);
                    fileDeleted=retry;
                    if(!database.containsReceived(file)){
                        if(retry){forgetMediaDeletion(file);cleaned.add(file.id);recovered++;}
                        continue;
                    }
                    if(!retry){
                        long size=deleteReceivedDownload(file);
                        if(size<0)continue;
                        fileDeleted=true;removed++;bytes+=size;
                        rememberMediaDeletion(file);
                    }
                    database.finishReceivedDeletion(file);
                    cleaned.add(file.id);
                    forgetMediaDeletion(file);
                    if(retry)recovered++;
                }catch(RuntimeException failed){
                    if(fileDeleted)pending++;
                }
            }
            int failed=seen.size()-cleaned.size()-pending;
            String summary="已删除文件 "+removed+" 项 · "+FileHistory.size(bytes);
            if(recovered>0)summary+="，补清历史 "+recovered+" 项";
            if(pending>0)summary+="，"+pending+" 项文件已删除，历史清理失败，请重试";
            if(failed>0)summary+="，"+failed+" 项未删除，记录已保留";
            report(summary);
            publishHistory();
            main.post(()->completed.accept(cleaned));
        });
    }
    private long deleteReceivedDownload(FileHistory.Entry file){
        ContentResolver resolver=getContentResolver();
        String name=MediaStore.MediaColumns.DISPLAY_NAME,path=MediaStore.MediaColumns.RELATIVE_PATH;
        String pending=MediaStore.MediaColumns.IS_PENDING,size=MediaStore.MediaColumns.SIZE;
        String where=path+"=? AND "+name+"=? AND "+pending+"=0 AND "+size+"=?";
        long actual;
        try(Cursor row=resolver.query(file.uri,new String[]{path,name,pending,size},null,null,null)){
            if(row==null || !row.moveToFirst() || !Received.DIRECTORY.equals(row.getString(0)) ||
                    !file.name.equals(row.getString(1)) || row.isNull(2) || row.getInt(2)!=0)return -1;
            actual=row.isNull(3)?-1:row.getLong(3);
        }
        if(actual<0 || file.bytes>=0 && actual!=file.bytes)return -1;
        // Once the user has requested deletion of this verified file, never restore a pending offer.
        database.markReceivedDeletion(file);
        return resolver.delete(file.uri,where,new String[]{Received.DIRECTORY,file.name,Long.toString(actual)})==1?actual:-1;
    }
    void report(String text){main.post(()->{if(screen!=null)screen.toast(text);});}
    // Report the actual database result, not merely the successful enqueue.
    void record(Uri uri,String name,long bytes,long at,boolean sent,java.util.function.Consumer<Boolean> completed){
        media.execute(()->{
            boolean saved;
            try {saved=database.add(uri,name,bytes,at,sent)>0;}
            catch(RuntimeException e){saved=false;}
            completed.accept(saved);
            if(saved)refreshSoon();
        });
    }
    void foreground(){
        liveIssue="";
        reloadFiles();
        worker.execute(()->{
            if(session==null && !paused && mayReceive()){nextTry=0;discover();}
        });
    }
    javax.crypto.SecretKey rememberedKey() throws Exception {return TrustedComputer.get();}
    void forgetKey() throws Exception {TrustedComputer.forget();}
    private void resumeUser(){
        paused=false;
        prefs.edit().remove("paused").apply();
    }
    void tryAddress(String address){
        if(session!=null)return;
        resumeUser();
        worker.execute(()->{
            if(session!=null || paused || !mayReceive())return;
            reconnectProblem="";
            try{
                javax.crypto.SecretKey key=rememberedKey();
                if(key!=null && restoreKnown(address,key)){poll();return;}
                status=reconnectProblem.isEmpty()?"此地址未能自动连接，请检查电脑端或输入配对码":reconnectProblem;
            }catch(Exception e){status="无法读取手机配对记录，请重新配对";}
            render();
        });
    }
    void search(){
        resumeUser();
        worker.execute(()->{nextTry=0;if(session==null && mayReceive())discover();});
    }
    void forget(){disconnect(true);}
    void discover(){
        if(paused || !mayReceive() || SystemClock.elapsedRealtime()<nextTry)return;
        nextTry=SystemClock.elapsedRealtime()+6500;
        String last=prefs.getString("last",getSharedPreferences("MainActivity",0).getString("address",""));
        reconnectProblem="";
        try{
            javax.crypto.SecretKey key=rememberedKey();remembered=key!=null;
            if(!remembered && live!=null)main.post(()->{
                if(!remembered && session==null)stopLive("");
            });
            if(!mayReceive() || paused || screen==null && !remembered)return;
            if(remembered && !last.isEmpty() && restoreKnown(last,key))return;
            if(paused || !mayReceive())return;
            Set<String> candidates;
            try{candidates=Reconnect.find();}
            catch(Exception ex){status=reconnectProblem.isEmpty()?"广播不可用，可直接输入电脑地址重连":reconnectProblem;render();return;}
            nearby=candidates.isEmpty()?"":candidates.iterator().next();
            if(remembered)for(String address:candidates){
                if(paused || !mayReceive())return;
                if(!address.equals(last) && restoreKnown(address,key))return;
            }
            status=!reconnectProblem.isEmpty()?reconnectProblem:remembered?"已记住电脑，暂时无法连接 · 请检查电脑端和 Wi-Fi":nearby.isEmpty()?"未发现电脑，可扫码或手动连接":"发现电脑，请核对地址并输入配对码";
        }catch(Exception e){status="无法读取手机配对记录，请重新配对";}
        render();
    }
    private boolean restoreKnown(String host,javax.crypto.SecretKey key){
        String previous=trustedPeer();
        if(!restore(host,key))return false;
        Lan next=session;
        if(!paused && next!=null && !previous.isEmpty() && previous.equals(next.peer))
            BackgroundDiagnostics.recovered(prefs);
        render();
        return true;
    }
    boolean restore(String host,javax.crypto.SecretKey key){
        long epoch=disconnectEpoch;
        try{
            Lan next=Reconnect.resume(host,key);if(next==null)return false;
            if(paused || epoch!=disconnectEpoch || !mayReceive())return false;
            next.peer=prefs.getString("peer",next.peer);
            if(!prefs.edit().putString("last",next.base).putString("peer",next.peer).commit())
                throw new IOException("未能保存电脑记录");
            if(paused || epoch!=disconnectEpoch || !mayReceive())return false;
            session=next;status="已自动连接";
            backgroundNotice("已重新连接，正在后台接收");
            return true;
        }catch(Lan.Status e){
            if(e.code==423)reconnectProblem="电脑已暂停，请点电脑上的「恢复自动连接」";
            else if(e.code==404)reconnectProblem="电脑端过旧，请退出旧版，运行互传 1.3";
            else if(e.code==401 && host.equals(prefs.getString("last","")))reconnectProblem="电脑未认可本次配对，请检查电脑上的连接或重新配对";
            return false;
        }catch(Exception e){return false;}
    }
    private void cancelFiles(Lan target){
        if(target!=null)target.stop(closer);
        Lan.Cancel active=receiving;
        if(active!=null && session==target)active.cancel(closer);
    }
    private void clearSession(){
        cancelFiles(session);receiving=null;session=null;offers.clear();unreachablePolls=0;
        notes=new JSONArray();known="";latestText="";event="";
    }
    void lost(){lost(Event.LOST);}
    private void lost(Event reason){
        if(screen==null && live!=null && !paused && session!=null && !trustedPeer().isEmpty())
            BackgroundDiagnostics.record(prefs,reason);
        clearSession();
        status="连接中断，正在寻找电脑…";nextTry=0;render();
        backgroundNotice("等待已配对电脑重连");
    }
    private static boolean denied(Exception e){return e instanceof Lan.Status && ((Lan.Status)e).code==401;}
    private void expire(Lan target){
        if(session!=target)return;
        if(remembered)lost(Event.EXPIRED);else reset();
    }
    // Upload/download threads can stop the original connection immediately, even during a control read.
    void unauthorized(Lan target){
        if(!current(target))return;
        cancelFiles(target);
        worker.execute(()->expire(target));
    }
    public void onCreate(){
        super.onCreate();
        database=new FileHistory(this);
        prefs=getSharedPreferences("device",0);
        paused=prefs.getBoolean("paused",false);
        // A hint for the visible Activity and OS restart only. discover() must still verify the key.
        remembered=!prefs.getString("peer","").isEmpty();
        worker.scheduleWithFixedDelay(this::tick,0,1500,TimeUnit.MILLISECONDS);
    }
    void tick(){
        if(paused || !mayReceive())return;
        if(session!=null)poll();
        else if(screen!=null || allowLive(true))discover();
    }
    void render(){main.post(()->{if(screen!=null)screen.render();});}
    void message(String s){event=s;render();}
    void reset(){
        clearSession();
        main.post(()->{if(session==null && (paused || !remembered))stopLive("");});
        status="已断开，请重新连接";render();
    }
    void connect(String address,String proof){
        if(session!=null)return;
        long epoch=disconnectEpoch;
        worker.execute(()->{
            if(session!=null || epoch!=disconnectEpoch)return;
            try {
                Lan next=new Lan(address);
                if(!proof.matches("[0-9]{6}|[a-fA-F0-9]{48}")) throw new IOException();
                java.security.KeyPair pair=Reconnect.create();
                next.publicKey=java.util.Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
                next.call("pair",proof,empty);
                if(epoch!=disconnectEpoch)return;
                remembered=false;
                try{
                    if(next.trust==null)throw new IOException();
                    javax.crypto.SecretKey derived=Reconnect.derive(pair.getPrivate(),next.trust);
                    TrustedComputer.save(derived);
                    String probe=UUID.randomUUID().toString();
                    if(!Reconnect.verify(TrustedComputer.get(),probe,Reconnect.sign(derived,probe)) ||
                         !BackgroundDiagnostics.newPairing(prefs.edit())
                             .putString("last",next.base).putString("peer",next.peer).commit())throw new IOException();
                    remembered=true;event="已记住电脑，下次自动连接";
                }catch(Exception e){event=next.trust==null?"电脑端过旧，仅本次可用。请退出旧版，打开互传 1.3 后重新配对":"手机未能保存配对记录，本次连接可用 · "+e.getClass().getSimpleName();}
                if(epoch!=disconnectEpoch)return;
                session=next;status="已配对";
                main.post(()->{
                    if(session!=next || epoch!=disconnectEpoch)return;
                    resumeUser();
                    if(live!=null && backgroundEnabled())prefs.edit().putString("livePeer",trustedPeer()).apply();
                    render();
                });
                if(!paused && mayReceive())poll();
            }catch(Lan.Status e){
                status=e.code==409?"电脑仍在等待旧连接，请先在电脑点断开，再配对":"请检查配对码是否有效";render();
            }catch(Exception e){status="连接失败，请检查地址和网络";render();}
        });
    }
    void leave(){disconnect(false);}
    private void disconnect(boolean forgetDevice){
        // Signal on the caller thread, before waiting for any previous network task.
        disconnectEpoch++;
        paused=true;
        prefs.edit().putBoolean("paused",true).remove("livePeer").apply();
        if(!forgetDevice && live!=null)BackgroundDiagnostics.record(prefs,Event.PAUSED);
        cancelFiles(session);stopLive("");
        status="正在断开…";render();
        worker.execute(()->{
            Lan target=session;
            reset();
            if(target!=null)closer.execute(()->{
                try{target.call("leave",null,empty);}catch(IOException ignored){}
            });
            if(forgetDevice){
                try{
                    forgetKey();prefs.edit().clear().putBoolean("paused",true).apply();remembered=false;
                    status="已忘记电脑，需重新配对";render();
                }catch(Exception e){message("无法清除配对记录");}
            }
        });
    }
    void retry(){
        Lan target=session;
        worker.execute(()->{if(current(target)){offers.retryFailed();poll();}});
    }
    private boolean current(Lan target){
        return target!=null && target==session && !target.control.stopped();
    }
    String callControl(Lan target,String path,byte[] body) throws IOException {
        return target.call(path,null,body);
    }
    private void updateNotes(String data) throws JSONException {
        if(data==null)return;
        JSONArray next=new JSONArray(data);
        String id=next.length()==0?"":next.getJSONObject(0).getString("id");
        String latest="";
        for(int j=0;j<next.length();j++){
            JSONObject item=next.getJSONObject(j);
            if(!item.getBoolean("fromPhone")){latest=item.getString("text");break;}
        }
        // Only advance the cursor after parsing. A bad response must be fetched again.
        known=id;latestText=latest;notes=next;
        if(next.length()>0 && !next.getJSONObject(0).getBoolean("fromPhone"))
            backgroundNotice("收到电脑文字，点此查看并复制");
    }
    void poll(){
        Lan target=session;
        if(!current(target))return;
        String query=offers.query(target);
        // Keep ACK retries bounded. A failed item rotates to the back, never blocking all others.
        int remaining=4;
        for(String id:new ArrayList<>(offers.saved)){
            if(remaining--==0 || !current(target) || !acknowledge(target,id))break;
        }
        if(!current(target))return;
        boolean listed=false,filesReached=false,filesOffline=false;
        try {
            String listing=callControl(target,query,null);
            filesReached=true;
            if(!current(target))return;
            offers.update(target,listing);
            listed=true;
        }catch(Exception e){
            if(denied(e)){expire(target);return;}
            filesOffline=!filesReached && e instanceof IOException && !(e instanceof Lan.Status);
        }
        if(!current(target))return;
        if(listed)startNext(target);
        boolean textOk=false,textOffline=false;
        try{
            String data=callControl(target,"text?known="+known,null);
            if(!current(target))return;
            updateNotes(data);
            textOk=true;
        }catch(Exception e){
            if(denied(e)){expire(target);return;}
            textOffline=e instanceof IOException && !(e instanceof Lan.Status);
        }
        if(!current(target))return;
        // An HTTP error or malformed response is not a lost connection. Never tear down
        // an active transfer solely because the two control endpoints were unreachable.
        if(!filesOffline || !textOffline)unreachablePolls=0;
        else if(++unreachablePolls>=3 && remembered && receiving==null && !target.sending.active()){
            lost();return;
        }
        if(listed)status=(textOk?"已连接 · ":"已连接（文字同步延迟） · ")+offers.computer;
        else status=textOk?"已连接，正在重试获取文件列表":"连接异常，正在重试…";
        render();
    }
    private boolean acknowledge(Lan target,String id){
        try{callControl(target,"saved/"+id,empty);}
        catch(Exception e){
            if(denied(e))expire(target);
            else if(current(target) && offers.saved.remove(id))offers.saved.add(id);
            return false;
        }
        if(!current(target))return false;
        offers.acknowledged(id);
        media.execute(()->{
            try{database.ackReceipt(target.peer,id);}
            catch(RuntimeException ignored){/* A stale receipt is safe; never delete the local file. */}
        });
        return true;
    }
    static boolean retryableDownload(Exception e){
        if(e instanceof Lan.Status){
            switch(((Lan.Status)e).code){
                case 408:case 409:case 429:case 500:case 502:case 503:case 504:return true;
                default:return false;
            }
        }
        return e instanceof java.net.SocketTimeoutException || e instanceof java.net.SocketException;
    }
    private void startNext(Lan target){
        if(!current(target) || receiving!=null || !mayReceive())return;
        RemoteOffers.Offer offer=offers.next();
        if(offer==null)return;
        Lan.Cancel job=new Lan.Cancel();receiving=job;
        downloads.execute(()->{
            Exception failure=null;
            try {
                if(current(target) && mayReceive()){
                    job.check();
                    if(!database.received(getContentResolver(),target.peer,offer.id,offer.size))
                        receive(target,job,offer.id,offer.name,offer.size);
                    refreshSoon();
                }else job.cancel(closer);
            }catch(Exception e){
                failure=e;
                if(denied(e))unauthorized(target);
            }
            Exception error=failure;
            worker.execute(()->{
                if(job!=receiving)return;
                receiving=null;
                if(!current(target) || job.stopped())return;
                if(error==null){
                    offers.saved.add(offer.id);
                    acknowledge(target,offer.id);
                }else if(retryableDownload(error) && offers.defer(offer.id,SystemClock.elapsedRealtime())){
                    message("接收暂时中断，稍后重试 · "+offer.name);
                }else{
                    offers.reject(offer.id);
                    message("接收失败，请检查手机空间和网络后点重试");
                }
                startNext(target);
            });
        });
    }
    private void receive(Lan target,Lan.Cancel job,String id,String name,long size) throws Exception {
        if(size<0 || name.contains("/") || name.contains("\\"))throw new IOException();
        job.check();
        message("接收中 · "+name);
        ContentResolver resolver=getContentResolver();
        ContentValues values=new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME,name);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,Received.DIRECTORY);
        values.put(MediaStore.MediaColumns.IS_PENDING,1);
        Uri uri=Objects.requireNonNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values));
        try {
            try(OutputStream out=resolver.openOutputStream(uri)){
                target.download(id,Objects.requireNonNull(out),size,job);
            }
            job.check();
            database.stageReceipt(target.peer,id,uri,size);
            job.check();
            values.clear();values.put(MediaStore.MediaColumns.IS_PENDING,0);
            if(resolver.update(uri,values,null,null)!=1)throw new IOException();
        }catch(Exception e){resolver.delete(uri,null,null);throw e;}
        try(Cursor row=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(row!=null && row.moveToFirst() && !row.isNull(0))name=row.getString(0);
        }catch(RuntimeException ignored){}
        // This file is visible now. A failed history write must not roll back the user's file.
        long historyId=database.publishReceipt(target.peer,id,name);
        if(!current(target) || job.stopped())return;
        message("已保存到 下载/互传 · "+name);
        if(historyId>0){
            try{alerts.received(historyId);}
            catch(RuntimeException ignored){/* A reminder is not part of saving or acknowledging the file. */}
        }
    }
    void text(String text){
        Lan target=session;
        worker.execute(()->{
            try {
                if(!current(target))throw new IOException();
                callControl(target,"text",text.getBytes(UTF_8));
                if(!current(target))return;
                main.post(()->{if(current(target) && screen!=null && screen.draft.getText().toString().equals(text))screen.draft.setText("");});
                message("文字已发送");poll();
            }catch(Exception e){
                if(denied(e))expire(target);
                else if(current(target))message("文字发送失败，草稿已保留");
            }
        });
    }
}
