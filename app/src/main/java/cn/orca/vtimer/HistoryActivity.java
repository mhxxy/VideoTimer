package cn.orca.vtimer;

import android.app.AlertDialog;
import android.os.*;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;
import cn.orca.vtimer.ExecutionLog.Row;
import cn.orca.vtimer.ExecutionLog.State;
import cn.orca.vtimer.HistoryTimeline.Kind;
import cn.orca.vtimer.HistoryTimeline.Step;

/** Only archived log entries can be removed. This screen never controls a session. */
public final class HistoryActivity extends Panel {
    private static final int PAGE=12, AMBER=0xFF875006, PEACH=0xFFFFF1DC, ROSE=0xFFFFEEEA;
    private static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("MM月dd日",Locale.CHINA),
            FULL=DateTimeFormatter.ofPattern("yyyy/MM/dd  HH:mm:ss",Locale.CHINA),
            CLOCK=DateTimeFormatter.ofPattern("HH:mm:ss",Locale.CHINA),
            TIME=DateTimeFormatter.ofPattern("HH:mm",Locale.CHINA);
    private static final String[] TABS={"全部","进行中","已完成","异常","其他"};
    // Combine the two existing archives only in this view. Each retains its own IDs and lifetime.
    private static final class Entry {
        final Row video;
        final PhotoLog.Record photo;
        final String id;
        final int category;
        final long sortTime;

        Entry(Row r){
            video=r;photo=null;id=r.id;
            category=r.state.live()?1:r.state==State.DONE?2:r.state.issue()?3:4;
            sortTime=r.state.live()?r.triggered:r.seen;
        }
        Entry(PhotoLog.Record r){
            photo=r;video=null;id="photo:"+r.id;
            category=r.active?1:r.warning || r.ended==0?3:"时段结束".equals(r.status)?2:4;
            sortTime=r.ended>0?r.ended:r.began;
        }
        boolean live(){return category==1;}
        String description(){
            if(photo!=null)return time(photo.began).format(FULL)+"\n"+photo.name+" · "+photo.tvName;
            return time(video.planned>0?video.planned:video.triggered).format(FULL)+"\n"+video.file+" · "+video.device;
        }
    }
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Map<TextView,Long> timers=new HashMap<>();
    private final Runnable check=new Runnable(){
        @Override public void run(){
            if(version!=ExecutionLog.revision() || photoVersion!=PhotoLog.version())refresh(false);
            tick();
            main.postDelayed(this,1000);
        }
    };
    private long version=-1,photoVersion=-1;
    private int filter,limit=PAGE,backY;
    private String selected="";
    private final Set<String> marked=new LinkedHashSet<>();
    private final Map<String,Entry> eligible=new LinkedHashMap<>();
    private boolean choosing,rawOpen,queriesOpen;
    private LinearLayout actions,filters,body,tools;
    private TextView title,selectAll,remove;
    private ScrollView scroll;

    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        if(saved!=null){
            filter=saved.getInt("filter");selected=saved.getString("selected","");
            limit=saved.getInt("limit",PAGE);backY=saved.getInt("backY");
            rawOpen=saved.getBoolean("rawOpen");
            queriesOpen=saved.getBoolean("queriesOpen");
            ArrayList<String> ids=saved.getStringArrayList("marked");
            if(ids!=null){choosing=true;marked.addAll(ids);}
        }
        FrameLayout frame=new FrameLayout(this);frame.setBackgroundColor(BG);
        if(Build.VERSION.SDK_INT>=29)frame.setForceDarkAllowed(false);
        if(Build.VERSION.SDK_INT>=35)frame.setOnApplyWindowInsetsListener((v,insets)->{
            android.graphics.Insets safe=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            v.setPadding(safe.left,safe.top,safe.right,safe.bottom);return insets;
        });
        LinearLayout layout=box(false);
        int width=Math.min(getResources().getDisplayMetrics().widthPixels,d(650));
        frame.addView(layout,new FrameLayout.LayoutParams(width,MATCH,Gravity.CENTER_HORIZONTAL));
        LinearLayout bar=box(true);bar.setPadding(d(7),d(5),d(16),d(4));
        bar.addView(button("‹ 返回",GREEN,0,15,this::onBackPressed));
        title=text("执行记录",20,INK,true);title.setGravity(Gravity.CENTER);
        bar.addView(title,flex());
        actions=box(true);bar.addView(actions);
        add(layout,bar,0);
        filters=box(false);filters.setPadding(d(15),0,d(15),0);
        add(layout,filters,0);
        scroll=new ScrollView(this);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setSaveEnabled(false);
        body=box(false);body.setPadding(d(15),0,d(15),d(22));
        scroll.addView(body,new ScrollView.LayoutParams(MATCH,WRAP));
        layout.addView(scroll,new LinearLayout.LayoutParams(MATCH,0,1));
        tools=box(true);tools.setBackgroundColor(PAPER);
        tools.setPadding(d(15),d(10),d(15),d(10));
        selectAll=button("",GREEN,SOFT,15,()->{
            if(marked.size()==eligible.size())marked.clear();
            else marked.addAll(eligible.keySet());
            refresh(false);
        });
        remove=button("",PAPER,RED,15,()->confirmDelete(new ArrayList<>(marked)));
        tools.addView(selectAll,flex());gap(tools,10);tools.addView(remove,flex());
        add(layout,tools,0);
        setContentView(frame);
    }
    @Override protected void onSaveInstanceState(Bundle out){
        super.onSaveInstanceState(out);
        out.putInt("filter",filter);out.putString("selected",selected);
        out.putInt("limit",limit);out.putInt("backY",backY);
        out.putBoolean("rawOpen",rawOpen);
        out.putBoolean("queriesOpen",queriesOpen);
        if(choosing)out.putStringArrayList("marked",new ArrayList<>(marked));
    }
    @Override protected void onResume(){
        super.onResume();refresh(false);
        main.removeCallbacks(check);main.postDelayed(check,1000);
    }
    @Override protected void onPause(){main.removeCallbacks(check);super.onPause();}
    @Override public void onBackPressed(){
        if(choosing){choosing=false;marked.clear();refresh(false);return;}
        if(selected.isEmpty()){finish();return;}
        selected="";refresh(false);scroll.scrollTo(0,backY);
    }

    private static ZonedDateTime time(long ms){return Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault());}
    private static String day(long ms){
        ZonedDateTime t=time(ms);
        LocalDate now=LocalDate.now();
        if(now.equals(t.toLocalDate()))return "今天";
        if(now.minusDays(1).equals(t.toLocalDate()))return "昨天";
        return t.format(DATE);
    }
    private void tick(){
        long now=System.currentTimeMillis();
        for(Map.Entry<TextView,Long> e:timers.entrySet()){
            e.getKey().setText("已运行 "+duration(now-e.getValue()));
        }
    }
    private static String duration(long ms){
        long s=Math.max(0,ms/1000);
        return String.format(Locale.ROOT,"%02d:%02d:%02d",s/3600,s/60%60,s%60);
    }
    private boolean accepts(Entry e){
        return filter==0 || filter==e.category;
    }
    private void choose(String id){
        choosing=true;
        if(id!=null)marked.add(id);
        refresh(false);
    }
    private void updateCount(){
        title.setText("已选 "+marked.size()+" 条");
        selectAll.setText(marked.size()==eligible.size()?"取消全选":"全选（"+eligible.size()+"）");
        remove.setEnabled(!marked.isEmpty());
        remove.setAlpha(marked.isEmpty()?.45f:1f);
        remove.setText(marked.isEmpty()?"删除":"删除（"+marked.size()+"）");
    }
    private void confirmDelete(List<String> ids){
        if(ids.isEmpty())return;
        Entry one=ids.size()==1?eligible.get(ids.get(0)):null;
        String what=one==null?"":one.description()+"\n\n";
        List<String> videos=new ArrayList<>(),pictures=new ArrayList<>();
        for(String id:ids){
            Entry entry=eligible.get(id);
            if(entry==null)continue;
            if(entry.photo!=null)pictures.add(entry.photo.id);
            else videos.add(entry.video.id);
        }
        AlertDialog dialog=new AlertDialog.Builder(this)
                .setTitle(ids.size()==1?"删除这条执行记录？":"删除所选 "+ids.size()+" 条执行记录？")
                .setMessage(what+"只删除本机的执行记录，删除后无法恢复。计划、正在执行的任务和原文件不受影响。")
                .setNegativeButton("取消",null)
                .setPositiveButton("删除",(d,which)->{
                    int count=videos.isEmpty()?0:ExecutionLog.deleteArchived(this,videos);
                    if(count>=0 && !pictures.isEmpty()){
                        int deleted=PhotoLog.deleteArchived(this,pictures);
                        count=deleted<0?-1:count+deleted;
                    }
                    if(count>=0){
                        boolean detail=!selected.isEmpty();
                        selected="";choosing=false;marked.clear();refresh(false);
                        if(detail)scroll.scrollTo(0,backY);
                    }
                    Toast.makeText(this,count<0?"删除失败，请重试":count==0?"所选记录已不存在":
                            "已删除 "+count+" 条执行记录",Toast.LENGTH_SHORT).show();
                }).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(RED);
    }
    private void refresh(boolean top){
        version=ExecutionLog.revision();
        photoVersion=PhotoLog.version();
        List<Entry> all=new ArrayList<>();
        for(Row r:ExecutionLog.rows(this))all.add(new Entry(r));
        for(PhotoLog.Record r:PhotoLog.list(this))all.add(new Entry(r));
        all.sort((a,b)->a.live()==b.live()?Long.compare(b.sortTime,a.sortTime):a.live()?-1:1);
        body.removeAllViews();filters.removeAllViews();actions.removeAllViews();timers.clear();
        eligible.clear();
        Entry focus=null;
        for(Entry r:all){
            if(r.id.equals(selected))focus=r;
            if(!r.live() && (accepts(r) || r.id.equals(selected)))eligible.put(r.id,r);
        }
        marked.retainAll(eligible.keySet());
        if(eligible.isEmpty())choosing=false;
        tools.setVisibility(choosing?View.VISIBLE:View.GONE);
        if(focus!=null){
            if(focus.photo!=null){
                title.setText("展示详情");
                photoSummary(card(body,""),focus);
                PhotoHistoryActivity.timeline(this,body,focus.photo);
            }else{
                title.setText("场次详情");details(focus.video);
            }
            if(focus.live())actions.addView(text("● 自动更新",12,GREEN,false));
            else actions.addView(button("删除记录",RED,ROSE,14,()->confirmDelete(Collections.singletonList(selected))));
        }else{
            selected="";rawOpen=false;queriesOpen=false;title.setText("执行记录");
            if(choosing){
                actions.addView(button("取消",GREEN,SOFT,15,this::onBackPressed));
                updateCount();
                hint(filters,"「"+TABS[filter]+"」中仅可勾选已结束的场次。全选包含当前筛选下未展开的记录。");
            }else{
                if(eligible.isEmpty())actions.addView(text("● 自动更新",12,GREEN,false));
                else actions.addView(button("选择",GREEN,SOFT,15,()->choose(null)));
                tabs(filters,TABS,filter,n->{filter=n;limit=PAGE;refresh(true);});
            }
            int hits=0;
            for(Entry r:all)if(accepts(r) && ++hits<=limit)summary(r);
            if(hits==0){
                LinearLayout empty=card(body,all.isEmpty()?"暂无执行记录":"没有符合条件的记录");
                hint(empty,all.isEmpty()?"图片或视频任务开始后，记录会显示在这里。":
                    filter==3?"这里显示播放中断、未确认展示、启动失败和结果未知等记录。":
                    filter==4?"这里显示手动结束、计划变更和跳过等记录。":"可切换到「全部」查看其他场次。");
            }
            if(hits>limit)add(body,button("查看更多  ·  还有 "+(hits-limit)+" 场",GREEN,PAPER,14,
                    ()->{limit+=PAGE;refresh(false);}),12);
            gap(body,10);
            if(!choosing && hits>0)hint(body,"点开查看详情，长按已结束的记录可多选删除。");
        }
        tick();
        if(top)scroll.scrollTo(0,0);
    }
    private static int ink(State s){
        return s.issue()?RED:s==State.DONE?GREEN:s.live()?0xFF1E5787:AMBER;
    }
    private TextView tag(Row r){
        State s=r.state;
        boolean syncing=s==State.CHECKING && HistoryTimeline.checking(r.detail);
        TextView t=text(syncing?"同步中":s.label,13,ink(s),true);
        t.setPadding(d(10),d(5),d(10),d(5));
        t.setBackground(color(s.issue()?ROSE:s==State.DONE?SOFT:s.live()?0xFFE8F3FF:PEACH,12));
        return t;
    }
    private void titleLine(LinearLayout p,Row r){
        LinearLayout line=box(true);
        long when=r.planned>0?r.planned:r.triggered;
        line.addView(text(day(when)+"  "+time(when).format(TIME),18,INK,true));
        gap(line,8);
        line.addView(text((selected.isEmpty()?"视频 · ":"")+(r.planned>0?"定时":"立即"),12,SUB,false),flex());
        line.addView(tag(r));add(p,line,0);
        TextView name=text(r.file+(r.goal.isEmpty()?"":"  ·  "+r.goal),15,INK,true);
        if(selected.isEmpty()){name.setMaxLines(2);name.setEllipsize(TextUtils.TruncateAt.END);}
        add(p,name,11);
        TextView device=text(r.device,13,SUB,false);
        device.setMaxLines(2);device.setEllipsize(TextUtils.TruncateAt.END);
        add(p,device,4);
    }
    private TextView elapsed(long start){
        TextView current=text("",13,GREEN,true);timers.put(current,start);return current;
    }
    private String lastLabel(State s){
        if(s==State.LIKELY || s==State.UNCONFIRMED)return "检测到超时";
        if(s==State.UNKNOWN)return "最后服务记录";
        if(s==State.SKIPPED)return "记录时间";
        if(s==State.INTERRUPTED)return "检测到中断";
        if(s==State.FAILED)return "启动失败";
        return "结束时间";
    }
    private void photoSummary(LinearLayout panel,Entry entry){
        PhotoLog.Record r=entry.photo;
        boolean detail=!selected.isEmpty();
        int fg=entry.live()?0xFF1E5787:entry.category==2?GREEN:r.warning?RED:AMBER;
        int bg=entry.live()?0xFFE8F3FF:entry.category==2?SOFT:r.warning?ROSE:PEACH;
        LinearLayout row=box(true);
        TextView type=text("图片",13,GREEN,true);
        type.setBackground(color(SOFT,8));type.setPadding(d(7),d(4),d(7),d(4));
        row.addView(type);gap(row,8);
        row.addView(text(day(r.began)+"  "+clock(r.start)+" – "+clock(r.end),16,INK,true),flex());
        TextView tag=text(entry.live()?"进行中":entry.category==2?"已完成":r.status,13,fg,true);
        tag.setPadding(d(9),d(5),d(9),d(5));tag.setBackground(color(bg,12));
        gap(row,5);row.addView(tag);add(panel,row,0);
        TextView name=text(r.name,15,INK,true);
        if(!detail){name.setMaxLines(2);name.setEllipsize(TextUtils.TruncateAt.END);}
        add(panel,name,11);
        add(panel,text(r.tvName,13,SUB,false),4);
        if(entry.live()){
            String state=r.events.isEmpty()?r.status:r.events.get(r.events.size()-1).text;
            add(panel,text(state,14,r.warning?RED:GREEN,false),8);
        }
        if(detail){
            gap(panel,12);line(panel);
            info(panel,"任务开始",time(r.began).format(FULL));
            if(r.ended>0)info(panel,"结束时间",time(r.ended).format(FULL));
            if(r.active)add(panel,elapsed(r.began),10);
        }
    }
    private void summary(Entry r){
        LinearLayout p=card(body,"");
        if(!choosing){
            clickable(p,PAPER,18,()->{backY=scroll.getScrollY();selected=r.id;refresh(true);});
            if(!r.live())p.setOnLongClickListener(v->{choose(r.id);return true;});
        }
        if(r.photo!=null)photoSummary(p,r);
        else{
            titleLine(p,r.video);
            gap(p,11);line(p);
            TextView result=text(HistoryTimeline.summary(r.video),14,ink(r.video.state),false);
            result.setMaxLines(3);result.setEllipsize(TextUtils.TruncateAt.END);add(p,result,10);
        }
        LinearLayout footer=box(true);
        if(r.live())footer.addView(elapsed(r.sortTime),flex());
        else if(r.photo!=null)footer.addView(text(r.photo.ended>0?"结束时间  "+time(r.photo.ended).format(CLOCK):
                "未记录结束时间",13,SUB,false),flex());
        else footer.addView(text(lastLabel(r.video.state)+"  "+time(r.video.seen).format(CLOCK),13,SUB,false),flex());
        if(!choosing)footer.addView(text("详情  ›",13,GREEN,true));
        else if(r.live())footer.addView(text("不可选",13,SUB,false));
        else{
            TextView mark=badge("",GREEN,SOFT,26);
            mark.setPadding(d(10),0,d(10),0);footer.addView(mark);
            Runnable update=()->{
                boolean on=marked.contains(r.id);
                p.setSelected(on);
                mark.setText(on?"✓ 已选":"○ 未选");
                mark.setTextColor(on?PAPER:SUB);
                mark.setBackground(color(on?GREEN:BG,13));
            };
            clickable(p,PAPER,18,()->{
                if(!marked.add(r.id))marked.remove(r.id);
                update.run();updateCount();
            });
            update.run();
        }
        add(p,footer,8);
    }
    private void info(LinearLayout p,String key,String value){
        LinearLayout row=box(true);
        row.addView(text(key,13,SUB,false),lp(d(92),WRAP));
        TextView data=text(value,14,INK,false);data.setGravity(Gravity.END);
        row.addView(data,flex());add(p,row,10);
    }
    private void details(Row r){
        LinearLayout head=card(body,"");
        titleLine(head,r);
        if(r.state.live())add(head,elapsed(r.triggered),10);
        gap(head,12);line(head);
        add(head,text(HistoryTimeline.summary(r),15,ink(r.state),true),11);
        if(r.state==State.UNKNOWN)hint(head,"最后服务记录来自手机，只说明那时服务仍在运行。");
        if(r.state==State.LIKELY || r.state==State.UNCONFIRMED)
            hint(head,"手机等待进度更新超时，已结束本次投放。用时包含等待时间，实际画面可能更早停止。");
        if(r.state==State.INTERRUPTED)hint(head,"此处记录手机检测到异常的时间，可能晚于电视画面实际停止的时间。");
        if(r.state==State.INTERRUPTED && r.detail.startsWith("电视长时间没有播放进度"))
            hint(head,"电视仍报告播放中，手机未确认正常结束。最后显示的遍数只说明已进入该遍，无法确认是否播完。");
        timeline(r);
        LinearLayout stamps=card(body,"执行时间");
        if(r.planned>0)info(stamps,"计划开始",time(r.planned).format(FULL));
        if(r.state!=State.SKIPPED){
            info(stamps,"任务触发",time(r.triggered).format(FULL));
            info(stamps,"开始播放",r.started==0?"尚未确认":time(r.started).format(FULL));
        }
        if(!r.state.live())info(stamps,lastLabel(r.state),time(r.seen).format(FULL));
        if(r.started>0 && r.ended>=r.started && r.state!=State.UNKNOWN)
            info(stamps,"开播后用时",duration(r.ended-r.started)+"（含暂停）");
        gap(stamps,5);
    }

    private static String eventTime(Row r,long at){
        ZonedDateTime t=time(at);
        String clock=t.format(CLOCK);
        return t.toLocalDate().equals(time(r.triggered).toLocalDate())?clock:t.format(DATE)+" "+clock;
    }

    private void timeline(Row r){
        LinearLayout events=card(body,"");
        LinearLayout heading=box(true);
        heading.addView(text("执行过程",17,INK,true),flex());
        if(r.started>0 && r.ended>=r.started && r.state!=State.UNKNOWN)
            heading.addView(text("开播后 "+duration(r.ended-r.started),13,SUB,false));
        add(events,heading,1);
        if(r.truncated)hint(events,"仅保留首条和最近的状态变化，中间部分记录已省略。");
        List<Step> steps=new ArrayList<>(),recovered=new ArrayList<>();
        int total=0;
        for(Step step:HistoryTimeline.steps(r)){
            if(step.kind==Kind.RECOVERED){
                recovered.add(step);
                total+=Math.max(1,step.count);
            }else steps.add(step);
        }
        gap(events,15);
        for(int i=0;i<steps.size();i++)milestone(events,r,steps.get(i),i==0,i+1==steps.size());
        if(total>0){
            line(events);
            String label="查询详情 · 已恢复 "+total+" 次"+(queriesOpen?"  ▴":"  ▾");
            add(events,button(label,GREEN,0,14,()->{queriesOpen=!queriesOpen;refresh(false);}),2);
            if(queriesOpen){
                hint(events,"以下时长为手机等待状态恢复的时间，不能据此判断画面是否卡顿。");
                for(Step step:recovered)queryGroup(events,r,step);
                gap(events,12);
            }
        }
        line(events);
        TextView toggle=button("",GREEN,0,14,this::toggleRaw);
        toggle.setText(rawOpen?"收起原始日志  ▴":"查看原始日志  ▾");
        add(events,toggle,2);
        if(rawOpen){
            for(Step step:recovered)if(step.count>step.recoveries.size()){
                hint(events,"重复查询过多，部分查询明细已省略。");
                break;
            }
            rawEvents(events,r);
        }
    }
    private void toggleRaw(){
        rawOpen=!rawOpen;
        refresh(false);
    }

    private void milestone(LinearLayout parent,Row r,Step step,boolean first,boolean last){
        LinearLayout item=box(true);item.setGravity(Gravity.TOP);
        int accent=step.kind==Kind.END?ink(r.state):step.kind==Kind.CHECK?0xFF246392:
                step.kind==Kind.NOTE?SUB:GREEN;
        TextView stamp=text(eventTime(r,step.at),13,SUB,false);
        stamp.setPadding(0,d(2),0,0);
        int column=Math.max(d(66),(int)Math.ceil(stamp.getPaint().measureText("00:00:00"))+d(2));
        item.addView(stamp,lp(column,WRAP));

        FrameLayout rail=new FrameLayout(this);
        int y=d(11);
        if(!first || !last){
            FrameLayout.LayoutParams path=new FrameLayout.LayoutParams(d(2),last?y:MATCH,Gravity.CENTER_HORIZONTAL);
            path.topMargin=first?y:0;rail.addView(block(LINE,0),path);
        }
        FrameLayout.LayoutParams dot=new FrameLayout.LayoutParams(d(10),d(10),Gravity.CENTER_HORIZONTAL);
        dot.topMargin=y-d(5);rail.addView(block(accent,5),dot);
        item.addView(rail,lp(d(20),MATCH));gap(item,7);
        LinearLayout copy=box(false);copy.setPadding(0,0,0,d(17));
        add(copy,text(step.title,15,last || step.kind==Kind.CHECK?accent:INK,true),0);
        if(!step.note.isEmpty())add(copy,text(step.note,13,SUB,false),4);
        item.addView(copy,flex());add(parent,item,0);
    }

    private static String queryTime(long ms){
        return ms<1000?"不足 1 秒":Math.round(ms/1000.0)+" 秒";
    }
    private void queryGroup(LinearLayout copy,Row r,Step step){
        if(step.count==0){
            querySpan(copy,r,step.at,step.replyAt);
            return;
        }
        String stats=step.part+" · 共 "+step.count+" 次 · 最长 "+queryTime(step.longest);
        add(copy,text(stats,14,GREEN,true),12);
        for(int i=0;i<step.recoveries.size();i++){
            if(i==1 && step.count>step.recoveries.size())
                hint(copy,"中间 "+(step.count-step.recoveries.size())+" 次已计入汇总，明细已省略。");
            long[] span=step.recoveries.get(i);
            querySpan(copy,r,span[0],span[1]);
        }
    }
    private void querySpan(LinearLayout copy,Row r,long from,long to){
        String range=eventTime(r,from)+" – "+eventTime(r,to);
        add(copy,text(range+" · "+queryTime(to-from),13,SUB,false),7);
    }

    private void rawEvents(LinearLayout events,Row r){
        line(events);
        JSONArray raw=r.rawEvents();
        for(int i=0;i<raw.length();i++){
            JSONArray pair=raw.optJSONArray(i);
            if(pair==null)continue;
            long at=pair.optLong(0);
            LinearLayout item=box(true);item.setGravity(Gravity.TOP);
            String label=eventTime(r,at);
            item.addView(text(label,13,SUB,false),lp(d(76),WRAP));
            boolean latest=i==raw.length()-1;
            LinearLayout copy=box(false);
            add(copy,text(pair.optString(1),14,latest?ink(r.state):INK,latest),0);
            JSONObject failures=pair.optJSONObject(2);
            if(failures!=null){
                List<String> notes=new ArrayList<>();
                for(Iterator<String> keys=failures.keys();keys.hasNext();){
                    String reason=keys.next();
                    int count=failures.optInt(reason);
                    notes.add(reason+(count>1?" × "+count:""));
                }
                if(!notes.isEmpty())add(copy,text("查询失败 · "+TextUtils.join("、",notes),13,SUB,false),4);
            }
            item.addView(copy,flex());
            add(events,item,12);
        }
        gap(events,6);
    }
}
