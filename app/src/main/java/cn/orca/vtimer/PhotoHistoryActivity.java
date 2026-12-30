package cn.orca.vtimer;

import android.app.AlertDialog;
import android.os.*;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import cn.orca.vtimer.PhotoLog.Record;
import cn.orca.vtimer.PhotoLog.Event;

/** A read-only view of picture sessions, apart from removing an archived log. */
public final class PhotoHistoryActivity extends Panel {
    private static final int PAGE=12, ROSE=0xFFFFEEEA;
    private static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("yyyy/MM/dd",Locale.CHINA),
        START=DateTimeFormatter.ofPattern("yyyy/MM/dd  HH:mm",Locale.CHINA),
        TIME=DateTimeFormatter.ofPattern("HH:mm:ss",Locale.CHINA);
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Runnable check=new Runnable(){
        @Override public void run(){
            if(version!=PhotoLog.version())refresh();
            main.postDelayed(this,1500);
        }
    };
    private long version;
    private String television="",selected="";
    private int limit=PAGE,backY;
    private TextView title;
    private LinearLayout actions,filters,body;
    private ScrollView scroll;

    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        if(saved!=null){
            television=saved.getString("tv","");
            selected=saved.getString("selected","");
            backY=saved.getInt("backY");
            limit=saved.getInt("limit",PAGE);
        }
        FrameLayout root=new FrameLayout(this);
        root.setBackgroundColor(BG);
        if(Build.VERSION.SDK_INT>=29)root.setForceDarkAllowed(false);
        if(Build.VERSION.SDK_INT>=35)root.setOnApplyWindowInsetsListener((v,ins)->{
            android.graphics.Insets b=ins.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            v.setPadding(b.left,b.top,b.right,b.bottom);
            return ins;
        });
        LinearLayout page=box(false);
        root.addView(page,new FrameLayout.LayoutParams(Math.min(d(600),getResources().getDisplayMetrics().widthPixels),
            MATCH,Gravity.CENTER_HORIZONTAL));
        LinearLayout bar=box(true);
        bar.setPadding(d(8),d(4),d(8),d(4));
        bar.addView(button("‹ 返回",GREEN,0,15,this::onBackPressed),lp(d(84),WRAP));
        title=text("展示日志",20,INK,true);
        title.setGravity(Gravity.CENTER);
        bar.addView(title,flex());
        actions=box(true);
        actions.setGravity(Gravity.CENTER);
        bar.addView(actions,lp(d(84),WRAP));
        add(page,bar,0);
        filters=box(false);
        filters.setPadding(d(15),0,d(15),0);
        add(page,filters,0);
        scroll=new ScrollView(this);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        body=box(false);
        body.setPadding(d(15),0,d(15),d(20));
        scroll.addView(body,new ScrollView.LayoutParams(MATCH,WRAP));
        page.addView(scroll,new LinearLayout.LayoutParams(MATCH,0,1));
        setContentView(root);
        if(saved!=null)scroll.post(()->scroll.scrollTo(0,saved.getInt("scroll")));
    }
    @Override protected void onSaveInstanceState(Bundle out){
        super.onSaveInstanceState(out);
        out.putString("tv",television);
        out.putString("selected",selected);
        out.putInt("limit",limit);
        out.putInt("backY",backY);
        out.putInt("scroll",scroll.getScrollY());
    }
    @Override protected void onResume(){
        super.onResume();
        refresh();
        main.postDelayed(check,1500);
    }
    @Override protected void onPause(){
        main.removeCallbacks(check);
        super.onPause();
    }
    @Override public void onBackPressed(){
        if(selected.isEmpty()){finish();return;}
        selected="";
        refresh();
        scroll.post(()->scroll.scrollTo(0,backY));
    }

    private void refresh(){
        version=PhotoLog.version();
        List<Record> records=PhotoLog.list(this);
        Map<String,String> screens=new LinkedHashMap<>();
        screens.put("","全部电视");
        actions.removeAllViews();
        filters.removeAllViews();
        body.removeAllViews();
        for(Record r:records){
            if(r.id.equals(selected)){
                title.setText("展示详情");
                if(r.active)automatic();
                else actions.addView(button("删除记录",RED,ROSE,14,()->confirmDelete(r)));
                summary(r,true);
                timeline(this,body,r);
                return;
            }
            screens.putIfAbsent(r.tvId.toLowerCase(Locale.ROOT),r.tvName);
        }
        selected="";
        title.setText("展示日志");
        automatic();
        if(!screens.containsKey(television))television="";
        if(screens.size()>2){
            LinearLayout picker=box(true);
            picker.setPadding(d(14),0,d(14),0);
            picker.setMinimumHeight(d(46));
            picker.addView(text(screens.get(television),15,GREEN,true),flex());
            picker.addView(text("  ▾",16,GREEN,true));
            clickable(picker,PAPER,14,()->filter(screens));
            add(filters,picker,2);
        }
        if(records.isEmpty()){
            LinearLayout empty=card(body,"暂无展示日志");
            hint(empty,"图片计划开始执行后，可在这里查看每台电视的展示情况。");
            return;
        }
        int hits=0;
        boolean live=false;
        for(Record r:records){
            if(!television.isEmpty() && !television.equalsIgnoreCase(r.tvId))continue;
            if(++hits>limit)continue;
            if(hits==1 || live!=r.active)add(body,text(r.active?"进行中":"历史记录",15,SUB,true),15);
            live=r.active;
            summary(r,false);
        }
        if(hits>limit)add(body,button("查看更多  ·  还有 "+(hits-limit)+" 条",GREEN,PAPER,14,
            ()->{limit+=PAGE;refresh();}),12);
    }
    private void automatic(){
        actions.addView(text("● 自动更新",12,GREEN,false));
    }
    private void filter(Map<String,String> screens){
        List<String> ids=new ArrayList<>(screens.keySet());
        new AlertDialog.Builder(this).setTitle("筛选电视")
            .setSingleChoiceItems(screens.values().toArray(new String[0]),ids.indexOf(television),(dialog,i)->{
                dialog.dismiss();
                television=ids.get(i);
                limit=PAGE;
                refresh();
                scroll.scrollTo(0,0);
            }).setNegativeButton("取消",null).show();
    }
    private static ZonedDateTime time(long ms){
        return Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault());
    }
    private void summary(Record r,boolean detail){
        LinearLayout panel=card(body,"");
        LinearLayout header=box(true);
        header.addView(text(time(r.began).format(START),16,INK,true),flex());
        TextView status=text(r.status,13,r.warning?RED:r.active?GREEN:SUB,true);
        status.setBackground(color(r.warning?ROSE:r.active?SOFT:BG,12));
        status.setPadding(d(10),d(5),d(10),d(5));
        header.addView(status);
        add(panel,header,0);
        add(panel,text(r.tvName,16,INK,true),10);
        TextView file=text(r.name,14,SUB,false);
        if(!detail){
            file.setSingleLine(true);
            file.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            clickable(panel,PAPER,18,()->{
                backY=scroll.getScrollY();
                selected=r.id;
                refresh();
                scroll.scrollTo(0,0);
            });
        }
        add(panel,file,5);
        LinearLayout foot=box(true);
        foot.addView(text("计划时段  "+clock(r.start)+" – "+clock(r.end),14,SUB,false),flex());
        if(!detail)foot.addView(text("详情  ›",14,GREEN,true));
        add(panel,foot,10);
    }
    static void timeline(Panel ui,LinearLayout body,Record r){
        LinearLayout panel=ui.card(body,"展示过程");
        boolean unknown=!r.active && r.ended==0;
        LocalDate day=time(r.began).toLocalDate();
        for(int i=0;i<r.events.size();i++){
            if(i==1 && r.truncated)ui.add(panel,ui.text("部分中间记录已省略",13,SUB,false),12);
            Event event=r.events.get(i);
            ZonedDateTime at=time(event.at);
            if(!at.toLocalDate().equals(day)){
                day=at.toLocalDate();
                ui.add(panel,ui.text(at.format(DATE),14,SUB,true),12);
            }
            boolean last=!unknown && i==r.events.size()-1;
            LinearLayout row=ui.box(true);
            row.setGravity(Gravity.TOP);
            TextView stamp=ui.text(at.format(TIME),13,SUB,false);
            stamp.setPadding(0,ui.d(2),0,0);
            row.addView(stamp);
            ui.gap(row,10);
            int accent=event.warning?RED:GREEN;
            LinearLayout.LayoutParams dot=ui.lp(ui.d(8),ui.d(8));
            dot.topMargin=ui.d(6);
            row.addView(ui.block(accent,4),dot);
            ui.gap(row,10);
            row.addView(ui.text(event.text,15,last||event.warning?accent:INK,last),ui.flex());
            ui.add(panel,row,13);
        }
        if(unknown)ui.add(panel,ui.text("手机未记录结束时间，无法确认最后的展示情况。",14,RED,false),13);
        ui.gap(panel,5);
    }
    private void confirmDelete(Record r){
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("删除这条展示日志？")
            .setMessage(time(r.began).format(START)+"\n"+r.tvName+"\n"+r.name+"\n\n删除后无法恢复。图片和投放计划不受影响。")
            .setNegativeButton("取消",null).setPositiveButton("删除",(d,which)->{
                boolean deleted=PhotoLog.delete(this,r.id);
                if(deleted)onBackPressed();
                Toast.makeText(this,deleted?"已删除展示日志":"未能删除这条日志",Toast.LENGTH_SHORT).show();
            }).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(RED);
    }
}
