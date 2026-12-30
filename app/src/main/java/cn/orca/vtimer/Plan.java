package cn.orca.vtimer;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.time.ZoneId;
import java.util.ArrayList;

/** A plan has a stable ID once scheduled. Local playback uses a separate working copy. */
public final class Plan {
    public String id="";
    public boolean external, daily, loop, keepScreen;
    public boolean tv, mirror, separatePlays;
    boolean unlimited(){return !external && loop && count==0 && minutes==0 && endMinute<0;}
    boolean localRepeat(){return cast() && single() && loop && (count>1 || unlimited()) && items.get(0).uri.startsWith("content://");}
    boolean mirrors(){return mirror && !tv && !external;}
    public String tvId="", tvName="", tvLocation="";
    // -1 leaves the renderer untouched. The first time slot supplies the default
    // for new slots. Other times can be adjusted without changing their peers.
    int volume=-1;
    boolean restoreVolume=true;
    private final java.util.TreeMap<Integer,Integer> levels=new java.util.TreeMap<>();
    int volumeAt(int minute){
        return volume<0?-1:levels.getOrDefault(minute,volume);
    }
    void setVolume(int value){
        volume=value>=0 && value<=100?value:-1;
        levels.clear();
        if(volume<0)restoreVolume=true;
    }
    void adjustVolume(int minute,int value){
        if(volume<0 || value<0 || value>100)return;
        if(minute==startMinute){
            for(int m:additional)levels.putIfAbsent(m,volume);
            volume=value;
        }else if(additional.contains(minute))levels.put(minute,value);
    }
    // For a single video the first slot supplies the default. Zero means
    // loop until the shared time limit, or until stopped if there is no limit.
    private final java.util.TreeMap<Integer,Integer> counts=new java.util.TreeMap<>();
    void clearSlotCounts(){counts.clear();}
    boolean mixedCounts(){return single() && startMinute>=0 && !additional.isEmpty() && !counts.isEmpty();}
    int countAt(int minute){
        int base=count==0 && !loop && single()?1:count;
        return counts.getOrDefault(minute,base);
    }
    void setRepeatCount(int value){
        count=value;
        loop=value!=1;
        counts.clear();
    }
    void adjustCount(int minute,int value){
        if(!single() || minute<0 || value<0 || value>9999)return;
        if(minute==startMinute){
            int old=countAt(startMinute);
            for(int m:additional)counts.putIfAbsent(m,old);
            count=value;loop=value!=1;
            counts.values().removeIf(v->v==value);
        }else if(additional.contains(minute)){
            if(value==countAt(startMinute))counts.remove(minute);
            else counts.put(minute,value);
        }
    }
    // Resolve against the scheduled wall time, even if the alarm arrives late.
    // The caller has already stored the complete plan for its next occurrence.
    void useSlotCount(long start,long day,ZoneId zone){
        if(!mixedCounts())return;
        for(int m:slots())if(ClockLogic.at(day,m,zone)==start){
            setRepeatCount(countAt(m));
            return;
        }
    }
    // Keep a time's volume and repeat count when editing/reordering slots.
    void replaceSlots(java.util.TreeSet<Integer> times,int movedFrom,int movedTo){
        if(times.isEmpty())throw new IllegalArgumentException();
        java.util.TreeMap<Integer,Integer> next=new java.util.TreeMap<>();
        java.util.TreeMap<Integer,Integer> repeats=new java.util.TreeMap<>();
        for(int m:times){
            int source=m==movedTo && movedFrom>=0?movedFrom:m;
            next.put(m,volumeAt(source));
            if(mixedCounts())repeats.put(m,countAt(source));
        }
        startMinute=times.first();
        additional.clear();additional.addAll(times);additional.remove(startMinute);
        setVolume(next.remove(startMinute));
        if(volume>=0)levels.putAll(next);
        counts.clear();
        if(!repeats.isEmpty()){
            setRepeatCount(repeats.remove(startMinute));
            for(int m:additional)adjustCount(m,repeats.get(m));
        }
    }
    int scheduledVolume(long start,long day,ZoneId zone){
        if(volume>=0 && startMinute>=0){
            for(int m:slots())if(ClockLogic.at(day,m,zone)==start)return volumeAt(m);
        }
        return volume;
    }
    boolean cast(){return tv && !external;}
    boolean single(){return !external && items.size()==1;}
    String unit(){return single()?" 遍":" 条";}
    public String packageName = "", url = "";
    public int startMinute = -1, endMinute = -1, minutes, count;
    int days=127;
    final java.util.TreeSet<Integer> additional=new java.util.TreeSet<>();
    int[] slots(){
        java.util.TreeSet<Integer> times=new java.util.TreeSet<>(additional);
        times.add(startMinute);
        int[] values=new int[times.size()];int i=0;
        for(int m:times)values[i++]=m;
        return values;
    }
    long nextSlot(long now,long onceDay,ZoneId zone){
        return ClockLogic.nextSlot(now,slots(),daily?days:0,onceDay,zone);
    }
    long firstSlot(long now,ZoneId zone){
        long today=ClockLogic.day(now,zone);
        long n=nextSlot(now,today,zone);
        return n==0&&!daily?nextSlot(now,today+1,zone):n;
    }
    public final ArrayList<Item> items = new ArrayList<>();

    public static final class Item {
        public String uri, name;
        public Item(String uri, String name) {
            this.uri = uri;
            this.name = name;
        }
    }

    static SharedPreferences store(Context context) {
        return context.getSharedPreferences("video_schedule", Context.MODE_PRIVATE);
    }

    public static Plan load(Context context) {
        return fromJson(store(context).getString("plan", null));
    }

    public static Plan fromJson(String encoded) {
        if (encoded == null) return new Plan();
        try {
            JSONObject json = new JSONObject(encoded);
            Plan plan = new Plan();
            plan.id = json.optString("id","");
            plan.external = json.optBoolean("external");
            plan.tv = json.optBoolean("tv");
            plan.mirror = json.optBoolean("mirror");
            plan.separatePlays = json.optBoolean("separatePlays");
            plan.tvId = json.optString("tvId", "");
            plan.tvName = json.optString("tvName", "");
            plan.tvLocation = json.optString("tvLocation", "");
            plan.daily = json.optBoolean("daily");
            plan.loop = json.optBoolean("loop");
            plan.keepScreen = json.optBoolean("keepScreen");
            plan.packageName = json.optString("app", "");
            plan.url = json.optString("url", "");
            plan.startMinute = json.optInt("start", -1);
            plan.days=json.optInt("days",127)&127;
            if(plan.days==0)plan.days=127;
            JSONArray extra=json.optJSONArray("additional");
            if(extra!=null && plan.startMinute>=0)for(int k=0;k<extra.length();k++){
                int m=extra.optInt(k,-1);
                if(m>=0 && m<1440 && m!=plan.startMinute)plan.additional.add(m);
            }
            plan.endMinute = json.optInt("end", -1);
            plan.setVolume(json.optInt("volume",-1));
            plan.restoreVolume=json.optBoolean("restoreVolume",true);
            JSONObject levels=json.optJSONObject("slotVolumes");
            if(plan.volume>=0 && levels!=null)for(int m:plan.additional){
                plan.adjustVolume(m,levels.optInt(String.valueOf(m),-1));
            }
            plan.minutes = json.optInt("minutes");
            plan.count = json.optInt("count");
            JSONArray list = json.getJSONArray("items");
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.getJSONObject(i);
                plan.items.add(new Item(item.getString("uri"), item.optString("name", "视频")));
            }
            JSONObject counts=json.optJSONObject("slotCounts");
            if(counts!=null && plan.single())for(int m:plan.additional){
                plan.adjustCount(m,counts.optInt(String.valueOf(m),-1));
            }
            return plan;
        } catch (JSONException badData) {
            // Do not start anything if a saved plan cannot be reconstructed.
            return new Plan();
        }
    }

    public String toJson() {
        try {
            JSONArray list = new JSONArray();
            JSONObject volumes=new JSONObject();
            JSONObject repeats=new JSONObject();
            if(mixedCounts())for(int m:additional){
                if(counts.containsKey(m))repeats.put(String.valueOf(m),countAt(m));
            }
            if(volume>=0)for(int m:additional){
                if(volumeAt(m)!=volume)volumes.put(String.valueOf(m),volumeAt(m));
            }
            for (Item item : items) {
                list.put(new JSONObject().put("uri", item.uri).put("name", item.name));
            }
            return new JSONObject()
                    .put("id",id)
                    .put("external", external).put("app", packageName).put("url", url)
                    .put("tv",tv).put("tvId",tvId).put("tvName",tvName).put("tvLocation",tvLocation)
                    .put("volume",volume).put("restoreVolume",restoreVolume).put("slotVolumes",volumes)
                    .put("separatePlays",separatePlays).put("mirror",mirror).put("daily", daily).put("loop", loop).put("keepScreen", keepScreen)
                    .put("start", startMinute).put("end", endMinute)
                    .put("days",days).put("additional",new JSONArray(additional))
                    .put("minutes", minutes).put("count", count)
                    .put("slotCounts",repeats.length()==0?null:repeats)
                    .put("items", list).toString();
        } catch (JSONException invalid) {
            throw new IllegalArgumentException("无法保存播放列表", invalid);
        }
    }

    public void save(Context context) {
        store(context).edit().putString("plan", toJson()).apply();
    }

    public long deadline(long startMillis) {
        return ClockLogic.deadline(startMillis, endMinute, minutes, ZoneId.systemDefault());
    }
}
