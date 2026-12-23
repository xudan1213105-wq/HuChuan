package cn.lan.huchuan;

import android.net.Uri;
import java.io.IOException;
import java.util.*;
import org.json.*;

/** Control-thread only. A 204 reuses the pending work, not an empty list. */
final class RemoteOffers {
    static final class Offer {
        final String id,name;
        final long size;
        Offer(JSONObject entry) throws JSONException {
            id=entry.getString("id");name=entry.getString("name");size=entry.getLong("size");
        }
    }
    private Lan owner;
    private String version="";
    String computer="";
    final Map<String,Offer> pending=new LinkedHashMap<>();
    final Set<String> saved=new LinkedHashSet<>(),failed=new HashSet<>();
    private static final long[] BACKOFF_MS={1500,4500};
    private static final class Retry {
        final int attempt;
        final long due;
        Retry(int attempt,long due){this.attempt=attempt;this.due=due;}
    }
    private final Map<String,Retry> retries=new HashMap<>();
    void clear(){
        owner=null;version="";computer="";
        pending.clear();saved.clear();failed.clear();retries.clear();
    }
    String query(Lan target){
        if(owner!=target)clear();
        return version.isEmpty()?"files":"files?known="+Uri.encode(version);
    }
    void update(Lan target,String data) throws JSONException,IOException {
        if(owner!=target)clear();
        if(data==null){
            if(version.isEmpty())throw new IOException("缺少文件清单");
            return;
        }
        JSONObject list=new JSONObject(data);
        JSONArray files=list.getJSONArray("files");
        Map<String,Offer> next=new LinkedHashMap<>();
        for(int i=0;i<files.length();i++){
            JSONObject item=files.getJSONObject(i);
            if(item.optBoolean("saved") || item.optBoolean("unavailable"))continue;
            Offer offer=new Offer(item);
            if(offer.id.matches("[a-f0-9]{32}"))next.put(offer.id,offer);
        }
        computer=list.getString("computer");
        version=list.optString("version","");
        pending.clear();pending.putAll(next);
        saved.retainAll(next.keySet());failed.retainAll(next.keySet());retries.keySet().retainAll(next.keySet());
        owner=target;
    }
    // Keep the backoff on the offer, not in the executor queue. Other files can run first.
    boolean defer(String id,long now){
        if(!pending.containsKey(id) || failed.contains(id) || saved.contains(id))return false;
        Retry prior=retries.get(id);
        int attempt=prior==null?0:prior.attempt;
        if(attempt>=BACKOFF_MS.length){reject(id);return false;}
        retries.put(id,new Retry(attempt+1,now+BACKOFF_MS[attempt]));
        return true;
    }
    void reject(String id){
        retries.remove(id);
        if(pending.containsKey(id))failed.add(id);
    }
    void retryFailed(){failed.clear();}
    Offer next(){return next(android.os.SystemClock.elapsedRealtime());}
    Offer next(long now){
        for(Offer item:pending.values()){
            Retry retry=retries.get(item.id);
            if((retry==null || retry.due<=now) && !saved.contains(item.id) && !failed.contains(item.id))return item;
        }
        return null;
    }
    void acknowledged(String id){
        pending.remove(id);saved.remove(id);failed.remove(id);retries.remove(id);
    }
}
