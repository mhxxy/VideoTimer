package cn.orca.vtimer;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Foreground notification and workers dedicated to daily picture displays. */
public final class PhotoService extends Service {
    private static final String CHANNEL="tv-pictures";
    private static final int NOTE=7219;
    private static final Map<String,PhotoSession> jobs=new ConcurrentHashMap<>();
    private static volatile PhotoService instance;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private final Runnable update=this::sync;
    private final Runnable show=this::notifyStatus;
    private int lastId;

    static String status(PhotoPlan p){
        PhotoSession job=jobs.get(p.id);
        return job!=null && job.plan.revision.equals(p.revision)?job.status:"正在启动";
    }
    static void refresh(Context c,boolean needed){
        PhotoService running=instance;
        if(running!=null)running.handler.post(running.update);
        else if(needed && c.startForegroundService(new Intent(c,PhotoService.class))==null)
            throw new IllegalStateException("Picture service unavailable");
    }

    @Override public android.os.IBinder onBind(Intent intent){return null;}
    @Override public void onCreate(){
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel(CHANNEL,"图片投放",NotificationManager.IMPORTANCE_LOW));
    }
    @Override public int onStartCommand(Intent intent,int flags,int id){
        lastId=id;
        Notification notification=note();
        if(Build.VERSION.SDK_INT>=29)startForeground(NOTE,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        else startForeground(NOTE,notification);
        instance=this;
        sync();
        return jobs.isEmpty()?START_NOT_STICKY:START_STICKY;
    }
    private void sync(){
        if(instance!=this)return;
        long now=System.currentTimeMillis();
        ZoneId zone=ZoneId.systemDefault();
        Map<String,PhotoPlan> current=new LinkedHashMap<>();
        for(PhotoPlan p:PhotoSchedule.list(this))if(p.deadline(now,zone)>0)current.put(p.id,p);
        for(PhotoSession job:new ArrayList<>(jobs.values())){
            PhotoPlan p=current.get(job.plan.id);
            if(p==null || !p.revision.equals(job.plan.revision) || p.deadline(now,zone)!=job.deadline || !job.isAlive()){
                jobs.remove(job.plan.id);
                job.cancelDisplay();
            }
        }
        for(PhotoPlan p:current.values()){
            if(jobs.containsKey(p.id))continue;
            PhotoSession job=new PhotoSession(this,p,p.deadline(now,zone),()->handler.post(show)){
                @Override public void run(){
                    try{super.run();}
                    finally{
                        handler.post(()->{
                            if(instance==PhotoService.this && jobs.remove(p.id,this)){
                                // Also handle the cutoff if Android delivers the alarm late.
                                PhotoSchedule.restore(PhotoService.this);
                                sync();
                            }
                        });
                    }
                }
            };
            jobs.put(p.id,job);
            job.start();
        }
        if(jobs.isEmpty()){
            instance=null;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelfResult(lastId);
        }else notifyStatus();
    }

    private Notification note(){
        StringBuilder lines=new StringBuilder();
        for(PhotoSession s:jobs.values()){
            if(lines.length()>0)lines.append('\n');
            lines.append(s.plan.tvName).append(" · ").append(s.status);
        }
        String title=jobs.isEmpty()?"图片投放":"图片投放 · "+jobs.size()+" 台电视";
        Intent open=new Intent(this,PhotoListActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return new Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_timer).setOngoing(true)
            .setShowWhen(false).setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentTitle(title).setContentText(lines.length()==0?"正在启动":lines.toString())
            .setStyle(new Notification.BigTextStyle().bigText(lines.toString()))
            .setContentIntent(PendingIntent.getActivity(this,NOTE,open,PendingIntent.FLAG_IMMUTABLE)).build();
    }

    private void notifyStatus(){
        if(instance==this && !jobs.isEmpty())
            getSystemService(NotificationManager.class).notify(NOTE,note());
    }

    @Override public void onDestroy(){
        instance=null;
        handler.removeCallbacksAndMessages(null);
        for(PhotoSession job:jobs.values())job.cancelDisplay();
        jobs.clear();
        super.onDestroy();
    }
}
