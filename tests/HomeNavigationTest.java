package cn.orca.vtimer;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.junit.After;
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
import org.robolectric.shadows.ShadowAlarmManager;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** User-visible home navigation, including the small phone layout and activity recreation. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE,qualifiers="zh-rCN-w320dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public final class HomeNavigationTest {
    private Context app;

    @Before public void prepare(){
        app=RuntimeEnvironment.getApplication();
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        clear();
    }
    @After public void clear(){
        Schedule.cancel(app);
        Plan.store(app).edit().clear().commit();
        app.getSharedPreferences("daily-picture",0).edit().clear().commit();
        app.getSharedPreferences("picture-history",0).edit().clear().commit();
    }
    private static void collect(View v,List<TextView> out){
        if(v.getVisibility()!=View.VISIBLE)return;
        if(v instanceof TextView)out.add((TextView)v);
        if(v instanceof ViewGroup){
            ViewGroup group=(ViewGroup)v;
            for(int i=0;i<group.getChildCount();i++)collect(group.getChildAt(i),out);
        }
    }
    private static List<TextView> visible(MainActivity a){
        List<TextView> rows=new ArrayList<>();
        collect(a.findViewById(android.R.id.content),rows);
        return rows;
    }
    private static View find(MainActivity a,String label){
        for(TextView v:visible(a))if(label.contentEquals(v.getText()))return v;
        return null;
    }
    private static void tap(MainActivity a,String label){
        View node=find(a,label);
        assertNotNull(label,node);
        while(!node.isClickable() && node.getParent() instanceof View)node=(View)node.getParent();
        assertTrue(label,node.isEnabled() && node.performClick());
        shadowOf(Looper.getMainLooper()).idle();
    }
    private static List<String> labels(MainActivity a){
        List<String> labels=new ArrayList<>();
        for(TextView v:visible(a))labels.add(v.getText().toString());
        return labels;
    }
    private static void home(MainActivity a){
        List<String> labels=labels(a);
        int photo=labels.indexOf("图片投放"),video=labels.indexOf("视频投放"),plans=labels.indexOf("已预约的计划");
        assertTrue(labels.toString(),photo>=0 && video>photo && plans>video);
        assertNull(find(a,"选择视频"));
        assertNull(find(a,"＋ 新建视频计划"));
        assertEquals(1,Collections.frequency(labels,"执行记录"));
        assertEquals(1,Collections.frequency(labels,"使用帮助"));
        assertNull(find(a,"‹ 返回"));
    }
    private static void videoList(MainActivity a){
        List<String> labels=labels(a);
        List<String> header=Arrays.asList("‹ 返回","视频投放","使用帮助");
        assertTrue(labels.toString(),labels.size()>=header.size());
        assertEquals(header,labels.subList(0,header.size()));
        for(String label:header)assertEquals(label,1,Collections.frequency(labels,label));
        TextView title=(TextView)find(a,"视频投放");
        assertEquals(Gravity.CENTER_HORIZONTAL,title.getGravity()&Gravity.HORIZONTAL_GRAVITY_MASK);
        assertNull(find(a,"返回首页"));
        assertNull(find(a,"执行记录"));
        assertNotNull(find(a,"＋ 新建视频计划"));
    }
    private static Plan selected(){
        Plan p=new Plan();
        p.items.add(new Plan.Item("content://example/clip","Orca.mp4"));
        p.tv=true;
        p.tvName="会议室电视";
        p.tvId="uuid:meeting";
        p.tvLocation="http://192.168.8.21/description.xml";
        return p;
    }

    @Test public void emptyHomeSeparatesPhotoVideoAndReservationsAcrossRecreation(){
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            home(a);
            tap(a,"图片投放");
            assertEquals(PhotoListActivity.class.getName(),shadowOf(a).getNextStartedActivity().getComponent().getClassName());
            tap(a,"视频投放");
            videoList(a);
            assertNull(find(a,"选择视频"));
            assertNull(find(a,"沿用上次选择"));
            tap(a,"使用帮助");
            AlertDialog help=ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(help);
            assertTrue(help.isShowing());
            assertEquals("快速上手",help.getListView().getItemAtPosition(0));
            help.dismiss();
            ui.recreate();
            a=ui.get();
            videoList(a);
            tap(a,"‹ 返回");
            home(a);
            tap(a,"执行记录");
            assertEquals(HistoryActivity.class.getName(),shadowOf(a).getNextStartedActivity().getComponent().getClassName());
            tap(a,"视频投放");
            tap(a,"＋ 新建视频计划");
            assertNotNull(find(a,"选择视频"));
            assertNotNull(find(a,"浏览手机视频"));
            tap(a,"我的计划");
            home(a);
            assertTrue(Schedule.list(app).isEmpty());
            assertTrue(PhotoSchedule.list(app).isEmpty());
        }
    }

    @Test public void homeUsesTheActualPhotoDaysAndLinksToSharedHistory(){
        PhotoPlan photo=new PhotoPlan(app,"pic",UUID.randomUUID().toString(),"周末.png",
            "uuid:lobby","门厅电视","http://192.168.8.22/description.xml",480,1140,true,"rev",true,96);
        app.getSharedPreferences("daily-picture",0).edit().putString(photo.id,photo.json()).commit();
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            home(a);
            assertNotNull(find(a,"图片"));
            assertNotNull(find(a,"周六、周日"));
            assertNotNull(find(a,"08:00  –  19:00"));
            assertNotNull(find(a,"周末.png"));
            tap(a,"执行记录");
            assertEquals(HistoryActivity.class.getName(),shadowOf(a).getNextStartedActivity().getComponent().getClassName());
            assertEquals(photo.json(),PhotoSchedule.get(app,photo.id).json());
        }
    }

    private AlertDialog openDeletePicture(MainActivity a,PhotoPlan photo){
        String label="删除图片计划 "+photo.tvName+" "+photo.name;
        for(TextView button:visible(a)){
            if(!label.equals(button.getContentDescription()))continue;
            assertEquals("删除",button.getText().toString());
            assertTrue(button.performClick());
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(dialog.isShowing());
            String message=shadowOf(dialog).getMessage().toString();
            assertTrue(message.contains(photo.tvName));
            assertTrue(message.contains(photo.name));
            return dialog;
        }
        throw new AssertionError(label);
    }

    @Test public void homeDeletePictureConfirmsAndOnlyRemovesTheSelectedPlan() throws Exception {
        Plan video=selected();
        video.startMinute=522;video.daily=true;video.days=31;
        long next=Schedule.arm(app,video);
        String saved=Schedule.list(app).get(0).toJson();
        PhotoPlan target=new PhotoPlan(app,"meeting",UUID.randomUUID().toString(),"会议.png",
            video.tvId,video.tvName,video.tvLocation,510,1140,true,"rev",true,31);
        PhotoPlan other=new PhotoPlan(app,"side",UUID.randomUUID().toString(),"侧厅.png",
            "uuid:side","侧厅电视","http://192.168.8.23/description.xml",480,1140,true,"rev2");
        app.getSharedPreferences("daily-picture",0).edit()
            .putString(target.id,target.json()).putString(other.id,other.json()).commit();
        PhotoLog log=PhotoLog.begin(app,target);
        log.state("正在展示图片");log.finish(true,false);
        String record=PhotoLog.list(app).get(0).id;
        target.image.getParentFile().mkdirs();
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            assertTrue(target.image.createNewFile());
            assertTrue(target.movie.createNewFile());
            assertTrue(other.image.createNewFile());
            assertEquals(3,Collections.frequency(labels(a),"删除"));
            openDeletePicture(a,target).getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(target.json(),PhotoSchedule.get(app,target.id).json());
            assertTrue(target.image.exists() && target.movie.exists());
            openDeletePicture(a,target).getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertNull(shadowOf(a).getNextStartedActivity());
            assertNull(PhotoSchedule.get(app,target.id));
            assertNull(find(a,target.name));
            assertFalse(target.image.exists() || target.movie.exists());
            assertTrue(other.image.exists());
            assertEquals(other.json(),PhotoSchedule.get(app,other.id).json());
            assertEquals(2,Collections.frequency(labels(a),"删除"));
            assertEquals(saved,Schedule.list(app).get(0).toJson());
            assertEquals(next,Schedule.next(app,video.id));
            assertEquals(record,PhotoLog.list(app).get(0).id);
            tap(a,other.name);
            assertEquals(PhotoListActivity.class.getName(),shadowOf(a).getNextStartedActivity().getComponent().getClassName());
        }finally{
            target.removeMedia();other.removeMedia();
        }
    }

    @Test public void oldConfirmationCannotRemoveAnUpdatedPhotoPlan()throws Exception{
        PhotoPlan photo=new PhotoPlan(app,"entry",UUID.randomUUID().toString(),"入口.png",
            "uuid:entry","入口电视","",480,1140,true,"rev");
        app.getSharedPreferences("daily-picture",0).edit().putString(photo.id,photo.json()).commit();
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            AlertDialog dialog=openDeletePicture(ui.get(),photo);
            PhotoSchedule.enable(app,photo.id,false);
            String paused=PhotoSchedule.get(app,photo.id).json();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(paused,PhotoSchedule.get(app,photo.id).json());
            assertNull(find(ui.get(),photo.name));
        }
    }

    @Test public void previousSelectionIsOptionalAndNewVideoStartsWithAnEmptyDraft(){
        Plan last=selected();
        last.save(app);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            home(a);
            tap(a,"视频投放");
            tap(a,"沿用上次选择");
            assertNotNull(find(a,"Orca.mp4"));
            tap(a,"下一步 · 选择设备");
            ui.recreate();
            a=ui.get();
            assertNotNull(find(a,"选择播放设备"));
            a.onBackPressed();
            assertNotNull(find(a,"Orca.mp4"));
            tap(a,"我的计划");
            home(a);
            tap(a,"视频投放");
            tap(a,"＋ 新建视频计划");
            assertNull(find(a,"Orca.mp4"));
            assertNotNull(find(a,"浏览手机视频"));
            assertEquals(last.toJson(),Plan.load(app).toJson());
            assertTrue(Schedule.list(app).isEmpty());
        }
    }

    @Test public void videoNotificationAndHomeKeepBothReservationsAndTheirSettings(){
        Plan p=selected();
        p.startMinute=522;
        p.daily=true;
        p.days=31;
        p.additional.add(749);
        p.additional.add(1112);
        p.setRepeatCount(2);
        p.adjustCount(1112,1);
        long next=Schedule.arm(app,p);
        String saved=Schedule.list(app).get(0).toJson();
        PhotoPlan photo=new PhotoPlan(app,"pic",UUID.randomUUID().toString(),"门厅.png",
            "uuid:lobby","门厅电视","http://192.168.8.22/description.xml",480,1140,true,"rev");
        PhotoPlan paused=new PhotoPlan(app,"paused",UUID.randomUUID().toString(),"暂停.png",
            "uuid:side","侧厅电视","http://192.168.8.23/description.xml",480,1140,false,"revision");
        app.getSharedPreferences("daily-picture",0).edit()
            .putString(photo.id,photo.json()).putString(paused.id,paused.json()).commit();
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            home(a);
            assertNotNull(find(a,"修改计划"));
            assertNotNull(find(a,"复制到其他电视"));
            assertNotNull(find(a,"门厅电视"));
            assertNull(find(a,"侧厅电视"));
            tap(a,"门厅.png");
            assertEquals(PhotoListActivity.class.getName(),shadowOf(a).getNextStartedActivity().getComponent().getClassName());
            tap(a,"视频投放");
            videoList(a);
            assertNull(find(a,"门厅电视"));
            a.onBackPressed();
            home(a);
            a.onNewIntent(new Intent(MainActivity.SHOW_CASTS));
            videoList(a);
            assertNotNull(find(a,"修改计划"));
            assertNull(find(a,"图片投放"));
            ui.recreate();
            videoList(ui.get());
            tap(ui.get(),"‹ 返回");
            home(ui.get());
            assertEquals(1,Schedule.list(app).size());
            assertEquals(next,Schedule.next(app,p.id));
            assertEquals(saved,Schedule.list(app).get(0).toJson());
            assertEquals(2,PhotoSchedule.list(app).size());
            assertEquals(photo.json(),PhotoSchedule.get(app,photo.id).json());
            assertEquals(paused.json(),PhotoSchedule.get(app,paused.id).json());
        }
    }
}
