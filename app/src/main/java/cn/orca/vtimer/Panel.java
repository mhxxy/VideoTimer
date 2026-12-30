package cn.orca.vtimer;

import android.app.Activity;
import android.graphics.*;
import android.graphics.drawable.*;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.util.Locale;

abstract class Panel extends Activity {
    static final int INK=0xFF142D2B, SUB=0xFF526964, GREEN=0xFF00765C, MINT=0xFF80EAC4,
            SOFT=0xFFE4F6EF, PAPER=0xFFFFFFFF, BG=0xFFF2F5F4, LINE=0xFFE3EAE7, DARK=0xFF103938, RED=0xFFAF402F;
    static final int MATCH=-1, WRAP=-2;
    int d(float n){return (int)(n*getResources().getDisplayMetrics().density+.5f);}
    static String clock(int n){return String.format(Locale.ROOT,"%02d:%02d",n/60,n%60);}
    GradientDrawable color(int fill,int radius){
        GradientDrawable g=new GradientDrawable();g.setCornerRadius(d(radius));g.setColor(fill);return g;
    }
    void clickable(View v,int fill,int radius,Runnable action){
        v.setClickable(true);v.setFocusable(true);
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(0x290D9374),color(fill,radius),color(PAPER,radius)));
        v.setOnClickListener(button->action.run());
    }
    LinearLayout box(boolean horizontal){
        LinearLayout l=new LinearLayout(this);
        l.setOrientation(horizontal?LinearLayout.HORIZONTAL:LinearLayout.VERTICAL);
        if(horizontal)l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }
    LinearLayout.LayoutParams lp(int w,int h){return new LinearLayout.LayoutParams(w,h);}
    LinearLayout.LayoutParams flex(){return new LinearLayout.LayoutParams(0,WRAP,1);}
    void add(LinearLayout parent, View v,int space){
        LinearLayout.LayoutParams p=lp(MATCH,WRAP);p.topMargin=d(space);parent.addView(v,p);
    }
    void gap(LinearLayout parent,int n){parent.addView(new Space(this),lp(d(n),d(n)));}
    void line(LinearLayout p){p.addView(block(LINE,0),lp(MATCH,Math.max(1,d(.7f))));}
    View block(int bg,int radius){View v=new View(this);v.setBackground(color(bg,radius));return v;}
    TextView text(String s,int sp,int c,boolean bold){
        TextView t=new TextView(this);t.setTextSize(sp);t.setTextColor(c);t.setText(s);t.setGravity(Gravity.CENTER_VERTICAL);
        if(bold)t.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        t.setIncludeFontPadding(false);t.setLineSpacing(d(2),1);return t;
    }
    TextView button(String s,int fg,int bg,int size,Runnable action){
        TextView t=text(s,size,fg,true);t.setGravity(Gravity.CENTER);t.setMinHeight(d(46));
        t.setPadding(d(10),d(8),d(10),d(8));clickable(t,bg,13,action);return t;
    }
    LinearLayout card(LinearLayout parent,String s){
        LinearLayout p=box(false);p.setPadding(d(16),d(14),d(16),d(12));
        GradientDrawable shape=color(PAPER,18);shape.setStroke(Math.max(1,d(.7f)),LINE);p.setBackground(shape);
        add(parent,p,12);
        if(!s.isEmpty()){TextView title=text(s,17,INK,true);title.setPadding(0,d(1),0,d(5));p.addView(title);}
        return p;
    }
    void option(LinearLayout p,String label,String value,boolean set,Runnable click){
        LinearLayout row=box(true);row.setMinimumHeight(d(52));row.setPadding(0,d(6),0,d(6));
        TextView key=text(label,15,INK,false);
        TextView val=text(value,15,set?GREEN:SUB,set);
        val.setMaxLines(2);val.setGravity(Gravity.CENTER_VERTICAL|Gravity.END);val.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(key);gap(row,12);row.addView(val,flex());gap(row,9);
        row.addView(text("›",22,0xFF849994,false));clickable(row,0,10,click);p.addView(row,lp(MATCH,WRAP));
    }
    void check(LinearLayout p,String label,boolean enabled,Runnable toggle){
        LinearLayout row=box(true);row.setMinimumHeight(d(49));
        row.addView(text(label,15,INK,false),flex());
        Switch sw=new Switch(this);sw.setChecked(enabled);sw.setClickable(false);sw.setFocusable(false);
        sw.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);row.addView(sw);
        row.setContentDescription(label+(enabled?"，已开启":"，已关闭"));
        clickable(row,0,9,toggle);p.addView(row,lp(MATCH,WRAP));
    }
    void tabs(LinearLayout p,String[] labels,int selected,java.util.function.IntConsumer set){
        LinearLayout row=box(true);row.setPadding(d(4),d(4),d(4),d(4));row.setBackground(color(BG,14));
        for(int i=0;i<labels.length;i++){
            final int n=i; boolean on=selected==i;
            TextView t=button(labels[i],on?GREEN:SUB,on?PAPER:0,14,()->set.accept(n));
            t.setPadding(d(3),d(8),d(3),d(8));t.setMinHeight(d(40));t.setSelected(on);
            row.addView(t,flex());
        }
        add(p,row,7);gap(p,5);
    }
    void hint(LinearLayout p,String s){
        TextView t=text(s,13,SUB,false);t.setPadding(0,d(5),0,d(8));t.setLineSpacing(d(4),1f);
        add(p,t,0);
    }
    TextView badge(String label,int fg,int bg,int width){
        TextView v=text(label,14,fg,true);v.setGravity(Gravity.CENTER);
        v.setBackground(color(bg,width/2));v.setMinWidth(d(width));v.setMinHeight(d(width));return v;
    }
    /** Draw uncluttered source and output symbols at native screen density. */
    class Symbol extends View {
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        final int icon;
        Symbol(int icon){super(Panel.this);this.icon=icon;setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);}
        @Override protected void onDraw(Canvas c){
            c.save();c.scale(getWidth()/48f,getHeight()/48f);
            paint.setColor(SOFT);paint.setStyle(Paint.Style.FILL);c.drawRoundRect(0,0,48,48,14,14,paint);
            paint.setStrokeJoin(Paint.Join.ROUND);paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(GREEN);paint.setStrokeWidth(2f);paint.setStyle(Paint.Style.STROKE);
            if(icon==0){
                Path f=new Path();f.moveTo(12,21);f.lineTo(12,15);f.lineTo(21,15);
                f.lineTo(24,18);f.lineTo(36,18);f.lineTo(36,32);f.quadTo(36,34,34,34);
                f.lineTo(14,34);f.quadTo(12,34,12,32);f.close();c.drawPath(f,paint);
                c.drawLine(12,22,36,22,paint);
            }else if(icon==2){
                c.drawRoundRect(16,10,32,38,3,3,paint);c.drawLine(22,34,26,34,paint);
            }else{
                c.drawRoundRect(10,13,38,32,3,3,paint);
                if(icon==1){c.drawLine(24,32,24,36,paint);c.drawLine(18,36,30,36,paint);}
                Path p=new Path();p.moveTo(21,18);p.lineTo(29,22.5f);p.lineTo(21,27);p.close();
                paint.setStyle(Paint.Style.FILL);c.drawPath(p,paint);
            }
            c.restore();
        }
    }
    class Dial extends View {
        final Paint pen=new Paint(Paint.ANTI_ALIAS_FLAG);
        Dial(){super(Panel.this);setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);}
        @Override protected void onDraw(Canvas c){
            float w=getWidth()/2f;c.translate(w,getHeight()/2f);
            float r=w*.88f;
            pen.setStyle(Paint.Style.STROKE);pen.setStrokeCap(Paint.Cap.ROUND);pen.setStrokeWidth(d(3.2f));
            pen.setColor(0x355DEAC1);c.drawCircle(0,0,r,pen);
            pen.setColor(MINT);c.drawArc(-r,-r,r,r,-90,250,false,pen);
            pen.setStrokeWidth(d(1));
            for(int i=0;i<24;i++){pen.setColor(i%6==0?0xEEFFFFFF:0x559EF2D7);c.drawLine(0,-r+d(5),0,-r+d(i%6==0?10:7),pen);c.rotate(15);}
            pen.setStyle(Paint.Style.FILL);pen.setColor(PAPER);
            Path path=new Path();path.moveTo(-r*.21f,-r*.31f);path.lineTo(r*.34f,0);path.lineTo(-r*.21f,r*.31f);path.close();
            c.drawPath(path,pen);
        }
    }
}
