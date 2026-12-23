package cn.lan.huchuan;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.hardware.Camera;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

@SuppressWarnings("deprecation")
public class ScanActivity extends Activity implements SurfaceHolder.Callback {
    private static final int CAMERA_REQUEST=10, NAVY=0xff101b30, BLUE=0xff2459dc;
    private final ExecutorService decoder=Executors.newSingleThreadExecutor();
    private final Handler timer=new Handler(Looper.getMainLooper());
    private Camera camera;
    private boolean resumed, requested;
    private int previewWidth, previewHeight;
    private SurfaceView preview;
    private FrameLayout viewport;
    private TextView headline, detail;
    private Button action;

    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}

    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        requested=state!=null && state.getBoolean("requested");
        LinearLayout root=new LinearLayout(this);
        root.setBackgroundColor(NAVY);
        root.setOrientation(LinearLayout.VERTICAL);
        if(Build.VERSION.SDK_INT>=30){
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((v,i)->{
                Insets bars=i.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
                v.setPadding(bars.left,bars.top,bars.right,bars.bottom);
                return i;
            });
        }
        LinearLayout top=new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(20),dp(6),dp(12),dp(6));
        TextView title=label(20,Color.WHITE);
        title.setText("扫码连接电脑");
        title.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setAccessibilityHeading(true);
        top.addView(title,new LinearLayout.LayoutParams(0,WRAP_CONTENT,1));
        Button cancel=button("取消",0xff233651);
        cancel.setContentDescription("取消扫码");
        cancel.setOnClickListener(v->finish());
        top.addView(cancel);
        root.addView(top,MATCH_PARENT,WRAP_CONTENT);

        LinearLayout body=new LinearLayout(this);
        root.addView(body,new LinearLayout.LayoutParams(MATCH_PARENT,0,1));
        viewport=new FrameLayout(this);
        viewport.setBackgroundColor(Color.BLACK);
        viewport.setVisibility(View.GONE);
        preview=new SurfaceView(this);
        preview.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        preview.getHolder().addCallback(this);
        viewport.addView(preview,new FrameLayout.LayoutParams(MATCH_PARENT,MATCH_PARENT,Gravity.CENTER));
        viewport.addView(new Finder(),MATCH_PARENT,MATCH_PARENT);
        viewport.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->fitPreview());
        body.addView(viewport);

        ScrollView panel=new ScrollView(this);
        panel.setFillViewport(true);
        body.addView(panel);
        LinearLayout guidance=new LinearLayout(this);
        guidance.setOrientation(LinearLayout.VERTICAL);
        guidance.setGravity(Gravity.CENTER);
        guidance.setPadding(dp(22),dp(16),dp(22),dp(16));
        panel.addView(guidance,MATCH_PARENT,WRAP_CONTENT);
        headline=label(18,Color.WHITE);
        headline.setTypeface(Typeface.DEFAULT_BOLD);
        headline.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        guidance.addView(headline,MATCH_PARENT,WRAP_CONTENT);
        detail=label(14,0xffc7d5eb);
        detail.setPadding(0,dp(8),0,dp(14));
        guidance.addView(detail,MATCH_PARENT,WRAP_CONTENT);
        action=button("",BLUE);
        action.setVisibility(View.GONE);
        guidance.addView(action,MATCH_PARENT,WRAP_CONTENT);
        Button manual=button("手动连接",0xff233651);
        manual.setOnClickListener(v->{
            setResult(RESULT_CANCELED,new Intent().putExtra("manual",true));
            finish();
        });
        LinearLayout.LayoutParams manualParams=new LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT);
        manualParams.topMargin=dp(8);
        guidance.addView(manual,manualParams);
        arrange(body,panel,false);
        body.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            boolean wide=r-l>b-t && r-l>=dp(480);
            if(wide!=(body.getOrientation()==LinearLayout.HORIZONTAL))arrange(body,panel,wide);
        });
        setContentView(root);
    }

    private void arrange(LinearLayout body,ScrollView panel,boolean wide){
        body.setOrientation(wide?LinearLayout.HORIZONTAL:LinearLayout.VERTICAL);
        int width=wide?0:MATCH_PARENT, height=wide?MATCH_PARENT:0;
        viewport.setLayoutParams(new LinearLayout.LayoutParams(width,height,wide?1.25f:1.8f));
        panel.setLayoutParams(new LinearLayout.LayoutParams(width,height,1));
    }

    private TextView label(int size,int color){
        TextView view=new TextView(this);
        view.setGravity(Gravity.CENTER);view.setTextSize(size);view.setTextColor(color);
        return view;
    }

    private Button button(String text,int color){
        Button b=new Button(this);
        b.setText(text);b.setAllCaps(false);b.setTextSize(15);b.setTextColor(Color.WHITE);
        GradientDrawable shape=new GradientDrawable();
        shape.setColor(color);shape.setCornerRadius(dp(14));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33ffffff),shape,null));
        b.setMinHeight(dp(48));b.setMinimumHeight(dp(48));b.setPadding(dp(16),dp(10),dp(16),dp(10));
        return b;
    }

    private void message(String title,String hint){
        if(!title.contentEquals(headline.getText()))headline.setText(title);
        if(!hint.contentEquals(detail.getText()))detail.setText(hint);
    }

    private void blocked(String title,String hint,String text,View.OnClickListener listener){
        release();
        viewport.setVisibility(View.GONE);
        message(title,hint);
        action.setText(text);
        action.setOnClickListener(listener);
        action.setVisibility(listener==null?View.GONE:View.VISIBLE);
    }

    private void openCameraSettings(){
        try{
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));
        }catch(RuntimeException e){
            message("无法打开设置","请在系统设置中检查互传的相机权限，或选择手动连接。");
        }
    }

    private void start(){
        if(!resumed || isFinishing() || camera!=null)return;
        if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED){
            boolean settings=requested && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA);
            blocked("扫码需要相机权限","相机仅用于识别电脑上的互传二维码。也可以手动输入地址和配对码。",
                settings?"打开应用设置":"允许使用相机",v->{
                    if(settings){openCameraSettings();return;}
                    requested=true;
                    try{
                        requestPermissions(new String[]{Manifest.permission.CAMERA},CAMERA_REQUEST);
                    }catch(RuntimeException e){
                        blocked("无法请求相机权限","可在应用设置中检查相机权限，或选择手动连接。",
                            "打开应用设置",button->openCameraSettings());
                    }
                });
            return;
        }
        action.setVisibility(View.GONE);
        viewport.setVisibility(View.VISIBLE);
        message("将电脑上的互传二维码放入框内","手机和电脑需连接到同一局域网。");
        SurfaceHolder holder=preview.getHolder();
        if(!holder.getSurface().isValid())return;
        try {
            int count=Camera.getNumberOfCameras();
            if(count==0){blocked("未检测到相机","可使用电脑上显示的地址和配对码连接。","",null);return;}
            Camera.CameraInfo info=new Camera.CameraInfo();
            int id=0;
            for(int i=0;i<count;i++){
                Camera.getCameraInfo(i,info);
                if(info.facing==Camera.CameraInfo.CAMERA_FACING_BACK){id=i;break;}
            }
            Camera.getCameraInfo(id,info);
            Camera opened=camera=Camera.open(id);
            int rotation=getWindowManager().getDefaultDisplay().getRotation()*90;
            int angle=info.facing==Camera.CameraInfo.CAMERA_FACING_FRONT
                ? (360-(info.orientation+rotation)%360)%360 : (info.orientation-rotation+360)%360;
            opened.setDisplayOrientation(angle);
            opened.setPreviewDisplay(holder);
            Camera.Parameters p=opened.getParameters();
            if(p.getSupportedFocusModes()!=null && p.getSupportedFocusModes().contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)){
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                opened.setParameters(p);
            }
            Camera.Size size=opened.getParameters().getPreviewSize();
            previewWidth=angle%180==0?size.width:size.height;
            previewHeight=angle%180==0?size.height:size.width;
            fitPreview();
            opened.setErrorCallback((err,source)->{if(camera==source)cameraError();});
            opened.startPreview();
            preview.setKeepScreenOn(true);
            nextFrame(opened,size);
        }catch(IOException|RuntimeException e){cameraError();}
    }

    private void cameraError(){
        blocked("相机暂时不可用","请检查相机权限或关闭占用相机的应用，再试一次。","重试",v->start());
    }

    // Fit the sensor aspect ratio without stretching the QR square.
    private void fitPreview(){
        int w=viewport.getWidth(),h=viewport.getHeight();
        if(camera==null || w<=0 || h<=0 || previewWidth<=0 || previewHeight<=0)return;
        float scale=Math.max((float)w/previewWidth,(float)h/previewHeight);
        int width=Math.round(previewWidth*scale),height=Math.round(previewHeight*scale);
        ViewGroup.LayoutParams current=preview.getLayoutParams();
        if(current.width!=width || current.height!=height)
            preview.setLayoutParams(new FrameLayout.LayoutParams(width,height,Gravity.CENTER));
    }

    // One frame at a time; never let stale callbacks finish a new scan after resume.
    private void nextFrame(Camera source,Camera.Size size){
        if(camera!=source || !resumed || isFinishing())return;
        try {
            source.setOneShotPreviewCallback((data,c)->{
                if(camera!=c || !resumed || isFinishing())return;
                decoder.execute(()->{
                    String qr=read(data,size);
                    timer.post(()->{
                        if(camera!=c || !resumed || isFinishing())return;
                        if(qr!=null && qr.matches("http://[0-9.]+:[0-9]+/#[a-fA-F0-9]{48}")){
                            setResult(RESULT_OK,new Intent().putExtra("qr",qr));
                            finish();
                            return;
                        }
                        if(qr!=null)message("这不是互传的连接码","请对准电脑端互传窗口里的二维码。");
                        timer.postDelayed(()->nextFrame(c,size),300);
                    });
                });
            });
        }catch(RuntimeException e){cameraError();}
    }

    private static String read(byte[] data,Camera.Size size){
        try {
            LuminanceSource src=new PlanarYUVLuminanceSource(data,size.width,size.height,0,0,size.width,size.height,false);
            return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(src))).getText();
        }catch(ReaderException|RuntimeException ignored){return null;}
    }

    private void release(){
        timer.removeCallbacksAndMessages(null);
        preview.setKeepScreenOn(false);
        Camera old=camera;
        camera=null;
        if(old==null)return;
        try {old.setOneShotPreviewCallback(null);old.stopPreview();}catch(RuntimeException ignored){}
        try {old.release();}catch(RuntimeException ignored){}
    }

    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] grants){
        super.onRequestPermissionsResult(code,permissions,grants);
        if(code==CAMERA_REQUEST){
            // An interrupted permission dialog is not a permanent denial.
            if(grants.length==0)requested=false;
            start();
        }
    }
    @Override protected void onSaveInstanceState(Bundle state){state.putBoolean("requested",requested);super.onSaveInstanceState(state);}
    @Override protected void onResume(){super.onResume();resumed=true;start();}
    @Override protected void onPause(){resumed=false;release();super.onPause();}
    @Override protected void onDestroy(){decoder.shutdownNow();super.onDestroy();}
    @Override public void surfaceCreated(SurfaceHolder h){start();}
    @Override public void surfaceChanged(SurfaceHolder h,int format,int w,int height){}
    @Override public void surfaceDestroyed(SurfaceHolder h){release();}

    private final class Finder extends View {
        private final Paint ink=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path shade=new Path();
        private final RectF box=new RectF();

        Finder(){super(ScanActivity.this);setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);}

        @Override protected void onSizeChanged(int w,int h,int oldW,int oldH){
            float s=Math.min(dp(340),Math.min(w,h)*0.76f);
            box.set((w-s)/2,(h-s)/2,(w+s)/2,(h+s)/2);
            shade.rewind();
            shade.setFillType(Path.FillType.EVEN_ODD);
            shade.addRect(0,0,w,h,Path.Direction.CW);
            shade.addRoundRect(box,dp(16),dp(16),Path.Direction.CW);
        }

        @Override protected void onDraw(Canvas canvas){
            ink.setStyle(Paint.Style.FILL);ink.setColor(0x97050d1d);
            canvas.drawPath(shade,ink);
            ink.setStyle(Paint.Style.STROKE);ink.setStrokeWidth(dp(2));ink.setColor(0x99ffffff);
            canvas.drawRoundRect(box,dp(16),dp(16),ink);
            ink.setStrokeWidth(dp(4));ink.setStrokeCap(Paint.Cap.ROUND);ink.setColor(0xff86d7ff);
            canvas.save();
            for(int i=0;i<4;i++){
                canvas.drawArc(box.left,box.top,box.left+dp(32),box.top+dp(32),180,90,false,ink);
                canvas.drawLine(box.left,box.top+dp(16),box.left,box.top+dp(32),ink);
                canvas.drawLine(box.left+dp(16),box.top,box.left+dp(32),box.top,ink);
                canvas.rotate(90,box.centerX(),box.centerY());
            }
            canvas.restore();
        }
    }
}
