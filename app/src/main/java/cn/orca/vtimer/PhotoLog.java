package cn.orca.vtimer;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Local history of picture workers. No media, commands or video records live here. */
final class PhotoLog {
    private static final String STORE="picture-history";
    private static final String PROCESS=UUID.randomUUID().toString();
    private static final int KEEP=100, EVENT_LIMIT=60;
    private static volatile long changes;

    static final class Event {
        final long at;
        final String text;
        final boolean warning;
        Event(long at,String text,boolean warning){
            this.at=at;
            this.text=text;
            this.warning=warning;
        }
    }

    static final class Record {
        final String id,tvId,tvName,name;
        final int start,end;
        final long began;
        final List<Event> events=new ArrayList<>();
        String status;
        long ended;
        boolean active,warning,truncated;

        Record(PhotoPlan p){
            id=UUID.randomUUID().toString();
            tvId=p.tvId;
            String host=p.tvLocation==null?null:Uri.parse(p.tvLocation).getHost();
            tvName=host==null || p.tvName.contains(host)?p.tvName:p.tvName+"  ·  "+host;
            name=p.name;
            start=p.start;
            end=p.end;
            began=System.currentTimeMillis();
            active=true;
        }

        Record(String key,JSONObject data)throws JSONException{
            id=key;
            tvName=data.getString("tvName");
            tvId=data.getString("tvId");
            name=data.getString("name");
            start=data.getInt("start");
            end=data.getInt("end");
            began=data.getLong("began");
            ended=data.getLong("ended");
            active=ended==0 && PROCESS.equals(data.optString("process"));
            boolean lost=ended==0 && !active;
            status=lost?"结果未知":data.getString("status");
            warning=lost || data.optBoolean("warning");
            truncated=data.optBoolean("truncated");
            JSONArray items=data.getJSONArray("events");
            for(int i=0;i<items.length();i++){
                JSONObject item=items.getJSONObject(i);
                events.add(new Event(item.getLong("at"),item.getString("text"),item.optBoolean("warning")));
            }
        }

        String json()throws JSONException{
            JSONArray items=new JSONArray();
            for(Event event:events)items.put(new JSONObject().put("at",event.at)
                .put("text",event.text).put("warning",event.warning));
            return new JSONObject().put("tvId",tvId).put("tvName",tvName).put("name",name)
                .put("start",start).put("end",end).put("began",began).put("ended",ended)
                .put("process",PROCESS).put("status",status).put("warning",warning)
                .put("truncated",truncated).put("events",items).toString();
        }
    }

    private static SharedPreferences prefs(Context c){
        return c.getSharedPreferences(STORE,Context.MODE_PRIVATE);
    }

    static long version(){return changes;}

    static synchronized List<Record> list(Context c){
        List<Record> result=new ArrayList<>();
        try{
            for(Map.Entry<String,?> entry:prefs(c).getAll().entrySet()){
                try{
                    result.add(new Record(entry.getKey(),new JSONObject(String.valueOf(entry.getValue()))));
                }catch(JSONException ignored){ /* Skip a damaged record, keep the rest. */ }
            }
            result.sort((a,b)->a.active==b.active?Long.compare(b.began,a.began):(a.active?-1:1));
        }catch(RuntimeException ignored){}
        return result;
    }

    static synchronized boolean delete(Context c,String id){
        return deleteArchived(c,java.util.Collections.singletonList(id))==1;
    }

    static synchronized int deleteArchived(Context c,List<String> ids){
        try{
            SharedPreferences store=prefs(c);
            SharedPreferences.Editor edit=store.edit();
            int removed=0;
            for(String id:new java.util.HashSet<>(ids)){
                String data=store.getString(id,null);
                if(data==null)continue;
                try{
                    if(new Record(id,new JSONObject(data)).active)continue;
                    edit.remove(id);removed++;
                }catch(JSONException ignored){}
            }
            if(removed>0){edit.apply();changes++;}
            return removed;
        }catch(RuntimeException ignored){return -1;}
    }

    private static synchronized void save(Context c,Record r)throws JSONException{
        SharedPreferences store=prefs(c);
        SharedPreferences.Editor edit=store.edit().putString(r.id,r.json());
        if((!r.active || r.events.size()==1) && store.getAll().size()>=KEEP){
            int count=0;
            for(Record old:list(c)){
                if(!old.id.equals(r.id) && !old.active && ++count>(r.active?KEEP:KEEP-1))edit.remove(old.id);
            }
        }
        edit.apply();
        changes++;
    }

    private final Context app;
    private final PhotoPlan plan;
    private final Record record;
    private boolean seen;
    private boolean direct;
    private String stopNote;

    private PhotoLog(Context c,PhotoPlan p){
        app=c;
        plan=p;
        record=new Record(p);
        add("连接中","开始连接电视",false);
    }

    static PhotoLog begin(Context c,PhotoPlan p){
        try{return new PhotoLog(c,p);}
        catch(RuntimeException unavailable){return null;}
    }

    private void add(String status,String text,boolean warning){
        if(record.active && status.equals(record.status))return;
        record.status=status;
        record.warning=warning;
        if(record.events.size()>=EVENT_LIMIT){
            record.events.remove(1);
            record.truncated=true;
        }
        record.events.add(new Event(record.active?System.currentTimeMillis():record.ended,text,warning));
        try{
            save(app,record);
        }catch(JSONException | RuntimeException ignored){ /* Logging must never control the display. */ }
    }

    // Only stable transitions belong in history. A request or a retry is not TV confirmation.
    void state(String value){
        if(!record.active)return;
        switch(value){
            case "正在确认图片直投":
                direct=true;
                add("直投确认中","已请求电视展示静态图片",false);
                break;
            case "直投未确认，改用兼容方式":
                direct=false;
                add("切换方式","图片直投未获确认，改用兼容方式",false);
                break;
            case "正在展示图片":
                add("展示中",direct?(seen?"恢复图片直投":"电视已确认图片直投"):
                    (seen?"恢复展示图片":"电视已确认展示图片"),false);
                seen=true;
                break;
            case "视频优先 · 播完恢复图片":
                add("视频优先","视频优先，等待播完后恢复投图",false);
                break;
            case "等待电视上线 · 自动重试":
                add("等待上线",seen?"连接暂时不可用，等待电视重新上线":"等待电视上线",false);
                break;
            case "等待恢复图片":
                add("等待恢复","电视未在展示图片，等待重试",true);
                break;
            case "展示中断，等待自动重投":
                add("等待重投","连续 3 次未确认展示，25 秒后自动重投",true);
                break;
            case "状态查询失败，等待自动重投":
                add("等待重连","连续 5 次未查到电视状态，25 秒后重新连接投图",true);
                break;
            case "文件丢失，请重新选择图片":
                add("文件丢失","找不到投放文件，请重新选择图片",true);
                break;
            case "电视未接受图片，稍后重试":
                add("电视未接受",value,true);
                break;
        }
    }

    void unconfirmedStop(String reason){stopNote=reason;}

    void finish(boolean cutoff,boolean cancelled){
        if(!record.active)return;
        record.active=false;
        record.ended=System.currentTimeMillis();
        if(cutoff){
            if(stopNote!=null)add("停止未确认",stopNote,true);
            else if(!seen)add("未确认展示","时段结束，未收到电视的展示确认",true);
            else add("时段结束","已到图片展示结束时间",false);
            return;
        }
        if(cancelled)try{
            PhotoPlan current=PhotoSchedule.get(app,plan.id);
            if(current==null){add("计划已删除","图片计划已删除",false);return;}
            if(!current.enabled){add("已暂停","已暂停投图",false);return;}
            if(!current.revision.equals(plan.revision)){add("计划已修改","计划已修改，本次投图结束",false);return;}
        }catch(RuntimeException ignored){}
        add("提前结束","图片投放服务提前结束",true);
    }
}
