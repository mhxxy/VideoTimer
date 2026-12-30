package cn.orca.vtimer;

import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.hardware.Camera;
import android.net.Uri;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import com.google.zxing.PlanarYUVLuminanceSource;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** QR frames are processed in memory, with no analytics or cloud request. */
@SuppressWarnings("deprecation")
public final class ScanActivity extends Panel implements TextureView.SurfaceTextureListener {
    private static final int CAMERA=20, IMAGE=21;
    private TextureView preview;
    private TextView hint;
    private Camera camera;
    private boolean resumed,reading,asked,completed;
    private final AtomicBoolean busy=new AtomicBoolean();
    private final ExecutorService worker=Executors.newSingleThreadExecutor();

    @Override public void onCreate(Bundle saved){
        super.onCreate(saved);
        LinearLayout page=box(false);page.setBackgroundColor(BG);
        page.setFitsSystemWindows(true);page.setPadding(d(16),d(12),d(16),d(14));
        LinearLayout top=box(true);top.addView(text("扫描电视二维码",21,INK,true),flex());
        top.addView(button("返回",GREEN,BG,15,this::finish));page.addView(top);
        hint=text("对准 TCL 电视「多屏互动 APP」的二维码，尽量靠近并避开反光。",14,SUB,false);
        hint.setMinHeight(d(64));add(page,hint,4);
        FrameLayout frame=new FrameLayout(this);frame.setBackgroundColor(DARK);
        preview=new TextureView(this);preview.setSurfaceTextureListener(this);
        frame.addView(preview,new FrameLayout.LayoutParams(MATCH,MATCH));
        page.addView(frame,new LinearLayout.LayoutParams(MATCH,0,1));
        add(page,button("从电视照片识别",PAPER,GREEN,16,this::photo),12);
        add(page,button("手动输入设备 IP",GREEN,SOFT,15,()->send("manual")),8);
        setContentView(page);
        if(saved!=null)asked=saved.getBoolean("asked");
        if(!granted() && !asked){
            asked=true;requestPermissions(new String[]{Manifest.permission.CAMERA},CAMERA);
        }
    }
    private boolean granted(){return checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED;}
    @Override protected void onSaveInstanceState(Bundle b){super.onSaveInstanceState(b);b.putBoolean("asked",asked);}
    @Override public void onRequestPermissionsResult(int request,String[] names,int[] results){
        super.onRequestPermissionsResult(request,names,results);startCamera();
    }
    @Override protected void onResume(){super.onResume();resumed=true;startCamera();}
    @Override protected void onPause(){resumed=false;closeCamera();super.onPause();}
    @Override protected void onDestroy(){worker.shutdownNow();super.onDestroy();}
    @Override public void onSurfaceTextureAvailable(SurfaceTexture t,int w,int h){startCamera();}
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture t,int w,int h){if(camera!=null){closeCamera();startCamera();}}
    @Override public void onSurfaceTextureUpdated(SurfaceTexture t){}
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture t){closeCamera();return true;}

    private void startCamera(){
        if(!resumed || reading || !preview.isAvailable() || camera!=null || completed)return;
        if(!granted()){hint.setText("未允许使用相机。可以直接从照片识别，或输入电视上显示的设备 IP。");return;}
        try{
            Camera.CameraInfo info=new Camera.CameraInfo();
            int n=0;
            for(;n<Camera.getNumberOfCameras();n++){
                Camera.getCameraInfo(n,info);
                if(info.facing==Camera.CameraInfo.CAMERA_FACING_BACK)break;
            }
            camera=Camera.open(n);
            camera.setDisplayOrientation(info.orientation);
            Camera.Parameters params=camera.getParameters();
            Camera.Size size=params.getPreviewSize();
            for(Camera.Size s:params.getSupportedPreviewSizes()){
                if(Math.abs(s.width-1280)<Math.abs(size.width-1280))size=s;
            }
            params.setPreviewFormat(ImageFormat.NV21);
            params.setPreviewSize(size.width,size.height);
            if(params.getSupportedFocusModes().contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            camera.setParameters(params);
            final int w=size.width,h=size.height;
            float ratio=info.orientation%180==0?w/(float)h:h/(float)w;
            float target=preview.getWidth()/(float)preview.getHeight();
            Matrix m=new Matrix();
            m.setScale(Math.min(1f,ratio/target),Math.min(1f,target/ratio),preview.getWidth()/2f,preview.getHeight()/2f);
            preview.setTransform(m);
            camera.setPreviewTexture(preview.getSurfaceTexture());
            camera.setPreviewCallback((data,from)->{
                if(data==null || data.length<w*h || camera!=from || !busy.compareAndSet(false,true))return;
                final byte[] pixels=java.util.Arrays.copyOf(data,w*h);
                worker.execute(()->{
                    try{
                        String ip=TvQr.read(new PlanarYUVLuminanceSource(pixels,w,h,0,0,w,h,false));
                        if(ip!=null)runOnUiThread(()->{if(from==camera && resumed)send(ip);});
                    }catch(IOException e){runOnUiThread(()->{if(from==camera)hint.setText(e.getMessage());});}
                    catch(RuntimeException ignored){}
                    finally{busy.set(false);}
                });
            });
            camera.startPreview();
            hint.setText("对准「多屏互动 APP」二维码，尽量靠近并避开反光。仅在手机本地识别地址。");
        }catch(Exception e){
            closeCamera();hint.setText("无法打开相机。请从照片识别或手动输入电视上的设备 IP。");
        }
    }
    private void closeCamera(){
        Camera old=camera;camera=null;
        if(old==null)return;
        try{old.setPreviewCallback(null);old.stopPreview();}catch(RuntimeException ignored){}
        try{old.release();}catch(RuntimeException ignored){}
    }
    private void send(String ip){
        if(completed || isDestroyed() || isFinishing())return;
        completed=true;
        setResult(RESULT_OK,new Intent().putExtra("address",ip));finish();
    }
    private void photo(){
        if(reading)return;
        closeCamera();
        try{startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
            .addCategory(Intent.CATEGORY_OPENABLE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),IMAGE);}
        catch(Exception e){hint.setText("无法打开相册，请输入设备 IP。");}
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request!=IMAGE || result!=RESULT_OK || data==null || data.getData()==null)return;
        Uri uri=data.getData();
        reading=true;closeCamera();hint.setText("正在本地识别照片…");
        worker.execute(()->{
            String msg="没有读到二维码，请靠近电视重新拍照或输入设备 IP。";
            try{
                String ip=decode(this,uri);
                if(ip!=null){runOnUiThread(()->send(ip));return;}
            }catch(IOException e){if(e.getMessage()!=null && e.getMessage().startsWith("这个码"))msg=e.getMessage();}
            catch(RuntimeException | OutOfMemoryError ignored){}
            final String reason=msg;
            runOnUiThread(()->{if(!isDestroyed()){reading=false;startCamera();hint.setText(reason);}});
        });
    }
    static String decode(Context c,Uri uri)throws IOException{
        if(!"content".equals(uri.getScheme()))return null;
        BitmapFactory.Options opts=new BitmapFactory.Options();opts.inJustDecodeBounds=true;
        try(InputStream in=c.getContentResolver().openInputStream(uri)){BitmapFactory.decodeStream(in,null,opts);}
        int largest=Math.max(opts.outWidth,opts.outHeight);if(largest<=0)return null;
        opts.inJustDecodeBounds=false;opts.inSampleSize=1;opts.inPreferredConfig=Bitmap.Config.ARGB_8888;
        while(largest/opts.inSampleSize>2200)opts.inSampleSize*=2;
        Bitmap b;
        try(InputStream in=c.getContentResolver().openInputStream(uri)){b=BitmapFactory.decodeStream(in,null,opts);}
        if(b==null)return null;
        int w=b.getWidth(),h=b.getHeight();int[] px=new int[w*h];
        try{b.getPixels(px,0,w,0,0,w,h);}finally{b.recycle();}
        return TvQr.photo(px,w,h);
    }
}
