package cn.orca.vtimer;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.*;
import java.util.*;

/**
 * A single foreground notification, with an independent worker and a unique
 * deadline alarm per TV. Never use a mutable "last saved plan" for delivery.
 */
public class TvCastService extends Service {
    private static final int NOW=704;
    private static final String SHOWING="showing", START="cn.orca.vtimer.TV_START";
    static final String STOP="cn.orca.vtimer.TV_STOP", EXPIRE="cn.orca.vtimer.TV_EXPIRE";

    static final class Run {
        final Plan plan;
        final long token,start,deadline,elapsedEnd;
        volatile String progress="正在启动投放";
        volatile int volume=-1,mute=-1;
        volatile String volumeStatus="";
        volatile boolean stopping;
        private volatile TvSession worker;
        private TvCastService owner;
        private ExecutionLog log;

        Run(Plan p,long when){
            plan=Plan.fromJson(p.toJson());
            token=nextToken();
            long now=System.currentTimeMillis();
            start=when>0?when:now;
            deadline=plan.deadline(start);
            elapsedEnd=plan.minutes>0?SystemClock.elapsedRealtime()+(start-now)+plan.minutes*60000L:0;
        }
    }

    // Reserve on the calling thread, before service delivery. The Intent carries
    // only an opaque token, even for 100 large document URIs. The app is one
    // process and a stale Intent after process death must not replay an old job.
    private static final Map<Long,Run> live=new LinkedHashMap<>();
    private static long sequence=UUID.randomUUID().getLeastSignificantBits() & Long.MAX_VALUE;
    private static synchronized long nextToken(){
        if(sequence==Long.MAX_VALUE)sequence=0;
        return ++sequence;
    }
    private static final Handler main=new Handler(Looper.getMainLooper());
    private boolean destroyed;
    private int lastStart;

    static synchronized List<Run> runs(){return new ArrayList<>(live.values());}
    static synchronized List<Plan> retained(Context c){
        ArrayList<Plan> result=new ArrayList<>();
        for(Run r:live.values())result.add(r.plan);
        return result;
    }
    static synchronized boolean busy(String tvId){
        for(Run r:live.values())if(r.plan.tvId.equalsIgnoreCase(tvId))return true;
        return false;
    }
    // The destination of a saved plan can change while its old snapshot is
    // running. Ad-hoc casts have no schedule ID and are independent.
    static synchronized boolean runningPlan(String id){
        if(id==null || id.isEmpty())return false;
        for(Run r:live.values())if(id.equals(r.plan.id))return true;
        return false;
    }
    static boolean start(Context c,Plan plan,long when){
        if(plan==null || !plan.cast() || plan.tvId.isEmpty() || plan.items.isEmpty()){
            if(plan!=null)ExecutionLog.failed(c,plan,when,"电视或视频设置不完整");
            PlaybackService.missed(c,"请选择电视和视频");
            return false;
        }
        Run r=new Run(plan,when);
        synchronized(TvCastService.class){
            if(busy(r.plan.tvId)){
                ExecutionLog.skipped(c,r.plan,r.start,"同一台电视仍在投放，已跳过重叠时段，不补播");
                PlaybackService.missed(c,"「"+r.plan.tvName+"」仍在投放，已跳过本场");
                return false;
            }
            live.put(r.token,r);
            r.log=ExecutionLog.begin(c,r.plan,r.start);
        }
        try{
            Intent command=new Intent(c,TvCastService.class).setAction(START).putExtra("token",r.token);
            if(c.startForegroundService(command)==null)throw new IllegalStateException("No casting service");
            return true;
        }catch(RuntimeException denied){
            remove(r);
            r.log.finish("投放服务未能启动，请检查后台运行权限",true);
            PlaybackService.missed(c,"「"+r.plan.tvName+"」未能启动，请检查后台运行权限");
            return false;
        }
    }

    private static synchronized Run find(long token){return live.get(token);}
    private static synchronized boolean remove(Run r){return live.remove(r.token,r);}

    static void setVolume(long token,int percent){
        if(percent<0 || percent>100)return;
        TvSession session=volumeTarget(token,"正在调节音量…");
        if(session!=null)session.setVolume(percent);
    }
    static void setMute(long token,boolean muted){
        TvSession session=volumeTarget(token,"正在设置静音…");
        if(session!=null)session.setMute(muted);
    }
    static void readVolume(long token){
        TvSession session=volumeTarget(token,"正在读取电视音量…");
        if(session!=null)session.readVolume();
    }
    private static TvSession volumeTarget(long token,String status){
        Run job=find(token);
        if(job==null || job.stopping)return null;
        job.volumeStatus=job.worker==null?"电视正在连接，请在开始播放后重试":status;
        return job.worker;
    }

    static void stop(long token){cancel(token,"已手动结束投放");}
    private static void cancel(long token,String reason){
        Run r=find(token);
        if(r==null || r.stopping)return;
        r.stopping=true;
        r.progress="正在结束投放…";
        r.log.stopping(reason);
        if(r.worker==null){remove(r);r.log.finish(reason,false);return;}
        r.worker.cancelRun(reason);
        r.owner.refresh();
    }

    @Override public IBinder onBind(Intent intent){return null;}
    @Override public void onCreate(){
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel(SHOWING,"正在放映",NotificationManager.IMPORTANCE_LOW));
    }

    private Notification note(){
        List<Run> all=runs();
        String title=all.size()==1?"电视投放 · "+all.get(0).plan.tvName:
            all.isEmpty()?"正在结束投放":"正在投放 · "+all.size()+" 台电视";
        StringBuilder details=new StringBuilder();
        for(Run r:all){
            if(details.length()>0)details.append('\n');
            details.append(r.plan.tvName).append(" · ").append(r.progress);
            if(details.length()>1200)break;
        }
        Intent open=new Intent(this,MainActivity.class).setAction(MainActivity.SHOW_CASTS)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_CLEAR_TOP);
        Notification.Builder b=new Notification.Builder(this,SHOWING)
            .setSmallIcon(R.drawable.ic_timer).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_TRANSPORT)
            .setContentTitle(title).setContentText(all.size()==1?all.get(0).progress:"点击分别管理各台电视")
            .setStyle(new Notification.BigTextStyle().bigText(details.toString())).setShowWhen(false)
            .setContentIntent(PendingIntent.getActivity(this,NOW,open,PendingIntent.FLAG_IMMUTABLE));
        // Keep the controls accessible even when the user leaves the app
        // immediately after starting a cast. The service owns the run.
        if(Build.VERSION.SDK_INT>=31)b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        if(all.size()==1 && !all.get(0).stopping){
            b.addAction(new Notification.Action.Builder(Icon.createWithResource(this,R.drawable.ic_timer),
                "结束投放",action(this,STOP,all.get(0).token,0)).build());
        }
        return b.build();
    }

    private void refresh(){
        if(destroyed)return;
        if(runs().isEmpty()){
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelfResult(lastStart);
        }else try{getSystemService(NotificationManager.class).notify(NOW,note());}
        catch(RuntimeException ignored){}
    }

    @Override public int onStartCommand(Intent command,int flags,int id){
        lastStart=id;
        Run job=command!=null && START.equals(command.getAction())?find(command.getLongExtra("token",0)):null;
        try{
            if(Build.VERSION.SDK_INT>=29)startForeground(NOW,note(),ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            else startForeground(NOW,note());
        }catch(RuntimeException denied){
            if(job!=null && job.worker==null)finish(job,"无法启动电视投放，请检查系统权限",true);
            else refresh();
            return START_NOT_STICKY;
        }
        if(job==null || job.worker!=null || job.stopping){
            refresh();
            return START_NOT_STICKY;
        }
        job.owner=this;
        if(job.deadline>0 && job.deadline<=System.currentTimeMillis()){
            finish(job,"已过结束时间",false);
            return START_NOT_STICKY;
        }
        try{
            job.worker=makeSession(job,new TvSession.Listener(){
                @Override public void volume(int percent,int mute,String status){
                    if(find(job.token)!=job || job.stopping)return;
                    job.volume=percent;
                    job.mute=mute;
                    job.volumeStatus=status;
                }
                @Override public void diagnostic(String text){
                    main.post(()->{
                        if(!destroyed && find(job.token)==job)job.log.diagnostic(text);
                    });
                }
                @Override public void queryFailed(String reason){
                    main.post(()->{
                        if(!destroyed && find(job.token)==job && !job.stopping)job.log.queryFailed(reason);
                    });
                }
                @Override public void status(int item,int count,String message){
                    main.post(()->{
                        if(destroyed || find(job.token)!=job || job.stopping)return;
                        job.progress=job.log.tv(message);
                        refresh();
                    });
                }
                @Override public void done(String message,boolean failed){
                    main.post(()->finish(job,message,failed));
                }
            });
            if(job.deadline>0)arm(this,job.token,job.deadline);
            job.worker.start();
        }catch(RuntimeException failure){finish(job,"未能启动电视播放",true);}
        return START_NOT_STICKY;
    }

    TvSession makeSession(Run job,TvSession.Listener listener){
        return new TvSession(this,job.plan,job.token,job.deadline,job.elapsedEnd,listener,true);
    }

    private void finish(Run job,String message,boolean failed){
        if(!remove(job))return;
        if(job.deadline>0)disarm(this,job.token);
        job.log.finish(message,failed);
        PlaybackService.missed(this,"「"+job.plan.tvName+"」"+message);
        refresh();
    }

    @Override public void onDestroy(){
        destroyed=true;
        for(Run job:runs())if(job.owner==this)cancel(job.token,"投放服务已结束");
        super.onDestroy();
    }

    private static PendingIntent action(Context c,String action,long token,int flags){
        Intent i=new Intent(c,AlarmReceiver.class).setAction(action)
            .setData(Uri.parse("videotimer://cast/"+token)).putExtra("token",token);
        return PendingIntent.getBroadcast(c,0,i,flags|PendingIntent.FLAG_IMMUTABLE);
    }

    static SharedPreferences records(Context c){
        return c.getSharedPreferences("tv_cast_deadlines",Context.MODE_PRIVATE);
    }

    // The worker checks its own deadline and monotonic timer. A separate alarm
    // can recover the exact TV and media URI if the process is killed.
    private static void arm(Context c,long token,long deadline){
        try{
            AlarmManager am=c.getSystemService(AlarmManager.class);
            PendingIntent stop=action(c,EXPIRE,token,0);
            try{
                if(Schedule.exact(c))am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,deadline,stop);
                else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,deadline,stop);
            }catch(SecurityException denied){am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,deadline,stop);}
            records(c).edit().putLong(token+"/end",deadline).apply();
        }catch(RuntimeException ignored){ /* Worker timer remains active. */ }
    }
    private static void disarm(Context c,long token){
        records(c).edit().remove(token+"/end").apply();
        try{
            PendingIntent stop=action(c,EXPIRE,token,PendingIntent.FLAG_NO_CREATE);
            if(stop!=null){c.getSystemService(AlarmManager.class).cancel(stop);stop.cancel();}
        }catch(RuntimeException ignored){}
    }

    // True requests a background recovery lookup from the broadcast receiver.
    static boolean expire(Context c,long token){
        SharedPreferences p=records(c);
        long deadline=p.getLong(token+"/end",0);
        if(deadline<=0)return false;
        if(System.currentTimeMillis()<deadline){
            arm(c,token,deadline);
            return false;
        }
        disarm(c,token);
        if(find(token)!=null){
            cancel(token,"已到结束时间");
            return false;
        }
        return p.getLong(token+"/tvRun",0)==token;
    }
}
