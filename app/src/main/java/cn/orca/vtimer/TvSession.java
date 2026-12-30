package cn.orca.vtimer;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.PowerManager;
import android.os.SystemClock;
import android.webkit.MimeTypeMap;
import java.io.IOException;
import java.util.Locale;

/** One worker per run. No TV operation or file read takes place on the UI thread. */
class TvSession extends Thread {
    interface Listener {
        void status(int index,int count,String message);
        default void queryFailed(String reason){}
        default void diagnostic(String message){}
        default void volume(int percent,int mute,String status){}
        void done(String result,boolean failed);
    }
    private final Context app;
    private final Plan plan;
    private final Listener listener;
    private final SessionVolume volume;
    private final long token,deadline,elapsedEnd;
    private final boolean isolated;
    private volatile String cancelled;
    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock wifi;
    private long renewed;
    private TvTransport transport;
    private volatile String owned="";
    private String lastUri="";
    private int index,loopBatch=TvFile.LOOP_BATCH;
    private long completed;
    private String problem;
    private boolean wrongTrack,ending;

    TvSession(Context c,Plan plan,long token,long deadline,long elapsedEnd,Listener listener){
        this(c,plan,token,deadline,elapsedEnd,listener,false);
    }

    TvSession(Context c,Plan plan,long token,long deadline,long elapsedEnd,Listener listener,boolean isolated){
        super("TV-playlist");
        this.isolated=isolated;
        this.app=c.getApplicationContext();
        this.plan=plan;
        this.token=token;
        this.deadline=deadline;
        this.elapsedEnd=elapsedEnd;
        this.listener=listener;
        volume=new SessionVolume(plan,listener,this::mayAdjustVolume);
    }

    void setVolume(int percent){
        if(percent>=0 && percent<=100)volume.request(percent,-1);
    }
    void setMute(boolean muted){volume.request(-1,muted?1:0);}
    void readVolume(){volume.request(-1,-1);}

    void cancelRun(String reason){
        cancelled=reason;
        if(volume.close())interrupt();
    }
    private boolean expired(){
        return (deadline>0 && System.currentTimeMillis()>=deadline) ||
               (elapsedEnd>0 && SystemClock.elapsedRealtime()>=elapsedEnd);
    }
    private void check() throws InterruptedException {
        if(cancelled!=null || isInterrupted())throw new InterruptedException();
        if(expired()){
            cancelled="已到结束时间";
            throw new InterruptedException();
        }
        if(cpu!=null && SystemClock.elapsedRealtime()-renewed>=600000){
            cpu.acquire(1800000L);
            renewed=SystemClock.elapsedRealtime();
        }
    }
    @SuppressWarnings("deprecation")
    private void hold(){
        cpu=app.getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"VideoTimer:tv");
        cpu.setReferenceCounted(false);
        cpu.acquire(1800000L);
        renewed=SystemClock.elapsedRealtime();
        try{
            wifi=app.getSystemService(WifiManager.class).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,"VideoTimer:stream");
            wifi.setReferenceCounted(false);
            wifi.acquire();
        }catch(RuntimeException ignored){wifi=null;}
    }
    private void release(){
        try{if(wifi!=null && wifi.isHeld())wifi.release();}catch(RuntimeException ignored){}
        try{if(cpu!=null && cpu.isHeld())cpu.release();}catch(RuntimeException ignored){}
    }

    TvDiscovery.Device locate() throws IOException {
        return TvDiscovery.reconnect(app,plan.tvId,plan.tvLocation);
    }

    private void report(String message){report(completed,message);}
    private void report(long count,String message){
        listener.status(index,(int)Math.min(Integer.MAX_VALUE,count),message);
    }
    @Override public void run(){
        String result="";
        boolean failed=false;
        try{
            problem="电视计划不完整，请重新选择电视和视频";
            if(plan.tvId.isEmpty() || plan.items.isEmpty() || !plan.cast())throw new IOException();
            if(isolated)PhotoSession.giveWayToVideo(plan.tvId);
            hold();
            TvDiscovery.Device tv=null;
            problem="无法连接「"+plan.tvName+"」，请检查电视是否开机、投屏接收和 Wi-Fi";
            for(int i=0;i<3;i++){
                check();
                report(i==0?"正在连接「"+plan.tvName+"」":"电视暂未响应，正在重试（"+i+" / 2）");
                try{tv=locate();}catch(IOException ignored){}
                if(tv!=null && plan.tvId.equalsIgnoreCase(tv.id))break;
                tv=null;
                if(i<2)Thread.sleep(2500);
            }
            if(tv==null)throw new IOException();
            transport=new TvTransport(tv.control,tv.service);
            while(true){
                check();
                completed+=playOne(tv,plan.items.get(index));
                if((plan.count>0 && completed>=plan.count) ||
                   (index+1>=plan.items.size() && !plan.loop))break;
                index=(index+1)%plan.items.size();
            }
            result="电视已播完 "+completed+plan.unit()+"，投放已结束";
        }catch(InterruptedException interrupted){
            result="已取消电视投放";
        }catch(Exception e){
            failed=true;
            result=problem==null?"电视连接异常":problem;
        }finally{
            volume.close();
            Thread.interrupted();
            if(cancelled!=null){result=cancelled;failed=false;}
            boolean ours=!wrongTrack;
            if(!owned.isEmpty() && ours && !ending && !stopOurs()){
                ours=false;
                result+="。未确认电视已停止，请检查电视";
                failed=true;
            }
            if(volume.needsRestore() && ours && !volume.restore(this::stillOurs))
                result+="。未能恢复电视音量，请检查电视";
            forget();
            release();
            listener.done(result,failed);
        }
    }

    private static String networkType(String url){
        String path=Uri.parse(url).getLastPathSegment();
        if(path!=null && path.contains(".")){
            String ext=path.substring(path.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
            String mime=MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if(mime!=null && mime.startsWith("video/"))return mime;
            if("m3u8".equals(ext))return "application/vnd.apple.mpegurl";
        }
        return "video/mp4";
    }

    private int playOne(TvDiscovery.Device tv,Plan.Item item) throws IOException,InterruptedException {
        int passes=1;
        if(plan.localRepeat() && !plan.separatePlays){
            if(plan.count==0)passes=loopBatch;
            else if(completed==0)passes=plan.count;
        }
        try{return send(tv,item,passes);}
        catch(ContinuousRejected refused){
            loopBatch=1;
            check();
            report("电视未接受连续投放，改用分次播放");
            return send(tv,item,1);
        }
    }
    private static final class ContinuousRejected extends IOException {}
    private int send(TvDiscovery.Device tv,Plan.Item item,int passes) throws IOException,InterruptedException {
        report("正在投放第 "+(plan.single()?completed+1:index+1)+plan.unit()+"到「"+plan.tvName+"」");
        problem="无法读取第 "+(index+1)+" 条视频，请把文件保存到手机并重新选择";
        String uri=item.uri;
        if(!uri.startsWith("content://") && !uri.startsWith("http://") && !uri.startsWith("https://"))throw new IOException();
        try(TvFile file=uri.startsWith("content://")?TvFile.open(app,tv.localIp,tv.tvIp,uri,passes):null){
            RepeatedMovie movie=file==null?null:file.movie;
            if(passes!=1){
                // Remember a working batch or a one-pass fallback for this run.
                if(plan.count==0)loopBatch=movie==null?1:movie.passes;
                if(movie==null)report("当前格式改用分次播放");
                else report(plan.count==0?"正在连续循环投放":"正在连续投放 "+passes+" 遍");
            }
            String url=file==null?uri:file.url();
            String mime=file==null?networkType(uri):file.mime();
            if(url.indexOf('\r')>=0 || url.indexOf('\n')>=0 || Uri.parse(url).getUserInfo()!=null)throw new IOException();
            check();
            problem="电视未接受第 "+(index+1)+" 条，请检查投屏权限、视频格式或直链";
            try{transport.load(url,item.name,mime);}
            catch(IOException rejected){
                if(movie!=null && rejected instanceof TvTransport.Refused)throw new ContinuousRejected();
                throw rejected;
            }
            lastUri=owned=url;
            ending=false;
            // A token and the exact URI guard recovery against a later unrelated TV session.
            if(deadline>0){
                SharedPreferences p=isolated?TvCastService.records(app):Plan.store(app);
                String key=isolated?token+"/":"";
                if(!isolated || p.getLong(key+"end",0)>0)
                    p.edit().putLong(key+"tvRun",token).putString(key+"tvUri",owned)
                        .putString(key+"tvRunId",tv.id).putString(key+"tvRunLocation",tv.location).apply();
            }
            check();
            volume.prepare(tv.volume);
            check();
            try{transport.play();}
            catch(IOException rejected){
                check();
                String state=transport.state();
                if(plan.count==0 && movie!=null && rejected instanceof TvTransport.Refused
                        && ("STOPPED".equals(state) || "NO_MEDIA_PRESENT".equals(state))){
                    owned="";
                    forget();
                    throw new ContinuousRejected();
                }
                if(!"PLAYING".equals(state))throw rejected;
            }
            try{observe(movie,file);}
            finally{volume.playing(false);}
            owned="";
            forget();
            return movie==null?1:movie.passes;
        }
    }

    private void observe(RepeatedMovie movie,TvFile file) throws InterruptedException,IOException {
        boolean started=false,positionOk=true;
        int errors=0,stopped=0;
        long began=System.nanoTime(),since=began,lastPos=-1,nextProbe=began;
        CastHealth health=new CastHealth(began/1_000_000L,file!=null,movie==null?-1:movie.passes*movie.passMillis);
        boolean looping=plan.loop && plan.count==0;
        int reportedPass=-1;
        String previous="";
        for(;;){
            check();
            String state;
            problem="无法读取电视播放状态，已停止后续投放";
            try{state=transport.state();}
            catch(IOException e){
                check();
                volume.playing(false);
                long now=System.nanoTime()/1_000_000L;
                if(file!=null)health.transfer(now,file.bytesSent());
                try{listener.queryFailed(TvTransport.queryReason(e));}catch(RuntimeException ignored){/* diagnostics only */}
                if(health.lost(now)){
                    // Loss of the control channel does not grant permission to
                    // stop whichever programme is currently on the renderer.
                    ending=true;
                    problem="长时间无法连接电视，请检查手机后台联网和电视投屏状态";
                    throw e;
                }
                if(errors++==0)report(health.receiving(now)?"电视仍在读取视频，正在恢复播放状态查询":"正在重新确认电视播放状态");
                Thread.sleep(errors<5?1200:2500);
                continue;
            }
            check();
            long now=System.nanoTime();
            long ms=now/1_000_000L;
            if(file!=null)health.transfer(ms,file.bytesSent());
            health.responded(ms);
            if(errors>0){previous="";errors=0;}
            boolean playing="PLAYING".equals(state);
            boolean stoppedNow="STOPPED".equals(state) || "NO_MEDIA_PRESENT".equals(state);
            if(!playing && !"PAUSED_PLAYBACK".equals(state))volume.playing(false);
            if(started && stoppedNow){
                ending=true;
                if(++stopped>=2){
                    // A stop well before the end is not a completion.
                    if(health.earlyStop(ms)){
                        problem="电视提前停止，已取消后续投放";
                        throw new IOException();
                    }
                    return;
                }
                Thread.sleep(450);
                continue;
            }
            ending=false;
            stopped=0;
            if(playing || "PAUSED_PLAYBACK".equals(state)){
                if(positionOk || now-nextProbe>=0){
                    try{
                        TvTransport.Position pos=transport.position();
                        positionOk=true;
                        if(!pos.uri.isEmpty() && !owned.equals(pos.uri)){
                            wrongTrack=true;
                            problem="电视正在播放其他内容，已退出本次投放";
                        }
                        health.position(ms,pos.elapsedMs,pos.durationMs);
                        if(pos.elapsedMs>=0)lastPos=pos.elapsedMs;
                    }catch(IOException unsupported){
                        positionOk=false;
                        nextProbe=now+15000000000L;
                    }
                    if(wrongTrack)throw new IOException();
                }
                volume.onPlayback(playing,ms);
                if(playing){
                    started=true;
                    if(movie!=null){
                        int pass=(int)Math.min(movie.passes-1,Math.max(0,lastPos)/movie.passMillis);
                        if(pass!=reportedPass || !state.equals(previous)){
                            reportedPass=pass;
                            String detail;
                            if(looping)detail=lastPos<0?"（循环）":"第 "+(completed+pass+1)+" 遍 · 循环中";
                            else detail=lastPos<0?"共 "+movie.passes+" 遍":"第 "+(pass+1)+" / "+movie.passes+" 遍";
                            report(completed+pass,"正在「"+plan.tvName+"」连续播放"+detail);
                        }
                    }else if(!state.equals(previous)){
                        report("正在「"+plan.tvName+"」"+(plan.localRepeat()?"分次":"")+"播放第 "+
                            (plan.single()?completed+1:index+1)+plan.unit()+(looping?" · 循环中":""));
                    }
                    if(!looping && now-began>86400000000000L){
                        problem="电视长时间没有播放进度，已结束投放";
                        throw new IOException();
                    }
                    if(positionOk && health.stalled(ms)){
                        int batch=movie==null?1:movie.passes;
                        boolean last=plan.count>0?completed+batch>=plan.count:
                                !plan.loop && index+1>=plan.items.size();
                        problem=stallResult(health,last,batch);
                        try{
                            long change=System.currentTimeMillis()-Math.max(0,ms-health.lastProgressAt());
                            String clock=new java.text.SimpleDateFormat("MM-dd HH:mm:ss",Locale.ROOT)
                                    .format(new java.util.Date(change));
                            listener.diagnostic("无进度保护 · 电视仍报播放中 · 最后进度 "+progress(health)
                                    +" · 最后变化 "+clock);
                        }catch(RuntimeException ignored){/* diagnostics only */}
                        throw new IOException();
                    }
                }else{
                    if(!state.equals(previous))report("电视已暂停，等待电视继续播放");
                    health.paused(ms);
                }
            }
            if(!state.equals(previous))since=now;
            if(!health.receiving(ms) && ((!started && now-began>40000000000L) ||
               (started && !playing && now-since>300000000000L))){
                problem="电视没有继续播放，请确认电视能免确认接收投屏且支持此视频";
                throw new IOException();
            }
            previous=state;
            Thread.sleep(playing?1100:550);
        }
    }

    static final String LIKELY_END="疑似已播完", UNCONFIRMED_END="结果待确认";
    static String stallResult(CastHealth health,boolean last,int passes){
        if(!last)return "电视长时间没有播放进度，后续播放未完成";
        String label=health.nearEnd(passes)?LIKELY_END:UNCONFIRMED_END;
        return label+" · 最后进度 "+progress(health)+"，电视未确认结束";
    }
    private static String progress(CastHealth health){
        return clock(health.lastPosition())+" / "+clock(health.totalDuration());
    }
    private static String clock(long ms){
        if(ms<0)return "未知";
        long s=ms/1000;
        return String.format(Locale.ROOT,"%02d:%02d:%02d",s/3600,s/60%60,s%60);
    }

    private boolean mayAdjustVolume(boolean initial){
        String expected=owned;
        if(cancelled!=null || expected.isEmpty() || expired())return false;
        // Load has just succeeded for the initial setting. Some receivers do
        // not expose a URI until Play, but never overwrite a different track.
        try{
            String current=transport.position().uri;
            if(!expected.equals(current) && (!initial || !current.isEmpty()))return false;
        }catch(IOException unavailable){if(!initial)return false;}
        return cancelled==null && expected.equals(owned) && !expired();
    }

    private boolean stillOurs(){
        try{
            String current=transport.position().uri;
            return current.isEmpty() || lastUri.equals(current);
        }catch(IOException unavailable){
            // Some renderers do not expose a track after the player exits.
            try{
                String state=transport.state();
                return "STOPPED".equals(state) || "NO_MEDIA_PRESENT".equals(state);
            }catch(IOException ignored){return false;}
        }
    }
    private boolean stopOurs(){
        try{
            String current=transport.position().uri;
            if(!current.isEmpty() && !owned.equals(current))return false;
        }catch(IOException unavailable){ /* not all renderers implement track position */ }
        try{transport.stop();return true;}catch(IOException failed){return false;}
    }
    private void forget(){
        forget(isolated?TvCastService.records(app):Plan.store(app),isolated?token+"/":"",token);
    }
    private static void forget(SharedPreferences p,String key,long token){
        if(p.getLong(key+"tvRun",0)==token)
            p.edit().remove(key+"tvRun").remove(key+"tvUri").remove(key+"tvRunId").remove(key+"tvRunLocation").apply();
    }
    /** After process death only stop playback if the target AND the exact media match. */
    static void recover(Context c,long token){
        recover(c,token,false);
    }
    static void recover(Context c,long token,boolean isolated){
        SharedPreferences p=isolated?TvCastService.records(c):Plan.store(c);
        String key=isolated?token+"/":"";
        if(token==0 || p.getLong(key+"tvRun",0)!=token)return;
        boolean stopped=false;
        String id=p.getString(key+"tvRunId",""),url=p.getString(key+"tvUri","");
        try{
            TvDiscovery.Device d=TvDiscovery.reconnect(c,id,p.getString(key+"tvRunLocation",""));
            if(id.equalsIgnoreCase(d.id) && !url.isEmpty()){
                TvTransport t=new TvTransport(d.control,d.service);
                if(url.equals(t.position().uri) && p.getLong(key+"tvRun",0)==token
                        && !TvCastService.busy(id) && (isolated || !PlaybackService.active())){
                    t.stop();stopped=true;
                }
            }
        }catch(Exception ignored){}
        if(p.getLong(key+"tvRun",0)==token){
            forget(p,key,token);
            if(!TvCastService.busy(id) && (isolated || !PlaybackService.active()))
                PlaybackService.missed(c,stopped?"投放已按时停止":"定时服务曾中断，未确认电视已停止");
        }
    }
}
