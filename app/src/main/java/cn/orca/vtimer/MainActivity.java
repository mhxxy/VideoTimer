package cn.orca.vtimer;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.net.Uri;
import android.os.*;
import android.provider.*;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.lang.ref.WeakReference;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.*;

public final class MainActivity extends Panel {
    static final String SHOW_CASTS="cn.orca.vtimer.SHOW_CASTS";
    private static WeakReference<MainActivity> visible=new WeakReference<>(null);
    private static final int CHOOSE=10, NOTIFY=11, SCAN_TV=12, LIBRARY=13;
    private String lastAddress="";
    private boolean downloadPicker;
    private final Handler handler=new Handler(Looper.getMainLooper());
    private Plan draft;
    private int source;
    private ScrollView scroll;
    private LinearLayout content,base,footer;
    private View footerLine,appBar,videoBar;
    private TextView nowLabel, nowDetail, primary, plansButton;
    private final Map<Long,TextView> tvProgress=new HashMap<>();
    private final Map<Long,VolumePanel.Live> volumePanels=new HashMap<>();
    private boolean lastActive, notificationAsked, resumeArm;
    private long lastNext;
    private String currentApp="";
    private boolean starting, overview, videosOnly, advanced, first=true;
    private int page, lastPage=-1;
    private String banner="";
    private boolean error;
    private Batch importing;
    private TextView progress;
    private final static java.util.concurrent.ExecutorService files=java.util.concurrent.Executors.newSingleThreadExecutor();
    private boolean editing(){return !draft.id.isEmpty();}
    private boolean backToPlan(){return editing() && !overview;}
    private boolean enough(){return draft.external?!draft.packageName.isEmpty():!draft.items.isEmpty();}
    private boolean outputReady(){return !draft.cast() || !draft.tvId.isEmpty();}

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        draft=b==null?Plan.load(this):Plan.fromJson(b.getString("draft"));
        source=b!=null?b.getInt("source"):draft.external?2:
            !draft.items.isEmpty() && isWeb(draft.items.get(0).uri)?1:0;
        if(b==null && !Plan.store(this).contains("plan"))draft.tv=true;
        if(b==null)draft.id="";
        overview=b==null || b.getBoolean("overview");
        videosOnly=b==null?SHOW_CASTS.equals(getIntent().getAction()):b.getBoolean("videosOnly");
        if(b!=null){page=b.getInt("page");advanced=b.getBoolean("advanced");}
        advanced|=draft.endMinute>=0 || draft.minutes>0;
        importing=(Batch)getLastNonConfigurationInstance();
        if(b!=null)lastAddress=b.getString("lastAddress","");
        if(b!=null)downloadPicker=b.getBoolean("downloadPicker");
        if(b==null && importing==null && !PlaybackService.active())cleanup();
        notificationAsked=Plan.store(this).getBoolean("askedNotify",false);
        FrameLayout frame=new FrameLayout(this);
        frame.setBackgroundColor(BG);
        if(Build.VERSION.SDK_INT>=29)frame.setForceDarkAllowed(false);
        base=box(false);base.setBackgroundColor(BG);
        frame.addView(base,new FrameLayout.LayoutParams(Math.min(getResources().getDisplayMetrics().widthPixels,d(650)),MATCH,Gravity.CENTER_HORIZONTAL));
        if(Build.VERSION.SDK_INT>=35){
            frame.setOnApplyWindowInsetsListener((v,insets)->{
                android.graphics.Insets safe=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
                v.setPadding(safe.left,safe.top,safe.right,safe.bottom);return insets;
            });
        }
        LinearLayout top=box(true);top.setBackgroundColor(BG);top.setMinimumHeight(d(54));top.setPadding(d(18),d(4),d(12),d(4));
        ImageView logo=new ImageView(this);logo.setImageResource(R.drawable.ic_app);
        top.addView(logo,lp(d(33),d(33))); gap(top,10);
        top.addView(text("定时放映",21,INK,true),flex());
        plansButton=button("我的计划",GREEN,SOFT,14,this::togglePlans);
        top.addView(plansButton);
        top.addView(button("使用帮助",GREEN,BG,14,this::help));
        appBar=top;
        base.addView(appBar,lp(MATCH,WRAP));
        videoBar=videoListBar();
        videoBar.setVisibility(View.GONE);
        base.addView(videoBar,lp(MATCH,WRAP));
        scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(BG);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalFadingEdgeEnabled(false);
        scroll.setSmoothScrollingEnabled(false);
        scroll.setSaveEnabled(false);
        content=box(false);content.setBackgroundColor(BG);content.setPadding(d(15),d(4),d(15),d(18));
        scroll.addView(content,new ScrollView.LayoutParams(MATCH,WRAP));
        base.addView(scroll,new LinearLayout.LayoutParams(MATCH,0,1));
        line(base);
        footerLine=base.getChildAt(base.getChildCount()-1);
        footer=box(false);footer.setBackgroundColor(PAPER);footer.setPadding(d(16),d(10),d(16),d(12));
        base.addView(footer,lp(MATCH,WRAP));setContentView(frame);
    }
    @Override protected void onSaveInstanceState(Bundle b){
        b.putBoolean("downloadPicker",downloadPicker);
        super.onSaveInstanceState(b);b.putString("lastAddress",lastAddress);b.putString("draft",draft.toJson());b.putInt("source",source);
        b.putInt("page",page);b.putBoolean("overview",overview);b.putBoolean("advanced",advanced);
        b.putBoolean("videosOnly",videosOnly);
    }
    @Override protected void onResume(){
        super.onResume();visible=new WeakReference<>(this);
        if(first || resumeArm)try{Schedule.restore(this);}catch(RuntimeException ignored){toast("请检查闹钟权限");}
        if(first)PhotoSchedule.restore(this);
        if(first || lastActive!=PlaybackService.active() || lastNext!=Schedule.next(this) || draft.external || overview || page==1)render();
        first=false;
        if(importing!=null)importing.attach(this);
        handler.removeCallbacks(refresh);handler.post(refresh);
        if(resumeArm){resumeArm=false;if(Schedule.exact(this))requestStart();}
    }
    @Override protected void onPause(){
        if(importing!=null)importing.owner=null;
        if(visible.get()==this)visible.clear();handler.removeCallbacks(refresh);super.onPause();
    }
    @Override public Object onRetainNonConfigurationInstance(){return importing;}
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);
        if(SHOW_CASTS.equals(intent.getAction()) && importing==null){
            overview=true;videosOnly=true;render();scroll.scrollTo(0,0);
        }
    }
    @Override public void onBackPressed(){
        if(importing!=null){cancelImport();return;}
        if(!PlaybackService.active()){
            if(overview){
                if(videosOnly){videosOnly=false;render();}
                else super.onBackPressed();
                return;
            }
            if(page>0){go(page-1);return;}
            if(backToPlan()){resetDraft();overview=true;go(0);return;}
            overview=true;videosOnly=true;render();return;
        }
        super.onBackPressed();
    }
    @Override protected void onDestroy(){handler.removeCallbacksAndMessages(null);super.onDestroy();}
    private final Runnable refresh=new Runnable(){
        @Override public void run(){
            if(visible.get()!=MainActivity.this)return;
            List<TvCastService.Run> live=TvCastService.runs();
            if(lastActive!=PlaybackService.active() || lastNext!=Schedule.next(MainActivity.this)
                    || ((lastActive || (overview && importing==null)) &&
                      (live.size()!=tvProgress.size() || live.stream().anyMatch(r->!tvProgress.containsKey(r.token)))))render();
            for(TvCastService.Run r:live){
                TextView label=tvProgress.get(r.token);
                if(label!=null){
                    String shown=progressLabel(r);
                    if(!TextUtils.equals(label.getText(),shown))label.setText(shown);
                }
                VolumePanel.Live volume=volumePanels.get(r.token);
                if(volume!=null)volume.update();
            }
            if(PlaybackService.active()){
                String progressText=PlaybackService.progressText();
                if(!TextUtils.equals(progressText,nowLabel.getText()))nowLabel.setText(progressText);
                String s=PlaybackService.status();
                if(s.isEmpty())s=PlaybackService.title();
                if(!TextUtils.equals(s,nowDetail.getText()))nowDetail.setText(s);
            }
            handler.postDelayed(this,1000);
        }
    };
    static void openIfVisible(Plan plan){
        MainActivity a=visible.get();
        if(a==null || a.isFinishing() || a.isDestroyed())return;
        a.starting=false;
        a.render();
        a.openPlayback(plan);
    }
    private void openPlayback(Plan p){
        if(p.cast())return;
        Intent i=p.external?ExternalMedia.launch(this,p.packageName,p.url):new Intent(this,PlayerActivity.class);
        if(i==null){toast("请手动打开目标视频应用");return;}
        try{startActivity(i);}catch(RuntimeException e){toast("无法自动打开，请手动进入目标应用");}
    }
    private void keepScreen(boolean on){
        if(on)getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    private String dayTime(long time){
        ZonedDateTime z=Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault());
        LocalDate t=LocalDate.now();
        return (t.equals(z.toLocalDate())?"今天 ": t.plusDays(1).equals(z.toLocalDate())?"明天 ":z.format(DateTimeFormatter.ofPattern("M月d日 E ",Locale.CHINA)))+
            z.format(DateTimeFormatter.ofPattern("HH:mm",Locale.CHINA));
    }
    private static int sourceOf(Plan p){
        return p.external?2:!p.items.isEmpty() && isWeb(p.items.get(0).uri)?1:0;
    }
    private static String stopText(Plan p){
        if(p.unlimited())return "一直循环，手动停止";
        List<String> stops=new ArrayList<>();
        if(p.count>0)stops.add("播完 "+p.count+p.unit());
        else if(p.single() && !p.loop)stops.add("播完 1 遍");
        else if(!p.external && !p.loop)stops.add("列表播完");
        if(p.endMinute>=0)stops.add(clock(p.endMinute)+" 到时");
        if(p.minutes>0)stops.add(p.minutes+" 分钟后");
        return stops.isEmpty()?"请选择结束条件":(p.loop && p.count==0 && !p.external?"循环播放 · ":"")+TextUtils.join(" 或 ",stops)+"停止";
    }
    private String startText(Plan p){
        return p.startMinute<0?"立即开始":repeatName(p)+(p.mixedCounts()?"\n":" ")+slotText(p);
    }
    private static String countLabel(Plan p,int minute){
        int n=p.countAt(minute);
        return n==0?"循环":n+" 遍";
    }
    private static String mixedHeading(Plan p){
        String s=repeatName(p);
        if(p.endMinute>=0)s+="  ·  最晚 "+clock(p.endMinute)+" 结束";
        if(p.minutes>0)s+="  ·  每场最多 "+p.minutes+" 分钟";
        return s;
    }
    private String planText(Plan p){
        return p.mixedCounts()?mixedHeading(p)+"\n"+slotText(p):startText(p)+"  ·  "+stopText(p);
    }
    private static String slotText(Plan p){
        List<String> list=new ArrayList<>();
        for(int m:p.slots())list.add(clock(m)+(p.mixedCounts()?"\u00a0"+countLabel(p,m).replace(" ",""):""));
        return TextUtils.join(p.mixedCounts()?"　":"、",list);
    }
    private static String repeatName(Plan p){
        if(!p.daily)return p.additional.isEmpty()?"仅一次":"仅一天";
        if(p.days==127)return "每天";
        if(p.days==31)return "周一至周五";
        if(p.days==96)return "周六、周日";
        List<String> days=new ArrayList<>();
        for(int i=0;i<7;i++)if((p.days&(1<<i))!=0)days.add("周"+"一二三四五六日".charAt(i));
        return TextUtils.join("、",days);
    }
    private String destination(Plan p){
        return p.external?"手机上的视频应用":p.cast()?(p.tvName.isEmpty()?"待选电视":p.tvName):p.mirrors()?"手机屏幕镜像":"本机播放";
    }
    private String listName(Plan p){
        return p.external?appLabel(p):p.items.isEmpty()?"尚未选视频":p.single()?p.items.get(0).name:"播放列表 · "+p.items.size()+" 个视频";
    }
    private void go(int n){
        banner="";error=false;page=n;render();
    }
    private void advance(){
        if(importing!=null || starting || PlaybackService.active())return;
        if(page==0){
            if(!enough()){if(draft.external)apps();else if(source==0)library();else urlDialog(false);return;}
            go(1);
        }else if(page==1){
            if(!outputReady()){findTv(false);return;}
            if(draft.single() && draft.count>1)draft.loop=true;
            go(2);
        }else requestStart();
    }
    private void actions(String label,Runnable click,String back,Runnable previous){
        LinearLayout row=box(true);
        if(back!=null){
            TextView secondary=button(back,GREEN,SOFT,15,previous);
            secondary.setMinHeight(d(50));row.addView(secondary,lp(WRAP,WRAP));gap(row,10);
        }
        primary=button(label,PAPER,GREEN,16,click);primary.setMinHeight(d(50));row.addView(primary,flex());
        add(footer,row,0);
    }
    private void notice(String message,boolean problem){
        TextView t=text(message,14,problem?RED:GREEN,false);
        t.setPadding(d(14),d(11),d(14),d(11));t.setBackground(color(problem?0xFFFFEFEA:SOFT,12));add(content,t,10);
    }
    private void heading(String title,String note){
        add(content,text(title,23,INK,true),16);
        if(!note.isEmpty()){
            TextView label=text(note,14,SUB,false);label.setMaxLines(2);label.setEllipsize(TextUtils.TruncateAt.END);
            add(content,label,6);
        }
    }
    private void steps(){
        String[] labels={"选视频","选设备","设计划"};
        LinearLayout row=box(true);row.setBackground(color(PAPER,15));row.setPadding(d(8),d(3),d(8),d(3));
        for(int i=0;i<3;i++){
            int n=i;
            LinearLayout group=box(true);group.setGravity(Gravity.CENTER);
            group.setMinimumHeight(d(42));boolean current=n==page;
            TextView no=badge(i<page?"✓":""+(i+1),current?PAPER:n<page?GREEN:SUB,current?GREEN:n<page?SOFT:BG,23);
            group.addView(no);gap(group,5);
            group.addView(text(labels[i],13,current?GREEN:SUB,current));
            clickable(group,current?SOFT:PAPER,12,()->{
                if(n==page)return;
                if(n>0 && !enough()){toast("请先选好视频");return;}
                if(n>1 && !outputReady()){go(1);toast("请先选择要投放的电视");return;}
                if(n==2 && draft.single() && draft.count>1)draft.loop=true;
                go(n);
            });
            group.setSelected(current);
            row.addView(group,flex());
        }
        add(content,row,1);
    }
    private LinearLayout videoListBar(){
        LinearLayout bar=box(true);
        bar.setPadding(d(8),d(4),d(8),d(4));
        bar.addView(button("‹ 返回",GREEN,0,15,this::togglePlans),lp(d(80),WRAP));
        TextView title=text("视频投放",20,INK,true);
        title.setGravity(Gravity.CENTER);
        bar.addView(title,flex());
        TextView help=button("使用帮助",GREEN,0,14,this::help);
        help.setPadding(0,0,0,0);
        bar.addView(help,lp(d(80),WRAP));
        return bar;
    }
    private void render(){
        if(isDestroyed() || isFinishing())return;
        boolean wasActive=lastActive;
        lastActive=PlaybackService.active();lastNext=Schedule.next(this);
        boolean waiting=editing();
        if(wasActive && !lastActive && lastNext>0)overview=true;
        if(lastActive)starting=false;
        Plan local=Schedule.localPlan(this);
        keepScreen(!lastActive && local!=null && local.keepScreen);
        int screen=lastActive?6:importing!=null?5:overview?(videosOnly?7:4):page;
        if(lastPage!=screen){scroll.scrollTo(0,0);lastPage=screen;}
        content.removeAllViews();footer.removeAllViews();
        tvProgress.clear();volumePanels.clear();
        boolean home=screen==4;
        appBar.setVisibility(screen==7?View.GONE:View.VISIBLE);
        videoBar.setVisibility(screen==7?View.VISIBLE:View.GONE);
        footer.setVisibility(home?View.GONE:View.VISIBLE);
        footerLine.setVisibility(footer.getVisibility());
        plansButton.setVisibility(lastActive || importing!=null || (home && !editing() && page==0)?View.GONE:View.VISIBLE);
        plansButton.setText(!overview?"我的计划":"继续编辑");
        if(lastActive){summary(Plan.load(this));liveCards(TvCastService.runs());activePanel();return;}
        if(home || screen==7){plansPanel(local);return;}
        if(importing!=null){
            heading("正在导入视频","正在检查内容和读取权限，请稍候。");
            LinearLayout status=card(content,"");
            ProgressBar bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);bar.setIndeterminate(true);
            add(status,bar,8);progress=text(importing.label,15,INK,true);add(status,progress,10);
            hint(status,"遇到只允许临时读取的文件，会在应用内保存一份副本，方便定时播放。");
            actions("取消导入",this::cancelImport,null,null);return;
        }
        steps();
        if(page==0){
            heading("选择视频",draft.external?"选择手机上已安装的视频应用。":"同一个视频只需添加一次，播放遍数在第 3 步设置。");
            if(!banner.isEmpty())notice(banner,error);
            sourcePanel();
            if(waiting)hint(content,TvCastService.runningPlan(draft.id)?"本场按原设置播完。修改只对后续场次生效。":"正在修改预约。点「更新预约」之前，原计划继续有效。");
            else resultNote();
            String label=enough()?"下一步 · 选择设备":draft.external?"选择视频应用":source==0?"浏览手机视频":"添加视频直链";
            actions(label,this::advance,waiting?"返回预约":null,this::onBackPressed);
        }else if(page==1){
            heading("选择播放设备",listName(draft));
            destinationPanel();
            actions(outputReady()?"下一步 · 设置计划":"搜索电视",this::advance,"上一步",()->go(0));
        }else{
            heading("设置播放计划",destination(draft)+"  ·  "+listName(draft));
            schedulePanel();
            String label=draft.startMinute<0?(draft.external?"开始控制":draft.cast()?"开始投屏":"开始播放"):(waiting?"更新预约":"保存预约");
            TextView sum=text(planText(draft),13,GREEN,true);
            sum.setGravity(Gravity.CENTER);sum.setPadding(0,0,0,d(8));sum.setMaxLines(2);sum.setEllipsize(TextUtils.TruncateAt.END);add(footer,sum,0);
            actions(label,this::advance,"上一步",()->go(1));
        }
    }
    private void togglePlans(){
        if(importing!=null || starting)return;
        if(overview && videosOnly)videosOnly=false;
        else overview=!overview;
        render();
    }
    private void resetDraft(){
        draft=new Plan();draft.tv=true;source=page=0;
        currentApp=lastAddress=banner="";advanced=error=false;
    }
    private void compose(Plan saved,boolean copy){
        resetDraft();
        if(saved!=null){
            draft=Plan.fromJson(saved.toJson());
            source=sourceOf(draft);
            advanced=draft.endMinute>=0 || draft.minutes>0;
            if(copy){
                draft.id=draft.tvName=draft.tvLocation=draft.tvId="";
                draft.tv=true;draft.mirror=draft.keepScreen=false;
                page=1;
            }
        }
        overview=false;videosOnly=false;cleanup();render();
    }
    private void deviceAddress(LinearLayout parent,Plan p){
        deviceAddress(parent,p,SUB);
    }
    private void deviceAddress(LinearLayout parent,Plan p,int tint){
        if(!p.cast())return;
        String ip=Uri.parse(p.tvLocation).getHost();
        if(!TextUtils.isEmpty(ip) && !p.tvName.contains(ip))add(parent,text("保存时的 IP  "+ip,13,tint,false),0);
    }
    // Keep the device on its own line. Never rewrite the service status used
    // by the notification, the phone player or the execution log.
    private String progressLabel(TvCastService.Run r){
        String value=r.progress;
        if(lastActive || !value.contains("「"))return value;
        String tv="「"+r.plan.tvName+"」";
        if(value.equals("正在连接"+tv))return "正在连接电视";
        if(value.startsWith("正在投放第 ") && value.endsWith("到"+tv))
            return value.substring(0,value.length()-tv.length()-1);
        if(value.startsWith("正在"+tv)){
            String status=value.substring(2+tv.length());
            if(r.plan.single() && r.plan.count>1 && status.endsWith(" 遍") && !status.contains(" / "))
                status=status.replaceFirst("播放第 ([0-9]+) 遍$","播放第 $1 / "+r.plan.count+" 遍");
            return status;
        }
        return value;
    }
    private LinearLayout castHeader(TvCastService.Run r,TextView progress){
        LinearLayout outer=card(content,"");
        outer.setPadding(0,0,0,0);
        LinearLayout header=box(false);header.setPadding(d(17),d(15),d(17),d(16));
        android.graphics.drawable.GradientDrawable shape=color(DARK,0);
        float radius=d(18);
        shape.setCornerRadii(new float[]{radius,radius,radius,radius,0,0,0,0});
        header.setBackground(shape);
        LinearLayout row=box(true);
        row.addView(block(MINT,4),lp(d(8),d(8)));gap(row,7);
        row.addView(text("正在投放",15,MINT,true));gap(row,12);
        progress.setTextColor(PAPER);
        progress.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        row.addView(progress,flex());add(header,row,0);
        TextView video=text(listName(r.plan),22,PAPER,true);
        video.setMaxLines(2);video.setEllipsize(TextUtils.TruncateAt.END);
        add(header,video,12);
        add(header,text(destination(r.plan),15,0xFFC9E8DE,false),5);
        deviceAddress(header,r.plan,0xFFC9E8DE);
        if(!r.plan.single() || r.plan.minutes>0 || r.plan.endMinute>=0 || r.plan.unlimited())
            add(header,text(stopText(r.plan),14,MINT,false),6);
        add(outer,header,0);
        LinearLayout controls=box(false);controls.setPadding(d(12),d(12),d(12),d(12));
        add(outer,controls,0);
        return controls;
    }
    private void liveCards(List<TvCastService.Run> live){
        for(TvCastService.Run r:live){
            LinearLayout panel,buttons=null;
            TextView status=text(progressLabel(r),15,GREEN,true);
            tvProgress.put(r.token,status);
            if(lastActive){
                panel=card(content,"正在投放  ·  "+destination(r.plan));
                deviceAddress(panel,r.plan);
                add(panel,text(listName(r.plan)+"  ·  "+stopText(r.plan),14,SUB,false),2);
                add(panel,status,10);
            }else{
                panel=castHeader(r,status);
                buttons=box(true);add(panel,buttons,0);
            }
            volumePanels.put(r.token,new VolumePanel.Live(this,panel,r,buttons));
            if(!r.stopping && !r.plan.id.isEmpty() && !r.plan.daily && Schedule.next(this,r.plan.id)==0 && !PlaybackService.active()){
                add(panel,button("预约下一场",GREEN,SOFT,15,()->{
                    Plan next=Plan.fromJson(r.plan.toJson());
                    next.additional.clear();
                    next.startMinute=Instant.ofEpochMilli(r.start).atZone(ZoneId.systemDefault()).toLocalTime().toSecondOfDay()/60;
                    compose(next,false);
                    go(2);
                }),8);
            }
            TextView stop=button("结束本次投放",RED,buttons==null?BG:0xFFFFF1EE,15,()->{TvCastService.stop(r.token);render();});
            stop.setContentDescription("结束投放 "+destination(r.plan));
            stop.setEnabled(!r.stopping);
            if(buttons==null)add(panel,stop,10);
            else{gap(buttons,10);buttons.addView(stop,flex());}
        }
    }
    private void openPictures(){
        startActivity(new Intent(this,PhotoListActivity.class));
    }
    private void entry(LinearLayout holder,int icon,String label,String detail,Runnable action){
        LinearLayout entry=box(true);
        entry.setPadding(d(12),d(8),d(14),d(8));
        ImageView symbol=new ImageView(this);
        symbol.setImageResource(icon);
        symbol.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        entry.addView(symbol,lp(d(38),d(38)));gap(entry,11);
        entry.addView(text(label,17,INK,true),flex());
        entry.addView(text(detail,14,SUB,false));gap(entry,9);
        entry.addView(text("›",23,SUB,false));
        clickable(entry,PAPER,14,action);add(holder,entry,0);
    }
    private void homeEntries(){
        LinearLayout entries=card(content,"");
        entries.setPadding(d(3),d(3),d(3),d(3));
        entry(entries,R.drawable.ic_photo_entry,"图片投放","按时段展示",this::openPictures);
        LinearLayout.LayoutParams divider=lp(MATCH,Math.max(1,d(.7f)));
        divider.leftMargin=d(61);divider.rightMargin=d(14);
        entries.addView(block(LINE,0),divider);
        entry(entries,R.drawable.ic_video_entry,"视频投放","立即或定时",()->{videosOnly=true;render();});
    }
    private LinearLayout planHeader(boolean picture,String title){
        LinearLayout row=box(true);
        TextView type=text(picture?"图片":"视频",13,picture?GREEN:0xFF245B9E,true);
        type.setBackground(color(picture?SOFT:0xFFE8F3FF,8));
        type.setPadding(d(8),d(5),d(8),d(5));
        row.addView(type);gap(row,9);
        row.addView(text(title,16,INK,true),flex());
        return row;
    }
    private void pictureSummary(PhotoPlan p){
        LinearLayout panel=card(content,"");
        panel.setPadding(d(16),d(5),d(16),d(12));
        LinearLayout row=planHeader(true,p.dayLabel());
        TextView remove=button("删除",RED,0,14,()->deletePicturePlan(p));
        remove.setContentDescription("删除图片计划 "+p.tvName+" "+p.name);
        row.addView(remove);
        add(panel,row,0);
        TextView window=text(clock(p.start)+"  –  "+clock(p.end),18,GREEN,true);
        window.setGravity(Gravity.CENTER);
        window.setBackground(color(SOFT,12));window.setPadding(0,d(8),0,d(8));
        add(panel,window,6);
        TextView tv=text(p.tvName,15,INK,true);
        tv.setMaxLines(2);tv.setEllipsize(TextUtils.TruncateAt.END);add(panel,tv,10);
        LinearLayout file=box(true);
        TextView name=text(p.name,14,SUB,false);
        name.setSingleLine();name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        file.addView(name,flex());gap(file,8);file.addView(text("›",20,SUB,false));
        add(panel,file,4);
        clickable(panel,PAPER,18,this::openPictures);
    }
    private void deletePicturePlan(PhotoPlan p){
        String ip=Uri.parse(p.tvLocation).getHost();
        String tv=ip==null || p.tvName.contains(ip)?p.tvName:p.tvName+"  ·  "+ip;
        new AlertDialog.Builder(this).setTitle("删除图片计划？")
            .setMessage(tv+"\n"+p.name+"\n"+p.dayLabel()+"  "+clock(p.start)+" – "+clock(p.end)+
                "\n\n将停止这台电视的本次投图并删除此计划。手机原图、执行记录和其他计划均保留。")
            .setNegativeButton("取消",null).setPositiveButton("删除",(dialog,which)->{
                try{
                    synchronized(PhotoSchedule.class){
                        PhotoPlan current=PhotoSchedule.get(this,p.id);
                        if(current==null || !current.revision.equals(p.revision))
                            throw new java.io.IOException("图片计划已变更，请重新核对");
                        PhotoSchedule.delete(this,p.id);
                    }
                }catch(java.io.IOException e){toast(e.getMessage());}
                render();
            }).show();
    }
    private void plansPanel(Plan local){
        List<Plan> plans=Schedule.list(this);
        List<TvCastService.Run> live=TvCastService.runs();
        boolean hasTv=!live.isEmpty() || plans.stream().anyMatch(Plan::cast);
        List<PhotoPlan> photos=videosOnly?Collections.emptyList():PhotoSchedule.list(this);
        if(!videosOnly){
            homeEntries();
            LinearLayout heading=box(true);
            heading.addView(text("已预约的计划",19,INK,true),flex());
            heading.addView(button("执行记录",GREEN,PAPER,15,
                ()->startActivity(new Intent(this,HistoryActivity.class))));
            add(content,heading,12);
        }
        if(videosOnly && (enough() || !draft.tvId.isEmpty() || page!=0 || editing())){
            add(content,button(editing() || page!=0?"继续编辑":"沿用上次选择",GREEN,SOFT,15,this::toggleEditor),10);
        }
        if(!plans.isEmpty() && !Schedule.exact(this)){
            notice("请允许闹钟权限，预约才能准时运行。",true);
            add(content,button("开启闹钟权限",GREEN,PAPER,15,()->openSettings(Schedule.exactSettings(this))),8);
        }
        liveCards(live);
        boolean warning=hasTv && (restricted() || !notificationsEnabled());
        if(warning)backgroundOption(content);
        if(plans.isEmpty() && live.isEmpty() && photos.stream().noneMatch(p->p.enabled)){
            LinearLayout empty=card(content,"");
            TextView note=text(videosOnly?"还没有视频计划":"还没有已预约的计划",16,SUB,false);
            note.setGravity(Gravity.CENTER);note.setPadding(0,d(16),0,d(16));add(empty,note,0);
        }
        for(Plan p:plans){
            LinearLayout card=card(content,"");
            card.setOnLongClickListener(v->{deletePlan(p);return true;});
            LinearLayout top=videosOnly?box(true):planHeader(false,p.mixedCounts()?mixedHeading(p):repeatName(p));
            if(videosOnly)top.addView(p.mixedCounts()?text(mixedHeading(p),17,INK,true):text(slotText(p),24,GREEN,true),flex());
            else card.setPadding(d(16),d(5),d(16),d(12));
            TextView remove=button("删除",RED,0,14,()->deletePlan(p));
            remove.setContentDescription("删除计划 "+destination(p)+" "+slotText(p));
            top.addView(remove);
            add(card,top,0);
            if(p.mixedCounts())slotBadges(card,p);
            else if(videosOnly)add(card,text(repeatName(p)+"  ·  "+stopText(p),15,INK,false),1);
            else{
                add(card,text(slotText(p),20,GREEN,true),3);
                add(card,text(stopText(p),14,SUB,false),5);
            }
            if(videosOnly){gap(card,13);line(card);gap(card,13);}
            else gap(card,10);
            LinearLayout media=box(true);
            if(videosOnly){media.addView(new Symbol(p.cast()?1:2),lp(d(40),d(40)));gap(media,10);}
            LinearLayout details=box(false);
            add(details,text(destination(p),15,INK,true),0);
            deviceAddress(details,p);
            TextView video=text(listName(p),videosOnly?15:14,SUB,false);
            video.setMaxLines(2);video.setEllipsize(TextUtils.TruncateAt.END);
            add(details,video,4);media.addView(details,flex());add(card,media,0);
            if(p.cast() && p.volume>=0)add(card,text(VolumePanel.summary(p),14,SUB,false),9);
            LinearLayout next=box(true);
            next.addView(text("下次播放",15,SUB,false));
            TextView at=text(dayTime(Schedule.next(this,p.id)),15,GREEN,true);
            at.setGravity(Gravity.END);next.addView(at,flex());add(card,next,videosOnly?13:9);
            if(TvCastService.runningPlan(p.id))add(card,text("修改下次生效，重叠时段跳过",14,SUB,false),8);
            LinearLayout buttons=box(true);
            buttons.addView(button("修改计划",GREEN,SOFT,14,()->compose(p,false)),flex());
            if(!p.external){
                gap(buttons,8);
                buttons.addView(button("复制到其他电视",GREEN,BG,14,()->compose(p,true)),flex());
            }
            add(card,buttons,videosOnly?13:10);
            if(local!=null && p.id.equals(local.id))add(card,button("亮屏等候",GREEN,BG,14,
                ()->startActivity(new Intent(this,PlayerActivity.class).putExtra("wait",true))),8);
        }
        for(PhotoPlan p:photos)if(p.enabled)pictureSummary(p);
        if(hasTv && !warning)backgroundOption(content);
        resultNote();
        if(videosOnly)actions("＋ 新建视频计划",()->compose(null,false),null,null);
    }
    private void toggleEditor(){
        videosOnly=false;overview=false;render();
    }
    private void deletePlan(Plan p){
        new AlertDialog.Builder(this).setTitle("删除这条计划？")
            .setMessage(destination(p)+"\n"+listName(p)+"\n"+startText(p)+"\n\n只取消这条计划之后的预约。正在播放的场次、手机原文件和其他计划不受影响。")
            .setNegativeButton("返回",null).setPositiveButton("删除",(d,w)->{
                Schedule.cancel(this,p.id);
                if(p.id.equals(draft.id))resetDraft();
                cleanup();render();
            }).show();
    }
    private void slotBadges(LinearLayout card,Plan p){
        int[] times=p.slots();
        int columns=Math.min(3,times.length);
        for(int base=0;base<times.length;base+=columns){
            LinearLayout row=box(true);
            for(int col=0;col<columns;col++){
                if(col>0)gap(row,6);
                if(base+col>=times.length){row.addView(new Space(this),flex());continue;}
                int m=times[base+col];
                LinearLayout cell=box(false);
                cell.setBackground(color(SOFT,12));cell.setPadding(d(2),d(8),d(2),d(8));
                TextView t=text(clock(m),17,GREEN,true),n=text(countLabel(p,m),14,INK,false);
                t.setGravity(Gravity.CENTER);n.setGravity(Gravity.CENTER);
                add(cell,t,0);add(cell,n,3);row.addView(cell,flex());
            }
            add(card,row,6);
        }
    }
    private void resultNote(){
        String result=Plan.store(this).getString("result","");
        if(!result.isEmpty())hint(content,"上次结果  ·  "+result);
        if(!overview && !result.isEmpty())historyLink();
    }
    private void historyLink(){
        LinearLayout link=box(true);
        link.setPadding(d(15),d(10),d(15),d(10));link.setMinimumHeight(d(52));
        link.addView(text("执行记录",16,GREEN,true),flex());
        link.addView(text("实时状态与历史结果  ›",13,SUB,false));
        clickable(link,PAPER,15,()->startActivity(new Intent(this,HistoryActivity.class)));
        add(content,link,10);
    }
    private void summary(Plan saved){
        LinearLayout hero=box(true);hero.setBackground(color(DARK,20));
        hero.setPadding(d(18),d(18),d(14),d(18));
        LinearLayout info=box(false);
        info.addView(text(lastActive?"正在放映":"已预约  ·  "+repeatName(saved),14,MINT,true));
        nowLabel=text(lastActive?PlaybackService.progressText():dayTime(lastNext),22,PAPER,true);
        add(info,nowLabel,9);
        nowDetail=text(lastActive?PlaybackService.status():stopText(saved),14,0xFFCEEBE2,false);
        add(info,nowDetail,6);hero.addView(info,flex());gap(hero,8);hero.addView(new Dial(),lp(d(64),d(64)));
        add(content,hero,4);
    }
    private void activePanel(){
        historyLink();
        Plan saved=Plan.load(this);
        LinearLayout p=card(content,saved.cast()?"电视投放  ·  "+saved.tvName:saved.external?"外部应用控制":"正在放映");
        hint(p,PlaybackService.title());
        if(saved.cast())hint(p,"播放由电视接管。请保持手机和电视在同一网络，投放结束后电视保持开机。");
        else add(p,button(saved.external?"打开目标应用":"返回播放画面",GREEN,SOFT,16,()->openPlayback(saved)),6);
        if(saved.external && saved.count>0){
            add(p,button("手动计 1 条",INK,BG,15,PlaybackService::manualCount),9);
            hint(p,"如果应用没有上报换集，播完一条时点此补计。达到设定条数会请求暂停。");
        }
        if(!saved.external && !saved.cast()){
            add(p,button("播放 / 暂停",INK,BG,15,PlaybackService::toggle),9);
            add(p,button("下一条",INK,BG,15,PlaybackService::next),9);
        }
        gap(p,6);
        if(lastNext>0)hint(p,"下次预约  "+dayTime(lastNext)+"。结束本次放映不会取消之后的预约。");
        add(footer,button("结束本次放映",PAPER,RED,17,()->{PlaybackService.stopPlayback();render();}),0);
    }
    private int nowMinute(){LocalTime t=LocalTime.now();return t.getHour()*60+t.getMinute();}
    private boolean crossDay(){return draft.endMinute<=(draft.startMinute<0?nowMinute():draft.startMinute);}

    private void sourcePanel(){
        LinearLayout p=card(content,"");
        tabs(p,new String[]{"本地视频","网络直链","其他应用"},source,n->{
            if(n==source)return;
            source=n;draft.external=n==2;banner="";render();
        });
        if(draft.external){
            option(p,"视频应用",appLabel(),!draft.packageName.isEmpty(),this::apps);line(p);
            option(p,"分享链接",draft.url.isEmpty()?"可选":"已填写 · 修改",!draft.url.isEmpty(),()->urlDialog(true));
            hint(p,"只能控制手机里的应用，不能自动投到电视。电视投放请选择本地文件或视频直链。");
            return;
        }
        boolean empty=draft.items.isEmpty();
        if(source==0){
            if(empty){
                LinearLayout pick=box(false);pick.setGravity(Gravity.CENTER_HORIZONTAL);pick.setPadding(d(8),d(18),d(8),d(14));
                pick.addView(new Symbol(0),lp(d(58),d(58)));
                TextView title=text("手机视频",17,GREEN,true);title.setGravity(Gravity.CENTER);
                add(pick,title,11);
                TextView sub=text("按时间查看视频和大小 · 隐藏安装包",13,SUB,false);sub.setGravity(Gravity.CENTER);
                add(pick,sub,6);clickable(pick,BG,14,this::library);add(p,pick,8);
            }else add(p,button("＋  添加手机视频",GREEN,SOFT,15,this::library),5);
            LinearLayout more=box(true);
            more.addView(button("下载文件",GREEN,SOFT,14,()->library(true)),new LinearLayout.LayoutParams(0,WRAP,1.15f));
            more.addView(block(LINE,1),lp(d(1),d(18)));
            more.addView(button("批量选择",GREEN,PAPER,14,()->picker(true,false)),flex());
            more.addView(block(LINE,1),lp(d(1),d(18)));
            more.addView(button("更多方式",GREEN,PAPER,14,this::otherPicker),flex());
            for(int i=0;i<more.getChildCount();i+=2)more.getChildAt(i).setPadding(0,d(8),0,d(8));
            add(p,more,4);
            add(p,button("系统文件选择器",SUB,BG,14,this::choose),5);
            add(p,button("删除已下载的安装包",SUB,BG,14,this::downloadsHelp),0);
        }else{
            add(p,button("＋  添加视频直链",GREEN,SOFT,15,()->urlDialog(false)),6);
            hint(p,"支持可以直接播放的 MP4 等视频网址。普通网页和应用分享页无法直接投放。");
        }
        if(!empty){
            line(p);
                LinearLayout header=box(true);
                header.addView(text("播放列表  ·  "+draft.items.size()+" 条",13,SUB,true),flex());
                header.addView(button("清空",SUB,0,13,()->new AlertDialog.Builder(this).setTitle("清空播放列表？")
                    .setMessage("仅从列表移除，不删除手机上的视频。").setNegativeButton("取消",null)
                    .setPositiveButton("清空",(di,w)->{draft.items.clear();changedList();render();}).show()));
                p.addView(header,lp(MATCH,WRAP));
                for(int i=0;i<draft.items.size();i++){
                    int n=i;Plan.Item item=draft.items.get(i);
                    LinearLayout r=box(true);r.setMinimumHeight(d(53));
                    TextView no=text(String.format(Locale.ROOT,"%02d",i+1),13,GREEN,true);
                    r.addView(no);gap(r,10);
                    LinearLayout desc=box(false);TextView name=text(item.name,14,INK,true);
                    name.setSingleLine();name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    desc.addView(name);
                    String kind=isWeb(item.uri)?"网络直链":VideoImport.isCopy(item.uri)?"应用内副本":"本地视频";
                    TextView meta=text(kind,12,SUB,false);add(desc,meta,4);
                    if(!isWeb(item.uri))VideoLibrary.showSize(meta,item.uri,kind);
                    r.addView(desc,flex());
                    if(draft.items.size()>1)r.addView(button("排序",GREEN,0,13,()->itemMenu(n)));
                    TextView remove=button("移除",RED,0,13,()->removeItem(item));
                    remove.setContentDescription("移除 "+item.name);
                    r.addView(remove);
                    clickable(r,0,9,()->itemMenu(n));p.addView(r,lp(MATCH,WRAP));line(p);
                }
        }
    }

    private void device(LinearLayout p,int icon,String label,String sub,boolean selected,Runnable onClick){
        LinearLayout row=box(true);
        row.setPadding(d(11),d(12),d(11),d(12));
        row.addView(new Symbol(icon),lp(d(42),d(42)));gap(row,11);
        LinearLayout desc=box(false);desc.addView(text(label,16,selected?GREEN:INK,true));
        add(desc,text(sub,13,SUB,false),4);row.addView(desc,flex());gap(row,6);
        TextView dot=badge(selected?"✓":"",PAPER,selected?GREEN:LINE,22);
        row.addView(dot);row.setSelected(selected);
        clickable(row,selected?SOFT:PAPER,14,onClick);add(p,row,5);
    }
    private void destinationPanel(){
        if(draft.external){
            LinearLayout p=card(content,"手机应用控制");
            device(p,2,appLabel(),"在这台手机上播放",true,this::apps);
            boolean authorized=ExternalMedia.granted(this);
            option(p,"媒体控制权限",authorized?"已允许":"去开启",authorized,this::accessHelp);
            hint(p,"只有控制其他应用时才需要通知使用权。自动暂停和计数取决于对方提供的媒体信息。");return;
        }
        LinearLayout p=card(content,"");
        device(p,1,"投到电视","到点自动连接 · 只投视频（DLNA）",draft.tv,()->{
            if(!draft.tv){draft.tv=true;draft.mirror=false;draft.keepScreen=false;render();}
        });
        device(p,2,"手机屏幕镜像","手动连电视 · 手机定时播放",draft.mirrors(),()->{
            if(!draft.mirrors()){draft.tv=false;draft.mirror=true;draft.keepScreen=true;render();}
        });
        device(p,2,"本机播放","只用手机播放",!draft.tv && !draft.mirrors(),()->{
            if(draft.tv || draft.mirror){draft.tv=false;draft.mirror=false;draft.keepScreen=false;render();}
        });
        if(draft.mirrors()){
            LinearLayout link=card(content,"先让电视显示手机画面");
            hint(link,"在手机系统投屏中选择 TCL 电视。看到手机画面后回到这里，点「下一步」设置时间和遍数。");
            add(link,button("打开小米系统投屏",PAPER,GREEN,15,this::systemCast),10);
            hint(link,"保持亮屏，在本应用等候。播完自动停视频，投屏连接需要手动断开。");
        }
        if(!draft.tv)return;
        boolean picked=!draft.tvId.isEmpty();
        LinearLayout pickedCard=card(content,picked?"已选电视":"连接 TCL 电视");
        if(picked){
            option(pickedCard,"更换设备",draft.tvName,true,()->findTv(false));
            add(pickedCard,button("检查连接",GREEN,SOFT,14,()->findTv(true)),5);
            backgroundOption(pickedCard);
            hint(pickedCard,"只连接这台电视。连接失败不会转到手机播放。");
        }else{
            hint(pickedCard,"在电视打开「多屏互动 → 远程设置」，扫描绑定二维码或输入旁边的设备 IP。");
        }
        add(pickedCard,button("扫描电视二维码",PAPER,GREEN,16,this::scanTv),7);
        add(pickedCard,button("手动输入设备 IP",GREEN,SOFT,15,()->enterTv(lastAddress,false)),8);
        hint(pickedCard,"扫码只在手机上提取地址，再检测电视是否能接收投屏。不会绑定厂商账号。");
    }
    private void systemCast(){
        new AlertDialog.Builder(this).setTitle("通过手机系统镜像")
            .setMessage("手机画面和通知可能出现在电视上。请选择自己的电视，确认连接后回到本应用。\n\n若设置页找不到电视，请下拉小米控制中心，点「投屏」。")
            .setNegativeButton("返回",null).setPositiveButton("打开系统投屏",(di,n)->{
                try{startActivity(new Intent(Settings.ACTION_CAST_SETTINGS));}
                catch(RuntimeException e){toast("请下拉手机控制中心，点「投屏」手动连接");}
            }).show();
    }
    private void setTimes(int count){
        draft.setRepeatCount(count);
    }
    private void forever(){
        draft.setRepeatCount(0);draft.minutes=0;draft.endMinute=-1;
        draft.separatePlays=false;advanced=false;render();
    }
    private void preset(){
        draft.replaceSlots(new TreeSet<>(Arrays.asList(520,750)),-1,-1);
        draft.daily=true;draft.days=31;draft.separatePlays=false;setTimes(2);
        draft.endMinute=-1;draft.minutes=0;advanced=false;render();
    }
    private void editSlot(int old){
        int ref=nowMinute();
        int initial=old>=0?old:(draft.slots()[draft.slots().length-1]+60)%1440;
        new TimeEntry(this,true,ref,value->{
            TreeSet<Integer> times=new TreeSet<>(draft.additional);
            times.add(draft.startMinute);
            times.remove(old);
            if(!times.add(value)){toast("已设置 "+clock(value)+"，原时段保留");return;}
            draft.replaceSlots(times,old,value);render();
        }).withSchedule().show(initial);
    }
    private void editSlotCount(int minute){
        int n=draft.countAt(minute);
        String loop=draft.minutes>0 || draft.endMinute>=0?"循环至结束条件满足":"一直循环";
        String[] choices={"1 遍","2 遍",n>2?"自定义（"+n+" 遍）":"自定义",loop};
        new AlertDialog.Builder(this).setTitle(clock(minute)+" 播放遍数")
                .setSingleChoiceItems(choices,n==0?3:n>2?2:n-1,(dialog,which)->{
                    dialog.dismiss();
                    if(which==2){quantity(true,minute);return;}
                    draft.adjustCount(minute,which==3?0:which+1);
                    render();
                }).setNegativeButton("取消",null).show();
    }
    private void slotControls(LinearLayout p){
        if(draft.additional.isEmpty()){
            option(p,"开始时间",clock(draft.startMinute),true,()->editSlot(draft.startMinute));
        }else{
            if(draft.single()){
                LinearLayout labels=box(true);
                for(String label:new String[]{"开始时间","播放遍数"}){
                    TextView t=text(label,14,SUB,false);t.setGravity(Gravity.CENTER);
                    labels.addView(t,flex());gap(labels,6);
                }
                gap(labels,52);add(p,labels,12);
            }
            int i=0;
            for(int m:draft.slots()){
                LinearLayout row=box(true);
                if(!draft.single())row.addView(text("时段 "+(++i),14,SUB,false),flex());
                row.addView(button(clock(m)+"  ›",GREEN,SOFT,17,()->editSlot(m)),flex());
                if(draft.single()){
                    gap(row,6);
                    String value=countLabel(draft,m);
                    TextView number=button(value+"  ▾",GREEN,SOFT,16,()->editSlotCount(m));
                    number.setContentDescription(clock(m)+" 播放遍数 "+value);
                    number.setPadding(d(2),d(7),d(2),d(7));
                    row.addView(number,flex());
                }
                gap(row,5);
                TextView remove=button("移除",RED,0,14,()->{
                    TreeSet<Integer> times=new TreeSet<>(draft.additional);
                    times.add(draft.startMinute);times.remove(m);
                    draft.replaceSlots(times,-1,-1);
                    render();
                });
                remove.setContentDescription("移除时段 "+clock(m));
                if(draft.single()){
                    remove.setPadding(0,d(8),0,d(8));row.addView(remove,lp(d(52),WRAP));
                }else row.addView(remove);
                add(p,row,6);
            }
        }
        add(p,button("＋ 添加时间",GREEN,BG,14,()->editSlot(-1)),6);
        add(p,text("重复日期",15,INK,true),14);
        int choice=!draft.daily?0:draft.days==127?1:draft.days==31?2:draft.days==96?3:-1;
        tabs(p,new String[]{"不重复","每天","工作日","周末"},choice,n->{
            draft.daily=n!=0;draft.days=n==2?31:n==3?96:127;render();
        });
        LinearLayout week=box(true);
        for(int i=0;i<7;i++){
            int bit=1<<i;boolean on=draft.daily && (draft.days&bit)!=0;
            String name="一二三四五六日".substring(i,i+1);
            TextView day=button(name,on?PAPER:GREEN,on?GREEN:BG,14,()->{
                draft.days=(draft.daily?draft.days:0)^bit;
                draft.daily=draft.days!=0;
                if(!draft.daily)draft.days=127;
                render();
            });
            day.setPadding(0,0,0,0);day.setMinHeight(d(45));day.setSelected(on);
            day.setContentDescription("周"+name+(on?" 已选":" 未选"));
            if(i>0)gap(week,3);week.addView(day,flex());
        }
        add(p,week,4);
        hint(p,(draft.daily?repeatName(draft)+"，点星期可自选。":"仅安排一天，已过时段跳过，全部已过则排到明天。")+
            (draft.additional.isEmpty()?"":draft.single()?"时间重叠时跳过后一场。":"每场按下方设置播放，时间重叠时跳过后一场。"));
        add(p,text("下次播放  "+dayTime(draft.firstSlot(System.currentTimeMillis(),ZoneId.systemDefault())),14,GREEN,true),1);
    }
    private boolean hasUnlimitedSlot(){
        if(!draft.mixedCounts())return draft.unlimited();
        if(draft.minutes>0 || draft.endMinute>=0)return false;
        for(int m:draft.slots())if(draft.countAt(m)==0)return true;
        return false;
    }
    private boolean offerContinuous(){
        if(!draft.mixedCounts())return draft.localRepeat();
        if(!draft.cast() || !draft.items.get(0).uri.startsWith("content://"))return false;
        for(int m:draft.slots())if(draft.countAt(m)>1)return true;
        return hasUnlimitedSlot();
    }
    private void schedulePanel(){
        if(draft.startMinute>=0 && TvCastService.runningPlan(draft.id))
            notice("正在投放的这一场不变。新设置从下一场生效，重叠时段自动跳过。",false);
        if(draft.single() && !Plan.store(this).getBoolean("hideWorkShortcut",false)){
            TextView quick=button("工作日 08:40、12:30 · 各播 2 遍",GREEN,SOFT,15,this::preset);
            quick.setOnLongClickListener(v->{
                new AlertDialog.Builder(this).setTitle("移除工作日快捷方式？")
                    .setMessage("已保存的计划不会改变。之后可在「使用帮助」中恢复。")
                    .setNegativeButton("返回",null).setPositiveButton("移除",(d,w)->{
                        Plan.store(this).edit().putBoolean("hideWorkShortcut",true).apply();render();
                    }).show();
                return true;
            });
            add(content,quick,10);
            hint(content,"点按填入时间，长按移除快捷方式。");
        }
        LinearLayout start=card(content,"什么时候开始");
        tabs(start,new String[]{"立即播放","定时播放"},draft.startMinute<0?0:1,n->{
            if(n==0){draft.startMinute=-1;draft.additional.clear();draft.clearSlotCounts();draft.setVolume(draft.volume);draft.daily=false;draft.keepScreen=false;render();}
            else if(draft.startMinute<0)pickTime(true);
        });
        if(draft.startMinute>=0){
            slotControls(start);
            if(draft.mirrors()){
                draft.keepScreen=true;
                hint(start,"保存后会亮屏等候。请保持镜像连接，每天播放前都要确认电视能看到手机画面。");
            }else if(draft.cast()){
                line(start);
                backgroundOption(start);
                hint(start,"保存后可回手机桌面。系统闹钟负责启动，到点后请保持手机和电视在同一 Wi-Fi。");
            }else if(!draft.cast() && !draft.external){
                line(start);
                check(start,"亮屏等候",draft.keepScreen,()->{draft.keepScreen=!draft.keepScreen;render();});
                hint(start,"在手机上定时显示画面，建议保持亮屏等候。");
            }
        }
        if(draft.single()){
            boolean mixed=draft.mixedCounts();
            LinearLayout amount=card(content,draft.additional.isEmpty()?"同一个视频播几遍":"统一设置所有时段的遍数");
            int chosen=mixed?-1:draft.count>2?2:draft.count==2?1:draft.unlimited()?3:draft.count==0 && draft.loop?-1:0;
            tabs(amount,new String[]{"1 遍","2 遍",!mixed && draft.count>2?draft.count+" 遍":"自定义","一直循环"},chosen,n->{
                if(n==2){quantity(true);return;}
                if(n==3){forever();return;}
                setTimes(n+1);render();
            });
            if(mixed)hint(amount,"已分别设置。选择上方选项会修改所有时段。");
            if(hasUnlimitedSlot())hint(amount,draft.cast()?"循环播放，直到在「我的计划」点「结束本次投放」。":"循环播放，直到手动结束本次放映。");
            if(offerContinuous()){
                line(amount);
                check(amount,"连续投放",!draft.separatePlays,()->{draft.separatePlays=!draft.separatePlays;render();});
                hint(amount,draft.separatePlays?"每遍单独投放，中间可能返回电视主页。":mixed?
                    "多遍的时段优先连续投放，播完最后一遍再退出。":draft.unlimited()?
                    "普通 MP4、MOV 优先连续投放。切换批次或格式不兼容时，电视可能短暂返回原界面。":"共播 "+draft.count+" 遍，最后一遍播完再退出。支持普通 MP4 和 MOV，格式不兼容时改用分次播放。");
            }else if(!mixed && !draft.unlimited())hint(amount,draft.loop && draft.count==0?"持续循环到指定的结束时间。点「一直循环」可取消时间限制。":
                (draft.count==2?"播完第一遍后自动从头再播一遍。":"共播放 "+Math.max(1,draft.count)+" 遍。")+
                (draft.cast()?"结束投屏后电视保持开机。":"播完自动停止。"));
        }else{
            LinearLayout limit=card(content,draft.external?"播放数量":"按列表顺序播放");
            option(limit,"播完几条",draft.count==0?"不限制":draft.count+" 条",draft.count>0,()->quantity(true));
            if(!draft.external)check(limit,"循环播放列表",draft.loop,()->{draft.loop=!draft.loop;render();});
            if(!draft.external && !draft.unlimited())add(limit,button("一直循环",GREEN,SOFT,14,this::forever),4);
            hint(limit,draft.external?"未提供换集信息的应用无法准确计数，请同时设定停止时间。":
                draft.unlimited()?"播完最后一条后从头循环，直到手动停止。":"点「一直循环」可清除条数和时间限制，循环播放整个列表。");
        }
        if(draft.cast())VolumePanel.editor(this,content,draft,this::render);
        LinearLayout extra=card(content,"");
        option(extra,"其他结束条件",advanced?"收起":draft.minutes>0||draft.endMinute>=0?"已设置":"可选",advanced||draft.minutes>0||draft.endMinute>=0,()->{advanced=!advanced;render();});
        if(advanced){
            line(extra);
            option(extra,"结束时刻",draft.endMinute<0?"不设置":clock(draft.endMinute)+(draft.additional.isEmpty() && crossDay()?"  次日":""),draft.endMinute>=0,()->pickTime(false));line(extra);
            if(!draft.additional.isEmpty())hint(extra,"每场按开始后的下一个结束时刻停止，倒计时从每场开始时重新计算。");
            option(extra,"倒计时",draft.minutes==0?"不设置":draft.minutes+" 分钟",draft.minutes>0,()->quantity(false));
            hint(extra,draft.loop && draft.count==0?"不设置结束时刻和倒计时会一直循环，直到手动停止。":"多个结束条件同时设置时，先满足的生效。只想播满指定遍数时，时间可以留空。");
        }
    }
    private void scanTv(){
        startActivityForResult(new Intent(this,ScanActivity.class),SCAN_TV);
    }
    private void enterTv(String address,boolean scanned){
        LinearLayout layout=box(false);layout.setPadding(d(22),d(12),d(22),0);
        hint(layout,scanned?"二维码读取成功。请核对设备 IP，下一步单独检测电视的播放接口。":"填写电视上显示的设备 IP。检测只会查询播放能力，不会打断节目。");
        EditText ip=field("例 192.168.1.100",address);
        ip.setSingleLine();ip.setKeyListener(android.text.method.DigitsKeyListener.getInstance("0123456789."));
        ip.setFilters(new InputFilter[]{new InputFilter.LengthFilter(15)});add(layout,ip,6);
        AlertDialog modal=new AlertDialog.Builder(this).setTitle(scanned?"已识别电视地址":"电视的设备 IP")
            .setView(layout).setPositiveButton("检测连接",null).setNegativeButton("返回",null).show();
        modal.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v->{
            try{
                lastAddress=TvDiscovery.literal(ip.getText().toString().trim()).getHostAddress();
                modal.dismiss();findTv(false,lastAddress);
            }catch(java.io.IOException bad){ip.setError("请输入完整的局域网 IPv4 地址");}
        });
    }
    private void findTv(boolean test){ findTv(test,null); }
    private void findTv(boolean test,String address){
        Context app=getApplicationContext();
        String id=draft.tvId, location=draft.tvLocation;
        AlertDialog waiting=new AlertDialog.Builder(this)
            .setTitle(test?"正在检查连接":address!=null?"正在检测 "+address:"正在搜索电视")
             .setMessage(test||address!=null?"正在读取电视播放状态，不会开始播放。":"请打开电视的 DLNA 接收功能，并让手机和电视连接同一家庭网络。")
            .setNegativeButton("取消",null).show();
        Thread search=new Thread(()->{
            try{
                if(test){
                    TvDiscovery.Device tv=TvDiscovery.reconnect(app,id,location);
                    if(!id.equalsIgnoreCase(tv.id))throw new java.io.IOException();
                    runOnUiThread(()->{
                        if(!waiting.isShowing() || isDestroyed() || isFinishing())return;
                        waiting.dismiss();
                        new AlertDialog.Builder(this).setTitle("已连接到 "+tv.name)
                            .setMessage("电视能响应播放状态查询。"+(tv.volume==null?"这次没有发现电视音量接口，仍可投放视频。":"已发现电视音量接口，实际调节效果可在播放时确认。"))
                            .setPositiveButton("知道了",null).show();
                    });
                }else{
                    TvDiscovery.Report report=new TvDiscovery.Report();
                    List<TvDiscovery.Device> devices=address==null?TvDiscovery.find(app):TvDiscovery.directed(app,address,report);
                    if(devices.isEmpty())throw new java.io.IOException("没有收到兼容的电视响应。可扫描「多屏互动」二维码，或输入设备 IP，单独检测这台电视。");
                    if(address!=null){
                        TvDiscovery.Device d=TvDiscovery.verify(devices,report);
                        runOnUiThread(()->{
                            if(!waiting.isShowing() || isDestroyed() || isFinishing())return;
                            waiting.dismiss();
                            new AlertDialog.Builder(this).setTitle("已读到电视播放状态")
                                .setMessage(d.name+"\n"+address+"\n\n"+report.details()+"\n\n确认是自己的电视后，建议先用短视频试播两遍。")
                                .setNegativeButton("返回",null).setPositiveButton("选择这台电视",(di,n)->{
                                    draft.tvId=d.id;draft.tvName=d.name;draft.tvLocation=d.location;render();
                                }).show();
                        });
                        return;
                    }
                    String[] names=new String[devices.size()];
                    for(int i=0;i<names.length;i++){
                        TvDiscovery.Device d=devices.get(i);
                        names[i]=d.name+"\n"+d.tvIp.getHostAddress();
                    }
                    runOnUiThread(()->{
                        if(!waiting.isShowing() || isDestroyed() || isFinishing())return;
                        waiting.dismiss();
                        new AlertDialog.Builder(this).setTitle("选择投屏电视")
                            .setItems(names,(di,n)->{
                                TvDiscovery.Device d=devices.get(n);
                                draft.tvId=d.id;draft.tvName=d.name;draft.tvLocation=d.location;
                                render();
                            }).setNegativeButton("返回",null).show();
                    });
                }
            }catch(Exception failure){
                runOnUiThread(()->{
                    if(!waiting.isShowing() || isDestroyed() || isFinishing())return;
                    waiting.dismiss();
                    String msg=failure instanceof java.io.IOException?failure.getMessage():null;
                    if(msg==null || !msg.matches("(?s).*[\u4e00-\u9fff].*"))msg="请检查手机 Wi-Fi 和局域网权限，确认电视已开启 DLNA，并关闭访客网络隔离后重试。";
                    boolean replied=failure instanceof TvDiscovery.Diagnostic && ((TvDiscovery.Diagnostic)failure).replied;
                    new AlertDialog.Builder(this).setTitle(replied?"电视已回应 · 播放控制未就绪":address!=null?"地址检测未通过":test?"电视没有响应":"没有找到可用的电视")
                        .setMessage(msg).setNegativeButton("返回",null)
                        .setNeutralButton("输入 IP",(di,n)->enterTv(lastAddress,false))
                        .setPositiveButton(address==null?"扫码检测":"重试",(di,n)->{if(address==null)scanTv();else findTv(false,address);}).show();
                });
            }
        },"TV-selection");
        waiting.setOnDismissListener(di->search.interrupt());
        search.start();
    }
    private String appLabel(){return appLabel(draft);}
    private String appLabel(Plan p){
        if(p.packageName.isEmpty())return "选择应用";
        try{
            PackageManager pm=getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(p.packageName,0)).toString();
        }catch(Exception e){return p!=draft || currentApp.isEmpty()?p.packageName:currentApp;}
    }
    private void apps(){
        List<String[]> list=ExternalMedia.targets(this);
        String[] names=new String[list.size()+1];
        for(int i=0;i<list.size();i++)names[i]=list.get(i)[1];
        names[list.size()]="手动输入应用包名";
        new AlertDialog.Builder(this).setTitle("选择视频应用").setItems(names,(di,w)->{
            if(w==list.size()){customPackage();return;}
            setTarget(list.get(w)[0],names[w]);
        }).setNegativeButton("取消",null).show();
    }
    private void setTarget(String pkg,String label){
        if(!draft.packageName.equals(pkg))draft.url="";
        draft.packageName=pkg;currentApp=label;render();
    }
    private void customPackage(){
        EditText e=field("例如 tv.danmaku.bili",draft.packageName);
        e.setSingleLine();
        prompt("应用包名",e,false,()->{
            String pkg=e.getText().toString().trim();
            if(!pkg.matches("[a-zA-Z][\\w]*(\\.[a-zA-Z][\\w]*)+") || pkg.equals(getPackageName())){
                e.setError("请填写其他应用的完整包名");return false;
            }
            setTarget(pkg,pkg);return true;
        });
    }
    private void removeItem(Plan.Item item){
        new AlertDialog.Builder(this).setTitle("从播放列表移除？")
            .setMessage(item.name+"\n\n保留手机上的原文件。"+(backToPlan()?"原预约在保存修改前继续有效。":""))
            .setNegativeButton("取消",null).setPositiveButton("移除",(d,w)->{
                if(draft.items.remove(item)){changedList();render();}
            }).show();
    }
    private void itemMenu(int n){
        if(n>=draft.items.size())return;
        Plan.Item item=draft.items.get(n);
        List<String> options=new ArrayList<>();
        if(n>0)options.add("上移");
        if(n+1<draft.items.size())options.add("下移");
        if(n>1)options.add("移到最前");
        options.add("从列表移除");
        new AlertDialog.Builder(this).setTitle(item.name).setItems(options.toArray(new String[0]),(di,w)->{
            if(n>=draft.items.size())return;
            if("从列表移除".equals(options.get(w))){removeItem(item);return;}
            draft.items.remove(n);
            switch(options.get(w)){
                case "上移":draft.items.add(n-1,item);break;
                case "下移":draft.items.add(n+1,item);break;
                case "移到最前":draft.items.add(0,item);break;
            }
            changedList();render();
        }).show();
    }
    private void changedList(){
        banner="";error=false;
        if(draft.single() && draft.count>1)draft.loop=true;
        if(draft.items.isEmpty()){draft.count=0;draft.loop=false;draft.clearSlotCounts();}
        cleanup();
    }
    private void cleanup(){
        Context app=getApplicationContext();
        Plan copy=Plan.fromJson(draft.toJson());
        files.execute(()->{try{VideoImport.cleanup(app,copy);}catch(RuntimeException ignored){}});
    }
    private void choose(){picker(false,false);}
    private void downloadsHelp(){
        new AlertDialog.Builder(this).setTitle("删除已下载的安装包")
            .setMessage("打开「文件管理」的 Download（下载）文件夹，长按名称以 .apk 结尾的安装包，核对后点「删除」。\n\n删除安装包不会卸载已安装的应用。请保留正在使用的 MP4 视频。")
            .setNegativeButton("知道了",null).setPositiveButton("打开下载",(di,w)->{
                try{startActivity(new Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS));}
                catch(RuntimeException missing){toast("请从手机文件管理打开 Download 文件夹");}
            }).show();
    }
    private String videoPermission(){
        return Build.VERSION.SDK_INT>=33?Manifest.permission.READ_MEDIA_VIDEO:Manifest.permission.READ_EXTERNAL_STORAGE;
    }
    private boolean partialVideos(){
        return Build.VERSION.SDK_INT>=34 &&
            checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)==PackageManager.PERMISSION_GRANTED;
    }
    private void requestVideos(){
        requestPermissions(Build.VERSION.SDK_INT>=34?
            new String[]{videoPermission(),Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED}:
            new String[]{videoPermission()},LIBRARY);
    }
    private void library(){library(false);}
    private void library(boolean downloads){
        downloadPicker=downloads;
        if(importing!=null || PlaybackService.active())return;
        if(draft.items.size()>=100){toast("播放列表已满，请先移除一些视频");return;}
        boolean full=checkSelfPermission(videoPermission())==PackageManager.PERMISSION_GRANTED;
        if(!full && !partialVideos()){
            new AlertDialog.Builder(this).setTitle(downloads?"查看下载文件":"浏览手机视频")
                .setMessage("允许读取后，可以搜索视频，查看大小和时长。也可以只选一个文件，无需开放视频库。")
                .setPositiveButton("继续授权",(d,w)->requestVideos())
                .setNegativeButton("从文件选择",(d,w)->choose()).show();
            return;
        }
        new VideoLibrary(this,downloads).show(uri->{
            LinkedHashSet<Uri> selected=new LinkedHashSet<>();selected.add(uri);beginImport(selected);
        },this::choose,full?null:this::requestVideos);
    }
    private void otherPicker(){
        new AlertDialog.Builder(this).setTitle("从哪里导入视频？")
            .setItems(new String[]{"文件管理器（包含下载文件）","手机相册（已识别的视频）"},(di,n)->{
                if(n==0){picker(false,true);return;}
                Intent album=new Intent(Intent.ACTION_GET_CONTENT).setType("video/*")
                    .addCategory(Intent.CATEGORY_OPENABLE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try{startActivityForResult(Intent.createChooser(album,"选择相册视频"),CHOOSE);}
                catch(RuntimeException e){picker(false,true);}
            }).setNegativeButton("取消",null).show();
    }
    private void picker(boolean multiple,boolean alternate){
        if(importing!=null)return;
        if(draft.items.size()>=100){toast("播放列表已满，请先移除一些视频");return;}
        // Download providers can label an MP4 as a binary file. Check the actual data after selection.
        Intent pick=new Intent(alternate?Intent.ACTION_GET_CONTENT:Intent.ACTION_OPEN_DOCUMENT)
                .setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if(multiple)pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true);
        if(!alternate){
            pick.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            pick.putExtra(DocumentsContract.EXTRA_INITIAL_URI,DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents","primary:Download"));
        }else pick=Intent.createChooser(pick,"从文件管理器或相册导入");
        try{startActivityForResult(pick,CHOOSE);}
        catch(RuntimeException e){
            if(!alternate)picker(multiple,true);
            else{banner="无法打开系统选择器。请启用手机的文件管理器后重试。";error=true;render();}
        }
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==SCAN_TV && result==RESULT_OK && data!=null){
            String ip=data.getStringExtra("address");
            if(ip!=null && !PlaybackService.active()){
                boolean scanned=!"manual".equals(ip);
                enterTv(scanned?ip:lastAddress,scanned);
            }
            return;
        }
        if(request!=CHOOSE || result!=RESULT_OK || importing!=null)return;
        LinkedHashSet<Uri> picked=new LinkedHashSet<>();
        if(data!=null){
            if(data.getData()!=null)picked.add(data.getData());
            ClipData clip=data.getClipData();
            if(clip!=null)for(int i=0;i<clip.getItemCount();i++)picked.add(clip.getItemAt(i).getUri());
        }
        picked.remove(null);
        beginImport(picked);
    }
    private void beginImport(LinkedHashSet<Uri> picked){
        if(importing!=null)return;
        if(picked.isEmpty() || picked.size()+draft.items.size()>100){
            banner=picked.isEmpty()?"没有取得视频文件，请点「更多方式」重试。":"播放列表最多添加 100 个视频，请减少选择数量。";
            error=true;render();return;
        }
        page=0;overview=false;
        importing=new Batch(getApplicationContext(),picked);
        if(visible.get()==this)importing.attach(this);
        render();
        importing.task=files.submit(importing);
    }
    private static final class Batch implements Runnable{
        final Context app;
        final Set<Uri> uris;
        final Handler main=new Handler(Looper.getMainLooper());
        final List<Plan.Item> added=new ArrayList<>();
        final List<String> errors=new ArrayList<>();
        MainActivity owner;
        java.util.concurrent.Future<?> task;
        String label="正在打开文件…";
        boolean done;
        Batch(Context app,Set<Uri> uris){this.app=app;this.uris=uris;}
        void attach(MainActivity a){owner=a;if(done)a.complete(this);}
        @Override public void run(){
            try{
                int n=0;
                for(Uri uri:uris){
                    if(Thread.currentThread().isInterrupted())break;
                    final String info="正在检查第 "+(++n)+" / "+uris.size()+" 个文件";
                    main.post(()->{label=info;if(owner!=null && owner.progress!=null)owner.progress.setText(info);});
                    try{added.add(VideoImport.read(app,uri));}
                    catch(java.io.IOException e){errors.add(TextUtils.isEmpty(e.getMessage())?"文件无法打开，请重新选择。":e.getMessage());}
                    catch(RuntimeException e){errors.add("无法读取视频，请从文件管理器重新选择。");}
                }
            }finally{main.post(()->{done=true;if(owner!=null)owner.complete(this);});}
        }
    }
    private void complete(Batch job){
        if(importing!=job || isFinishing() || isDestroyed())return;
        job.owner=null;importing=null;
        draft.items.addAll(job.added);
        if(draft.single() && draft.count>1)draft.loop=true;
        error=!job.errors.isEmpty();
        banner=job.added.size()==1?"已添加 "+job.added.get(0).name:
            job.added.isEmpty()?"":"已添加 "+job.added.size()+" 个视频";
        if(error)banner+=(banner.isEmpty()?"":"\n")+job.errors.size()+" 个文件未导入。"+job.errors.get(0);
        render();
    }
    private void cancelImport(){
        if(importing==null)return;
        importing.owner=null;
        if(importing.task!=null)importing.task.cancel(true);
        importing=null;banner="已取消导入，原视频没有改动。";error=false;cleanup();render();
    }
    private static boolean isWeb(String s){return s.startsWith("https://")||s.startsWith("http://");}
    private static String parseUrl(String input){
        Matcher match=Pattern.compile("https?://[^\\s<>\"，。！？、；]+",Pattern.CASE_INSENSITIVE).matcher(input);
        if(!match.find())return "";
        String value=match.group().replaceAll("[)）\\]】,;!]+$","");
        Uri u=Uri.parse(value).normalizeScheme();
        if(TextUtils.isEmpty(u.getHost()) || u.getUserInfo()!=null || u.toString().contains("\\"))return "";
        return u.toString();
    }
    private void urlDialog(boolean external){
        EditText e=field(external?"粘贴应用内的分享链接或分享文字":"https://…/video.mp4\n每行可填一个直链",external?draft.url:"");
        e.setMaxLines(6);e.setMinLines(2);
        e.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        prompt(external?"分享链接":"添加网络视频",e,external,()->{
            String value=e.getText().toString().trim();
            if(external && value.isEmpty()){draft.url="";render();return true;}
            String[] lines=external?new String[]{value}:value.split("\\r?\\n");
            ArrayList<Plan.Item> parsed=new ArrayList<>();
            for(String line:lines){
                if(line.trim().isEmpty())continue;
                String url=parseUrl(line);
                if(url.isEmpty() || url.length()>8192){e.setError("请使用有效的 HTTP 或 HTTPS 地址");return false;}
                if(external){draft.url=url;render();return true;}
                Uri u=Uri.parse(url);
                String name=u.getLastPathSegment();
                parsed.add(new Plan.Item(url,TextUtils.isEmpty(name)?u.getHost():name));
            }
            if(parsed.isEmpty()){e.setError("请输入视频直链");return false;}
            if(parsed.size()+draft.items.size()>100){e.setError("播放列表最多 100 条");return false;}
            draft.items.addAll(parsed);changedList();banner="已添加 "+parsed.size()+" 条网络直链";render();return true;
        });
    }
    private EditText field(String hint,String val){
        EditText e=new EditText(this);e.setTextSize(16);e.setHint(hint);e.setText(val);
        e.setTextColor(INK);e.setHintTextColor(SUB);e.setSelection(val.length());return e;
    }
    private interface Validate{boolean save();}
    private void prompt(String label,EditText e,boolean clear,Validate accept){
        LinearLayout l=box(false);l.setPadding(d(22),d(10),d(22),d(8));add(l,e,0);
        AlertDialog.Builder b=new AlertDialog.Builder(this).setTitle(label).setView(l)
                .setNegativeButton("取消",null).setPositiveButton("确定",null);
        if(clear)b.setNeutralButton("清除",(dlg,w)->{e.setText("");accept.save();});
        AlertDialog modal=b.create();modal.show();modal.getButton(DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(btn->{if(accept.save())modal.dismiss();});
    }
    private void pickTime(boolean start){
        int m=start?draft.startMinute:draft.endMinute;
        int ref=start || draft.startMinute<0?nowMinute():draft.startMinute;
        if(m<0)m=(ref+(start?5:30))%1440;
        new TimeEntry(this,start,ref,value->{
            if(start)draft.startMinute=value;
            else draft.endMinute=value;
            render();
        }).show(m);
    }
    private void quantity(boolean counts){quantity(counts,-1);}
    private void quantity(boolean counts,int minute){
        int val=minute>=0?draft.countAt(minute):counts?draft.count:draft.minutes, max=counts?9999:1440;
        EditText e=field("请输入 1 至 "+max+(counts?(draft.single()?" 之间的遍数":" 之间的条数"):" 之间的分钟数"),val==0?"":String.valueOf(val));
        e.setInputType(InputType.TYPE_CLASS_NUMBER);e.setSingleLine();e.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4)});
        String label=minute>=0?clock(minute)+" 播放几遍":counts?(draft.single()?"播放几遍":"播完几条后停止"):"倒计时（分钟）";
        prompt(label,e,minute<0,()->{
            String input=e.getText().toString().trim();
            int n=0;
            if(!input.isEmpty()){
                try{n=Integer.parseInt(input);}catch(NumberFormatException err){e.setError("请输入整数");return false;}
                if(n<=0 || n>max){e.setError("请输入 1 至 "+max+" 之间的整数");return false;}
            }
            if(minute>=0){
                if(n==0){e.setError("请输入 1 至 9999 之间的整数");return false;}
                draft.adjustCount(minute,n);
            }else if(counts && draft.single())setTimes(n==0?1:n);
            else if(counts){draft.clearSlotCounts();draft.count=n;}else draft.minutes=n;
            render();return true;
        });
    }

    private void requestStart(){
        if(PlaybackService.active()||starting)return;
        if(draft.external && draft.packageName.isEmpty()){apps();return;}
        if(!draft.external && draft.items.isEmpty()){if(source==0)choose();else urlDialog(false);return;}
        if(draft.cast() && draft.tvId.isEmpty()){findTv(false);return;}
        if(draft.external && draft.minutes==0 && draft.endMinute<0 && draft.count==0){
            advanced=true;render();toast("请设置结束时刻、倒计时或播放次数");scroll.fullScroll(View.FOCUS_DOWN);return;
        }
        if(draft.single() && draft.count>1)draft.loop=true;
        if(!draft.external && !draft.loop && draft.count>draft.items.size()){
            new AlertDialog.Builder(this).setTitle("播放条数超出列表长度")
                .setMessage("列表有 "+draft.items.size()+" 条。开启循环后会从头重播，播满 "+draft.count+" 条后结束。")
                .setNegativeButton("继续编辑",null).setPositiveButton("开启循环",(di,w)->{draft.loop=true;render();requestStart();}).show();
            return;
        }
        if(draft.external){
            if(!ExternalMedia.granted(this)){accessHelp();return;}
            if(!draft.url.isEmpty() && ExternalMedia.launch(this,draft.packageName,draft.url)==null){
                new AlertDialog.Builder(this).setTitle("所选应用无法打开这个链接").setMessage("可更换分享链接，或清除链接并在该应用中提前打开视频。")
                    .setNegativeButton("返回",null).setPositiveButton("编辑链接",(di,w)->urlDialog(true)).show();
                return;
            }
        }
        if(draft.startMinute>=0 && !Schedule.exact(this)){alarmHelp();return;}
        if(Build.VERSION.SDK_INT>=33 && !notificationAsked &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED){
            notificationAsked=true;Plan.store(this).edit().putBoolean("askedNotify",true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},NOTIFY);
            return;
        }
        if(draft.startMinute>=0 || draft.external || draft.cast() || draft.mirrors() || Schedule.next(this)>0){
            ArrayList<String> prompts=new ArrayList<>();
            prompts.add(listName(draft)+"\n"+destination(draft)+"\n"+planText(draft));
            if(draft.startMinute>=0)prompts.add("下次开始  "+dayTime(draft.firstSlot(System.currentTimeMillis(),ZoneId.systemDefault())));
            boolean editingLive=draft.startMinute>=0 && TvCastService.runningPlan(draft.id);
            if(editingLive)prompts.add("当前这场会按原设置播完。新设置从下一场生效，重叠时段跳过，不补播。");
            else if(draft.startMinute>=0 && editing())prompts.add("只更新这一条计划，其他预约保持不变。");
            if(draft.startMinute<0 && editing())prompts.add("只播放本次，不修改已保存的预约。");
            if(hasUnlimitedSlot())prompts.add((draft.mixedCounts()?"标为「循环」的时段":"")+"将持续循环，直到手动结束。同一设备上重叠的场次会跳过。");
            if(draft.mirrors())prompts.add("请确认电视已显示手机画面，并保持本应用亮屏。镜像断开后视频仍会在手机播放。播完请手动断开镜像。");
            if(draft.cast()){
                prompts.add(VolumePanel.summary(draft));
                if(draft.startMinute>=0)for(Plan p:Schedule.list(this)){
                    if(p.cast() && !p.id.equals(draft.id) && p.tvId.equalsIgnoreCase(draft.tvId)){
                        prompts.add("这台电视已有其他计划。若上一场还在投放，将跳过重叠的一场。");break;
                    }
                }
                if(!editingLive)prompts.add("选中的电视将收到播放地址，可能会打断正在观看的内容。");
                prompts.add("电视须开机并能免确认接收 DLNA。结束后停止投放，不关闭电视电源。");
            }
            if(draft.external){
                prompts.add("目标应用为「"+appLabel()+"」。先在这个应用中打开视频并开启连播，效果更可靠。");
                if(draft.count>0)prompts.add("换集按标题或媒体编号变化估算，跳过也可能计入。不提供这些信息的应用需要手动计数。");
                prompts.add("如果目标应用不接受播放或暂停指令，需要手动操作。");
            }
            new AlertDialog.Builder(this).setTitle(draft.startMinute<0?"开始本次任务？":"保存定时计划？")
                    .setMessage(TextUtils.join("\n\n",prompts)).setNegativeButton("返回",null)
                    .setPositiveButton("确认",(di,w)->commit()).show();
        }else commit();
    }
    private void commit(){
        if(starting || PlaybackService.active())return;
        try{
            if(draft.startMinute<0 && draft.cast()){
                if(TvCastService.busy(draft.tvId)){toast("这台电视正在投放，请先结束本次投放");return;}
                Plan run=Plan.fromJson(draft.toJson());run.id="";
                if(!TvCastService.start(this,run,System.currentTimeMillis())){
                    toast("无法开始投放，请检查手机后台运行权限");return;
                }
                Plan.store(this).edit().remove("result").apply();
                if(editing())resetDraft();else page=0;
                overview=true;cleanup();render();scroll.scrollTo(0,0);return;
            }
            if(draft.startMinute<0 && PlaybackService.busy()){toast("手机正在播放，请先结束本次放映");return;}
            boolean editingLive=draft.startMinute>=0 && TvCastService.runningPlan(draft.id);
            if(draft.startMinute>=0 && editing() && Schedule.next(this,draft.id)==0 && !editingLive){
                draft.id="";render();toast("原计划已结束。若要重新预约，请再点保存预约。");return;
            }
            long next=Schedule.arm(this,draft);
            Plan.store(this).edit().remove("result").apply();
            if(next==0){
                cleanup();
                starting=true;primary.setEnabled(false);primary.setText("正在开始…");
                PlaybackService.start(this,System.currentTimeMillis());
                handler.postDelayed(()->{starting=false;if(visible.get()==this)render();},2200);
            }else{
                boolean wait=draft.keepScreen && !draft.external && !draft.cast() && next==Schedule.nextLocal(this);
                boolean tv=draft.cast();
                resetDraft();overview=true;cleanup();render();
                toast((editingLive?"本场不变，后续预约已保存。":tv?"已保存，可以回手机桌面。":"已保存。")+"下次预约 "+dayTime(next));
                if(wait){
                    startActivity(new Intent(this,PlayerActivity.class).putExtra("wait",true));
                }
            }
        }catch(RuntimeException failed){
            starting=false;render();
            toast(failed instanceof IllegalStateException && draft.startMinute>=0 ?
                    "无法预约，请检查闹钟权限":"暂时无法启动，请重新打开应用后再试");
        }
    }
    @Override public void onRequestPermissionsResult(int req,String[] permissions,int[] grants){
        super.onRequestPermissionsResult(req,permissions,grants);
        if(req==LIBRARY){
            if(checkSelfPermission(videoPermission())==PackageManager.PERMISSION_GRANTED || partialVideos())library(downloadPicker);
            else{banner="视频库未授权。点「系统文件选择器」仍可从下载文件夹添加。";error=false;render();}
            return;
        }
        if(req==NOTIFY){
            if(grants.length==0 || grants[0]!=PackageManager.PERMISSION_GRANTED)toast("未开启通知，请回到本应用查看播放状态");
            requestStart();
        }
    }
    private void alarmHelp(){
        new AlertDialog.Builder(this).setTitle("允许按时开始")
                .setMessage("请允许「闹钟和提醒」，开启后返回即可继续预约。立即播放不需要这项权限。")
                .setNegativeButton("取消",null).setPositiveButton("去设置",(di,w)->{resumeArm=true;openSettings(Schedule.exactSettings(this));}).show();
    }
    private void accessHelp(){
        new AlertDialog.Builder(this).setTitle("外部应用控制")
                .setMessage("安卓要求先授予通知使用权，才能控制其他应用的媒体会话。此权限范围较大，只有选用外部应用模式才需要。\n\n定时放映只使用媒体会话，不读取通知正文。可随时在系统设置中撤销。若手机不允许授权，可改用本地视频或网络直链。")
                .setNegativeButton("返回",null).setPositiveButton("前往系统设置",(di,w)->openSettings(ExternalMedia.accessSettings())).show();
    }
    private boolean restricted(){
        ActivityManager am=getSystemService(ActivityManager.class);
        return Build.VERSION.SDK_INT>=28 && am!=null && am.isBackgroundRestricted();
    }
    private boolean notificationsEnabled(){
        NotificationManager manager=getSystemService(NotificationManager.class);
        if(manager==null || !manager.areNotificationsEnabled())return false;
        NotificationChannel channel=manager.getNotificationChannel("showing");
        return channel==null || channel.getImportance()!=NotificationManager.IMPORTANCE_NONE;
    }
    private void backgroundOption(LinearLayout parent){
        String message=restricted()?"后台运行受限":!notificationsEnabled()?"检查投放通知":"省电与通知";
        option(parent,"后台投放检查",message,true,this::backgroundHelp);
    }
    private void backgroundHelp(){
        PowerManager power=getSystemService(PowerManager.class);
        boolean exempt=power!=null && power.isIgnoringBatteryOptimizations(getPackageName());
        String state=(Build.VERSION.SDK_INT>=28?"后台运行  ·  "+(restricted()?"系统已限制":"未检测到系统限制")+"\n":"")
            +"闹钟和提醒  ·  "+(Schedule.exact(this)?"已允许":"未允许")+"\n"
            +"投放通知  ·  "+(notificationsEnabled()?"已开启":"未开启")+"\n"
            +"电池优化  ·  "+(exempt?"已豁免":"未豁免");
        String advice="小米还可能单独限制后台联网。点「应用信息」，在「省电策略」中选「无限制」，允许通知和后台自启动。不同系统版本的入口可能不同。"
            +"\n\n选择「投到电视」后可以回桌面。请保持 Wi-Fi 连接，不要强行停止应用或清理后台。手机屏幕镜像需要保持播放页在前台。";
        new AlertDialog.Builder(this).setTitle("后台投放检查")
            .setMessage(state+"\n\n"+advice)
            .setNegativeButton("返回",null)
            .setNeutralButton("电池优化",(a,w)->openSettings(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)))
            .setPositiveButton("应用信息",(a,w)->openSettings(appInfo())).show();
    }
    private Intent appInfo(){
        return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.fromParts("package",getPackageName(),null));
    }
    private void openSettings(Intent intent){
        try{startActivity(intent);}catch(RuntimeException unavailable){
            resumeArm=false;toast("请在系统设置中查找相关权限");
        }
    }
    private void help(){
        String[] options={"快速上手","小米后台运行设置","闹钟和提醒  ·  "+(Schedule.exact(this)?"已允许":"未开启"),
                "外部应用媒体控制  ·  "+(ExternalMedia.granted(this)?"已允许":"未开启"),"应用信息与通知","每天自动投到电视","电视音量和静音"};
        AlertDialog.Builder dialog=new AlertDialog.Builder(this).setTitle("使用帮助").setItems(options,(di,item)->{
            if(item==0)new AlertDialog.Builder(this).setTitle("如何定时放映")
                    .setMessage("1  点「视频投放 → ＋ 新建视频计划」，添加视频，选择同一网络中的电视。一个视频只需添加一次。\n\n2  设计划。可点工作日快捷方式填入两个时段，长按可移除快捷方式。点「＋ 添加时间」增加晚场，点时间右侧的遍数可只改这一场。下方统一设置会修改全部时段。\n\n3  保存后在首页「已预约的计划」查看。离开页面不会取消预约。要给其他电视单独设置，可点「复制到其他电视」或新建视频计划。\n\n4  长按视频计划卡片可删除未来预约。要结束当前播放，请在对应电视下点「结束本次投放」。")
                    .setPositiveButton("知道了",null).show();
            else if(item==1)backgroundHelp();
            else if(item==2)openSettings(Schedule.exactSettings(this));
            else if(item==3)accessHelp();
            else if(item==5)new AlertDialog.Builder(this).setTitle("每天自动投到电视")
                .setMessage("1  让电视开机并启用 DLNA 接收，手机和电视连同一家庭网络。投屏接收器需要能免确认接收视频。\n\n2  添加一个本地视频或网络直链，在「电视投放」中选中电视。建议先用一段短视频锁屏试播，确认会自动重播。\n\n3  选「定时播放」，设置时段和星期，选「2 遍」。本地视频可开启「连续投放」，最后保存预约。允许闹钟和后台运行，无需手机亮屏。\n\n4  到点只连接所选电视，播完结束投放，电视保持开机。手机和电视需全程联网。镜像专用设备、App 分享页和需要登录的内容不适用。")
                .setPositiveButton("知道了",null).show();
            else if(item==6)new AlertDialog.Builder(this).setTitle("电视音量和静音")
                .setMessage("选择「投到电视」，在第 3 步找到「电视音量」。默认保持原音量。点「指定音量」可为每个时间分别设置百分比。\n\n播放中打开「我的计划」，在对应电视下点「调节电视音量」。可以拖动滑块、点加减按钮或切换静音。本场的手动调整不修改预约。\n\n支持的电视可在播放结束时恢复原音量。若电视已静音，预约不会自动取消静音。电视不支持调音量或静音时，请用遥控器。")
                .setPositiveButton("知道了",null).show();
            else openSettings(appInfo());
        }).setNegativeButton("关闭",null);
        if(Plan.store(this).getBoolean("hideWorkShortcut",false)){
            dialog.setNeutralButton("恢复工作日快捷方式",(d,w)->{
                Plan.store(this).edit().remove("hideWorkShortcut").apply();render();toast("已恢复工作日快捷方式");
            });
        }
        dialog.show();
    }
    private void toast(String s){Toast.makeText(this,s,Toast.LENGTH_LONG).show();}
}

