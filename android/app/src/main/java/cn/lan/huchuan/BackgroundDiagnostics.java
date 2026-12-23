package cn.lan.huchuan;

import android.content.SharedPreferences;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Only fixed categories and local timestamps, scoped to the existing pairing preferences. */
final class BackgroundDiagnostics {
    private static final String SERVICE="bgDiagService", ACTION="bgDiagAction",
            LINK="bgDiagLink", RECOVERED="bgDiagRecoveredAt";
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("MM-dd HH:mm:ss",Locale.CHINA);

    enum Event {
        START_RESTRICTED(SERVICE,"后台接收启动受系统限制"),
        START_FAILED(SERVICE,"后台接收启动失败"), TIMEOUT(SERVICE,"后台接收已达系统时限"),
        STOPPED(SERVICE,"后台接收服务已停止"), DISABLED(ACTION,"手动关闭后台接收"),
        PAUSED(ACTION,"手动断开连接"), LOST(LINK,"后台连接中断"), EXPIRED(LINK,"后台会话已失效");
        final String slot,label;
        Event(String slot,String label){this.slot=slot;this.label=label;}
    }

    // No per-poll writes. Manual stops and successful retries never erase a service failure.
    static synchronized void record(SharedPreferences prefs,Event event){
        try {
            SharedPreferences.Editor edit=prefs.edit().putString(event.slot,event.name())
                .putLong(event.slot+"At",System.currentTimeMillis());
            if(LINK.equals(event.slot))edit.remove(RECOVERED);
            edit.apply();
        }catch(RuntimeException ignored){ /* Diagnostics never control receiving. */ }
    }

    static synchronized void recovered(SharedPreferences prefs){
        try {
            if(prefs.contains(LINK) && !prefs.contains(RECOVERED))
                prefs.edit().putLong(RECOVERED,System.currentTimeMillis()).apply();
        }catch(RuntimeException ignored){}
    }

    // Clear in the same transaction that replaces the pairing. Forget already clears all prefs.
    static SharedPreferences.Editor newPairing(SharedPreferences.Editor edit){
        return edit.remove(SERVICE).remove(SERVICE+"At").remove(ACTION).remove(ACTION+"At")
            .remove(LINK).remove(LINK+"At").remove(RECOVERED);
    }

    private static String time(long at){
        return TIME.format(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()));
    }

    static synchronized String summary(SharedPreferences prefs){
        try {
            StringBuilder lines=new StringBuilder();
            for(String slot:new String[]{SERVICE,LINK,ACTION}){
                String code=prefs.getString(slot,null);
                if(code==null)continue;
                Event event=Event.valueOf(code);
                if(!event.slot.equals(slot))continue;
                if(lines.length()>0)lines.append('\n');
                lines.append("上次").append(event.label).append("：").append(time(prefs.getLong(slot+"At",0)));
                if(LINK.equals(slot) && prefs.contains(RECOVERED))
                    lines.append("\n已重连：").append(time(prefs.getLong(RECOVERED,0)));
            }
            return lines.toString();
        }catch(RuntimeException ignored){return "";}
    }
}
