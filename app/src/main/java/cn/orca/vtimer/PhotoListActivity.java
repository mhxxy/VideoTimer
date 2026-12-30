package cn.orca.vtimer;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.*;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A separate dashboard keeps picture windows distinct from video reservations. */
public final class PhotoListActivity extends Panel {
    private LinearLayout body;
    private final Map<String,TextView> labels=new HashMap<>();
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService previews=Executors.newSingleThreadExecutor();
    private int generation;
    private final Runnable tick=new Runnable(){
        @Override public void run(){
            for(Map.Entry<String,TextView> entry:labels.entrySet()){
                String state=PhotoSchedule.status(PhotoListActivity.this,entry.getKey());
                if(!TextUtils.equals(state,entry.getValue().getText()))entry.getValue().setText(state);
            }
            main.postDelayed(this,1500);
        }
    };
    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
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
        bar.addView(button("‹ 返回",GREEN,0,15,this::finish),lp(d(80),WRAP));
        TextView title=text("图片投放",20,INK,true);
        title.setGravity(Gravity.CENTER);
        bar.addView(title,flex());
        TextView history=button("展示日志",GREEN,0,14,()->startActivity(new Intent(this,PhotoHistoryActivity.class)));
        history.setPadding(0,0,0,0);
        bar.addView(history,lp(d(80),WRAP));
        page.addView(bar,lp(MATCH,WRAP));
        ScrollView scroll=new ScrollView(this);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        body=box(false);
        body.setPadding(d(15),0,d(15),d(18));
        scroll.addView(body,new ScrollView.LayoutParams(MATCH,WRAP));
        page.addView(scroll,new LinearLayout.LayoutParams(MATCH,0,1));
        LinearLayout bottom=box(false);
        bottom.setBackgroundColor(PAPER);
        bottom.setPadding(d(16),d(10),d(16),d(12));
        TextView addPlan=button("＋ 新建图片计划",PAPER,GREEN,16,()->edit(null));
        addPlan.setMinHeight(d(50));
        bottom.addView(addPlan,lp(MATCH,WRAP));
        page.addView(bottom,lp(MATCH,WRAP));
        setContentView(root);
    }
    @Override protected void onResume(){
        super.onResume();
        PhotoSchedule.restore(this);
        render();
    }
    @Override protected void onPause(){
        main.removeCallbacks(tick);
        super.onPause();
    }
    @Override protected void onDestroy(){
        generation++;
        previews.shutdownNow();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
    private void edit(PhotoPlan p){
        Intent intent=new Intent(this,PhotoActivity.class);
        if(p!=null)intent.putExtra("photoId",p.id);
        startActivity(intent);
    }
    private void toggle(PhotoPlan p){
        if(!p.enabled && !Schedule.exact(this)){
            startActivity(Schedule.exactSettings(this));
            return;
        }
        try{PhotoSchedule.enable(this,p.id,!p.enabled);render();}
        catch(IOException e){Toast.makeText(this,e.getMessage(),Toast.LENGTH_LONG).show();}
    }
    private void remove(PhotoPlan p){
        new AlertDialog.Builder(this).setTitle("删除图片计划？").setMessage(p.tvName+"\n仅移除这台电视的图片投放，保留手机原图和视频预约。")
            .setNegativeButton("取消",null).setPositiveButton("删除",(dialog,which)->{
                try{PhotoSchedule.delete(this,p.id);render();}
                catch(IOException e){Toast.makeText(this,e.getMessage(),Toast.LENGTH_LONG).show();}
            }).show();
    }
    private void render(){
        int batch=++generation;
        labels.clear();
        body.removeAllViews();
        List<PhotoPlan> plans=PhotoSchedule.list(this);
        if(plans.isEmpty()){
            LinearLayout intro=card(body,"开机后自动展示图片");
            add(intro,text("选好图片和电视，设置重复日期与展示时段。电视晚开也能接上，到点只退出投放。",15,SUB,false),6);
            gap(intro,14);line(intro);gap(intro,10);
            add(intro,text("有视频预约的电视",16,INK,true),0);
            add(intro,text("到点先播视频，全部播完自动恢复图片。",15,SUB,false),5);
            add(intro,text("只展示图片的电视",16,INK,true),16);
            add(intro,text("再建一条图片计划，选择另一台电视即可。",15,SUB,false),5);
        }else{
            if(!Schedule.exact(this))add(body,button("允许闹钟权限，恢复定时投放",RED,PAPER,15,
                ()->startActivity(Schedule.exactSettings(this))),6);
            add(body,text("同一台电视优先播视频，播完后在展示时段内恢复图片。",14,SUB,false),5);
            for(PhotoPlan p:plans){
                LinearLayout card=card(body,"");
                card.setOnLongClickListener(v->{remove(p);return true;});
                String ip=Uri.parse(p.tvLocation).getHost();
                String label=ip==null || p.tvName.contains(ip)?p.tvName:p.tvName+"  ·  "+ip;
                TextView screen=text(label,17,INK,true);
                screen.setMaxLines(2);
                screen.setEllipsize(TextUtils.TruncateAt.END);
                add(card,screen,0);
                TextView status=text(PhotoSchedule.status(this,p.id),14,p.enabled?GREEN:SUB,true);
                labels.put(p.id,status);
                add(card,status,5);
                LinearLayout sample=box(true);
                ImageView thumb=new ImageView(this);
                thumb.setBackground(color(0xff000000,8));
                thumb.setClipToOutline(true);
                thumb.setContentDescription("预览 "+p.name);
                sample.addView(thumb,lp(d(96),d(54)));
                gap(sample,12);
                LinearLayout detail=box(false);
                TextView name=text(p.name,15,INK,false);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                add(detail,name,0);
                add(detail,text(p.dayLabel(),14,SUB,false),5);
                add(detail,text(clock(p.start)+" – "+clock(p.end),15,INK,true),3);
                sample.addView(detail,flex());
                add(card,sample,13);
                LinearLayout actions=box(true);
                actions.addView(button(p.enabled?"暂停投图":"启用投图",GREEN,SOFT,15,()->toggle(p)),flex());
                gap(actions,9);
                actions.addView(button("修改图片计划",INK,BG,15,()->edit(p)),flex());
                add(card,actions,14);
                previews.execute(()->{
                    try{
                        Bitmap bitmap=PhotoMovie.preview(this,Uri.fromFile(p.image),320);
                        main.post(()->{if(generation==batch)thumb.setImageBitmap(bitmap);else bitmap.recycle();});
                    }catch(IOException ignored){}
                });
            }
        }
        main.removeCallbacks(tick);
        main.post(tick);
    }
}
