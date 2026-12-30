package cn.orca.vtimer;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.*;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import java.util.Locale;
import java.util.function.IntConsumer;

import static cn.orca.vtimer.Panel.*;

/** A local editor: only confirmation writes minutes since midnight to the draft. */
final class TimeEntry {
    private final Panel a;
    private final boolean start;
    private final int reference;
    private final IntConsumer save;
    private EditText hour,minute;
    private TextView preview;
    private AlertDialog dialog;
    private boolean useSchedule;
    TimeEntry withSchedule(){useSchedule=true;return this;}

    TimeEntry(Panel a,boolean start,int reference,IntConsumer save){
        this.a=a;this.start=start;this.reference=reference;this.save=save;
    }
    void show(int initial){
        LinearLayout form=a.box(false);
        form.setPadding(a.d(20),a.d(15),a.d(20),a.d(4));
        LinearLayout row=a.box(true);
        hour=field("小时",true);
        minute=field("分钟",false);
        row.addView(column(hour,true),a.flex());
        TextView sep=a.text(":",32,INK,true);
        sep.setGravity(Gravity.CENTER);
        row.addView(sep,a.lp(a.d(26),WRAP));
        row.addView(column(minute,false),a.flex());
        a.add(form,row,0);
        preview=a.text("",13,SUB,false);
        preview.setGravity(Gravity.CENTER);preview.setMinimumHeight(a.d(40));
        a.add(form,preview,2);
        LinearLayout shortcuts=a.box(true);
        shortcut(shortcuts,"12:00",720);
        shortcut(shortcuts,"12:30",750);
        shortcut(shortcuts,start?"5 分钟后":"+30 分钟",(reference+(start?5:30))%1440);
        a.add(form,shortcuts,0);
        ScrollView scroll=new ScrollView(a);
        scroll.addView(form,new ScrollView.LayoutParams(MATCH,WRAP));
        AlertDialog.Builder builder=new AlertDialog.Builder(a)
            .setTitle(start?"开始时间 · 24 小时制":"结束时刻 · 24 小时制")
            .setView(scroll).setNegativeButton("取消",null).setPositiveButton("确定",null);
        if(!start)builder.setNeutralButton("清除",(d,w)->save.accept(-1));
        dialog=builder.show();
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v->confirm());
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            |WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        set(initial);
    }
    private void shortcut(LinearLayout parent,String label,int value){
        if(parent.getChildCount()>0)a.gap(parent,6);
        TextView b=a.button(label,GREEN,SOFT,14,()->set(value));
        b.setPadding(a.d(2),a.d(5),a.d(2),a.d(5));b.setMinHeight(a.d(48));
        if(!start && label.startsWith("+"))b.setContentDescription("开始后 30 分钟结束");
        parent.addView(b,a.flex());
    }
    private LinearLayout column(EditText e,boolean hours){
        LinearLayout col=a.box(false);
        String unit=hours?"小时":"分钟";
        TextView label=a.text(unit,13,SUB,true);label.setGravity(Gravity.CENTER);
        a.add(col,label,0);
        a.add(col,e,7);
        LinearLayout adjust=a.box(true);
        for(int dir:new int[]{-1,1}){
            TextView b=a.button(dir<0?"−":"＋",GREEN,BG,19,()->step(dir*(hours?60:1)));
            b.setContentDescription((dir<0?"减少":"增加")+"一"+unit);
            b.setMinHeight(a.d(48));b.setPadding(0,0,0,0);
            if(dir>0)a.gap(adjust,5);
            adjust.addView(b,a.flex());
        }
        a.add(col,adjust,6);
        return col;
    }
    private EditText field(String label,boolean hours){
        EditText e=new EditText(a);
        e.setSingleLine();e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setFilters(new InputFilter[]{new InputFilter.LengthFilter(2)});
        e.setContentDescription(label);e.setGravity(Gravity.CENTER);
        e.setTextSize(34);e.setTextColor(INK);e.setTypeface(Typeface.DEFAULT_BOLD);
        e.setPadding(0,a.d(6),0,a.d(6));e.setMinHeight(a.d(64));
        e.setSelectAllOnFocus(true);
        e.setOnClickListener(v->e.selectAll());
        e.setOnFocusChangeListener((v,on)->style(e,on));
        style(e,false);
        e.setImeOptions(hours?EditorInfo.IME_ACTION_NEXT:EditorInfo.IME_ACTION_DONE);
        e.setOnEditorActionListener((v,id,k)->{
            if(id==EditorInfo.IME_ACTION_NEXT){minute.requestFocus();minute.selectAll();return true;}
            if(id==EditorInfo.IME_ACTION_DONE){confirm();return true;}
            return false;
        });
        e.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int i,int n,int after){}
            public void onTextChanged(CharSequence s,int i,int n,int count){}
            public void afterTextChanged(Editable s){if(preview!=null)update();}
        });
        return e;
    }
    private void style(EditText e,boolean focused){
        GradientDrawable g=a.color(focused?SOFT:BG,12);
        if(focused)g.setStroke(a.d(2),GREEN);
        e.setBackground(g);
    }
    private int value(EditText e){
        try{return Integer.parseInt(e.getText().toString());}
        catch(NumberFormatException bad){return -1;}
    }
    private int read(){
        int h=value(hour),m=value(minute);
        return h<0||h>23||m<0||m>59?-1:h*60+m;
    }
    private void update(){
        int time=read();
        preview.setTextColor(time<0?RED:SUB);
        preview.setText(time<0?"小时填 00–23，分钟填 00–59":
            (useSchedule?"按计划日期  ":start?(time<=reference?"明天 ":"今天 "):(time<=reference?"次日 ":"当天 "))+clock(time)+(start?" 开始":" 结束"));
        if(dialog!=null)dialog.getButton(DialogInterface.BUTTON_POSITIVE).setEnabled(time>=0);
    }
    private void step(int delta){int n=read();if(n>=0)set((n+delta+1440)%1440);}
    private void set(int time){
        hour.setText(String.format(Locale.ROOT,"%02d",time/60));
        minute.setText(String.format(Locale.ROOT,"%02d",time%60));
        if(hour.hasFocus())hour.selectAll();
        if(minute.hasFocus())minute.selectAll();
    }
    private void confirm(){
        int n=read();
        if(n<0){update();return;}
        dialog.dismiss();save.accept(n);
    }
}
