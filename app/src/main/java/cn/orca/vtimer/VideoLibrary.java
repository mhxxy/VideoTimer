package cn.orca.vtimer;

import android.app.AlertDialog;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.*;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static cn.orca.vtimer.Panel.*;

/** Read-only MediaStore view. The selected URI goes through the usual import checks. */
final class VideoLibrary {
    private static final ExecutorService io=Executors.newFixedThreadPool(2);
    private static final Handler main=new Handler(Looper.getMainLooper());
    private static final Uri videos=MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
    private static final String[] columns={MediaStore.Video.Media._ID,OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,MediaStore.Video.Media.DURATION};
    static String sizeLabel(long bytes){
        if(bytes<0)return "大小未知";
        if(bytes<1000)return bytes+" B";
        if(bytes<1000000)return String.format(Locale.ROOT,"%.2f KB",bytes/1000d);
        if(bytes<1000000000)return String.format(Locale.ROOT,"%.2f MB",bytes/1000000d);
        return String.format(Locale.ROOT,"%.2f GB",bytes/1000000000d);
    }
    static void showSize(TextView target,String uri,String kind){
        ContentResolver resolver=target.getContext().getApplicationContext().getContentResolver();
        io.execute(()->{
            try(Cursor c=resolver.query(Uri.parse(uri),new String[]{OpenableColumns.SIZE},null,null,null)){
                if(c==null || !c.moveToFirst())return;
                int col=c.getColumnIndex(OpenableColumns.SIZE);
                if(col<0 || c.isNull(col))return;
                String size=sizeLabel(c.getLong(col));
                main.post(()->target.setText(kind+"  ·  "+size));
            }catch(RuntimeException unavailable){/* Optional metadata only. */}
        });
    }

    static final class Entry {
        final Uri uri;
        final String name,info;
        final boolean apk;
        Entry(Uri source,long id,String name,long bytes,long millis,boolean installer){
            this.uri=ContentUris.withAppendedId(source,id);
            apk=installer;
            this.name=name;
            long sec=millis/1000;
            String time=sec<=0?"":sec>=3600?String.format(Locale.ROOT,"%d:%02d:%02d",sec/3600,sec/60%60,sec%60):
                String.format(Locale.ROOT,"%02d:%02d",sec/60,sec%60);
            info=sizeLabel(bytes)+(apk?"    ·    安装包":time.isEmpty()?"":"    ·    "+time);
        }
    }
    static List<Entry> read(Cursor c){
        return read(c,videos,false);
    }
    static List<Entry> read(Cursor c,Uri source,boolean downloads){
        ArrayList<Entry> result=new ArrayList<>();
        int id=c.getColumnIndexOrThrow(columns[0]),name=c.getColumnIndexOrThrow(columns[1]);
        int size=c.getColumnIndex(columns[2]),duration=c.getColumnIndex(columns[3]);
        while(c.moveToNext() && !Thread.currentThread().isInterrupted()){
            String title=c.getString(name);
            if(TextUtils.isEmpty(title))title="视频 "+c.getLong(id);
            String lower=title.trim().toLowerCase(Locale.ROOT);
            boolean apk=lower.matches(".*\\.(apk|apks|xapk|aab|apkm)$");
            if(apk && !downloads)continue;
            if(!apk && !source.equals(videos) && !lower.matches(".*\\.(mp4|mov|m4v|mkv|avi|webm|wmv|mpg|3gp|ts|ogv|flv)$"))continue;
            result.add(new Entry(source,c.getLong(id),title,size<0||c.isNull(size)?-1:c.getLong(size),
                duration<0||c.isNull(duration)?0:c.getLong(duration),apk));
        }
        return result;
    }
    private final Panel a;
    private final List<Entry> rows=new ArrayList<>();
    private List<Entry> all=Collections.emptyList();
    private final Adapter adapter=new Adapter();
    private TextView caption;
    private EditText search;
    private boolean loaded,failed;
    private final boolean downloads;
    VideoLibrary(Panel activity,boolean downloads){a=activity;this.downloads=downloads;}
    void show(Consumer<Uri> select,Runnable fallback, Runnable more){
        LinearLayout body=a.box(false);
        body.setPadding(a.d(18),a.d(12),a.d(18),0);
        search=new EditText(a);search.setSingleLine();search.setHint("搜索视频文件名");
        search.setContentDescription("搜索视频文件名");
        search.setTextSize(15);search.setTextColor(INK);search.setHintTextColor(SUB);
        search.setPadding(a.d(12),a.d(9),a.d(12),a.d(9));search.setMinHeight(a.d(46));
        search.setBackground(a.color(BG,12));a.add(body,search,0);
        caption=a.text("正在读取视频…",13,SUB,false);
        caption.setPadding(0,a.d(8),0,a.d(8));a.add(body,caption,2);
        ListView list=new ListView(a);list.setOverScrollMode(View.OVER_SCROLL_NEVER);
        list.setContentDescription("可选视频");
        list.setAdapter(adapter);list.setDivider(null);
        int height=Math.min(a.d(390),a.getResources().getDisplayMetrics().heightPixels/2);
        body.addView(list,new LinearLayout.LayoutParams(MATCH,height,1));
        AlertDialog dialog=new AlertDialog.Builder(a).setTitle(downloads?"下载 · Download":"手机视频").setView(body)
            .setNegativeButton("取消",null).setPositiveButton("系统文件",(d,w)->fallback.run()).create();
        if(more!=null)a.add(body,a.button("授权更多视频",GREEN,SOFT,14,()->{dialog.dismiss();more.run();}),1);
        list.setOnItemClickListener((l,v,pos,id)->{
            Entry e=rows.get(pos);if(e.apk)return;
            dialog.dismiss();select.accept(e.uri);
        });
        search.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int i,int n,int after){}
            public void onTextChanged(CharSequence s,int i,int n,int count){}
            public void afterTextChanged(Editable s){filter();}
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            |WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.show();
        ContentResolver resolver=a.getApplicationContext().getContentResolver();
        Future<?> job=io.submit(()->{
            List<Entry> entries=null;
            boolean older=downloads && Build.VERSION.SDK_INT<29;
            Uri source=older?MediaStore.Files.getContentUri("external"):videos;
            String where=downloads?(older?"_data LIKE ?":"relative_path LIKE ?"):null;
            String[] params=downloads?new String[]{older?Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS).getAbsolutePath()+"/%":"Download/%"}:null;
            try(Cursor c=resolver.query(source,columns,where,params,MediaStore.Video.Media.DATE_ADDED+" DESC, _id DESC")){
                if(c!=null)entries=read(c,source,downloads);
            }catch(RuntimeException denied){/* Keep the system picker available. */}
            final List<Entry> result=entries;
            main.post(()->{
                if(!dialog.isShowing()||a.isDestroyed()||a.isFinishing())return;
                loaded=true;failed=result==null;
                if(!failed)all=result;
                filter();
            });
        });
        dialog.setOnDismissListener(di->job.cancel(true));
    }
    private void filter(){
        if(!loaded)return;
        String q=search.getText().toString().trim().toLowerCase(Locale.ROOT);
        rows.clear();
        for(Entry e:all)if(q.isEmpty()||e.name.toLowerCase(Locale.ROOT).contains(q))rows.add(e);
        caption.setText(failed?"无法读取，请点「系统文件」":rows.isEmpty()?
            "没有找到视频，请点「系统文件」":downloads?"最近下载  ·  点选视频添加":"最近添加  ·  "+rows.size()+" 个视频");
        adapter.notifyDataSetChanged();
    }
    private final class Adapter extends BaseAdapter {
        @Override public int getCount(){return rows.size();}
        @Override public Entry getItem(int n){return rows.get(n);}
        @Override public boolean areAllItemsEnabled(){return false;}
        @Override public boolean isEnabled(int n){return !getItem(n).apk;}
        @Override public long getItemId(int n){return n;}
        @Override public View getView(int n,View reused,ViewGroup parent){
            LinearLayout row=(LinearLayout)reused;
            if(row==null){
                row=a.box(true);row.setMinimumHeight(a.d(70));
                row.addView(a.new Symbol(0),a.lp(a.d(38),a.d(38)));a.gap(row,10);
                LinearLayout lines=a.box(false);TextView name=a.text("",15,INK,true);
                name.setSingleLine();name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                a.add(lines,name,0);a.add(lines,a.text("",13,SUB,false),5);
                row.addView(lines,a.flex());a.gap(row,7);row.addView(a.text("＋",20,GREEN,true));
            }
            LinearLayout lines=(LinearLayout)row.getChildAt(2);
            Entry e=getItem(n);
            row.setAlpha(e.apk?.6f:1f);
            ((TextView)row.getChildAt(4)).setText(e.apk?"":"＋");
            ((TextView)lines.getChildAt(0)).setText(e.name);
            ((TextView)lines.getChildAt(1)).setText(e.info);
            return row;
        }
    }
}
