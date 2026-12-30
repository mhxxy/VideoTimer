package cn.orca.vtimer;

import android.content.res.ColorStateList;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.function.IntConsumer;
import static cn.orca.vtimer.Panel.*;

/** Volume choices for a saved plan and controls tied to one live renderer session. */
final class VolumePanel {
    private VolumePanel(){}

    static String summary(Plan plan){
        if(plan.volume<0)return "保持电视原音量";
        String levels=plan.volume+"%";
        if(!plan.additional.isEmpty()){
            ArrayList<String> slots=new ArrayList<>();
            for(int m:plan.slots())slots.add(clock(m)+" "+plan.volumeAt(m)+"%");
            levels=TextUtils.join("、",slots);
        }
        return "电视音量  "+levels+(plan.restoreVolume?" · 结束后恢复":" · 结束后保留");
    }

    static void editor(Panel a,LinearLayout parent,Plan plan,Runnable redraw){
        LinearLayout box=a.card(parent,"电视音量");
        a.tabs(box,new String[]{"保持原音量","指定音量"},plan.volume<0?0:1,index->{
            if((index==1)==(plan.volume>=0))return;
            plan.setVolume(index==0?-1:30);
            redraw.run();
        });
        if(plan.volume<0){
            a.hint(box,"开始投放时不调音量。播放中可在「我的计划」里手动调节。");
            return;
        }
        for(int m:plan.slots()){
            String title=m<0?"播放音量":clock(m);
            new Slider(a,box,title,plan.volumeAt(m),false,value->plan.adjustVolume(m,value));
        }
        a.line(box);
        a.check(box,"结束后恢复原音量",plan.restoreVolume,()->{
            plan.restoreVolume=!plan.restoreVolume;redraw.run();
        });
        a.hint(box,"仅调节这台电视。若电视不支持调音量，仍会继续播放。");
    }

    private static final class Slider {
        final TextView percent,minus,plus;
        final SeekBar bar;
        final LinearLayout root;
        final IntConsumer change;
        final boolean live;
        boolean dragging;
        long pendingUntil;
        Slider(Panel a,LinearLayout box,String title,int initial,boolean live,IntConsumer change){
            this.change=change;this.live=live;
            root=a.box(false);
            LinearLayout head=a.box(true);
            head.addView(a.text(title,15,INK,true),a.flex());
            percent=a.text(initial+"%",18,GREEN,true);
            head.addView(percent);
            a.add(root,head,3);
            LinearLayout row=a.box(true);
            bar=new SeekBar(a);
            bar.setMax(100);
            bar.setProgress(initial);
            bar.setProgressTintList(ColorStateList.valueOf(GREEN));
            bar.setThumbTintList(ColorStateList.valueOf(GREEN));
            bar.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));
            bar.setContentDescription(title.endsWith("音量")?title:title+" 音量");
            bar.setMinimumHeight(a.d(48));
            minus=a.button("−",GREEN,SOFT,21,()->step(-1));
            plus=a.button("＋",GREEN,SOFT,18,()->step(1));
            minus.setContentDescription(title+" 降低音量");
            plus.setContentDescription(title+" 提高音量");
            minus.setPadding(0,0,0,0);plus.setPadding(0,0,0,0);
            row.addView(minus,a.lp(a.d(46),a.d(46)));
            row.addView(bar,a.flex());
            row.addView(plus,a.lp(a.d(46),a.d(46)));
            a.add(root,row,4);a.gap(root,10);a.add(box,root,6);
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
                public void onStartTrackingTouch(SeekBar s){dragging=true;}
                public void onProgressChanged(SeekBar s,int value,boolean user){
                    percent.setText(value+"%");
                    if(user && (!live || !dragging))submit(value);
                }
                public void onStopTrackingTouch(SeekBar s){
                    dragging=false;
                    if(live)submit(s.getProgress());
                }
            });
        }
        void submit(int value){
            pendingUntil=SystemClock.elapsedRealtime()+2000;
            change.accept(value);
        }
        void step(int delta){
            int value=bar.getProgress()+delta;
            if(value<0 || value>100)return;
            bar.setProgress(value);submit(value);
        }
        void reflect(int value){
            if(!dragging && SystemClock.elapsedRealtime()>=pendingUntil && value!=bar.getProgress())bar.setProgress(value);
        }
    }

    static final class Live {
        private final TvCastService.Run run;
        private final LinearLayout controls;
        private final TextView toggle,status,mute;
        private final Slider slider;
        private boolean expanded;
        private final boolean compact;

        Live(Panel a,LinearLayout panel,TvCastService.Run run,LinearLayout buttons){
            this.run=run;
            compact=buttons!=null;
            toggle=a.button("调节电视音量",GREEN,SOFT,15,this::toggle);
            toggle.setContentDescription("调节电视音量 "+run.plan.tvName);
            if(compact)buttons.addView(toggle,a.flex());
            else a.add(panel,toggle,10);
            status=a.text("",compact?14:13,SUB,false);
            a.add(panel,status,5);
            controls=a.box(false);
            slider=new Slider(a,controls,"当前音量",0,true,v->TvCastService.setVolume(run.token,v));
            LinearLayout row=a.box(true);
            mute=a.button("静音",GREEN,BG,15,()->{
                if(run.mute>=0)TvCastService.setMute(run.token,run.mute==0);
            });
            TextView read=a.button("重新读取",GREEN,BG,14,()->TvCastService.readVolume(run.token));
            row.addView(mute,a.flex());a.gap(row,8);row.addView(read,a.flex());
            a.add(controls,row,2);
            a.hint(controls,run.plan.restoreVolume?"只调节本场，结束后尝试恢复原音量。":"本场结束后保留调节结果。");
            a.add(panel,controls,0);
            update();
        }
        private void toggle(){
            expanded=!expanded;
            if(expanded)TvCastService.readVolume(run.token);
            update();
        }
        void update(){
            int level=run.volume;
            String suffix=level>=0?"  "+level+"%":"";
            if(run.mute==1)suffix+=" · 已静音";
            String label=expanded?"收起音量调节":(compact?"音量":"调节电视音量")+suffix;
            if(!TextUtils.equals(label,toggle.getText()))toggle.setText(label);
            toggle.setEnabled(!run.stopping);
            String note=run.volumeStatus;
            if(compact && !expanded && level>=0 && "已同步电视音量".equals(note))note="";
            if(expanded && TextUtils.isEmpty(note) && level<0)note="正在读取电视音量…";
            if(!TextUtils.equals(note,status.getText()))status.setText(note);
            status.setVisibility(TextUtils.isEmpty(note)?View.GONE:View.VISIBLE);
            controls.setVisibility(expanded && !run.stopping?View.VISIBLE:View.GONE);
            if(!expanded || run.stopping)return;
            slider.root.setVisibility(level<0?View.GONE:View.VISIBLE);
            if(level>=0)slider.reflect(level);
            mute.setVisibility(run.mute<0?View.GONE:View.VISIBLE);
            String action=run.mute==1?"取消静音":"静音";
            if(!TextUtils.equals(action,mute.getText()))mute.setText(action);
        }
    }
}
