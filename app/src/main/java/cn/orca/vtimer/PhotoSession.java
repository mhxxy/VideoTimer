package cn.orca.vtimer;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.FileInputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/** One worker per display. Pictures never occupy a video reservation or change volume. */
class PhotoSession extends Thread {
    private static final ConcurrentHashMap<String,Object> gates=new ConcurrentHashMap<>();
    private static String key(String id){return id.toLowerCase(Locale.ROOT);}

    // Video has already reserved the TV in TvCastService. Wait only for an in-flight
    // picture command on this TV. No new picture command can pass the busy check.
    static void giveWayToVideo(String tvId){
        Object gate=gates.get(key(tvId));
        if(gate!=null)synchronized(gate){ /* handoff */ }
    }

    final PhotoPlan plan;
    final long deadline;
    volatile String status="正在连接电视";
    private final Context app;
    private final Object gate;
    private final Runnable change;
    private volatile boolean cancelled;
    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock wifi;
    private long renewal;
    private PhotoLog log;
    private boolean useMovie, directWorked;

    PhotoSession(Context context,PhotoPlan p,long stop,Runnable changed){
        super("Picture-display");
        app=context.getApplicationContext();
        plan=p;
        deadline=stop;
        gate=gates.computeIfAbsent(key(p.tvId),unused->new Object());
        change=changed;
    }

    void cancelDisplay(){cancelled=true;interrupt();}
    boolean video(){return TvCastService.busy(plan.tvId);}
    long now(){return System.currentTimeMillis();}
    TvDiscovery.Device connect()throws IOException{
        return TvDiscovery.reconnect(app,plan.tvId,plan.tvLocation);
    }
    private boolean inWindow(){
        return !cancelled && now()<deadline;
    }
    private void state(String value){
        if(!value.equals(status)){
            status=value;
            change.run();
            if(!cancelled && log!=null)log.state(value);
        }
    }
    private void check()throws InterruptedException{
        if(!inWindow() || isInterrupted())throw new InterruptedException();
        long tick=SystemClock.elapsedRealtime();
        if(cpu!=null && tick>=renewal){
            cpu.acquire(15*60_000L);
            renewal=tick+10*60_000L;
        }
    }
    void pause(long ms)throws InterruptedException{
        Thread.sleep(ms);
    }
    // Wake promptly for either direction of the handoff, without polling the TV
    // at that rate. The video service owns the entire multi-pass video session.
    private void waitForChange(long ms,boolean wasVideo)throws InterruptedException{
        while(ms>0 && video()==wasVideo){
            check();
            long slice=Math.min(Math.min(ms,1000),deadline-now());
            if(slice<=0)return;
            pause(slice);
            ms-=slice;
        }
    }

    @SuppressWarnings("deprecation")
    private void holdWifi(){
        try{
            wifi=app.getSystemService(WifiManager.class).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,"VideoTimer:picture");
            wifi.setReferenceCounted(false);
            wifi.acquire();
        }catch(RuntimeException denied){wifi=null;}
    }
    private void releaseWifi(){
        try{if(wifi!=null && wifi.isHeld())wifi.release();}catch(RuntimeException ignored){}
        wifi=null;
    }

    @Override public void run(){
        try{
            log=PhotoLog.begin(app,plan);
            cpu=app.getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"VideoTimer:picture");
            cpu.setReferenceCounted(false);
            while(inWindow()){
                check();
                if(video()){
                    state("视频优先 · 播完恢复图片");
                    waitForChange(5000,true);
                    continue;
                }
                if(!plan.movie.isFile()){
                    state("文件丢失，请重新选择图片");
                    waitForChange(60_000,false);
                    continue;
                }
                try{
                    TvDiscovery.Device tv=connect();
                    check();
                    if(tv==null || !tv.id.equalsIgnoreCase(plan.tvId))throw new IOException();
                    if(video())continue;
                    holdWifi();
                    show(tv);
                }catch(IOException | RuntimeException missing){
                    state(missing instanceof TvTransport.Refused?"电视未接受图片，稍后重试":"等待电视上线 · 自动重试");
                }finally{
                    releaseWifi();
                }
                waitForChange(25_000,false);
            }
        }catch(InterruptedException stopped){
            // Disable, edit, or end of the daily window.
        }finally{
            releaseWifi();
            try{if(cpu!=null && cpu.isHeld())cpu.release();}catch(RuntimeException ignored){}
            if(log!=null)log.finish(now()>=deadline,cancelled);
        }
    }

    private void show(TvDiscovery.Device tv)throws IOException,InterruptedException{
        if(plan.direct && !useMovie){
            try(PhotoJpeg image=new PhotoJpeg(app,plan.image);
                FileInputStream stream=new FileInputStream(image.file);
                TvFile file=TvFile.photo(tv.localIp,tv.tvIp,stream,image.file.length())){
                present(tv,file,image.file.length());
                return;
            }catch(IOException | RuntimeException unsupported){
                check();
                if(video())return;
                // Keep a working fallback across video handoffs and on JPEG-incompatible TVs.
                useMovie=true;
                state("直投未确认，改用兼容方式");
            }
        }
        try(FileInputStream stream=new FileInputStream(plan.movie);
            TvFile file=new TvFile(tv.localIp,tv.tvIp,stream,0,plan.movie.length(),"video/mp4")){
            present(tv,file,0);
        }catch(IOException | RuntimeException failure){
            if(directWorked)useMovie=false;
            throw failure;
        }
    }

    // Retire only this display. Reconnection and a fresh media URL come from the
    // normal retry loop, without toggling the saved plan or restarting other TVs.
    private boolean releaseForRetry(TvTransport transport,TvFile file,boolean jpeg)throws InterruptedException{
        check();
        if(video())return false;
        try{
            String current=jpeg?transport.photoUri():transport.position().uri;
            if(!file.url().equals(current))return false;
            synchronized(gate){
                check();
                if(video())return false;
                transport.stop();
                return true;
            }
        }catch(IOException ignored){ /* Unavailable or unverified media must not block reconnection. */ }
        return false;
    }

    private void present(TvDiscovery.Device tv,TvFile file,long jpegSize)throws IOException,InterruptedException{
            TvTransport transport=new TvTransport(tv.control,tv.service);
            boolean loaded=false;
            try{
                synchronized(gate){
                    check();
                    if(video())return;
                    if(jpegSize>0)transport.loadPhoto(file.url());
                    else transport.load(file.url(),"图片投放",file.mime());
                    loaded=true;
                    check();
                    if(video())return;
                    try{transport.play();}
                    catch(IOException e){if(!"PLAYING".equals(transport.state()))throw e;}
                }
                state(jpegSize>0?"正在确认图片直投":"正在确认投放");
                int failures=0, idle=0;
                boolean confirmed=false,displayed=false;
                while(inWindow() && !video()){
                    waitForChange(confirmed?15000:3000,false);
                    check();
                    if(video())break;
                    try{
                        String result=transport.state();
                        failures=0;
                        confirmed="PLAYING".equals(result) && (jpegSize==0 || file.bytesSent()>=jpegSize);
                        if(confirmed){
                            displayed=true;
                            if(jpegSize>0)directWorked=true;
                            state("正在展示图片");
                            idle=0;
                        }else if(++idle>=3){
                            if(jpegSize>0 && !displayed)break;
                            if(directWorked)useMovie=false;
                            if(releaseForRetry(transport,file,jpegSize>0))loaded=false;
                            if(inWindow() && !video())state(displayed || directWorked?
                                    "展示中断，等待自动重投":"等待恢复图片");
                            return;
                        }
                    }catch(IOException e){
                        // Keep the media endpoint alive during transient status failures.
                        confirmed=false;
                        if(++failures>=5){
                            if(!displayed)throw e;
                            // A lost status channel does not prove JPEG is unsupported.
                            // Reconnect without sending a blind Stop to a possibly healthy TV.
                            if(directWorked)useMovie=false;
                            if(inWindow() && !video())state("状态查询失败，等待自动重投");
                            return;
                        }
                        state("正在确认电视状态");
                    }
                }
                if(jpegSize>0 && idle>=3)throw new IOException("电视未确认图片直投");
            }finally{
                // A video takes over via SetAVTransportURI. Never send Stop into that
                // handoff. On a normal cutoff only stop the exact URI we served.
                if(loaded && !inWindow()){
                    Thread.interrupted();
                    synchronized(gate){
                        if(jpegSize>0 && !video())try{
                            String current=transport.photoUri();
                            if(file.url().equals(current) && !video())transport.stop();
                            else if(current.isEmpty() && !video() && log!=null)
                                log.unconfirmedStop("无法确认当前图片，未发送停止指令");
                        }catch(IOException e){
                            if(log!=null)log.unconfirmedStop("时段结束，电视未确认停止直投");
                        }
                        else if(jpegSize==0 && !video())try{
                            if(file.url().equals(transport.position().uri) && !video())transport.stop();
                        }catch(IOException ignored){}
                    }
                }
            }
    }
}
