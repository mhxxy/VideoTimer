package cn.orca.vtimer;

import android.app.AlertDialog;
import android.content.Context;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.time.Duration;
import java.util.UUID;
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
@Config(sdk=35,qualifiers="zh-rCN-w320dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public final class MixedHistoryTest {
    private Context app;

    @Before public void setUp(){
        app=RuntimeEnvironment.getApplication();
        for(String store:new String[]{"picture-history","execution_live","execution_past"})
            app.getSharedPreferences(store,0).edit().clear().commit();
    }
    private PhotoLog picture(String name){
        return PhotoLog.begin(app,new PhotoPlan(app,name,UUID.randomUUID().toString(),
            name+".png","uuid:"+name,name+"电视","",480,1140,true,"v1"));
    }
    private void completedVideo(){
        Plan plan=new Plan();
        plan.tv=true;plan.tvId="a";plan.tvName="客厅";plan.tvLocation="";
        plan.items.add(new Plan.Item("content://movies/1","Orca.mp4"));
        ExecutionLog log=ExecutionLog.begin(app,plan,System.currentTimeMillis());
        log.tv("正在「客厅」播放第 1 遍");
        log.finish("电视已播完 1 遍，投放已结束",false);
    }
    private static View find(View v,String label,boolean exact){
        if(v instanceof TextView){
            String value=((TextView)v).getText().toString();
            if(exact?value.equals(label):value.contains(label))return v;
        }
        if(v instanceof ViewGroup){
            ViewGroup parent=(ViewGroup)v;
            for(int i=0;i<parent.getChildCount();i++){
                View hit=find(parent.getChildAt(i),label,exact);
                if(hit!=null)return hit;
            }
        }
        return null;
    }
    private static void tap(View root,String label){
        View v=find(root,label,true);
        assertNotNull(label,v);
        while(!v.isClickable() && v.getParent() instanceof View)v=(View)v.getParent();
        assertTrue(v.performClick());
    }
    private static void visible(View root,String... labels){
        for(String label:labels)assertNotNull(label,find(root,label,false));
    }
    private static void refresh(){
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
    }

    @Test public void livePictureSharesHistoryWithVideoAndMovesToCompletedOnCutoff(){
        completedVideo();
        try(ActivityController<HistoryActivity> ui=Robolectric.buildActivity(HistoryActivity.class).setup()){
            View root=ui.get().findViewById(android.R.id.content);
            PhotoLog log=picture("门厅");
            log.state("等待电视上线 · 自动重试");
            refresh();
            visible(root,"Orca.mp4","门厅.png","门厅电视","08:00","19:00");
            tap(root,"进行中");
            assertNull(find(root,"Orca.mp4",false));
            tap(root,"详情  ›");
            visible(root,"展示详情","展示过程","进行中","等待电视上线");
            assertNull(find(root,"删除记录",true));
            log.state("正在展示图片");
            log.state("视频优先 · 播完恢复图片");
            refresh();
            visible(root,"进行中","视频优先");
            log.state("正在展示图片");
            log.finish(true,false);
            refresh();
            visible(root,"已完成","恢复展示图片","删除记录");
            ui.get().onBackPressed();
            assertNull(find(root,"门厅.png",false));
            tap(root,"已完成");
            visible(root,"Orca.mp4","门厅.png");
            assertEquals(1,PhotoLog.list(app).size());
            assertEquals(1,ExecutionLog.rows(app).size());
        }
    }

    @Test public void noConfirmationEarlyExitAndUnconfirmedStopAreNotSuccessfulWindows(){
        picture("未上线").finish(true,false);
        PhotoLog early=picture("提前");
        early.state("正在展示图片");
        early.finish(false,false);
        PhotoLog unknown=picture("未停止");
        unknown.state("正在展示图片");
        unknown.unconfirmedStop("电视未确认停止");
        unknown.finish(true,false);
        try(ActivityController<HistoryActivity> ui=Robolectric.buildActivity(HistoryActivity.class).setup()){
            View root=ui.get().findViewById(android.R.id.content);
            tap(root,"已完成");
            assertNull(find(root,".png",false));
            tap(root,"异常");
            visible(root,"未上线.png","提前.png","未停止.png");
        }
    }

    @Test public void deleteBothArchivesButKeepThePictureThatWasRunningWhenSelecting(){
        completedVideo();
        PhotoLog old=picture("旧图");
        old.state("正在展示图片");old.finish(true,false);
        PhotoLog ongoing=picture("新图");
        ongoing.state("正在展示图片");
        try(ActivityController<HistoryActivity> ui=Robolectric.buildActivity(HistoryActivity.class).setup()){
            View root=ui.get().findViewById(android.R.id.content);
            tap(root,"选择");
            visible(root,"不可选");
            tap(root,"全选（2）");
            tap(root,"删除（2）");
            ongoing.finish(true,false);
            refresh();
            assertTrue(ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick());
            refresh();
            assertTrue(ExecutionLog.rows(app).isEmpty());
            assertEquals(1,PhotoLog.list(app).size());
            assertEquals("新图.png",PhotoLog.list(app).get(0).name);
            visible(root,"新图.png");
            assertNull(find(root,"旧图.png",false));
        }
    }

    @Test public void deletingOnePictureFromItsDetailLeavesTheVideoAndActivePictureAlone(){
        completedVideo();
        PhotoLog archived=picture("午间");
        archived.state("正在展示图片");archived.finish(true,false);
        picture("大堂").state("正在展示图片");
        try(ActivityController<HistoryActivity> ui=Robolectric.buildActivity(HistoryActivity.class).setup()){
            View root=ui.get().findViewById(android.R.id.content);
            tap(root,"午间.png");
            ui.recreate();root=ui.get().findViewById(android.R.id.content);
            visible(root,"展示详情","午间.png","已完成");
            tap(root,"删除记录");
            assertTrue(ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick());
            refresh();
            assertNull(find(root,"午间.png",false));
            visible(root,"大堂.png","Orca.mp4");
            assertEquals(1,PhotoLog.list(app).size());
            assertTrue(PhotoLog.list(app).get(0).active);
            assertEquals(ExecutionLog.State.DONE,ExecutionLog.rows(app).get(0).state);
        }
    }
}
