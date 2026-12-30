package cn.orca.vtimer;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import java.io.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

/** Alarms for the picture display have their own recipient, storage and lifetime. */
public final class PhotoSchedule extends BroadcastReceiver {
    static final String START="cn.orca.vtimer.photo.BEGIN", END="cn.orca.vtimer.photo.END";
    private static final String STORE="daily-picture";
    private static volatile String issue="";

    private static SharedPreferences prefs(Context c){return c.getSharedPreferences(STORE,Context.MODE_PRIVATE);}
    static PhotoPlan get(Context c,String id){
        return id==null?null:PhotoPlan.read(c,id,prefs(c).getString(id,null));
    }
    static List<PhotoPlan> list(Context c){
        List<PhotoPlan> result=new ArrayList<>();
        for(String id:prefs(c).getAll().keySet()){
            PhotoPlan p=get(c,id);
            if(p!=null)result.add(p);
        }
        result.sort(Comparator.comparing((PhotoPlan p)->p.tvName).thenComparing(p->p.id));
        return result;
    }

    static String status(Context c,String id){
        PhotoPlan p=get(c,id);
        if(p==null)return "未设置";
        if(!p.enabled)return "已暂停";
        if(!Schedule.exact(c))return "请允许闹钟权限";
        if(!issue.isEmpty())return issue;
        long now=System.currentTimeMillis();
        ZoneId zone=ZoneId.systemDefault();
        if(p.deadline(now,zone)==0){
            LocalDate today=Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
            LocalDate next=Instant.ofEpochMilli(p.nextStart(now,zone)).atZone(zone).toLocalDate();
            String when=next.equals(today)?"今天":next.equals(today.plusDays(1))?"明天":PhotoPlan.dayLabel(PhotoPlan.dayBit(next));
            return when+" "+Panel.clock(p.start)+" 开始";
        }
        return PhotoService.status(p);
    }

    static PhotoPlan save(Context context, PhotoPlan previous, Uri selected, String name,
                     String id,String tvName,String location,int start,int end)throws IOException {
        return save(context,previous,selected,name,id,tvName,location,start,end,previous!=null && previous.direct);
    }

    static PhotoPlan save(Context context, PhotoPlan previous, Uri selected, String name,
                     String id,String tvName,String location,int start,int end,boolean direct)throws IOException {
        return save(context,previous,selected,name,id,tvName,location,start,end,direct,
            previous==null?PhotoPlan.EVERY_DAY:previous.days);
    }

    static PhotoPlan save(Context context, PhotoPlan previous, Uri selected, String name,
                     String id,String tvName,String location,int start,int end,boolean direct,int days)throws IOException {
        Context c=context.getApplicationContext();
        if(start<0 || end>1439 || start>=end)throw new IOException("结束时间要晚于开始时间，请选择同一天内的时段");
        if(days<1 || days>PhotoPlan.EVERY_DAY)throw new IOException("请至少选择一天");
        if(id==null || id.trim().isEmpty())throw new IOException("请先选择电视");
        if(selected==null && previous==null)throw new IOException("请先选择图片");
        if(selected!=null && !"content".equals(selected.getScheme()))throw new IOException("请从手机文件中选择图片");
        if(!Schedule.exact(c))throw new IOException("请先允许闹钟权限");
        boolean create=selected!=null || previous==null || previous.duration()!=(end-start)*60_000L || !previous.movie.isFile();
        String planId=previous==null?UUID.randomUUID().toString():previous.id;
        PhotoPlan p=new PhotoPlan(c,planId,create?UUID.randomUUID().toString():previous.mediaId,
            selected==null?previous.name:name==null?"图片":name,id,tvName,location,start,end,true,UUID.randomUUID().toString(),direct,days);
        // Never hold the scheduler lock while reading a provider or encoding. The old plan
        // remains fully usable until both the new source and playable file exist.
        boolean installed=false;
        try{
            if(create){
                File parent=p.image.getParentFile();
                if(!parent.isDirectory() && !parent.mkdirs())throw new IOException("无法保存图片，请检查手机存储空间");
                try(InputStream in=selected==null?new FileInputStream(previous.image):c.getContentResolver().openInputStream(selected);
                    FileOutputStream out=new FileOutputStream(p.image)){
                    if(in==null)throw new IOException("无法读取图片");
                    byte[] buffer=new byte[65536];
                    int count;
                    while((count=in.read(buffer))!=-1){
                        if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("已取消保存");
                        out.write(buffer,0,count);
                    }
                }catch(IOException | SecurityException e){
                    throw new IOException("无法保存图片，请检查存储空间或重新选择图片",e);
                }
                PhotoMovie.create(c,Uri.fromFile(p.image),p.movie,p.duration());
            }
            synchronized(PhotoSchedule.class){
                PhotoPlan current=get(c,p.id);
                for(PhotoPlan other:list(c)){
                    if(!other.id.equals(p.id) && other.tvId.equalsIgnoreCase(id))
                        throw new IOException("这台电视已有图片计划，请返回修改原计划");
                }
                if(current==null?previous!=null:previous==null || !previous.revision.equals(current.revision))
                    throw new IOException("图片计划已变更，请重新打开");
                replace(c,current,p);
                installed=true;
            }
        }finally{
            if(create && !installed)p.removeMedia();
        }
        if(create && previous!=null)previous.removeMedia();
        return p;
    }

    static synchronized void enable(Context c,String id,boolean on)throws IOException {
        PhotoPlan p=get(c,id);
        if(p==null)throw new IOException("请先保存图片计划");
        if(on && (!p.movie.isFile() || !p.image.isFile()))throw new IOException("找不到图片，请重新选择");
        replace(c,p,p.enabled(c,on));
    }

    static synchronized void delete(Context c,String id)throws IOException {
        PhotoPlan p=get(c,id);
        if(p!=null){
            replace(c,p,null);
            p.removeMedia();
        }
    }

    private static boolean write(Context c,String id,PhotoPlan p){
        SharedPreferences.Editor edit=prefs(c).edit();
        return (p==null?edit.remove(id):edit.putString(id,p.json())).commit();
    }

    private static void replace(Context c,PhotoPlan old,PhotoPlan next)throws IOException {
        if(next!=null && next.enabled && !Schedule.exact(c))throw new IOException("请先允许闹钟权限");
        String id=next==null?old.id:next.id;
        if(!write(c,id,next)){
            write(c,id,old);
            throw new IOException("无法保存计划，请检查手机存储空间");
        }
        try{
            apply(c);
        }catch(RuntimeException denied){
            write(c,id,old);
            try{apply(c);}catch(RuntimeException ignored){issue="请检查后台运行权限";}
            throw new IOException("无法启动图片投放，请检查闹钟和后台运行权限",denied);
        }
    }

    private static PendingIntent alarm(Context c,String action){
        return PendingIntent.getBroadcast(c,0,new Intent(c,PhotoSchedule.class).setAction(action),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
    }

    // The next opening and closing boundary may belong to different screens.
    // Reconcile every window after either edge. No video alarm is changed here.
    private static void apply(Context c){
        issue="";
        long now=System.currentTimeMillis(), start=Long.MAX_VALUE, end=Long.MAX_VALUE;
        ZoneId zone=ZoneId.systemDefault();
        for(PhotoPlan p:list(c))if(p.enabled){
            start=Math.min(start,p.nextStart(now,zone));
            long stop=p.deadline(now,zone);
            if(stop!=0)end=Math.min(end,stop);
        }
        arm(c,START,start);
        arm(c,END,end);
        PhotoService.refresh(c,end!=Long.MAX_VALUE);
    }

    private static void arm(Context c,String action,long at){
        AlarmManager manager=c.getSystemService(AlarmManager.class);
        if(at==Long.MAX_VALUE)manager.cancel(alarm(c,action));
        else if(Schedule.exact(c))
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,at,alarm(c,action));
    }

    static synchronized void restore(Context c){
        if(prefs(c).getAll().isEmpty())return;
        try{apply(c);}
        catch(RuntimeException denied){issue="启动受限，请检查后台自启动和闹钟权限";}
    }

    @Override public void onReceive(Context c,Intent intent){
        // Never trust an old alarm as a command to start or stop: the user may
        // have edited, disabled or deleted this display while it was queued.
        if(intent!=null)restore(c);
    }
}
