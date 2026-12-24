package cn.lan.huchuan;

import android.app.AlertDialog;
import android.content.*;
import android.graphics.*;
import android.graphics.text.LineBreaker;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.text.Layout;
import android.text.TextUtils;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.Future;
import cn.lan.huchuan.FileHistory.Entry;
import static cn.lan.huchuan.MainActivity.*;

/** One user-initiated open at a time, independent of history refreshes. */
final class FileOpener {
    private final MainActivity ui;
    private AlertDialog loading;
    private AlertDialog active;
    private Future<?> reading;
    private Runnable delayedProgress;
    private boolean progressShown;
    private int sourcePage;
    private Runnable pending;
    private Intent installer;
    private static final int TEXT_LIMIT=32768;
    private static final String LIMIT_NOTICE="仅预览前 "+TEXT_LIMIT+" 个字符";
    FileOpener(MainActivity activity){ui=activity;}

    void open(Entry file){
        if(loading!=null)return;
        sourcePage=ui.page;
        AlertDialog progress=new AlertDialog.Builder(ui).setCustomTitle(header(file,"正在读取…"))
                .setNegativeButton("取消",(d,w)->cancelOpen(d)).create();
        loading=progress;progressShown=false;
        progress.setOnCancelListener(this::cancelOpen);
        delayedProgress=()->{
            if(loading!=progress || ui.app.screen!=ui || ui.isFinishing() || ui.isDestroyed())return;
            if(sourcePage!=ui.page){cancelOpen(progress);return;}
            progressShown=true;progress.show();
        };
        ui.app.main.postDelayed(delayedProgress,200);
        reading=ui.app.opener.submit(()->{
            Runnable result=prepare(file);
            ui.runOnUiThread(()->{
                if(loading!=progress || ui.isDestroyed() || ui.isFinishing())return;
                reading=null;
                clearDelay();
                pending=result;
                resume();
            });
        });
    }
    private void clearDelay(){
        if(delayedProgress!=null)ui.app.main.removeCallbacks(delayedProgress);
        delayedProgress=null;
    }
    private void cancelOpen(DialogInterface dialog){
        if(dialog==null || loading!=dialog)return;
        loading=null;pending=null;
        clearDelay();
        if(reading!=null)reading.cancel(true);
        reading=null;
        dialog.dismiss();
    }
    void resume(){
        if(ui.app.screen!=ui || pending==null || loading==null)return;
        // Back or a tap outside can dismiss the loader before onCancel is dispatched.
        if(sourcePage!=ui.page || (progressShown && !loading.isShowing())){
            cancelOpen(loading);return;
        }
        Runnable result=pending;pending=null;
        loading.dismiss();loading=null;
        result.run();
    }
    void destroy(){
        cancelOpen(loading);
        if(active!=null)active.dismiss();
        active=null;installer=null;
    }
    private Runnable prepare(Entry file){
        ContentResolver resolver=ui.getContentResolver();
        try {
            Intent view=file.view(resolver);
            if(FileHistory.type(file.name)==1 && !file.extension().equals("svg")){
                try{
                    int[] dimensions=new int[2];
                    Bitmap image=ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver,file.uri),(decoder,info,source)->{
                        dimensions[0]=info.getSize().getWidth();dimensions[1]=info.getSize().getHeight();
                        int longest=Math.max(dimensions[0],dimensions[1]);
                        decoder.setTargetSampleSize(Math.max(1,(int)Math.ceil(longest/2048.0)));
                    });
                    return ()->{
                        ImageView preview=new ImageView(ui);
                        String size=dimensions[0]+" × "+dimensions[1];
                        preview.setContentDescription("图片预览："+file.name+"，"+size+" 像素");
                        preview.setAdjustViewBounds(true);preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
                        preview.setBackground(ui.shape(BG,12));ui.pad(preview,8,8);preview.setImageBitmap(image);
                        previewDialog(file,view,preview,size,false);
                    };
                }catch(IOException|IllegalArgumentException ignored){} // Let another viewer try unsupported formats.
            }
            try(InputStream stream=resolver.openInputStream(file.uri)){
                if(stream==null)throw new IOException();
                if(file.isText()){
                    TextPreview text=readText(stream);
                    return ()->previewText(file,view,text);
                }
            }
            return ()->launch(view);
        }catch(SecurityException e){return ()->readError(file,file.sent?
                "读取权限已失效。请从文件选择器重新选择原文件。":"读取权限已失效。请在系统下载中查看，或让电脑重发。");}
        catch(FileNotFoundException e){return ()->readError(file,"文件可能已移动或删除。请检查原文件是否还在。");}
        catch(IOException|RuntimeException e){return ()->readError(file,"暂时无法读取。请确认文件已下载到手机，再重试。");}
    }
    private static final class TextPreview {
        final String text;
        final boolean truncated;
        TextPreview(String text,boolean truncated){this.text=text;this.truncated=truncated;}
    }
    static String readPreview(InputStream stream)throws IOException{
        TextPreview preview=readText(stream);
        return preview.text+(preview.truncated?"\n\n"+LIMIT_NOTICE+"，打开原文件可查看全文。":"");
    }
    private static TextPreview readText(InputStream stream)throws IOException{
        char[] chars=new char[TEXT_LIMIT+1];int n=0;
        Reader reader=new InputStreamReader(stream,StandardCharsets.UTF_8);
        while(n<chars.length){int read=reader.read(chars,n,chars.length-n);if(read<0)break;n+=read;}
        if(n<=TEXT_LIMIT)return new TextPreview(new String(chars,0,n),false);
        // Never leave half an emoji at the end of a bounded preview.
        int end=Character.isSurrogatePair(chars[TEXT_LIMIT-1],chars[TEXT_LIMIT])?TEXT_LIMIT-1:TEXT_LIMIT;
        return new TextPreview(new String(chars,0,end),true);
    }
    private boolean compact(){
        android.content.res.Configuration config=ui.getResources().getConfiguration();
        return config.screenHeightDp<440 || config.screenWidthDp<360 || config.fontScale>=1.25f;
    }
    private LinearLayout header(Entry file,String detail){
        boolean small=compact();
        LinearLayout box=ui.column(null);
        int inset=ui.dp(small?14:20);
        box.setPaddingRelative(inset,ui.dp(small?8:16),inset,ui.dp(small?6:10));
        TextView title=ui.label(box,file.name,small?16:18);
        ui.pad(title,0,2);
        ui.bold(title);title.setAccessibilityHeading(true);
        title.setMaxLines(small?1:2);title.setEllipsize(TextUtils.TruncateAt.END);
        title.setContentDescription(file.name);
        String ext=file.extension();
        String type=ext.matches("[a-z0-9]{1,8}")?ext.toUpperCase(Locale.ROOT):FileHistory.TYPES[FileHistory.type(file.name)];
        TextView meta=ui.label(box,type+"  ·  "+FileHistory.size(file.bytes)+"  ·  "+detail,13);
        meta.setMaxLines(small?1:2);meta.setEllipsize(TextUtils.TruncateAt.END);
        meta.setTextColor(MUTED);ui.pad(meta,0,1);
        return box;
    }
    private void previewText(Entry file,Intent view,TextPreview preview){
        String visible=preview.text;
        boolean plain=file.extension().equals("txt") || file.extension().equals("md");
        TextView body=new TextView(ui);ui.pad(body,14,12);
        body.setBackground(ui.shape(BG,12));body.setTextColor(visible.isEmpty()?MUTED:INK);
        body.setTextSize(plain?16:14);
        if(!plain)body.setTypeface(Typeface.MONOSPACE);
        body.setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE);
        body.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
        body.setLineSpacing(ui.dp(2),1.12f);body.setTextIsSelectable(!visible.isEmpty());
        body.setText(visible.isEmpty()?"文件为空":visible);
        previewDialog(file,view,body,"UTF-8",preview.truncated);
    }
    private void previewDialog(Entry file,Intent view,View preview,String details,boolean truncated){
        boolean small=compact();
        LinearLayout title=header(file,details);
        if(truncated){
            TextView notice=ui.label(title,small?LIMIT_NOTICE:LIMIT_NOTICE+"，打开原件可查看全文",13);
            notice.setTextColor(BLUE);notice.setBackground(ui.shape(PALE,8));
            ui.pad(notice,8,small?2:5);ui.gap(notice,small?2:6);
        }
        // The fixed title and button panel never scroll with the file. Long screenshots
        // use their natural aspect ratio inside the same viewport as selectable text.
        ScrollView scroll=new ScrollView(ui);
        scroll.setFillViewport(true);scroll.setVerticalScrollBarEnabled(true);
        ui.pad(scroll,small?10:16,0);scroll.addView(preview,-1,-2);
        AlertDialog.Builder builder=new AlertDialog.Builder(ui).setCustomTitle(title)
                .setView(scroll).setNegativeButton("关闭",null)
                .setPositiveButton(small?"打开":"外部打开",(d,w)->{
                    if(Received.APK.equals(view.getType()))launch(view);
                    else launch(Intent.createChooser(view,"选择打开方式"));
                });
        if(ContentResolver.SCHEME_CONTENT.equals(file.uri.getScheme()) && !Received.APK.equals(view.getType())){
            builder.setNeutralButton(small?"分享":"分享原件",(d,w)->{
                Intent share=new Intent(Intent.ACTION_SEND).setType(view.getType())
                        .putExtra(Intent.EXTRA_STREAM,file.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                share.setClipData(ClipData.newRawUri(file.name,file.uri));
                try{ui.startActivity(Intent.createChooser(share,"分享原文件"));}
                catch(RuntimeException e){readError(file,"未能分享。请检查文件读取权限和可用的分享应用。");}
            });
        }
        AlertDialog dialog=show(builder);
        if(dialog==null)return;
        Window window=dialog.getWindow();
        if(window!=null){
            Rect bounds=new Rect();
            if(Build.VERSION.SDK_INT>=30){
                WindowMetrics metrics=ui.getWindowManager().getCurrentWindowMetrics();
                bounds.set(metrics.getBounds());
                Insets bars=metrics.getWindowInsets().getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                bounds.left+=bars.left;bounds.top+=bars.top;
                bounds.right-=bars.right;bounds.bottom-=bars.bottom;
            }else ui.getWindow().getDecorView().getWindowVisibleDisplayFrame(bounds);
            int margin=ui.dp(small?8:14);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN |
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            window.setBackgroundDrawable(ui.shape(WHITE,18));
            if(bounds.width()>margin*2 && bounds.height()>margin*2){
                window.setLayout(Math.min(ui.dp(760),bounds.width()-2*margin),
                        Math.min(ui.dp(980),bounds.height()-2*margin));
            }
        }
        Button open=dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        Button share=dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        previewAction(open,"用其他应用打开原文件",BLUE,WHITE);
        previewAction(share,"分享原文件",PALE,BLUE);
    }
    private void previewAction(Button button,String label,int background,int foreground){
        if(button==null || button.getVisibility()!=View.VISIBLE)return;
        button.setContentDescription(label);
        ui.tint(button,background,foreground);
        button.setMinWidth(ui.dp(48));button.setMinimumWidth(ui.dp(48));
        ui.pad(button,compact()?8:12,6);
    }
    private AlertDialog show(AlertDialog.Builder builder){
        if(ui.isDestroyed() || ui.isFinishing())return null;
        if(active!=null)active.dismiss();
        AlertDialog dialog=builder.create();
        active=dialog;
        dialog.setOnDismissListener(d->{if(active==dialog)active=null;});
        dialog.show();
        for(int id:new int[]{AlertDialog.BUTTON_NEGATIVE,AlertDialog.BUTTON_NEUTRAL,AlertDialog.BUTTON_POSITIVE}){
            Button button=dialog.getButton(id);
            if(button==null)continue;
            button.setMinHeight(ui.dp(48));button.setMinimumHeight(ui.dp(48));
            button.setTextColor(id==AlertDialog.BUTTON_NEGATIVE?MUTED:BLUE);
        }
        return dialog;
    }
    private void readError(Entry file,String reason){
        AlertDialog.Builder dialog=new AlertDialog.Builder(ui).setCustomTitle(header(file,"无法打开"))
                .setMessage(reason).setNegativeButton("关闭",null).setPositiveButton("重试",(d,w)->open(file));
        if(!file.sent)dialog.setNeutralButton("系统下载",(d,w)->ui.downloads());
        show(dialog);
    }
    private void launch(Intent view){
        try{
            if(Received.APK.equals(view.getType()) && !ui.getPackageManager().canRequestPackageInstalls()){
                show(new AlertDialog.Builder(ui).setTitle("打开 APK 安装包")
                        .setMessage("系统尚未允许互传安装应用。仅在确认安装包来源可信时授权，安装仍需你确认。")
                        .setNegativeButton("取消",null).setPositiveButton("去设置",(d,w)->{
                            try{
                                installer=view;
                                ui.startActivityForResult(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:"+ui.getPackageName())),INSTALL_PERMISSION);
                            }catch(RuntimeException e){installer=null;error("请在系统设置中允许互传安装未知应用，再重新打开安装包。");}
                        }));
                return;
            }
            if(Received.APK.equals(view.getType())){
                show(new AlertDialog.Builder(ui).setTitle("打开 APK 安装包？")
                        .setMessage("仅打开来源可信的安装包。接下来由系统确认是否安装。")
                        .setNegativeButton("取消",null).setPositiveButton("继续打开",(d,w)->startView(view)));
                return;
            }
            startView(view);
        }catch(RuntimeException e){error("无法检查打开权限，请在系统设置中确认。");}
    }
    // Keep the fallback user-driven, read-only and scoped to the original content URI.
    // Package installation must never fall through to a generic viewer.
    static Intent alternateViewer(Intent original){
        Uri uri=original.getData();
        String type=original.getType();
        if(!Intent.ACTION_VIEW.equals(original.getAction()) || uri==null ||
                !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || type==null ||
                "*/*".equals(type) || Received.APK.equalsIgnoreCase(type.split(";",2)[0].trim()))return null;
        Intent alternate=new Intent(Intent.ACTION_VIEW).setDataAndType(uri,"*/*")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        alternate.setClipData(ClipData.newRawUri("原文件",uri));
        return alternate;
    }
    private void startView(Intent view){
        try{ui.startActivity(view);}
        catch(ActivityNotFoundException e){
            Intent alternate=alternateViewer(view);
            if(alternate==null){error("手机没有能打开这种文件的应用。可在系统下载中查看。");return;}
            show(new AlertDialog.Builder(ui).setTitle("没有匹配的打开方式")
                    .setMessage("可以自己选择应用读取这个文件，或在系统下载中查看。")
                    .setPositiveButton("选择其他应用",(d,w)->startView(Intent.createChooser(alternate,"选择打开方式")))
                    .setNeutralButton("系统下载",(d,w)->ui.downloads())
                    .setNegativeButton("关闭",null));
        }
        catch(RuntimeException e){error("系统未能打开文件，请检查应用权限或从系统下载中打开。");}
    }
    static final int INSTALL_PERMISSION=21;
    void afterSettings(){
        Intent view=installer;installer=null;
        if(view==null)return;
        try{
            if(ui.getPackageManager().canRequestPackageInstalls())launch(view);
            else ui.toast("未授权，已取消打开安装包");
        }catch(RuntimeException e){
            ui.toast("无法确认安装权限，已取消打开安装包");
        }
    }
    private void error(String reason){
        show(new AlertDialog.Builder(ui).setTitle("无法打开文件").setMessage(reason)
                .setPositiveButton("系统下载",(d,w)->ui.downloads()).setNegativeButton("关闭",null));
    }
}
