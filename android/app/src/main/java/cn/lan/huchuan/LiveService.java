package cn.lan.huchuan;
import android.app.*;
import android.content.Intent;
import android.os.IBinder;

public class LiveService extends Service {
    private Transfers app;
    private static final int ID=41;
    static final String CHANNEL="transfers";
    public IBinder onBind(Intent i){return null;}
    public int onStartCommand(Intent i,int flags,int startId){
        app=(Transfers)getApplication();
        if(i!=null && "stop".equals(i.getAction())){
            app.setBackground(false);
            stopSelf();
            return START_NOT_STICKY;
        }
        // Re-check on delivery: a stop/forget may overtake startForegroundService().
        if(!app.allowLive(i==null)){
            app.liveDeclined();stopSelf(startId);
            return START_NOT_STICKY;
        }
        try {
            NotificationManager nm=getSystemService(NotificationManager.class);
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,"后台接收",NotificationManager.IMPORTANCE_LOW));
            // Promote promptly. Device verification and HTTP stay on the existing control worker.
            startForeground(ID,notice(app.session==null?"等待已配对电脑重连":"正在后台接收，点此打开互传"));
            return app.liveStarted(this)?START_STICKY:START_NOT_STICKY;
        }catch(RuntimeException e){
            app.liveFailed(e);stopSelf();return START_NOT_STICKY;
        }
    }
    Notification notice(String text){
        int mode=PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),mode);
        PendingIntent stop=PendingIntent.getService(this,1,new Intent(this,LiveService.class).setAction("stop"),mode);
        return new Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("互传 · 后台接收").setContentText(text).setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(open).addAction(new Notification.Action.Builder(null,"停止接收",stop).build()).build();
    }
    void update(String text){
        if(app.live!=this)return;
        try{getSystemService(NotificationManager.class).notify(ID,notice(text));}
        catch(RuntimeException ignored){/* Notification visibility must not interrupt the transfer. */}
    }
    @Override public void onTimeout(int id,int type){
        if(app!=null && app.live==this)app.liveTimedOut();
        stopSelf();
    }
    public void onDestroy(){
        if(app!=null)app.liveEnded(this);
        stopForeground(STOP_FOREGROUND_REMOVE);super.onDestroy();
    }
}
