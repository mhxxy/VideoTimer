package cn.orca.vtimer;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.*;
import android.view.Surface;
import java.util.Locale;

/** The main looper owns the player, clock and transport callbacks. */
public final class PlaybackService extends Service {
    private static final String CHANNEL="showing", REPORT="result", START="play", STOP="stop", ADD="count", TOGGLE="toggle";
    private static final int NOW=702, RESULT=703;
    private static PlaybackService current;
    private static long launchUntil;
    private static String last="";
    private final Handler h=new Handler(Looper.getMainLooper());
    private Plan plan;
    private long token, end, elapsedEnd;
    private int index, finished, failures;
    private String message="", name="";
    private MediaPlayer player;
    private MediaSession media;
    private Surface surface;
    private ExternalMedia other;
    private TvSession television;
    private ExecutionLog log;
    private boolean tvEnding;
    private boolean ready, paused, focusPaused, closing;
    private AudioFocusRequest focus;
    private final AudioAttributes attrs=new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build();

    public static void start(Context c,long start){
        Intent intent=new Intent(c,PlaybackService.class).setAction(START).putExtra("start",start);
        launchUntil=SystemClock.elapsedRealtime()+12000;
        try{c.startForegroundService(intent);}
        catch(RuntimeException failed){launchUntil=0;throw failed;}
    }
    static boolean busy(){return current!=null || SystemClock.elapsedRealtime()<launchUntil;}
    public static void expire(Context c,long expected){
        if(current!=null && current.token==expected)current.finishRun("已到结束时间",false);
        else if(current==null && Plan.store(c).getLong("externalRun",0)==expected && expected!=0){
            Plan.store(c).edit().remove("externalRun").apply();
            Plan saved=Plan.load(c);
            if(saved.external){
                ExternalMedia m=new ExternalMedia(c,saved.packageName,new ExternalMedia.Listener(){
                    public void status(String s){} public void completed(){}
                });
                m.close(true);
                missed(c,m.closeStatus());
            }
        }
    }
    public static boolean active(){return current!=null;}
    public static boolean external(){return active() && current.plan.external;}
    public static String title(){return active()?current.name:"";}
    public static String status(){return active()?current.message:last;}
    public static boolean playing(){
        try{return active() && current.ready && current.player.isPlaying();}catch(RuntimeException bad){return false;}
    }
    public static int position(){
        try{return active() && current.ready?current.player.getCurrentPosition():0;}catch(RuntimeException bad){return 0;}
    }
    public static int duration(){
        try{return active() && current.ready?current.player.getDuration():0;}catch(RuntimeException bad){return 0;}
    }
    public static void seek(int ms){
        try{if(duration()>0) current.player.seekTo(Math.max(0,Math.min(ms,duration())),MediaPlayer.SEEK_CLOSEST_SYNC);}
        catch(RuntimeException ignored){}
    }
    public static void attach(Surface s){
        if(!active() || s==null || !s.isValid())return;
        current.surface=s;
        try{if(current.player!=null) current.player.setSurface(s);}catch(RuntimeException ignored){}
    }
    public static void detach(Surface s){
        if(!active() || current.surface!=s)return;
        current.surface=null;
        try{if(current.player!=null) current.player.setSurface(null);}catch(RuntimeException ignored){}
    }
    public static int width(){try{return active() && current.ready?current.player.getVideoWidth():0;}catch(RuntimeException ignored){return 0;}}
    public static int height(){try{return active() && current.ready?current.player.getVideoHeight():0;}catch(RuntimeException ignored){return 0;}}
    public static void toggle(){if(active())current.setPlay(current.paused);}
    public static void next(){if(active() && !external() && !current.plan.cast())current.advance(false);}
    public static void stopPlayback(){if(active())current.finishRun("已结束本次播放",false);}
    public static void manualCount(){if(external() && current.other!=null)current.other.manualComplete();}
    public static boolean counting(){return active() && current.plan.count>0;}
    public static String progressText(){return active()?current.progress():"";}
    private long remaining(){
        long now=System.currentTimeMillis();
        long left=end==0?Long.MAX_VALUE:end-now;
        if(elapsedEnd>0)left=Math.min(left,elapsedEnd-SystemClock.elapsedRealtime());
        return left;
    }
    private String progress(){
        String s=plan.single() && plan.count>0?"第 "+Math.min(finished+1,plan.count)+" / "+plan.count+" 遍":
                plan.count>0?"已播 "+finished+" / "+plan.count+" 条":
                plan.external?"外部应用":plan.single() && plan.loop?"循环播放":"第 "+(index+1)+" / "+plan.items.size()+" 条";
        if(end>0){
            long sec=Math.max(0,(remaining()+999)/1000);
            s+="  ·  剩余 "+String.format(Locale.ROOT,"%02d:%02d:%02d",sec/3600,sec/60%60,sec%60);
        }
        return s;
    }
    private static PendingIntent open(Context c,Intent i,int code){
        return PendingIntent.getActivity(c,code,i,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
    }
    private static NotificationManager notices(Context c){return c.getSystemService(NotificationManager.class);}
    public static void missed(Context c,String reason){
        last=reason;
        Plan.store(c).edit().putString("result",reason).apply();
        try{
            notices(c).createNotificationChannel(new NotificationChannel(REPORT,"播放结果与提醒",NotificationManager.IMPORTANCE_DEFAULT));
            Notification result=new Notification.Builder(c,REPORT).setSmallIcon(R.drawable.ic_timer)
                    .setContentTitle("定时放映").setContentText(reason).setStyle(new Notification.BigTextStyle().bigText(reason))
                    .setAutoCancel(true).setContentIntent(open(c,new Intent(c,MainActivity.class),4)).build();
            notices(c).notify(RESULT,result);
        }catch(RuntimeException ignored){}
    }
    private Notification.Action action(String key,String label){
        Intent i=new Intent(this,PlaybackService.class).setAction(key).putExtra("token",token);
        return new Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this,R.drawable.ic_timer),
                label,PendingIntent.getService(this,key.hashCode(),i,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE)).build();
    }
    private Notification note(){
        Intent i=plan.cast()?new Intent(this,MainActivity.class):plan.external?ExternalMedia.launch(this,plan.packageName,plan.url):new Intent(this,PlayerActivity.class);
        if(i==null)i=new Intent(this,MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        String detail=message.isEmpty()?"点击查看播放画面":message;
        String line=progress()+" · "+detail;
        Notification.Builder b=new Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_timer)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(true).setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_TRANSPORT).setContentTitle(name).setContentText(line)
                .setStyle(new Notification.BigTextStyle().bigText(line)).setShowWhen(false)
                .setContentIntent(open(this,i,plan.external?2:1));
        if(plan.external && plan.count>0)b.addAction(action(ADD,"手动计 1 条"));
        if(!plan.external && !plan.cast())b.addAction(action(TOGGLE,paused?"继续":"暂停"));
        b.addAction(action(STOP,"结束"));
        return b.build();
    }
    private void update(){
        if(closing || current!=this)return;
        if(log!=null && !plan.cast())log.local(message,finished,index,ready,paused);
        try{notices(this).notify(NOW,note());}catch(RuntimeException ignored){}
        if(media!=null){
            int mode=!ready?PlaybackState.STATE_BUFFERING:paused?PlaybackState.STATE_PAUSED:PlaybackState.STATE_PLAYING;
            media.setPlaybackState(new PlaybackState.Builder().setState(mode,position(),paused?0:1)
                    .setActions(PlaybackState.ACTION_PLAY|PlaybackState.ACTION_PAUSE|PlaybackState.ACTION_PLAY_PAUSE
                            |PlaybackState.ACTION_STOP|PlaybackState.ACTION_SKIP_TO_NEXT|PlaybackState.ACTION_SEEK_TO).build());
        }
    }
    private final Runnable tick=new Runnable(){
        @Override public void run(){
            if(current!=PlaybackService.this || closing)return;
            long left=remaining();
            if(left<=0){finishRun("已到结束时间",false);return;}
            if(end>0)update();
            h.postDelayed(this,Math.min(left,5000));
        }
    };
    @Override public IBinder onBind(Intent i){return null;}
    @Override public int onStartCommand(Intent i,int flags,int id){
        if(i==null){stopSelf(id);return START_NOT_STICKY;}
        String key=i.getAction();
        if(!START.equals(key)){
            if(current==null){stopSelf(id);return START_NOT_STICKY;}
            if(i.getLongExtra("token",-1)==token){
                if(STOP.equals(key))stopPlayback();
                else if(ADD.equals(key))manualCount();
                else if(TOGGLE.equals(key))toggle();
            }
            return START_NOT_STICKY;
        }
        launchUntil=0;
        if(active()){
            // A repeating plan can reach tomorrow's slot while a loop is still active.
            if(log!=null)log.finish("播放服务切换至另一场",true);
            clear(true);
        }
        plan=Plan.load(this);
        token=SystemClock.elapsedRealtimeNanos();
        long now=System.currentTimeMillis();
        long start=i.getLongExtra("start",now);
        if(start<=0)start=now;
        log=ExecutionLog.begin(this,plan,start);
        end=plan.deadline(start);
        elapsedEnd=plan.minutes==0?0:SystemClock.elapsedRealtime()+start+plan.minutes*60000L-now;
        last=""; current=this; closing=false; paused=false; focusPaused=false;
        index=0;finished=0;failures=0;
        tvEnding=false;
        name=plan.cast()?"电视投放 · "+plan.tvName:plan.external?"外部应用 · 点击打开":"定时放映";
        message="正在启动";
        try{
            notices(this).createNotificationChannel(new NotificationChannel(CHANNEL,"正在放映",NotificationManager.IMPORTANCE_LOW));
            if(Build.VERSION.SDK_INT>=29)startForeground(NOW,note(),plan.cast()?
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE:ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(NOW,note());
            notices(this).cancel(RESULT);
            Plan.store(this).edit().remove("result").apply();
            if(remaining()<=0){finishRun("已过结束时间",false);return START_NOT_STICKY;}
            try{Schedule.armStop(this,token,end);}catch(RuntimeException ignored){ /* Handler remains active. */ }
            h.postDelayed(tick,Math.min(remaining(),5000));
            if(plan.cast())beginTv();
            else if(plan.external)beginExternal();
            else beginLocal();
            if(current==this)MainActivity.openIfVisible(plan);
        }catch(RuntimeException e){finishRun("播放启动失败，请检查权限和视频来源",true);}
        return START_NOT_STICKY;
    }
    private void beginTv(){
        long run=token;
        television=new TvSession(this,plan,token,end,elapsedEnd,new TvSession.Listener(){
            @Override public void diagnostic(String text){
                h.post(()->{
                    if(current==PlaybackService.this && !closing && token==run && log!=null)log.diagnostic(text);
                });
            }
            @Override public void queryFailed(String reason){
                h.post(()->{
                    if(current==PlaybackService.this && !closing && token==run && !tvEnding)log.queryFailed(reason);
                });
            }
            public void status(int item,int count,String text){
                h.post(()->{
                    if(current!=PlaybackService.this || closing || token!=run || tvEnding)return;
                    index=item;finished=count;
                    name=plan.items.get(item).name;
                    message=log.tv(text);
                    update();
                });
            }
            public void done(String result,boolean failed){
                h.post(()->{
                    if(current!=PlaybackService.this || closing || token!=run)return;
                    television=null;
                    finishRun(result,failed);
                });
            }
        });
        television.start();
    }
    private void beginExternal(){
        Plan.store(this).edit().putLong("externalRun",token).apply();
        other=new ExternalMedia(this,plan.packageName,new ExternalMedia.Listener(){
            public void status(String msg){message=msg; update();}
            public void completed(){
                if(current!=PlaybackService.this || closing)return;
                finished++;
                if(plan.count>0 && finished>=plan.count)finishRun("已达到设定条数",false);
                else update();
            }
        });
        other.start(plan.url.isEmpty());
        update();
    }
    private void beginLocal(){
        if(plan.items.isEmpty()){finishRun("没有可播放的视频",true);return;}
        focus=new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(value->{
                    if(current!=this || closing)return;
                    if(value==AudioManager.AUDIOFOCUS_LOSS){setPlay(false);focusPaused=false;}
                    else if(value==AudioManager.AUDIOFOCUS_LOSS_TRANSIENT || value==AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK){
                        if(!paused){setPlay(false);focusPaused=true;}
                    }else if(value==AudioManager.AUDIOFOCUS_GAIN && focusPaused){focusPaused=false;setPlay(true);}
                },h).build();
        media=new MediaSession(this,"VideoTimer");
        media.setCallback(new MediaSession.Callback(){
            public void onPause(){setPlay(false);}
            public void onPlay(){setPlay(true);}
            public void onSkipToNext(){next();}
            public void onSeekTo(long t){seek((int)t);}
            public void onStop(){stopPlayback();}
        },h);
        media.setActive(true);
        loadItem();
    }
    private void loadItem(){
        if(closing || current!=this)return;
        releasePlayer();
        if(remaining()<=0){finishRun("已到结束时间",false);return;}
        Plan.Item item=plan.items.get(index);
        name=item.name;
        message="正在加载视频…";
        update();
        MediaPlayer mp=new MediaPlayer();
        player=mp;
        try{
            mp.setAudioAttributes(attrs);
            mp.setWakeMode(this,PowerManager.PARTIAL_WAKE_LOCK);
            if(surface!=null && surface.isValid())mp.setSurface(surface);
            mp.setOnPreparedListener(p->{
                if(p!=player || closing)return;
                if(plan.single() && plan.loop && plan.count==0){
                    try{p.setLooping(true);}catch(RuntimeException unsupported){/* advance() repeats on completion. */}
                }
                ready=true;failures=0;
                media.setMetadata(new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE,name)
                        .putLong(MediaMetadata.METADATA_KEY_DURATION,duration()).build());
                setPlay(!paused);
            });
            mp.setOnCompletionListener(p->{if(p==player && ready)advance(true);});
            mp.setOnErrorListener((p,what,extra)->{if(p==player)failItem();return true;});
            mp.setOnInfoListener((p,what,extra)->{
                if(p!=player || !ready || paused)return false;
                if(what==MediaPlayer.MEDIA_INFO_BUFFERING_START)message="网络缓冲中…";
                if(what==MediaPlayer.MEDIA_INFO_BUFFERING_END)message="";
                return false;
            });
            Uri uri=Uri.parse(item.uri);
            String scheme=uri.getScheme();
            if("content".equals(scheme))mp.setDataSource(this,uri);
            else if("http".equals(scheme)||"https".equals(scheme))mp.setDataSource(item.uri);
            else throw new IllegalArgumentException();
            mp.prepareAsync();
            h.postDelayed(()->{if(mp==player && !ready)failItem();},45000);
        }catch(Exception bad){if(player==mp)failItem();}
    }
    private void failItem(){
        if(closing)return;
        releasePlayer();
        failures++;
        if(failures>=plan.items.size() || (index+1==plan.items.size() && !plan.loop)){
            finishRun("视频无法播放，请检查文件、网络或直链是否有效",true);
        }else{
            message="此条无法播放，正在跳过";update();
            h.postDelayed(()->{if(!closing && player==null)advance(false);},450);
        }
    }
    private void advance(boolean complete){
        if(closing || plan.external || plan.cast())return;
        if(complete)finished++;
        if(plan.count>0 && finished>=plan.count){finishRun("已播完 "+finished+plan.unit(),false);return;}
        if(index+1>=plan.items.size() && !plan.loop){finishRun("列表播放结束，已播完 "+finished+plan.unit(),false);return;}
        index=(index+1)%plan.items.size();
        loadItem();
    }
    private void setPlay(boolean play){
        if(closing || plan.external || plan.cast())return;
        if(remaining()<=0){finishRun("已到结束时间",false);return;}
        focusPaused=false; paused=!play;
        if(!ready){update();return;}
        try{
            if(play){
                if(getSystemService(AudioManager.class).requestAudioFocus(focus)!=AudioManager.AUDIOFOCUS_REQUEST_GRANTED){
                    paused=true;message="未取得音频焦点，请稍后点继续";
                }else{player.start();message="";}
            }else{if(player.isPlaying())player.pause();message="已暂停";}
            update();
        }catch(RuntimeException bad){failItem();}
    }
    private void releasePlayer(){
        ready=false;
        if(player!=null){
            MediaPlayer old=player;player=null;
            try{old.release();}catch(RuntimeException ignored){}
        }
    }
    private void clear(boolean pause){
        closing=true;
        h.removeCallbacksAndMessages(null);
        if(television!=null){
            television.cancelRun("电视投放已中断");
            television=null;
        }
        if(other!=null)other.close(pause);
        releasePlayer();
        if(media!=null){media.release();media=null;}
        if(focus!=null){getSystemService(AudioManager.class).abandonAudioFocusRequest(focus);focus=null;}
        if(current==this)current=null;
        other=null;
        Plan.store(this).edit().remove("externalRun").apply();
        try{Schedule.cancelStop(this);}catch(RuntimeException ignored){}
    }
    private void finishRun(String reason,boolean error){
        if(closing)return;
        if(television!=null && television.isAlive()){
            if(!tvEnding){
                tvEnding=true;
                message="正在结束电视投放";
                update();
                television.cancelRun(reason);
            }
            return;
        }
        ExternalMedia old=other;
        clear(true);
        if(old!=null)reason+=" · "+old.closeStatus();
        if(log!=null)log.finishPhone(reason,error,finished);
        last=reason;
        Plan.store(this).edit().putString("result",reason).apply();
        stopForeground(STOP_FOREGROUND_REMOVE);
        if(error || old!=null || plan.cast())missed(this,reason);
        stopSelf();
    }
    @Override public void onDestroy(){
        if(current==this && log!=null)log.finish("播放服务已结束，未收到正常完成结果",true);
        if(current==this)clear(true);
        surface=null;
        super.onDestroy();
    }
}
