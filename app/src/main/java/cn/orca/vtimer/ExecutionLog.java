package cn.orca.vtimer;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.*;

/**
 * A local observer. It never owns the player, schedules an alarm or contacts a TV.
 * All callbacks here arrive on the main looper. Only active rows get heartbeats,
 * so the archive is not rewritten during a long movie.
 */
final class ExecutionLog {
    static final int LIMIT=100, EVENTS=16;
    private static final String LIVE="execution_live", PAST="execution_past";
    private static final String PROCESS=UUID.randomUUID().toString();
    private static final Handler main=new Handler(Looper.getMainLooper());
    private static long changes;
    static long revision(){return changes;}

    enum State {
        STARTING("启动中"), PLAYING("播放中"), PAUSED("已暂停"), CHECKING("确认中"), STOPPING("结束中"),
        DONE("已完成"), TIMED("到时结束"), MANUAL("手动结束"), INTERRUPTED("已中断"),
        LIKELY(TvSession.LIKELY_END), UNCONFIRMED(TvSession.UNCONFIRMED_END),
        FAILED("启动失败"), SKIPPED("已跳过"), UNKNOWN("结果未知"), PARTIAL("未播完"), CONTROL("控制结束");
        final String label;
        State(String label){this.label=label;}
        boolean live(){return this==STARTING || this==PLAYING || this==PAUSED || this==CHECKING || this==STOPPING;}
        boolean issue(){return this==INTERRUPTED || this==FAILED || this==UNKNOWN || this==PARTIAL;}
    }

    static final class Row {
        String id,device,file,goal,detail,process=PROCESS;
        int pid=android.os.Process.myPid();
        long planned,triggered,started,ended,seen;
        State state;
        JSONArray events=new JSONArray(),diagnostics=new JSONArray();
        boolean truncated;
        String encode() throws JSONException {
            return new JSONObject().put("key",id).put("process",process).put("pid",pid).put("device",device)
                .put("file",file).put("goal",goal).put("detail",detail).put("state",state.name())
                .put("planned",planned).put("triggered",triggered).put("started",started)
                .put("ended",ended).put("seen",seen).put("events",events).put("cut",truncated)
                .put("diagnostics",diagnostics).toString();
        }
        static Row read(String raw) throws JSONException {
            JSONObject o=new JSONObject(raw);
            Row r=new Row();
            r.id=o.getString("key");r.process=o.optString("process");r.pid=o.optInt("pid");
            r.device=o.getString("device");r.file=o.getString("file");r.goal=o.optString("goal");
            r.detail=o.getString("detail");r.state=State.valueOf(o.getString("state"));
            r.planned=o.optLong("planned");r.triggered=o.getLong("triggered");
            r.started=o.optLong("started");r.ended=o.optLong("ended");r.seen=o.getLong("seen");
            r.events=o.getJSONArray("events");r.truncated=o.optBoolean("cut");
            if(o.optJSONArray("diagnostics")!=null)r.diagnostics=o.optJSONArray("diagnostics");
            return r;
        }
        void event(long at,String value){
            if(foldRecovery(at,value))return;
            // Keep a grouped check and its reply together when trimming a very long session.
            if(events.length()>=EVENTS){
                JSONArray old=events.optJSONArray(1);
                events.remove(1);
                if(old!=null && old.optJSONObject(2)!=null && old.optJSONObject(2).has("extra"))events.remove(1);
                truncated=true;
            }
            events.put(new JSONArray().put(at).put(value));
        }

        // Keep the first check/reply in the original format. Further confirmations
        // of the exact same playing status consume no additional milestone slots.
        private boolean foldRecovery(long at,String value){
            int n=events.length();
            if(n<4 || HistoryTimeline.pass(value).isEmpty())return false;
            JSONArray before=events.optJSONArray(n-4),first=events.optJSONArray(n-3);
            JSONArray reply=events.optJSONArray(n-2),pending=events.optJSONArray(n-1);
            if(before==null || first==null || reply==null || pending==null ||
                    !value.equals(before.optString(1)) || !value.equals(reply.optString(1)) ||
                    !HistoryTimeline.checking(first.optString(1)) ||
                    !HistoryTimeline.checking(pending.optString(1)))return false;
            try{
                JSONObject group=first.optJSONObject(2);
                if(group==null)group=new JSONObject();
                if(!group.has("extra"))group.put("extra",new JSONArray());
                JSONArray extra=group.getJSONArray("extra");
                long start=pending.getLong(0);
                group.put("count",group.optInt("count")+1);
                group.put("max",Math.max(group.optLong("max"),at-start));
                // Bound the detail for unlimited loops, retaining the aggregate.
                if(extra.length()>=31)extra.remove(0);
                JSONArray entry=new JSONArray().put(start).put(at).put(pending.optString(1));
                JSONObject diagnostics=pending.optJSONObject(2);
                if(diagnostics!=null)entry.put(diagnostics);
                extra.put(entry);
                if(first.length()==2)first.put(group);
                events.remove(n-1);
                return true;
            }catch(JSONException malformed){return false;}
        }

        private static JSONArray rawPair(long at,String text,JSONObject diagnostics){
            JSONArray result=new JSONArray().put(at).put(text);
            if(diagnostics!=null && diagnostics.has("failures"))result.put(diagnostics.optJSONObject("failures"));
            return result;
        }
        JSONArray rawEvents(){
            JSONArray raw=new JSONArray();
            for(int i=0;i<events.length();i++){
                JSONArray pair=events.optJSONArray(i);
                if(pair==null)continue;
                raw.put(rawPair(pair.optLong(0),pair.optString(1),pair.optJSONObject(2)));
                JSONArray previous=events.optJSONArray(i-1);
                JSONObject group=previous==null?null:previous.optJSONObject(2);
                if(group==null)continue;
                JSONArray extra=group.optJSONArray("extra");
                if(extra==null)continue;
                for(int j=0;j<extra.length();j++){
                    JSONArray entry=extra.optJSONArray(j);
                    if(entry==null)continue;
                    raw.put(rawPair(entry.optLong(0),entry.optString(2),entry.optJSONObject(3)));
                    raw.put(new JSONArray().put(entry.optLong(1)).put(pair.optString(1)));
                }
            }
            // Diagnostics never displace milestones or split a folded retry.
            if(diagnostics.length()==0)return raw;
            JSONArray merged=new JSONArray();
            int j=0;
            for(int i=0;i<raw.length();i++){
                JSONArray event=raw.optJSONArray(i);
                while(j<diagnostics.length()){
                    JSONArray note=diagnostics.optJSONArray(j);
                    if(note==null){j++;continue;}
                    if(note.optLong(0)>event.optLong(0) || i==0)break;
                    merged.put(note);j++;
                }
                merged.put(event);
            }
            while(j<diagnostics.length())merged.put(diagnostics.optJSONArray(j++));
            return merged;
        }
    }

    private final Row row=new Row();
    private SharedPreferences active,archive;
    private boolean closed,external;
    private int expected;
    private String unit;
    private String requestedStop="";
    private JSONObject queryErrors;
    private final Runnable heartbeat=new Runnable(){
        @Override public void run(){
            if(closed)return;
            row.seen=System.currentTimeMillis();
            persist();
            if(!closed)main.postDelayed(this,30000);
        }
    };

    private static SharedPreferences prefs(Context context,String name){
        return context.getSharedPreferences(name,Context.MODE_PRIVATE);
    }
    private static String shortText(String s){
        if(s==null)return "";
        String text=s.replace('\n',' ').replace('\r',' ').trim();
        return text.length()>180?text.substring(0,179)+"…":text;
    }
    private static String title(Plan p){
        if(p.external)return "外部应用";
        if(p.items.isEmpty())return "未选择视频";
        Plan.Item first=p.items.get(0);
        String name=first.uri.startsWith("content://")?shortText(first.name):"网络视频";
        if(name.isEmpty() || name.contains("://"))name="本地视频";
        return p.single()?name:name+" 等 "+p.items.size()+" 条";
    }
    private static String device(Plan p){
        if(!p.cast())return p.external?"手机应用":p.mirrors()?"手机屏幕镜像":"本机播放";
        String name=shortText(p.tvName),host=Uri.parse(p.tvLocation).getHost();
        if(name.isEmpty())name="电视";
        return host==null || name.contains(host)?name:name+" · "+shortText(host);
    }
    private static String goal(Plan p){
        List<String> rules=new ArrayList<>();
        if(p.count>0)rules.add(p.count+p.unit());
        else if(p.unlimited())rules.add("一直循环");
        else if(!p.external && !p.loop)rules.add(p.single()?"1 遍":"列表播完");
        if(p.minutes>0)rules.add(p.minutes+" 分钟");
        if(p.endMinute>=0)rules.add(Panel.clock(p.endMinute)+" 结束");
        return String.join(" 或 ",rules);
    }
    private ExecutionLog(Context c,Plan p,long start,State state,String message){
        try{
            active=prefs(c,LIVE);archive=prefs(c,PAST);
            external=p.external;
            unit=p.unit();
            expected=p.count>0?p.count:p.loop?0:p.items.size();
            row.planned=p.startMinute>=0?start:0;
            row.triggered=System.currentTimeMillis();
            row.device=device(p);row.file=title(p);row.goal=goal(p);
            row.id=UUID.randomUUID().toString();
            if(state==State.SKIPPED && row.planned>0 && !p.id.isEmpty()){
                // A missed alarm can be noticed more than once on resume.
                row.id="skip/"+p.id+"/"+row.planned;
                if(archive.contains(row.id)){closed=true;return;}
            }
            record(state,message,false);
            if(!closed)main.postDelayed(heartbeat,30000);
        }catch(RuntimeException ignored){closed=true;}
    }
    static ExecutionLog begin(Context c,Plan p,long start){
        return new ExecutionLog(c,p,start,State.STARTING,"任务已触发，正在启动");
    }
    static void skipped(Context c,Plan p,long start,String reason){
        new ExecutionLog(c,p,start,State.SKIPPED,reason);
    }
    static void failed(Context c,Plan p,long start,String reason){
        new ExecutionLog(c,p,start,State.FAILED,reason);
    }
    private void persist(){
        try{
            if(!closed)active.edit().putString(row.id,row.encode()).apply();
            else{
                saveFinal(archive,row);
                active.edit().remove(row.id).apply();
            }
        }catch(JSONException|RuntimeException ignored){
            // Recording is best effort. Do not propagate storage errors into playback.
        }
    }
    // The worker reports each failed request, but sends a status only once per
    // retry period. Attach counts to that event without using up timeline slots.
    void queryFailed(String reason){
        if(closed || !requestedStop.isEmpty())return;
        try{
            if(queryErrors==null)queryErrors=new JSONObject();
            if(!queryErrors.has(reason) && queryErrors.length()>=8)reason="其他查询错误";
            int n=queryErrors.optInt(reason);
            queryErrors.put(reason,n+1);
            // Save a new cause at once. Repeated counts ride the existing
            // heartbeat or next status instead of redrawing the screen per retry.
            if(n==0 && HistoryTimeline.checking(row.detail)){
                persist();
                changes++;
            }
        }catch(JSONException|RuntimeException ignored){}
    }
    void diagnostic(String text){
        if(closed)return;
        if(row.diagnostics.length()>=16)row.diagnostics.remove(0);
        row.diagnostics.put(new JSONArray().put(System.currentTimeMillis()).put(shortText(text)));
        persist();changes++;
    }
    private void record(State state,String message,boolean started){
        if(closed)return;
        String detail=shortText(message);
        if(row.state==state && detail.equals(row.detail))return;
        long now=System.currentTimeMillis();
        if(started && row.started==0)row.started=now;
        boolean wasChecking=HistoryTimeline.checking(row.detail);
        row.seen=now;row.state=state;row.detail=detail;
        row.event(now,detail);
        if(queryErrors!=null && !wasChecking && (HistoryTimeline.checking(detail) || !state.live())){
            try{
                row.events.getJSONArray(row.events.length()-1).put(new JSONObject().put("failures",queryErrors));
            }catch(JSONException|RuntimeException ignored){}
        }
        if(!HistoryTimeline.checking(detail))queryErrors=null;
        if(!state.live()){
            closed=true;main.removeCallbacks(heartbeat);
            if(state!=State.SKIPPED)row.ended=now;
        }
        persist();changes++;
    }

    // Observe existing renderer callbacks; loading or sending a URI is not
    // evidence of playback. Only the PLAYING reports include the quoted TV.
    String tv(String message){
        if(closed || !requestedStop.isEmpty() || message==null)return message;
        boolean playing=message.startsWith("正在「") && message.contains("」") && message.contains("播放");
        State state=playing?State.PLAYING:message.startsWith("电视已暂停")?State.PAUSED:
            message.contains("播放状态")?State.CHECKING:State.STARTING;
        record(state,message,playing);
        return HistoryTimeline.checking(message)?HistoryTimeline.syncText(row):message;
    }
    void local(String message,int finished,int item,boolean ready,boolean paused){
        if(closed)return;
        if(external){
            record(State.CHECKING,"已计 "+finished+" 条 · "+message,false);
        }else{
            boolean playing=ready && !paused && message.isEmpty();
            String status=playing?"播放中":message;
            record(playing?State.PLAYING:paused?State.PAUSED:ready?State.CHECKING:State.STARTING,
                    status+" · 已播完 "+finished+unit+(" 遍".equals(unit)?"":"，当前为列表第 "+(item+1)+" 条"),playing);
        }
    }
    void stopping(String reason){
        requestedStop=reason;
        record(State.STOPPING,reason.startsWith("已手动")?"已请求手动结束":"正在结束投放",false);
    }
    void finishPhone(String reason,boolean failed,int completed){
        if(!failed && reason.startsWith("列表播放结束") && completed<expected)
            record(State.PARTIAL,reason+"，有视频被跳过或未能播放",false);
        else finish(reason,failed);
    }
    void finish(String reason,boolean failed){
        if(closed)return;
        if(reason==null)reason="没有收到结束说明";
        String cause=requestedStop.isEmpty()?reason:requestedStop;
        State state;
        if(failed && row.started>0 && cause.startsWith(TvSession.LIKELY_END+" · "))state=State.LIKELY;
        else if(failed && row.started>0 && cause.startsWith(TvSession.UNCONFIRMED_END+" · "))state=State.UNCONFIRMED;
        else if(failed)state=row.started==0?State.FAILED:State.INTERRUPTED;
        else if(cause.startsWith("已到结束时间"))state=State.TIMED;
        else if(cause.startsWith("已过结束时间"))state=State.SKIPPED;
        else if(cause.startsWith("已手动结束") || cause.startsWith("已结束本次播放"))state=State.MANUAL;
        else if(cause.startsWith("投放服务已结束") || cause.startsWith("已取消电视投放"))state=State.INTERRUPTED;
        else if(external)state=State.CONTROL;
        else if(reason.startsWith("电视已播完") || reason.startsWith("已播完") ||
                reason.startsWith("列表播放结束") || reason.equals("播放已结束"))state=State.DONE;
        else state=State.UNKNOWN;
        record(state,reason,false);
    }

    private static void saveFinal(SharedPreferences archive,Row row) throws JSONException {
        SharedPreferences.Editor edit=archive.edit().putString(row.id,row.encode());
        Map<String,?> all=archive.getAll();
        if(all.size()>=LIMIT && !all.containsKey(row.id)){
            String oldest=null;long time=Long.MAX_VALUE;
            for(Map.Entry<String,?> e:all.entrySet()){
                long at=0;
                try{at=new JSONObject((String)e.getValue()).optLong("seen");}
                catch(JSONException|RuntimeException ignored){}
                if(at<time){oldest=e.getKey();time=at;}
            }
            if(oldest!=null)edit.remove(oldest);
        }
        edit.apply();
    }
    // Use the exact IDs confirmed by the user. Live updates can reorder the
    // list or add a new result while the confirmation dialog is open.
    static int deleteArchived(Context c,Collection<String> ids){
        try{
            SharedPreferences archive=prefs(c,PAST),active=prefs(c,LIVE);
            SharedPreferences.Editor edit=archive.edit();
            int removed=0;
            for(String id:new HashSet<>(ids)){
                if(id==null || active.contains(id))continue;
                String raw=archive.getString(id,null);
                if(raw==null)continue;
                try{
                    Row row=Row.read(raw);
                    if(row.state.live() || !id.equals(row.id))continue;
                    edit.remove(id);removed++;
                }catch(JSONException|IllegalArgumentException ignored){}
            }
            if(removed>0){edit.apply();changes++;}
            return removed;
        }catch(RuntimeException unavailable){return -1;}
    }
    // Read only on opening history, never in the worker. ExitInfo reports the
    // phone process, not when a buffered TV frame actually stopped playing.
    @android.annotation.TargetApi(30)
    private static final class ExitReport {
        static void attach(Context c,Row row){
            if(row.pid<=0)return;
            try{
                android.app.ActivityManager manager=c.getSystemService(android.app.ActivityManager.class);
                android.app.ApplicationExitInfo matched=null;
                long now=System.currentTimeMillis();
                for(android.app.ApplicationExitInfo info:manager.getHistoricalProcessExitReasons(c.getPackageName(),row.pid,8)){
                    long at=info.getTimestamp();
                    if(info.getPid()!=row.pid || !c.getPackageName().equals(info.getProcessName())
                        || at<row.seen || at>now)continue;
                    if(matched==null || at<matched.getTimestamp())matched=info;
                }
                if(matched==null)return;
                String why;
                switch(matched.getReason()){
                    case android.app.ApplicationExitInfo.REASON_LOW_MEMORY:why="系统内存不足";break;
                    case android.app.ApplicationExitInfo.REASON_ANR:why="应用无响应";break;
                    case android.app.ApplicationExitInfo.REASON_CRASH:
                    case android.app.ApplicationExitInfo.REASON_CRASH_NATIVE:why="应用崩溃";break;
                    case android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE:why="权限变更";break;
                    case android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED:why="应用更新";break;
                    case android.app.ApplicationExitInfo.REASON_USER_REQUESTED:why="系统收到停止请求";break;
                    default:why="具体原因未确认";
                }
                row.detail="手机投放进程已退出（"+why+"），未确认播放结果。";
                row.event(matched.getTimestamp(),"系统记录应用进程退出 · "+why);
            }catch(RuntimeException unavailable){ /* Optional diagnostic. */ }
        }
    }
    static List<Row> rows(Context c){
        List<Row> result=new ArrayList<>();
        try{
            SharedPreferences active=prefs(c,LIVE),archive=prefs(c,PAST);
            for(Map.Entry<String,?> e:active.getAll().entrySet()){
                try{
                    Row row=Row.read((String)e.getValue());
                    if(!archive.contains(row.id) && PROCESS.equals(row.process)){
                        result.add(row);continue;
                    }
                    if(!archive.contains(row.id)){
                        // No terminal callback in the previous process. Do not
                        // invent a failure, an end time or a successful finish.
                        row.state=State.UNKNOWN;
                        row.detail="应用进程已重新启动，未收到结束结果。无法确定是否播完或何时中断。";
                        if(android.os.Build.VERSION.SDK_INT>=30)ExitReport.attach(c,row);
                        saveFinal(archive,row);
                    }
                    active.edit().remove(e.getKey()).apply();
                }catch(JSONException|RuntimeException ignored){}
            }
            for(Object raw:archive.getAll().values()){
                try{result.add(Row.read((String)raw));}catch(JSONException|RuntimeException ignored){}
            }
        }catch(RuntimeException ignored){}
        result.sort(Comparator.<Row>comparingInt(r->r.state.live()?0:1)
                .thenComparing(Comparator.comparingLong((Row r)->r.state.live()?r.triggered:r.seen).reversed()));
        return result;
    }
}
