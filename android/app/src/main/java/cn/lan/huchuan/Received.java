package cn.lan.huchuan;

import android.content.*;
import android.net.Uri;
import android.os.Environment;
import android.webkit.MimeTypeMap;
import java.util.*;

class Received {
    static final String DIRECTORY=Environment.DIRECTORY_DOWNLOADS+"/互传/";
    static final String APK="application/vnd.android.package-archive";
    final Uri uri;
    final String name;
    Received(Uri uri,String name){this.uri=uri;this.name=name;}

    String extension(){
        int dot=name.lastIndexOf('.');
        return dot<0?"":name.substring(dot+1).toLowerCase(Locale.ROOT);
    }
    boolean isText(){
        return switch(extension()){
            case "txt","log","md","json","csv","xml","ini","yaml","yml" -> true;
            default -> false;
        };
    }
    String type(ContentResolver resolver){
        String ext=extension();
        if(ext.equals("apk"))return APK;
        if(isText())return "text/plain";
        String guess=MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if(guess!=null)return guess;
        try {
            String actual=resolver.getType(uri);
            if(actual!=null && !actual.isEmpty() && !actual.equals("application/octet-stream"))return actual;
        }catch(RuntimeException ignored){} // Some providers allow reads but no metadata query.
        return "*/*";
    }
    Intent view(ContentResolver resolver){
        Intent intent=new Intent(Intent.ACTION_VIEW).setDataAndType(uri,type(resolver))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri(name,uri));
        return intent;
    }
}
