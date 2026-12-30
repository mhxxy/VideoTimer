package cn.orca.vtimer;

import android.content.Context;
import org.json.JSONObject;
import org.json.JSONException;
import java.io.File;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.Instant;
import java.util.UUID;

/** One scheduled display per television, separate from the list of video reservations. */
final class PhotoPlan {
    static final int EVERY_DAY=127;
    final String id, revision, mediaId, name, tvId, tvName, tvLocation;
    final int start, end, days;
    final boolean enabled,direct;
    final File image, movie;

    PhotoPlan(Context c, String id, String mediaId, String name, String tvId, String tvName,
              String tvLocation, int start, int end, boolean enabled, String revision) {
        this(c,id,mediaId,name,tvId,tvName,tvLocation,start,end,enabled,revision,false);
    }

    PhotoPlan(Context c, String id, String mediaId, String name, String tvId, String tvName,
              String tvLocation, int start, int end, boolean enabled, String revision, boolean direct) {
        this(c,id,mediaId,name,tvId,tvName,tvLocation,start,end,enabled,revision,direct,EVERY_DAY);
    }

    PhotoPlan(Context c, String id, String mediaId, String name, String tvId, String tvName,
              String tvLocation, int start, int end, boolean enabled, String revision, boolean direct, int days) {
        if(days<1 || days>EVERY_DAY)throw new IllegalArgumentException("请选择投放日期");
        this.days=days;
        this.direct=direct;
        this.id=id;
        this.mediaId=mediaId;
        this.revision=revision;
        this.name=name;
        this.tvId=tvId;
        this.tvName=tvName;
        this.tvLocation=tvLocation;
        this.start=start;
        this.end=end;
        this.enabled=enabled;
        File folder=new File(c.getFilesDir(),"photo-display");
        image=new File(folder,mediaId+".image");
        movie=new File(folder,mediaId+".mp4");
    }

    PhotoPlan enabled(Context c,boolean value) {
        return new PhotoPlan(c,id,mediaId,name,tvId,tvName,tvLocation,start,end,value,UUID.randomUUID().toString(),direct,days);
    }

    static PhotoPlan read(Context c,String id,String json) {
        if(json==null)return null;
        try{
            JSONObject p=new JSONObject(json);
            String key=UUID.fromString(p.getString("media")).toString();
            return new PhotoPlan(c,id,key,p.getString("name"),p.getString("tvId"),
                p.getString("tvName"),p.optString("location",""),p.getInt("start"),
                p.getInt("end"),p.getBoolean("enabled"),p.getString("revision"),p.optBoolean("direct",false),
                p.has("days")?p.getInt("days"):EVERY_DAY);
        }catch(JSONException | IllegalArgumentException invalid){return null;}
    }

    String json(){
        try{
            return new JSONObject().put("revision",revision).put("media",mediaId).put("name",name)
                .put("tvId",tvId).put("tvName",tvName).put("location",tvLocation)
                .put("start",start).put("end",end).put("enabled",enabled)
                .put("direct",direct?Boolean.TRUE:null).put("days",days==EVERY_DAY?null:Integer.valueOf(days)).toString();
        }catch(JSONException invalid){throw new IllegalStateException(invalid);}
    }

    long duration() {return (end-start)*60_000L;}

    String dayLabel(){return dayLabel(days);}

    static String dayLabel(int days){
        if(days==EVERY_DAY)return "每天";
        if(days==31)return "周一至周五";
        StringBuilder label=new StringBuilder();
        for(int i=0;i<7;i++)if((days&(1<<i))!=0){
            if(label.length()>0)label.append('、');
            label.append('周').append("一二三四五六日".charAt(i));
        }
        return label.toString();
    }

    static int dayBit(LocalDate day){return 1<<(day.getDayOfWeek().getValue()-1);}

    static long at(LocalDate date,int minute,ZoneId zone) {
        return date.atTime(minute/60,minute%60).atZone(zone).toInstant().toEpochMilli();
    }

    /** Half-open local civil time window. A late TV can join any time before the cutoff. */
    long deadline(long now,ZoneId zone) {
        LocalDate day=Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        if(!enabled || (days&dayBit(day))==0)return 0;
        long stop=at(day,end,zone);
        return now>=at(day,start,zone) && now<stop?stop:0;
    }

    long nextStart(long now,ZoneId zone) {
        return ClockLogic.nextSlot(now,new int[]{start},days,0,zone);
    }

    void removeMedia() {
        image.delete();
        movie.delete();
    }
}
