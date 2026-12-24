package cn.lan.huchuan;

import android.content.*;
import java.util.*;
import org.json.*;

/** Positive media deletions only; independent of the history database transaction. */
final class ReceivedDeletionProofs {
    static final class Receipt {
        final String peer,id,uri;
        final long bytes,at;
        Receipt(String peer,String id,String uri,long bytes,long at){
            this.peer=peer;this.id=id;this.uri=uri;this.bytes=bytes;this.at=at;
        }
        boolean same(Receipt other){
            return peer.equals(other.peer) && id.equals(other.id) && uri.equals(other.uri) &&
                    bytes==other.bytes && at==other.at;
        }
        JSONArray encode(){return new JSONArray().put(peer).put(id).put(uri).put(bytes).put(at);}
        static Receipt decode(JSONArray row)throws JSONException{
            return new Receipt(row.getString(0),row.getString(1),row.getString(2),row.getLong(3),row.getLong(4));
        }
    }
    static final class Proof {
        final String identity;
        final List<Receipt> receipts;
        Proof(String identity,List<Receipt> receipts){this.identity=identity;this.receipts=new ArrayList<>(receipts);}
        String encode()throws JSONException{
            JSONArray rows=new JSONArray();
            for(Receipt r:receipts)rows.put(r.encode());
            return new JSONObject().put("identity",identity).put("receipts",rows).toString();
        }
        static Proof decode(Object raw)throws JSONException{
            if(!(raw instanceof String))return null;
            JSONObject obj=new JSONObject((String)raw);
            JSONArray rows=obj.getJSONArray("receipts");
            List<Receipt> receipts=new ArrayList<>();
            for(int i=0;i<rows.length();i++)receipts.add(Receipt.decode(rows.getJSONArray(i)));
            return new Proof(obj.getString("identity"),receipts);
        }
        boolean contains(Receipt expected){
            for(Receipt r:receipts)if(r.same(expected))return true;
            return false;
        }
    }
    private final SharedPreferences prefs;
    private final Map<Long,Proof> memory=new HashMap<>();
    ReceivedDeletionProofs(Context context){prefs=context.getSharedPreferences("receivedDeletionProofs",0);}
    private static String identity(FileHistory.Entry file){
        return file.time+"\n"+file.bytes+"\n"+file.uri+"\n"+file.name;
    }
    synchronized Proof find(FileHistory.Entry file){
        Proof proof=memory.get(file.id);
        if(proof!=null && proof.identity.equals(identity(file)))return proof;
        try{
            proof=Proof.decode(prefs.getString(Long.toString(file.id),null));
            if(proof!=null && proof.identity.equals(identity(file)))return proof;
        }catch(RuntimeException|JSONException ignored){}
        return null;
    }
    synchronized void remember(FileHistory.Entry file,List<Receipt> receipts){
        Proof proof=new Proof(identity(file),receipts);
        memory.put(file.id,proof);
        try{prefs.edit().putString(Long.toString(file.id),proof.encode()).commit();}
        catch(RuntimeException|JSONException ignored){/* Keep positive evidence in memory. */}
    }
    synchronized void forget(FileHistory.Entry file){
        memory.remove(file.id);
        try{prefs.edit().remove(Long.toString(file.id)).commit();}
        catch(RuntimeException ignored){}
    }
    synchronized boolean confirms(Receipt expected){
        for(Proof proof:memory.values())if(proof.contains(expected))return true;
        try{
            for(Object raw:prefs.getAll().values()){
                try{
                    Proof proof=Proof.decode(raw);
                    if(proof!=null && proof.contains(expected))return true;
                }catch(JSONException ignored){}
            }
        }catch(RuntimeException ignored){}
        return false;
    }
}
