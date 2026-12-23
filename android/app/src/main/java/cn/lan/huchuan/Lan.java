package cn.lan.huchuan;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import org.json.*;

final class Lan {
    interface ConnectionFactory { HttpURLConnection open(URL url) throws IOException; }
    private final ConnectionFactory connections;
    final String base;
    String cookie,trust,publicKey;
    // Random, local-only pairing identity. Never use the address as a device identifier.
    String peer=java.util.UUID.randomUUID().toString();
    final Cancel control=new Cancel(), sending=new Cancel();
    void stop(Executor closer){
        control.cancel(closer);
        sending.cancel(closer);
    }

    static final class Stalled extends SocketTimeoutException {
        final boolean waitingForSave;
        Stalled(boolean saving){
            super(saving?"等待电脑保存超时":"上传长时间没有进展");
            waitingForSave=saving;
        }
    }

    // A byte-progress deadline, not a total duration limit. Once all bytes have
    // been submitted, only the independent save/receipt deadline applies.
    static final class UploadWatch {
        static final long IDLE_MS=60_000, SAVE_MS=120_000;
        private long since;
        private volatile boolean waiting, stalled;
        boolean possible;
        final Runnable onSaving;
        UploadWatch(long nowMs){this(nowMs,()->{});}
        UploadWatch(long nowMs,Runnable onSaving){since=nowMs;this.onSaving=onSaving;}
        synchronized void progress(long nowMs){if(!waiting && !stalled)since=nowMs;}
        synchronized void saving(long nowMs){
            if(!waiting && !stalled){waiting=true;since=nowMs;}
        }
        synchronized boolean expired(long nowMs){
            return stalled || nowMs-since >= (waiting?SAVE_MS:IDLE_MS);
        }
        synchronized boolean expire(long nowMs){
            if(stalled || !expired(nowMs))return false;
            stalled=true;return true;
        }
    }
    static long now(){return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());}
    private static final ScheduledExecutorService TIMER=Executors.newSingleThreadScheduledExecutor();
    private static final ExecutorService INTERRUPT=Executors.newFixedThreadPool(2);

    // A token is confined to one serial I/O lane. Cancellation can come from the UI:
    // mark it first, then disconnect off the main thread to interrupt a blocking read/write.
    static final class Cancel {
        private volatile boolean cancelled;
        private volatile UploadWatch watch;
        private HttpURLConnection connection;
        private InputStream source;
        boolean stopped(){return cancelled;}
        synchronized boolean active(){return connection!=null && !cancelled;}
        void check() throws InterruptedIOException {
            if(cancelled)throw new InterruptedIOException("传输已取消");
            UploadWatch current=watch;
            if(current!=null && current.stalled)throw new Stalled(current.waiting);
        }
        synchronized void bind(HttpURLConnection c,InputStream input) throws IOException {
            check();connection=c;source=input;
        }
        synchronized void release(){connection=null;source=null;}
        private static void interrupt(HttpURLConnection c,InputStream input,Executor closer){
            if(c!=null)closer.execute(c::disconnect);
            if(input!=null)closer.execute(()->{try{input.close();}catch(IOException|RuntimeException ignored){}});
        }
        void cancel(Executor closer){
            HttpURLConnection c;
            InputStream input;
            synchronized(this){
                if(cancelled)return;
                cancelled=true;c=connection;input=source;
            }
            interrupt(c,input,closer);
        }
        private synchronized void expire(UploadWatch expected){
            // A late alarm must never close the next request or cancel the session.
            if(!cancelled && watch==expected && connection!=null && expected.expire(now()))
                interrupt(connection,source,INTERRUPT);
        }
    }
    Lan(String address) throws IOException {
        this(address,url->(HttpURLConnection)url.openConnection(Proxy.NO_PROXY));
    }
    Lan(String address,ConnectionFactory factory) throws IOException {
        connections=factory;
        String host=address.trim().replaceFirst("^http://", "").replaceFirst("/$", "");
        if(!host.contains(":")) host+=":52879";
        if(!host.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}:[1-9][0-9]{0,4}")) throw new IOException();
        String[] parts=host.split(":");
        for(String n:parts[0].split("\\.")) if(Integer.parseInt(n)>255 || (n.length()>1 && n.startsWith("0"))) throw new IOException();
        if(!InetAddress.getByName(parts[0]).isSiteLocalAddress() || Integer.parseInt(parts[1])>65535) throw new IOException();
        base="http://"+host;
    }
    static class Status extends IOException {
        final int code;
        Status(int value){code=value;}
    }
    private HttpURLConnection request(String path,String proof,String file,InputStream body,
                                       long size,Cancel cancel,String operation) throws IOException {
        cancel.check();
        HttpURLConnection c=connections.open(new URL(base+"/api/"+path));
        try {
            cancel.bind(c,file==null?null:body);
            if(operation!=null)c.setRequestProperty("X-Transfer-Id",operation);
            c.setInstanceFollowRedirects(false);
            boolean probing=path.equals("challenge") || path.equals("resume");
            c.setConnectTimeout(probing?1000:4500);
            c.setReadTimeout(file!=null?(int)UploadWatch.SAVE_MS:probing?1800:20000);
            if(path.equals("pair") && publicKey!=null)c.setRequestProperty("X-Device-Key",publicKey);
            c.setRequestProperty("User-Agent","HuChuan/1.3 Android");
            c.setRequestProperty("Accept-Encoding","identity");
            if(cookie!=null) c.setRequestProperty("Cookie",cookie);
            if(proof!=null) c.setRequestProperty("X-Pair",proof);
            if(file!=null) c.setRequestProperty("X-File-Name",URLEncoder.encode(file,"UTF-8").replace("+","%20"));
            if(size>=0){
                c.setRequestProperty("X-HuChuan","1"); c.setDoOutput(true); c.setFixedLengthStreamingMode(size);
                c.setRequestProperty("Content-Type","application/octet-stream");
                cancel.check();
                UploadWatch watch=cancel.watch;
                if(watch!=null && size==0)watch.possible=true;
                try(OutputStream out=c.getOutputStream()){if(body!=null) copy(body,out,size,cancel);}
                cancel.check();
                if(watch!=null){watch.saving(now());watch.onSaving.run();}
            }
            cancel.check();
            int status=c.getResponseCode();
            if(status!=200 && status!=204) throw new Status(status);
            if(proof!=null)trust=c.getHeaderField("X-Trust");
            if(proof!=null && !path.equals("challenge")){
                String header=c.getHeaderField("Set-Cookie");
                if(header==null || !header.matches("hc_device=[a-fA-F0-9]{48};.*")) throw new IOException();
                cookie=header.split(";")[0];
            }
            return c;
        }catch(IOException|RuntimeException e){cancel.release();c.disconnect();throw e;}
    }
    static void copy(InputStream in,OutputStream out,long expected) throws IOException {
        copy(in,out,expected,new Cancel());
    }
    static void copy(InputStream in,OutputStream out,long expected,Cancel cancel) throws IOException {
        byte[] buffer=new byte[65536];
        for(;;){
            cancel.check();
            int n=in.read(buffer);
            cancel.check();
            if(n==-1)break;
            if(n==0)continue;
            if((expected-=n)<0)throw new IOException();
            UploadWatch watch=cancel.watch;
            // A final write can reach Windows even when it throws locally.
            if(watch!=null && expected==0)watch.possible=true;
            out.write(buffer,0,n);
            if(watch!=null)watch.progress(now());
        }
        if(expected!=0)throw new EOFException();
    }
    void download(String id,OutputStream out,long size,Cancel cancel) throws IOException {
        HttpURLConnection c=request("get/"+id,null,null,null,-1,cancel,null);
        try(InputStream in=c.getInputStream()){copy(in,out,size,cancel);}
        finally{cancel.release();c.disconnect();}
    }

    static String receiptName(String raw,long expected) throws IOException {
        try {
            if(raw!=null && expected>=0){
                JSONTokener parser=new JSONTokener(raw);
                Object value=parser.nextValue();
                if(value instanceof JSONObject && parser.nextClean()==0){
                    JSONObject receipt=(JSONObject)value;
                    Object name=receipt.opt("name"),size=receipt.opt("size");
                    if(name instanceof String && (size instanceof Long || size instanceof Integer)
                            && ((Number)size).longValue()==expected){
                        String saved=(String)name;
                        // Windows can sanitize a name or add a duplicate-name suffix.
                        if(!saved.trim().isEmpty() && !saved.equals(".") && !saved.equals("..")
                            && saved.length()<=255 && saved.indexOf('/')<0 && saved.indexOf('\\')<0
                            && saved.chars().noneMatch(Character::isISOControl))return saved;
                    }
                }
            }
        }catch(JSONException ignored){}
        throw new IOException("电脑回执缺少有效文件名或文件大小不符");
    }

    // The receipt lookup and the upload share the outgoing lane and cancellation
    // token, never the control lane. A timeout interrupts only its own binding.
    private String exchange(String path,String id,String name,InputStream in,long size,UploadWatch watch) throws IOException {
        sending.watch=watch;
        ScheduledFuture<?> alarm=TIMER.scheduleWithFixedDelay(()->sending.expire(watch),1,1,TimeUnit.SECONDS);
        try {
            HttpURLConnection c=request(path,null,name,in,size,sending,id);
            try {
                sending.check();
                if(c.getResponseCode()!=200)throw new IOException("电脑没有返回保存回执");
                try(InputStream response=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
                    byte[] buf=new byte[2048];int n;
                    while((n=response.read(buf))!=-1){
                        sending.check();
                        if(out.size()+n>16384)throw new IOException("电脑回执过长");
                        out.write(buf,0,n);
                    }
                    sending.check();
                    return new String(out.toByteArray(),StandardCharsets.UTF_8);
                }
            }finally{sending.release();c.disconnect();}
        }catch(Status e){throw e;}
        catch(IOException|RuntimeException e){
            if(sending.stopped())throw new InterruptedIOException("传输已取消");
            if(watch.stalled || e instanceof SocketTimeoutException)throw new Stalled(watch.waiting);
            throw e;
        }finally{
            alarm.cancel(false);
            sending.watch=null;
        }
    }

    String upload(String id,String name,InputStream in,long size) throws IOException {
        return upload(id,name,in,size,new UploadWatch(now()));
    }
    String upload(String id,String name,InputStream in,long size,UploadWatch watch) throws IOException {
        return receiptName(exchange("upload",id,name,in,size,watch),size);
    }
    String uploadStatus(String id) throws IOException {
        UploadWatch watch=new UploadWatch(now());
        watch.saving(now());
        try{return exchange("upload/"+id,null,null,null,-1,watch);}
        catch(Status e){if(e.code==404)return null;throw e;}
    }
    String call(String path,String proof,byte[] data) throws IOException {
        // Leave is deliberately the only request permitted after the session has been stopped.
        return call(path,proof,data,path.equals("leave")?new Cancel():control);
    }
    private String call(String path,String proof,byte[] data,Cancel cancel) throws IOException {
        HttpURLConnection c=request(path,proof,null,data==null?null:new ByteArrayInputStream(data),data==null?-1:data.length,cancel,null);
        try {
            if(c.getResponseCode()==204)return null;
            try(InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
                byte[] buf=new byte[32768];int n;
                while((n=in.read(buf))!=-1){
                    cancel.check();if(out.size()+n>14000000)throw new IOException();out.write(buf,0,n);
                }
                return new String(out.toByteArray(),StandardCharsets.UTF_8);
            }
        }finally{cancel.release();c.disconnect();}
    }
}
