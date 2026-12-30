package cn.orca.vtimer;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ListView;
import android.widget.TextView;
import java.time.Duration;
import java.util.UUID;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, manifest=Config.NONE, qualifiers="zh-rCN-w320dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public final class PhotoHistoryActivityTest {
    private Context app;

    @Before public void setUp(){
        app=RuntimeEnvironment.getApplication();
        app.getSharedPreferences("picture-history",0).edit().clear().commit();
    }
    private PhotoLog begin(String name){
        return PhotoLog.begin(app,new PhotoPlan(app,name,UUID.randomUUID().toString(),
            name+".png","uuid:"+name,name+"电视","",480,1140,true,"v1"));
    }
    private static View find(View root,String label){
        if(root instanceof TextView && label.contentEquals(((TextView)root).getText()))return root;
        if(root instanceof ViewGroup){
            ViewGroup group=(ViewGroup)root;
            for(int i=0;i<group.getChildCount();i++){
                View match=find(group.getChildAt(i),label);
                if(match!=null)return match;
            }
        }
        return null;
    }
    private static void tap(View root,String label){
        View v=find(root,label);
        assertNotNull(label,v);
        while(!v.isClickable() && v.getParent() instanceof View)v=(View)v.getParent();
        assertTrue(v.performClick());
        shadowOf(Looper.getMainLooper()).idle();
    }
    private static void tick(){
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
    }

    @Test public void detailUpdatesWhileVisibleAndOnlyAllowsDeletingAnArchivedEntry(){
        try(ActivityController<PhotoHistoryActivity> screen=Robolectric.buildActivity(PhotoHistoryActivity.class).setup()){
            View root=screen.get().findViewById(android.R.id.content);
            assertNotNull(find(root,"暂无展示日志"));
            PhotoLog log=begin("前台");
            log.state("正在展示图片");
            tick();
            assertNotNull(find(root,"展示中"));
            assertNotNull(find(root,"计划时段  08:00 – 19:00"));
            tap(root,"前台.png");
            assertNotNull(find(root,"展示过程"));
            assertNull(find(root,"删除记录"));
            log.state("视频优先 · 播完恢复图片");
            tick();
            assertNotNull(find(root,"视频优先"));
            log.state("正在展示图片");
            tick();
            assertNotNull(find(root,"恢复展示图片"));
            assertNull(find(root,"删除记录"));
            log.finish(true,false);
            tick();
            assertNotNull(find(root,"时段结束"));
            tap(root,"删除记录");
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(1,PhotoLog.list(app).size());
            tap(root,"删除记录");
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(PhotoLog.list(app).isEmpty());
            assertNotNull(find(root,"暂无展示日志"));
        }
    }

    @Test public void filterAndDetailSurviveRotationAndBack(){
        PhotoLog archive=begin("会议室");
        archive.state("正在展示图片");
        archive.finish(true,false);
        begin("大厅");
        try(ActivityController<PhotoHistoryActivity> screen=Robolectric.buildActivity(PhotoHistoryActivity.class).setup()){
            View root=screen.get().findViewById(android.R.id.content);
            assertNotNull(find(root,"进行中"));
            assertNotNull(find(root,"历史记录"));
            tap(root,"全部电视");
            ListView choices=ShadowAlertDialog.getLatestAlertDialog().getListView();
            assertEquals("会议室电视",choices.getItemAtPosition(2));
            choices.performItemClick(null,2,2);
            assertNull(find(root,"大厅.png"));
            tap(root,"会议室.png");
            screen.recreate();
            root=screen.get().findViewById(android.R.id.content);
            assertNotNull(find(root,"展示详情"));
            screen.get().onBackPressed();
            assertNotNull(find(root,"会议室.png"));
            assertNull(find(root,"大厅.png"));
            tap(root,"会议室电视");
            ShadowAlertDialog.getLatestAlertDialog().getListView().performItemClick(null,0,0);
            assertNotNull(find(root,"大厅.png"));
        }
    }

    @Test public void previousProcessWithoutEndIsNotCalledCompleted()throws Exception{
        begin("入口").state("正在展示图片");
        String id=PhotoLog.list(app).get(0).id;
        SharedPreferences store=app.getSharedPreferences("picture-history",0);
        JSONObject data=new JSONObject(store.getString(id,"{}")).put("process","previous");
        store.edit().putString(id,data.toString()).commit();
        try(ActivityController<PhotoHistoryActivity> screen=Robolectric.buildActivity(PhotoHistoryActivity.class).setup()){
            View root=screen.get().findViewById(android.R.id.content);
            assertNotNull(find(root,"结果未知"));
            assertNull(find(root,"进行中"));
            tap(root,"入口.png");
            assertNotNull(find(root,"手机未记录结束时间，无法确认最后的展示情况。"));
            assertNull(find(root,"时段结束"));
        }
    }
}
