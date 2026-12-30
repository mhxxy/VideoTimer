package cn.orca.vtimer;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;
import cn.orca.vtimer.ExecutionLog.Row;
import cn.orca.vtimer.ExecutionLog.State;

/** Presentation only. The original events (including old installations) remain intact. */
final class HistoryTimeline {
    enum Kind { START, PLAY, CHECK, RECOVERED, NOTE, END }
    static final class Step {
        final long at, replyAt;
        final Kind kind;
        final String title,note;
        final List<long[]> recoveries=new ArrayList<>();
        int count;
        long longest;
        String part="";
        Step(long at,Kind kind,String title){this(at,kind,title,0,"");}
        Step(long at,Kind kind,String title,long replyAt,String note){
            this.at=at;this.kind=kind;this.title=title;this.replyAt=replyAt;this.note=note;
        }
        void addRecovery(String pass,JSONArray check,long reply){
            part=pass;
            long start=check.optLong(0);
            recoveries.add(new long[]{start,reply});
            count++;
            longest=Math.max(longest,reply-start);
            JSONObject group=check.optJSONObject(2);
            if(group==null)return;
            JSONArray extra=group.optJSONArray("extra");
            if(extra==null)return;
            count+=group.optInt("count",extra.length());
            longest=Math.max(longest,group.optLong("max"));
            for(int j=0;j<extra.length();j++){
                JSONArray entry=extra.optJSONArray(j);
                if(entry!=null)recoveries.add(new long[]{entry.optLong(0),entry.optLong(1)});
            }
        }
    }

    private static final String TRIGGER="任务已触发，正在启动",
            PAUSED="电视已暂停，等待电视继续播放",
            CHECK="正在重新确认电视播放状态",
            STREAMING="电视仍在读取视频，正在恢复播放状态查询";
    private static final Pattern PASS=Pattern.compile("(?:连续|分次)?播放第 (\\d+)(?: / \\d+)? (遍|条)(?: · 循环中)?");
    private static final Pattern FINISHED=Pattern.compile("电视已播完 (\\d+ (?:遍|条))，投放已结束");

    // Only a renderer's PLAYING report identifies a pass. Sending a URI or
    // announcing the intended count does not establish that playback started.
    static String pass(String s){
        if(!s.startsWith("正在「"))return "";
        int split=s.lastIndexOf('」');
        if(split<0)return "";
        Matcher m=PASS.matcher(s.substring(split+1));
        return m.matches()?"第 "+m.group(1)+" "+m.group(2):"";
    }
    static boolean checking(String s){return CHECK.equals(s) || STREAMING.equals(s);}
    static String syncText(Row row){
        for(int i=row.events.length()-2;i>=0;i--){
            JSONArray pair=row.events.optJSONArray(i);
            if(pair==null)break;
            String text=pair.optString(1);
            if(checking(text))continue;
            String part=pass(text);
            if(!part.isEmpty())return "上次确认播到"+part+"，正在自动重试";
            if(PAUSED.equals(text))return "上次确认为暂停，正在自动重试";
            break;
        }
        return "正在同步电视状态，手机会自动重试";
    }
    private static boolean setup(String s){
        return s.startsWith("正在连接「") || s.startsWith("正在投放第 ") ||
                s.startsWith("正在连续投放 ") || s.equals("正在连续循环投放");
    }
    static String summary(Row row){
        if(!row.state.live())return row.detail;
        if(checking(row.detail))return syncText(row);
        String part=pass(row.detail);
        if(!part.isEmpty())return "正在播放"+part;
        if(row.detail.startsWith("正在连接「"))return "正在连接电视";
        if(row.detail.startsWith("正在投放第 "))return "正在发送视频，等待电视确认播放";
        return row.detail;
    }

    static List<Step> steps(Row row){
        List<Step> out=new ArrayList<>();
        String previousPass="";
        boolean paused=false;
        for(int i=0;i<row.events.length();i++){
            JSONArray pair=row.events.optJSONArray(i);
            if(pair==null)continue;
            long at=pair.optLong(0);
            String s=pair.optString(1);
            boolean last=i==row.events.length()-1;
            if(last && !row.state.live()){
                Matcher end=FINISHED.matcher(s);
                // Preserve failure details and any suffix such as a volume warning.
                String label=row.state==State.DONE && end.matches()?"已播完 "+end.group(1):s;
                out.add(new Step(at,Kind.END,label));
            }else if(TRIGGER.equals(s)){
                out.add(new Step(at,Kind.START,row.planned>0?"定时任务触发":"手动启动任务"));
            }else if(setup(s)){
                // The raw view keeps all connection, URI and batch setup messages.
                // Keep the latest step visible if startup is still in progress.
                if(last)out.add(new Step(at,Kind.START,summary(row)));
                previousPass="";paused=false;
            }else if(checking(s)){
                JSONArray next=row.events.optJSONArray(i+1);
                String after=next==null?"":next.optString(1);
                String nextPass=pass(after);
                boolean same=!nextPass.isEmpty() && nextPass.equals(previousPass) && !paused;
                // The tail of a truncated legacy log may start inside a retry.
                // Its reply identifies a pass but cannot date its original start.
                boolean tail=row.truncated && i==1 && !nextPass.isEmpty() && previousPass.isEmpty();
                if(same || tail){
                    Step group=out.isEmpty()?null:out.get(out.size()-1);
                    if(group==null || group.kind!=Kind.RECOVERED || !nextPass.equals(group.part)){
                        String note=tail?"查询已恢复，正在播"+nextPass:"查询已恢复，仍在播"+nextPass;
                        group=new Step(at,Kind.RECOVERED,"暂未查到电视状态",next.optLong(0),note);
                        out.add(group);
                    }
                    group.addRecovery(nextPass,pair,next.optLong(0));
                    previousPass=nextPass;
                    i++;
                }else if(!nextPass.isEmpty() || PAUSED.equals(after)){
                    out.add(new Step(at,Kind.RECOVERED,"暂未查到电视状态",next.optLong(0),"查询已恢复"));
                }else{
                    boolean syncing=last && row.state.live();
                    out.add(new Step(at,Kind.CHECK,syncing?"正在同步电视状态":"暂未查到电视状态",0,
                            syncing?"手机会自动重试，无需操作。":"仅凭这次查询无法判断画面是否停止。"));
                }
            }else if(PAUSED.equals(s)){
                paused=true;
                out.add(new Step(at,Kind.NOTE,"电视已暂停"));
            }else{
                String part=pass(s);
                if(!part.isEmpty()){
                    String title=paused && part.equals(previousPass)?"继续播放"+part:"播放"+part;
                    out.add(new Step(at,Kind.PLAY,title));
                    previousPass=part;paused=false;
                }else{
                    // Do not infer a position from a requested total, the clock,
                    // a local player message or an unrecognised historical format.
                    String title=s.startsWith("正在「") && s.contains("」连续播放")?
                            "电视正在播放，遍数尚未确认":s;
                    out.add(new Step(at,Kind.NOTE,title));
                    previousPass="";paused=false;
                }
            }
        }
        return out;
    }
}
