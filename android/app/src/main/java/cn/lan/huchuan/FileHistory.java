package cn.lan.huchuan;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import android.net.Uri;
import android.provider.MediaStore;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Private, local metadata only. No session keys, text messages or file contents. */
final class FileHistory extends SQLiteOpenHelper {
    static final String[] TYPES={"全部类型","图片","视频","文档","压缩包","安装包","音频","其他"};
    static int type(String name){
        int dot=name.lastIndexOf('.');
        if(dot<0)return 7;
        switch(name.substring(dot+1).toLowerCase(Locale.ROOT)){
            case "png":case "jpg":case "jpeg":case "webp":case "gif":case "heic":case "heif":case "avif":case "bmp":case "svg":return 1;
            case "mp4":case "mov":case "mkv":case "avi":case "webm":case "3gp":case "flv":case "m4v":return 2;
            case "txt":case "log":case "md":case "pdf":case "doc":case "docx":case "xls":case "xlsx":case "ppt":case "pptx":case "csv":case "json":case "html":case "xml":case "epub":return 3;
            case "zip":case "7z":case "rar":case "tar":case "gz":case "xz":case "bz2":return 4;
            case "apk":case "apks":case "xapk":case "aab":case "msi":case "exe":return 5;
            case "mp3":case "aac":case "wav":case "flac":case "ogg":case "m4a":case "opus":return 6;
            default:return 7;
        }
    }
    static String size(long bytes){
        if(bytes<0)return "大小未知";
        if(bytes<1024)return bytes+" B";
        double n=bytes;int unit=0;
        while(n>=1024 && unit<4){n/=1024;unit++;}
        return String.format(Locale.ROOT,"%.1f %s",n,new String[]{"B","KB","MB","GB","TB"}[unit]);
    }
    static String day(LocalDate date,LocalDate today){
        return date.equals(today)?"今天":date.equals(today.minusDays(1))?"昨天":date.format(DateTimeFormatter.ofPattern("yyyy年M月d日"));
    }
    static final class Entry extends Received {
        final long id,bytes,time;
        final boolean sent;
        Entry(long id,Uri uri,String name,long bytes,long time,boolean sent){
            super(uri,name);this.id=id;this.bytes=bytes;this.time=time;this.sent=sent;
        }
        LocalDateTime date(){return LocalDateTime.ofInstant(Instant.ofEpochMilli(time),ZoneId.systemDefault());}
        String direction(){return sent?"已发送":"已接收";}
        boolean receivedDownload(){
            List<String> parts=uri.getPathSegments();
            return !sent && "content".equals(uri.getScheme()) && "media".equals(uri.getAuthority()) &&
                    parts.size()==3 && "downloads".equals(parts.get(1)) && parts.get(2).matches("[0-9]+");
        }
        boolean matches(int direction,int category,String keyword){
            return (direction==0 || direction==(sent?2:1)) && (category==0 || FileHistory.type(name)==category)
                    && name.toLowerCase(Locale.ROOT).contains(keyword.trim().toLowerCase(Locale.ROOT));
        }
    }
    final ReceivedDeletionProofs deletionProofs;
    FileHistory(Context context){
        super(context,"history.db",null,2);
        deletionProofs=new ReceivedDeletionProofs(context);
    }
    @Override public void onCreate(SQLiteDatabase db){
        db.execSQL("CREATE TABLE files(id INTEGER PRIMARY KEY AUTOINCREMENT,uri TEXT NOT NULL,name TEXT NOT NULL,bytes INTEGER NOT NULL,at_ms INTEGER NOT NULL,sent INTEGER NOT NULL,folded TEXT NOT NULL,category INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX ordered ON files(at_ms DESC,id DESC)");
        db.execSQL("CREATE UNIQUE INDEX incoming ON files(uri) WHERE sent=0");
        db.execSQL("CREATE TABLE migrations(name TEXT PRIMARY KEY)");
        createV2(db);
    }
    private static void createV2(SQLiteDatabase db){
        db.execSQL("CREATE INDEX file_sources ON files(uri)");
        db.execSQL("CREATE INDEX file_categories ON files(category,at_ms DESC,id DESC)");
        db.execSQL("CREATE INDEX file_directions ON files(sent,at_ms DESC,id DESC)");
        db.execSQL("CREATE TABLE receipts(peer TEXT NOT NULL,remote_id TEXT NOT NULL,uri TEXT NOT NULL,bytes INTEGER NOT NULL,"+
            "at_ms INTEGER NOT NULL,published INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(peer,remote_id))");
    }
    @Override public void onUpgrade(SQLiteDatabase db,int before,int after){
        if(before!=1 || after!=2)throw new IllegalStateException("Unknown database version");
        db.execSQL("ALTER TABLE files ADD COLUMN folded TEXT NOT NULL DEFAULT ''");
        db.execSQL("ALTER TABLE files ADD COLUMN category INTEGER NOT NULL DEFAULT 7");
        // Keep v1 rows, deletion decisions and one-time import state intact. Limit migration memory.
        long last=0;
        while(true){
            Map<Long,String> names=new LinkedHashMap<>();
            try(Cursor rows=db.rawQuery("SELECT id,name FROM files WHERE id>? ORDER BY id LIMIT 256",new String[]{Long.toString(last)})){
                while(rows.moveToNext())names.put(rows.getLong(0),rows.getString(1));
            }
            if(names.isEmpty())break;
            for(Map.Entry<Long,String> row:names.entrySet()){
                last=row.getKey();String name=row.getValue();
                db.execSQL("UPDATE files SET folded=?,category=? WHERE id=?",new Object[]{name.toLowerCase(Locale.ROOT),type(name),last});
            }
        }
        createV2(db);
    }
    long add(Uri uri,String name,long bytes,long time,boolean sent){
        ContentValues values=new ContentValues();
        values.put("uri",uri.toString());values.put("name",name);values.put("bytes",bytes);
        values.put("folded",name.toLowerCase(Locale.ROOT));values.put("category",type(name));
        values.put("at_ms",time);values.put("sent",sent?1:0);
        return getWritableDatabase().insertWithOnConflict("files",null,values,SQLiteDatabase.CONFLICT_IGNORE);
    }
    void remove(long id){getWritableDatabase().delete("files","id=?",new String[]{Long.toString(id)});}
    boolean removeSent(Entry entry){
        return entry.sent && getWritableDatabase().delete("files","id=? AND sent=1 AND uri=?",
                new String[]{Long.toString(entry.id),entry.uri.toString()})==1;
    }
    boolean containsReceived(Entry entry){
        try(Cursor c=getReadableDatabase().query("files",new String[]{"id"},"id=? AND sent=0 AND uri=?",
                new String[]{Long.toString(entry.id),entry.uri.toString()},null,null,null)){
            return c.moveToFirst();
        }
    }
    // MediaStore may be visible to history import while the receipt is still staged (0).
    // A confirmed deletion covers both staged and published (1) receipts for that item.
    private static final String LIVE_RECEIPT="published IN (0,1)";
    private static final String LIVE_AT_URI="uri=? AND "+LIVE_RECEIPT;
    long deleteReceivedMedia(Entry entry,java.util.function.LongSupplier delete,
                             java.util.function.LongConsumer confirmed){
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try{
            List<ReceivedDeletionProofs.Receipt> receipts=new ArrayList<>();
            try(Cursor row=db.query("receipts",new String[]{"peer","remote_id","bytes","at_ms"},
                    LIVE_AT_URI,new String[]{entry.uri.toString()},null,null,null)){
                while(row.moveToNext())receipts.add(new ReceivedDeletionProofs.Receipt(row.getString(0),
                        row.getString(1),entry.uri.toString(),row.getLong(2),row.getLong(3)));
            }
            // Tentative tombstones block receipt deletion until the provider result is known.
            db.execSQL("UPDATE receipts SET published=2 WHERE "+LIVE_AT_URI,
                    new String[]{entry.uri.toString()});
            long size=delete.getAsLong();
            if(size<0)return -1; // Roll back for an ineffective/failed media delete.
            confirmed.accept(size);
            // Capture positive evidence before a possible history transaction commit failure.
            deletionProofs.remember(entry,receipts);
            db.setTransactionSuccessful();
            return size;
        }finally{db.endTransaction();}
    }
    void finishReceivedDeletion(Entry entry,ReceivedDeletionProofs.Proof proof){
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try{
            // If the first tombstone commit failed, retry only the original receipt identities.
            // A later receipt for a reused URI must not be treated as deleted.
            for(ReceivedDeletionProofs.Receipt r:proof.receipts){
                db.execSQL("UPDATE receipts SET published=2 WHERE peer=? AND remote_id=? AND uri=?"+
                        " AND bytes=? AND at_ms=? AND "+LIVE_RECEIPT,
                        new String[]{r.peer,r.id,r.uri,Long.toString(r.bytes),Long.toString(r.at)});
            }
            db.delete("files","id=? AND sent=0 AND uri=?",
                    new String[]{Long.toString(entry.id),entry.uri.toString()});
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    void removeReceived(Entry entry){
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try{
            // A retry of an unacknowledged offer must not re-download a file the user deleted.
            db.execSQL("UPDATE receipts SET published=2 WHERE "+LIVE_AT_URI,new String[]{entry.uri.toString()});
            db.delete("files","id=? AND sent=0 AND uri=?",new String[]{Long.toString(entry.id),entry.uri.toString()});
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    boolean hasUri(Uri uri){
        try(Cursor c=getReadableDatabase().rawQuery("SELECT 1 FROM files WHERE uri=? LIMIT 1",new String[]{uri.toString()})){
            return c.moveToFirst();
        }
    }
    List<Entry> list(){return recent(Integer.MAX_VALUE);}
    List<Entry> recent(int limit){return page(0,0,"",null,limit);}
    List<Entry> page(int direction,int category,String keyword,Entry before,int limit){
        return page(direction,category,keyword,before,limit,null);
    }
    // A notification identifies an exact set of local, non-reusable row IDs.
    // Never infer membership from a filename, URI, timestamp range or the home feed.
    static final int BATCH_LIMIT=500;
    List<Entry> receivedPage(long[] ids,Entry before,int limit){
        if(ids==null || ids.length==0 || ids.length>BATCH_LIMIT)return Collections.emptyList();
        return page(1,0,"",before,limit,ids);
    }
    private List<Entry> page(int direction,int category,String keyword,Entry before,int limit,long[] ids){
        if(limit<1)throw new IllegalArgumentException("limit");
        ArrayList<Entry> entries=new ArrayList<>();
        ArrayList<String> args=new ArrayList<>();
        String sql="SELECT id,uri,name,bytes,at_ms,sent FROM files WHERE 1=1";
        if(direction!=0){sql+=" AND sent=?";args.add(direction==2?"1":"0");}
        if(ids!=null){
            sql+=" AND id IN ("+String.join(",",Collections.nCopies(ids.length,"?"))+")";
            for(long id:ids)args.add(Long.toString(id));
        }
        if(category!=0){sql+=" AND category=?";args.add(Integer.toString(category));}
        String needle=keyword.trim().toLowerCase(Locale.ROOT);
        if(!needle.isEmpty()){sql+=" AND instr(folded,?)>0";args.add(needle);}
        if(before!=null){
            sql+=" AND (at_ms,id)<(?,?)";args.add(Long.toString(before.time));args.add(Long.toString(before.id));
        }
        sql+=" ORDER BY at_ms DESC,id DESC LIMIT ?";args.add(Integer.toString(limit));
        try(Cursor c=getReadableDatabase().rawQuery(sql,args.toArray(new String[0]))){
            while(c.moveToNext())entries.add(new Entry(c.getLong(0),Uri.parse(c.getString(1)),c.getString(2),c.getLong(3),c.getLong(4),c.getInt(5)==1));
        }
        return entries;
    }
    // Stage only after the stream closes successfully, before making the MediaStore item visible.
    // A lost ACK must never trigger a second download just because this process was restarted.
    void stageReceipt(String peer,String id,Uri uri,long size){
        ContentValues row=new ContentValues();
        row.put("peer",peer);row.put("remote_id",id);row.put("uri",uri.toString());
        row.put("bytes",size);row.put("at_ms",System.currentTimeMillis());
        getWritableDatabase().insertOrThrow("receipts",null,row);
    }
    private static final String RECEIPT_KEY="peer=? AND remote_id=?";
    void publishReceipt(String peer,String id){publishReceipt(peer,id,null);}
    // Report only a newly inserted row, and only after the publication transaction commits.
    long publishReceipt(String peer,String id,String name){
        SQLiteDatabase db=getWritableDatabase();String[] key={peer,id};
        long historyId=-1;
        db.beginTransaction();
        try{
            try(Cursor c=db.query("receipts",new String[]{"uri","bytes","at_ms","published"},RECEIPT_KEY,key,null,null,null)){
                if(!c.moveToFirst())throw new IllegalStateException("Missing staged receipt");
                // A late publish must never turn a deletion (2) back into a live receipt.
                if(c.getInt(3)!=0){db.setTransactionSuccessful();return -1;}
                if(name!=null)historyId=add(Uri.parse(c.getString(0)),name,c.getLong(1),c.getLong(2),false);
            }
            ContentValues row=new ContentValues();row.put("published",1);
            if(db.update("receipts",row,RECEIPT_KEY,key)!=1)throw new IllegalStateException("Missing staged receipt");
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
        return historyId;
    }
    void ackReceipt(String peer,String id){
        getWritableDatabase().delete("receipts",RECEIPT_KEY,new String[]{peer,id});
    }
    private boolean missingReceipt(ReceivedDeletionProofs.Receipt observed,int observedState){
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try{
            int currentState;
            try(Cursor current=db.query("receipts",new String[]{"uri","bytes","at_ms","published"},RECEIPT_KEY,
                    new String[]{observed.peer,observed.id},null,null,null)){
                // A successful ACK may already have removed the previously observed receipt.
                if(!current.moveToFirst()){db.setTransactionSuccessful();return true;}
                ReceivedDeletionProofs.Receipt latest=new ReceivedDeletionProofs.Receipt(observed.peer,observed.id,
                        current.getString(0),current.getLong(1),current.getLong(2));
                if(!observed.same(latest))throw new IllegalStateException("Receipt changed during media verification");
                currentState=current.getInt(3);
            }
            // Match the exact deletion decision even if its history transaction commit failed.
            // This check and removal share the deletion decision's SQLite write lock, and
            // no provider Cursor or descriptor is held here.
            if(currentState==2 || deletionProofs.confirms(observed)){
                db.setTransactionSuccessful();return true;
            }
            if(currentState!=observedState)throw new IllegalStateException("Receipt changed during media verification");
            int removed=db.delete("receipts",RECEIPT_KEY+" AND uri=? AND bytes=? AND at_ms=? AND published=?",
                    new String[]{observed.peer,observed.id,observed.uri,Long.toString(observed.bytes),
                            Long.toString(observed.at),Integer.toString(observedState)});
            if(removed!=1)throw new IllegalStateException("Receipt changed during media verification");
            db.setTransactionSuccessful();return false;
        }finally{db.endTransaction();}
    }
    boolean received(ContentResolver resolver,String peer,String id,long size){
        Uri uri;int observedState;long observedAt;
        try(Cursor c=getReadableDatabase().query("receipts",new String[]{"uri","bytes","published","at_ms"},RECEIPT_KEY,
                                                 new String[]{peer,id},null,null,null)){
            if(!c.moveToFirst())return false;
            if(c.getLong(1)!=size)throw new IllegalStateException("Receipt size changed");
            observedState=c.getInt(2);
            if(observedState==2)return true;
            uri=Uri.parse(c.getString(0));observedAt=c.getLong(3);
        }
        boolean published=observedState!=0;
        // Unknown provider state is not absence: retry verification rather than re-downloading.
        String[] columns={MediaStore.MediaColumns.IS_PENDING,MediaStore.MediaColumns.SIZE,MediaStore.MediaColumns.DISPLAY_NAME};
        boolean missing,pending=false;String name=null;long catalogSize=-1;
        try(Cursor c=resolver.query(uri,columns,null,null,null)){
            if(c==null)throw new IllegalStateException("Cannot verify receipt");
            missing=!c.moveToFirst();
            if(!missing){
                if(c.isNull(0) || c.isNull(2))throw new IllegalStateException("Incomplete media metadata");
                pending=c.getInt(0)!=0;catalogSize=c.isNull(1)?-1:c.getLong(1);name=c.getString(2);
            }
        }
        if(missing)return missingReceipt(new ReceivedDeletionProofs.Receipt(peer,id,uri.toString(),size,observedAt),observedState);
        try(android.os.ParcelFileDescriptor file=resolver.openFileDescriptor(uri,"r")){
            if(file==null)throw new IllegalStateException("Cannot open received file");
            long actual=file.getStatSize();
            if((actual<0?catalogSize:actual)!=size)throw new IllegalStateException("Cannot verify file length");
        }catch(java.io.IOException e){throw new IllegalStateException("Cannot read received file",e);}
        if(pending){
            if(published)throw new IllegalStateException("Published file is pending");
            ContentValues values=new ContentValues();values.put(MediaStore.MediaColumns.IS_PENDING,0);
            if(resolver.update(uri,values,null,null)!=1)throw new IllegalStateException("Cannot publish received file");
        }
        if(!published)publishReceipt(peer,id,name);
        return true;
    }
    // One migration, not a directory mirror: deleting a record must not resurrect it.
    void importExisting(ContentResolver resolver){
        SQLiteDatabase db=getWritableDatabase();
        try(Cursor c=db.rawQuery("SELECT 1 FROM migrations WHERE name='downloads'",null)){if(c.moveToFirst())return;}
        Uri collection=MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        String[] columns={MediaStore.MediaColumns._ID,MediaStore.MediaColumns.DISPLAY_NAME,MediaStore.MediaColumns.SIZE,MediaStore.MediaColumns.DATE_ADDED};
        String filter=MediaStore.MediaColumns.RELATIVE_PATH+"=? AND "+MediaStore.MediaColumns.IS_PENDING+"=0";
        try(Cursor c=resolver.query(collection,columns,filter,new String[]{Received.DIRECTORY},null)){
            if(c==null)return;
            db.beginTransaction();
            try{
                while(c.moveToNext())add(ContentUris.withAppendedId(collection,c.getLong(0)),c.getString(1),c.isNull(2)?-1:c.getLong(2),c.getLong(3)*1000,false);
                db.execSQL("INSERT INTO migrations VALUES('downloads')");db.setTransactionSuccessful();
            }finally{db.endTransaction();}
        }
    }
}

