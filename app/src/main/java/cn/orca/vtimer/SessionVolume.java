package cn.orca.vtimer;

import java.io.IOException;
import java.util.function.BooleanSupplier;

/**
 * One controller per TV run. Initial settings run between Load and Play.
 * Live requests share one worker and a single coalesced slot so an unresponsive
 * volume service cannot block playback polling or build up a queue of writes.
 */
final class SessionVolume {
    interface Ownership { boolean allow(boolean initial); }
    private final Ownership ownership;
    private final TvSession.Listener listener;
    private final Plan plan;
    private TvVolume control;
    private boolean prepared, pending;
    private volatile boolean active, closed;
    private static final long VERIFY_AFTER_MS=3000L;
    private long firstPlaying=-1;
    private boolean verifyPending,verificationStarted,initiallyMuted;
    private volatile boolean playingNow,manualOverride;
    private int requested=-1, requestedMute=-1;
    private Thread worker;

    // Save raw TV values, not rounded slider percentages. If a remote changes
    // a value after our write, a future manual adjustment gets a new baseline.
    private Integer baseline, written, attempted;
    private int baselineMute=-1, writtenMute=-1, attemptedMute=-1;

    SessionVolume(Plan plan,TvSession.Listener listener,Ownership ownership){
        this.plan=plan;
        this.listener=listener;
        this.ownership=ownership;
    }

    void prepare(TvVolume device){
        if(prepared)return;
        prepared=true;
        control=device;
        if(plan.volume>=0 && plan.volume<=100){
            if(plan.startMinute>=0)note("预约音量 "+plan.volume+"%");
            apply(plan.volume,-1,true);
        }
    }

    synchronized void request(int volume,int mute){
        if(closed)return;
        if(volume>=0 || mute>=0){
            manualOverride=true;
            verifyPending=false;
        }
        if(volume>=0)requested=volume;
        if(mute>=0)requestedMute=mute;
        pending=true;
        dispatch();
    }

    synchronized void playing(boolean value){
        active=value;
        if(!value)playingNow=false;
        dispatch();
    }

    // Use the existing playback reports as the clock. Do not wait or perform
    // volume I/O on the thread that monitors the TV and serves the playlist.
    synchronized void onPlayback(boolean playing,long now){
        active=true;
        playingNow=playing;
        if(playing && plan.startMinute>=0 && plan.volume>=0 && plan.volume<=100 &&
                control!=null && !initiallyMuted && !manualOverride && !verificationStarted){
            if(firstPlaying<0)firstPlaying=now;
            if(now-firstPlaying>=VERIFY_AFTER_MS)verifyPending=true;
        }
        dispatch();
    }

    private boolean hasWork(){
        return active && !closed && (pending || (verifyPending && playingNow));
    }
    private void dispatch(){
        if(!hasWork() || worker!=null)return;
        worker=new Thread(this::drain,"TV-volume");
        worker.start();
    }

    private void drain(){
        for(;;){
            int volume,mute;
            boolean verify;
            synchronized(this){
                if(!hasWork()){
                    worker=null;
                    return;
                }
                verify=!pending && verifyPending;
                if(verify){verificationStarted=true;verifyPending=false;}
                volume=requested;
                mute=requestedMute;
                requested=requestedMute=-1;
                pending=false;
            }
            if(verify)verifyVolume();
            else apply(volume,mute,false);
        }
    }

    private void note(String text){
        try{listener.diagnostic(text);}catch(RuntimeException ignored){/* diagnostics only */}
    }

    private boolean mayVerify(){
        return !manualOverride && playingNow && !cancelled(false);
    }

    // Only the serial volume worker runs this. One fresh read, at most one
    // correction, and a readback. Never treat a successful write as confirmation.
    private void verifyVolume(){
        if(!mayVerify())return;
        int raw,percent,muted=-1;
        try{
            raw=control.getVolume();
            percent=control.toPercent(raw);
        }catch(IOException | RuntimeException failed){
            if(mayVerify()){
                note("开播后未能读取电视音量，未补调");
                listener.volume(-1,-1,"开播后未能核实音量，可重新读取");
            }
            return;
        }
        if(!mayVerify())return;
        try{muted=control.getMute()?1:0;}catch(IOException | RuntimeException ignored){/* optional */}
        if(!mayVerify())return;
        int target=control.toRaw(plan.volume);
        String reading="开播后实测 "+percent+"%";
        if(muted==1 || raw==target){
            note(reading+(muted==1?" · 电视已静音，未补调":" · 已符合预约"));
            listener.volume(percent,muted,muted==1?"电视已静音，保留原音量":"已同步电视音量");
            return;
        }
        if(!ownership.allow(false)){
            if(mayVerify()){
                note(reading+" · 无法确认当前播放内容，未补调");
                listener.volume(percent,muted,"无法确认当前播放内容，未调整电视");
            }
            return;
        }
        if(!mayVerify())return;
        if(baseline==null)baseline=raw;
        attempted=target;
        try{
            control.setVolume(target);
            written=target;
            attempted=null;
            note(reading+" · 已请求补调至 "+plan.volume+"%");
        }catch(IOException | RuntimeException failed){
            if(failed instanceof TvTransport.Refused)attempted=null;
            note(reading+" · 补调至 "+plan.volume+"% 未获确认");
        }
        if(!mayVerify())return;
        try{
            int actual=control.getVolume();
            if(!mayVerify())return;
            int level=control.toPercent(actual);
            note("补调后实测 "+level+"%"+(actual==target?" · 已符合预约":" · 未达到预约音量"));
            listener.volume(level,muted,actual==target?"已同步电视音量":"补调后仍与预约不符，可手动调整");
        }catch(IOException | RuntimeException failed){
            if(mayVerify()){
                note("补调后未能读取电视音量");
                listener.volume(-1,muted,"未能确认补调结果，可重新读取");
            }
        }
    }

    private boolean cancelled(boolean initial){
        return closed || (!initial && !active) || Thread.currentThread().isInterrupted();
    }

    private boolean canWrite(boolean initial,int percent,int muted){
        if(cancelled(initial))return false;
        if(!ownership.allow(initial)){
            listener.volume(percent,muted,"无法确认当前播放内容，未调整电视");
            return false;
        }
        return !cancelled(initial);
    }

    private void apply(int volume,int mute,boolean initial){
        if(control==null){
            if(initial && plan.startMinute>=0)note("电视未提供音量控制");
            listener.volume(-1,-1,"这台电视未提供音量控制，请使用遥控器");
            return;
        }
        int percent=-1,muted=-1;
        Integer raw=null;
        try{
            raw=control.getVolume();
            percent=control.toPercent(raw);
            if(raw.equals(attempted))written=raw;
            attempted=null;
            if(!raw.equals(written))written=null;
        }catch(IOException | RuntimeException ignored){ /* Mute may still work. */ }
        if(cancelled(initial))return;
        try{
            muted=control.getMute()?1:0;
            if(muted==attemptedMute)writtenMute=muted;
            attemptedMute=-1;
            if(muted!=writtenMute)writtenMute=-1;
        }catch(IOException | RuntimeException ignored){ /* Mute is optional. */ }
        if(cancelled(initial))return;
        if(initial && plan.startMinute>=0){
            baseline=raw;
            note(raw==null?"开播前未能读取电视音量":"开播前音量 "+percent+"%"+(muted==1?" · 已静音":""));
        }
        if(initial && muted==1){
            initiallyMuted=true;
            listener.volume(percent,muted,"电视已静音，保留原音量，可手动取消静音");
            return;
        }
        String status="";
        if(volume>=0){
            if(raw==null)status="无法读取原音量，未调整电视音量";
            else try{
                int target=control.toRaw(volume);
                if(raw!=target){
                    if(!canWrite(initial,percent,muted)){
                        if(initial && plan.startMinute>=0)note("开播前未确认播放内容，未调节音量");
                        return;
                    }
                    if(written==null)baseline=raw;
                    // A cancelled HTTP request may already have reached the
                    // renderer. Compare its raw state at cleanup, never retry.
                    attempted=target;
                    control.setVolume(target);
                    written=target;
                    attempted=null;
                    if(plan.startMinute>=0)note((initial?"开播前已请求调整至 ":"本场手动调至 ")+volume+"%");
                }
                percent=control.toPercent(target);
            }catch(IOException | RuntimeException failure){
                if(failure instanceof TvTransport.Refused)attempted=null;
                status="音量调整未确认，请检查电视";
                if(plan.startMinute>=0)note((initial?"开播前":"手动")+"调节音量未获确认");
            }
        }
        if(cancelled(initial))return;
        if(mute>=0){
            if(muted<0)status="无法读取电视静音状态，未更改静音";
            else if(mute!=muted)try{
                if(!canWrite(false,percent,muted))return;
                if(writtenMute<0)baselineMute=muted;
                attemptedMute=mute;
                control.setMute(mute==1);
                writtenMute=muted=mute;
                attemptedMute=-1;
            }catch(IOException | RuntimeException failure){
                if(failure instanceof TvTransport.Refused)attemptedMute=-1;
                status="静音设置未确认，请检查电视";
            }
        }
        if(status.isEmpty()){
            if(percent<0)status="无法读取电视音量，可使用遥控器调节";
            else if(muted<0)status="音量已同步，电视未返回静音状态";
            else status=muted==1?"电视已静音":"已同步电视音量";
        }
        listener.volume(percent,muted,status);
    }

    /** Exclude further writes before stopping the renderer. */
    synchronized boolean close(){
        if(closed)return false;
        closed=true;
        if(worker!=null)worker.interrupt();
        return true;
    }

    /** The run retains its TV reservation until all in-flight I/O has settled. */
    boolean needsRestore(){
        Thread current;
        synchronized(this){current=worker;}
        while(current!=null && current.isAlive()){
            try{current.join();}catch(InterruptedException ignored){}
        }
        return plan.restoreVolume && (written!=null || attempted!=null || writtenMute>=0 || attemptedMute>=0);
    }

    boolean restore(BooleanSupplier stillOurs){
        boolean ok=true;
        if(written!=null || attempted!=null)try{
            Integer raw=control.getVolume();
            if(!raw.equals(baseline) && (raw.equals(written) || raw.equals(attempted)) && stillOurs.getAsBoolean())
                control.setVolume(baseline);
        }catch(IOException | RuntimeException failure){ok=false;}
        if(writtenMute>=0 || attemptedMute>=0)try{
            int muted=control.getMute()?1:0;
            if(muted!=baselineMute && (muted==writtenMute || muted==attemptedMute) && stillOurs.getAsBoolean())
                control.setMute(baselineMute==1);
        }catch(IOException | RuntimeException failure){ok=false;}
        return ok;
    }
}
