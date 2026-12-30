package cn.orca.vtimer;

import android.app.AlarmManager;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.time.LocalTime;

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
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowAlarmManager;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Regression checks for the three-step wizard, including plans saved by older releases. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, qualifiers="zh-rCN-w393dp-h851dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public final class WizardTest {
    private static final String URI = "content://com.android.providers.media.documents/document/video%3A99";
    private static final String NAME = "演示课.mp4";
    private static final String TV_ID = "uuid:living-room";
    private static final String TV_LOCATION = "http://192.168.8.20:8192/upnp/description.xml";
    private Context app;

    @Before public void before() {
        app = RuntimeEnvironment.getApplication();
        Plan.store(app).edit().clear().commit();
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
    }

    @After public void after() {
        Schedule.cancel(app);
        Plan.store(app).edit().clear().commit();
    }

    private static Plan singleTvVideo() {
        Plan p = new Plan();
        p.items.add(new Plan.Item(URI, NAME));
        p.tv = true;
        p.tvId = TV_ID;
        p.tvName = "客厅电视";
        p.tvLocation = TV_LOCATION;
        return p;
    }

    private static Plan draft(MainActivity activity) throws Exception {
        Field field = MainActivity.class.getDeclaredField("draft");
        field.setAccessible(true);
        return (Plan) field.get(activity);
    }

    private static View find(View view, String text) {
        if (view.getVisibility() != View.VISIBLE) return null;
        if (text == null && view instanceof ScrollView) return view;
        if (view instanceof TextView && ((TextView) view).getText().toString().equals(text)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View root(MainActivity activity) {
        return activity.findViewById(android.R.id.content);
    }

    private static void assertPage(MainActivity activity) {
        ScrollView scroll = (ScrollView) find(root(activity), null);
        assertNotNull("Missing scrollable wizard body", scroll);
        assertEquals(View.OVER_SCROLL_NEVER, scroll.getOverScrollMode());
        assertEquals(1, scroll.getChildCount());
    }

    private static void openWizard(MainActivity activity,boolean reuse) {
        tap(activity,"视频投放");
        tap(activity,reuse?"沿用上次选择":"＋ 新建视频计划");
    }

    private static void tap(MainActivity activity, String text) {
        View button = find(root(activity), text);
        assertNotNull("Missing button: " + text, button);
        while (!button.isClickable() && button.getParent() instanceof View) {
            button = (View) button.getParent();
        }
        assertTrue("Disabled button: " + text, button.isEnabled());
        assertTrue("No click handler for " + text, button.performClick());
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void assertTvVideo(Plan plan) {
        assertTrue(plan.tv);
        assertFalse(plan.external);
        assertEquals(TV_ID, plan.tvId);
        assertEquals("客厅电视", plan.tvName);
        assertEquals(TV_LOCATION, plan.tvLocation);
        assertEquals(1, plan.items.size());
        assertEquals(URI, plan.items.get(0).uri);
        assertEquals(NAME, plan.items.get(0).name);
    }

    @Test public void mirrorKeepsLocalPlayerReadyForTwoRuns() throws Exception {
        singleTvVideo().save(app);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,true);
            tap(a,"下一步 · 选择设备");
            tap(a,"手机屏幕镜像");
            assertNotNull(find(root(a),"打开小米系统投屏"));
            tap(a,"下一步 · 设置计划");
            manualNoon(a);
            draft(a).save(app);
            Plan p=Plan.load(app);
            assertTrue(p.mirrors() && !p.cast() && p.keepScreen && p.daily && p.loop);
            assertEquals(2,p.count);
            assertEquals(720,p.startMinute);
            assertEquals(URI,p.items.get(0).uri);
        }
    }

    private static android.app.AlertDialog modal(){
        android.app.AlertDialog dialog=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(dialog!=null && dialog.isShowing());
        return dialog;
    }
    private static View byDescription(View v,String desc){
        if(desc.equals(v.getContentDescription()))return v;
        if(v instanceof ViewGroup){
            ViewGroup parent=(ViewGroup)v;
            for(int i=0;i<parent.getChildCount();i++){
                View child=byDescription(parent.getChildAt(i),desc);
                if(child!=null)return child;
            }
        }
        return null;
    }
    private static void confirm(){
        modal().getButton(-1).performClick();
        shadowOf(Looper.getMainLooper()).idle();
    }
    private static void manualNoon(MainActivity a){
        assertNull(find(root(a),"每天中午 12:00 · 播 2 遍"));
        tap(a,"定时播放");
        find(modal().getWindow().getDecorView(),"12:00").performClick();
        confirm();tap(a,"每天");tap(a,"2 遍");
    }
    private static final String WORK="工作日 08:40、12:30 · 各播 2 遍";
    private static void chooseCount(MainActivity a,String time,String current,int index){
        View button=byDescription(root(a),time+" 播放遍数 "+current);
        assertNotNull(time,button);assertTrue(button.performClick());
        android.widget.ListView options=modal().getListView();
        assertTrue(options.performItemClick(options.getAdapter().getView(index,null,options),index,index));
        shadowOf(Looper.getMainLooper()).idle();
    }
    private static void fillTime(String hour,String minute){
        View dialog=modal().getWindow().getDecorView();
        ((TextView)byDescription(dialog,"小时")).setText(hour);
        ((TextView)byDescription(dialog,"分钟")).setText(minute);
        confirm();
    }
    @Test @Config(qualifiers="zh-rCN-w320dp-h640dp-xhdpi",sdk=35)
    public void weekdayPlanWithDifferentEveningCountSurvivesEditingAndRestart()throws Exception{
        Plan old=singleTvVideo();old.startMinute=520;old.additional.add(750);
        old.days=31;old.daily=true;old.count=2;old.loop=true;
        assertFalse(old.toJson().contains("slotCounts"));
        Schedule.arm(app,old);
        Plan.store(app).edit().putBoolean("askedNotify",true).commit();
        String text="周一至周五\n08:40\u00a02遍　12:30\u00a02遍　18:32\u00a01遍";
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();tap(a,"修改计划");tap(a,"设计划");
            tap(a,"＋ 添加时间");fillTime("18","32");
            chooseCount(a,"18:32","2 遍",0);
            assertNotNull(find(root(a),text));assertNotNull(find(root(a),"连续投放"));
            assertNotNull(byDescription(root(a),"08:40 播放遍数 2 遍"));
            assertNotNull(byDescription(root(a),"12:30 播放遍数 2 遍"));
            ui.recreate();a=ui.get();assertNotNull(byDescription(root(a),"18:32 播放遍数 1 遍"));
            tap(a,"更新预约");assertTrue(shadowOf(modal()).getMessage().toString().contains(text));confirm();
            assertNotNull(find(root(a),"18:32"));assertNotNull(find(root(a),"1 遍"));
            assertEquals(1,Schedule.list(app).size());
            Plan saved=Schedule.list(app).get(0);assertEquals(old.id,saved.id);assertEquals(31,saved.days);
            assertArrayEquals(new int[]{520,750,1112},saved.slots());
            assertEquals(2,saved.countAt(520));assertEquals(2,saved.countAt(750));assertEquals(1,saved.countAt(1112));
        }
        Schedule.restore(app,true);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();tap(a,"修改计划");tap(a,"设计划");
            assertNotNull(find(root(a),text));tap(a,"2 遍");
            assertFalse(draft(a).mixedCounts());assertEquals(2,draft(a).countAt(1112));
            assertEquals(1,Schedule.list(app).get(0).countAt(1112));
            tap(a,"更新预约");confirm();
            assertFalse(Schedule.list(app).get(0).toJson().contains("slotCounts"));
        }
    }
    @Test public void customCountAndVolumeFollowTimeWhenItMovesOrBecomesTheOnlySlot()throws Exception{
        singleTvVideo().save(app);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,true);tap(a,"设计划");tap(a,WORK);
            Plan p=draft(a);p.setVolume(21);p.adjustVolume(750,40);
            chooseCount(a,"08:40","2 遍",0);
            assertNotNull(find(root(a),"连续投放"));assertEquals(2,p.countAt(750));
            chooseCount(a,"12:30","2 遍",2);
            android.widget.EditText field=(android.widget.EditText)find(modal().getWindow().getDecorView(),"2");
            assertNotNull(field);field.setText("0");confirm();assertTrue(modal().isShowing());assertEquals(2,p.countAt(750));
            field.setText("4");confirm();assertEquals(4,p.countAt(750));
            tap(a,"12:30  ›");fillTime("07","15");
            assertEquals(4,p.countAt(435));assertEquals(40,p.volumeAt(435));
            assertEquals(1,p.countAt(520));assertEquals(21,p.volumeAt(520));
            assertNotNull(byDescription(root(a),"07:15 播放遍数 4 遍"));
            byDescription(root(a),"移除时段 07:15").performClick();
            assertFalse(p.mixedCounts());assertEquals(1,p.count);assertFalse(p.loop);
            assertEquals(21,p.volume);assertTrue(p.additional.isEmpty());
            tap(a,"＋ 添加时间");fillTime("07","15");
            assertEquals(1,p.countAt(435));assertFalse(p.mixedCounts());
            chooseCount(a,"07:15","1 遍",3);
            assertEquals(0,p.countAt(435));assertEquals(1,p.countAt(520));
            tap(a,"立即播放");assertFalse(p.mixedCounts());assertTrue(p.unlimited());
        }
    }
    @Test public void inheritedSinglePlayAndTimeLimitsRemainSeparateFromOtherSlots(){
        Plan p=singleTvVideo();p.startMinute=520;p.additional.add(750);p.additional.add(1112);
        p.minutes=55;p.endMinute=1140;
        assertEquals(1,p.countAt(520));p.adjustCount(750,0);p.adjustCount(1112,3);
        Plan copy=Plan.fromJson(p.toJson());
        assertEquals(1,copy.countAt(520));assertEquals(0,copy.countAt(750));assertEquals(3,copy.countAt(1112));
        java.time.ZoneId zone=java.time.ZoneId.systemDefault();long today=java.time.LocalDate.now(zone).toEpochDay();
        copy.useSlotCount(ClockLogic.at(today,750,zone),today,zone);
        assertTrue(copy.loop);assertEquals(0,copy.count);assertFalse(copy.unlimited());
        assertEquals(55,copy.minutes);assertEquals(1140,copy.endMinute);
        assertFalse(copy.mixedCounts());
    }
    @Test public void updatingMorningInWizardWhileCastingKeepsBothTheLiveRunAndLunch()throws Exception{
        Plan p=singleTvVideo();p.startMinute=520;p.daily=true;p.count=2;p.loop=true;
        p.additional.add(750);p.setVolume(25);p.adjustVolume(750,48);
        Schedule.arm(app,p);
        Plan.store(app).edit().putBoolean("askedNotify",true).commit();
        assertTrue(TvCastService.start(app,p,System.currentTimeMillis()));
        TvCastService.Run current=TvCastService.runs().get(0);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();tap(a,"修改计划");tap(a,"设计划");
            assertNotNull(find(root(a),"后台投放检查"));
            tap(a,"08:40  ›");
            View dialog=modal().getWindow().getDecorView();
            ((TextView)byDescription(dialog,"小时")).setText("10");
            ((TextView)byDescription(dialog,"分钟")).setText("10");confirm();
            tap(a,"更新预约");confirm();
            Plan saved=Schedule.list(app).get(0);
            assertEquals(p.id,saved.id);assertArrayEquals(new int[]{610,750},saved.slots());
            assertEquals(25,saved.volumeAt(610));assertEquals(48,saved.volumeAt(750));
            assertSame(current,TvCastService.runs().get(0));
            assertFalse(current.stopping);assertEquals(p.toJson(),current.plan.toJson());
        }finally{TvCastService.stop(current.token);}
    }
    @Test public void oneShotInProgressCanScheduleFollowingSlotWithoutRestartingIt()throws Exception{
        Plan p=singleTvVideo();p.id="consumed";p.startMinute=520;p.count=2;p.loop=true;
        Plan.store(app).edit().putBoolean("askedNotify",true).commit();
        assertTrue(TvCastService.start(app,p,System.currentTimeMillis()));
        TvCastService.Run current=TvCastService.runs().get(0);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();tap(a,"预约下一场");tap(a,"1 遍");tap(a,"更新预约");confirm();
            assertEquals(1,Schedule.list(app).get(0).count);
            assertEquals(2,current.plan.count);assertFalse(current.stopping);
            assertSame(current,TvCastService.runs().get(0));
        }finally{TvCastService.stop(current.token);}
    }
    @Test public void backgroundCheckOpensAppInfoAndLeavesScheduledCastIntact(){
        Plan p=singleTvVideo();p.startMinute=520;p.daily=true;p.days=31;p.additional.add(750);
        long next=Schedule.arm(app,p);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            tap(a,"后台投放检查");
            assertNotNull(find(modal().getWindow().getDecorView(),"电池优化"));
            confirm();
            Intent settings=shadowOf(a).getNextStartedActivity();
            assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,settings.getAction());
            assertEquals("package:"+a.getPackageName(),settings.getDataString());
            ui.pause().stop().restart().start().resume();
            assertEquals(next,Schedule.next(app,p.id));
            tap(a,"修改计划");tap(a,"选设备");
            assertNotNull(find(root(a),"后台投放检查"));
        }
    }
    @Test public void twoVolumeSlidersSaveDistinctWorkdayLevelsAndFollowEditedTimes()throws Exception{
        singleTvVideo().save(app);
        Plan.store(app).edit().putBoolean("askedNotify",true).commit();
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,true);tap(a,"设计划");tap(a,WORK);
            assertEquals(-1,draft(a).volume);assertTrue(draft(a).restoreVolume);
            assertNull(byDescription(root(a),"08:40 音量"));
            tap(a,"指定音量");
            for(int i=0;i<20;i++)assertTrue(byDescription(root(a),"12:30 提高音量").performClick());
            assertNotNull(find(root(a),"50%"));
            assertTrue(byDescription(root(a),"08:40 降低音量").performClick());
            assertTrue(byDescription(root(a),"08:40 提高音量").performClick());
            assertEquals(30,draft(a).volumeAt(520));assertEquals(50,draft(a).volumeAt(750));
            tap(a,"保存预约");confirm();
            Plan saved=Schedule.list(app).get(0);
            assertEquals(30,saved.volumeAt(520));assertEquals(50,saved.volumeAt(750));
            assertNotNull(find(root(a),"电视音量  08:40 30%、12:30 50% · 结束后恢复"));
            tap(a,"修改计划");tap(a,"设计划");
            tap(a,"12:30  ›");
            View window=modal().getWindow().getDecorView();
            ((TextView)byDescription(window,"小时")).setText("07");
            ((TextView)byDescription(window,"分钟")).setText("15");confirm();
            assertEquals(435,draft(a).startMinute);assertEquals(50,draft(a).volumeAt(435));
            assertEquals(30,draft(a).volumeAt(520));
            byDescription(root(a),"移除时段 07:15").performClick();
            assertEquals(30,draft(a).volume);
            tap(a,"结束后恢复原音量");assertFalse(draft(a).restoreVolume);
            tap(a,"更新预约");confirm();assertFalse(Schedule.list(app).get(0).restoreVolume);
            tap(a,"修改计划");tap(a,"设计划");tap(a,"保持原音量");
            assertEquals(-1,draft(a).volume);assertTrue(draft(a).restoreVolume);
            tap(a,"更新预约");confirm();assertEquals(-1,Schedule.list(app).get(0).volume);
        }
    }
    @Test public void tvVolumeIsOptionalAndNeverShownForPhoneOrMirror()throws Exception{
        Plan old=Plan.fromJson(new org.json.JSONObject(singleTvVideo().toJson())
            .put("volume",(Object)null).put("restoreVolume",(Object)null).toString());
        assertEquals(-1,old.volume);assertTrue(old.restoreVolume);
        old.save(app);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,true);tap(a,"设计划");tap(a,"指定音量");
            assertNotNull(byDescription(root(a),"播放音量"));
            assertEquals(30,draft(a).volume);
            tap(a,"选设备");tap(a,"手机屏幕镜像");tap(a,"设计划");
            assertNull(find(root(a),"指定音量"));
            tap(a,"选设备");tap(a,"本机播放");tap(a,"设计划");
            assertNull(find(root(a),"电视音量"));
        }
    }
    @Test public void liveVolumeIsScopedToTheSelectedTvAndDoesNotChangeFuturePlans()throws Exception{
        Plan p=singleTvVideo();p.daily=true;p.startMinute=550;p.setVolume(30);Schedule.arm(app,p);
        assertTrue(TvCastService.start(app,p,System.currentTimeMillis()));
        TvCastService.Run run=TvCastService.runs().get(0);
        run.volume=30;run.mute=0;
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            assertTrue(byDescription(root(a),"调节电视音量 客厅电视").performClick());
            assertNotNull(find(root(a),"静音"));
            assertTrue(byDescription(root(a),"当前音量 提高音量").performClick());
            assertNotNull(find(root(a),"31%"));tap(a,"静音");
            assertEquals(30,Schedule.list(app).get(0).volume);
            tap(a,"结束本次投放");assertTrue(TvCastService.runs().isEmpty());
        }finally{TvCastService.stop(run.token);}
    }
    @Test public void hideShortcutSurvivesReopenWithoutDeletingPlans()throws Exception{
        Plan plan=singleTvVideo();plan.daily=true;plan.startMinute=520;
        Schedule.arm(app,plan);
        long at=Schedule.next(app,plan.id);
        for(int i=0;i<2;i++)try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();tap(a,"修改计划");
            tap(a,"下一步 · 选择设备");tap(a,"下一步 · 设置计划");
            assertNull(find(root(a),"每天中午 12:00 · 播 2 遍"));
            if(i==0){
                assertTrue(find(root(a),WORK).performLongClick());confirm();
                assertNull(find(root(a),WORK));
            }else{
                assertNull(find(root(a),WORK));
                tap(a,"使用帮助");modal().getButton(-3).performClick();
                shadowOf(Looper.getMainLooper()).idle();
                assertNotNull(find(root(a),WORK));
            }
            assertEquals(at,Schedule.next(app,plan.id));
        }
    }
    @Test public void homeEditCopyAndLongPressOperateOnOneTelevisionOnly()throws Exception{
        singleTvVideo().save(app);
        Plan.store(app).edit().putBoolean("askedNotify",true).commit();
        String firstId;long at;
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,true);
            assertNotNull(find(root(a),"删除已下载的安装包"));
            tap(a,"下一步 · 选择设备");tap(a,"下一步 · 设置计划");
            tap(a,WORK);tap(a,"保存预约");confirm();
            firstId=Schedule.list(app).get(0).id;
            at=Schedule.next(app,firstId);
            assertNotNull(find(root(a),"已预约的计划"));openWizard(a,false);assertNotNull(find(root(a),"选择视频"));
            assertEquals(at,Schedule.next(app,firstId));
            tap(a,"我的计划");openWizard(a,false);assertTrue(draft(a).id.isEmpty());
            tap(a,"我的计划");tap(a,"复制到其他电视");
            Plan copy=draft(a);
            assertTrue(copy.id.isEmpty() && copy.tvId.isEmpty() && copy.tvLocation.isEmpty());
            assertEquals(URI,copy.items.get(0).uri);
            copy.tvId="uuid:office";copy.tvName="会议室电视";
            copy.tvLocation="http://192.168.8.21:8192/description.xml";
            tap(a,"设计划");tap(a,"周末");tap(a,"一直循环");tap(a,"保存预约");confirm();
            tap(a,"视频投放");a.onBackPressed();assertNotNull(find(root(a),"已预约的计划"));
            assertEquals(2,Schedule.list(app).size());assertEquals(at,Schedule.next(app,firstId));
        }
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            assertNotNull(find(root(a),"会议室电视"));
            for(Plan p:Schedule.list(app)){
                if(p.id.equals(firstId)){assertTvVideo(p);assertEquals(2,p.count);assertEquals(31,p.days);}
                else{assertTrue(p.unlimited());assertEquals(96,p.days);}
            }
            Plan first=Schedule.list(app).get(0),second=Schedule.list(app).get(1);
            long otherTime=Schedule.next(app,second.id);
            tap(a,"修改计划");tap(a,"设计划");tap(a,"1 遍");tap(a,"更新预约");confirm();
            assertEquals(2,Schedule.list(app).size());assertEquals(otherTime,Schedule.next(app,second.id));
            View card=find(root(a),first.tvName);
            while(!card.isLongClickable())card=(View)card.getParent();
            assertTrue(card.performLongClick());confirm();
            assertEquals(0,Schedule.next(app,first.id));
            assertEquals(otherTime,Schedule.next(app,second.id));assertEquals(1,Schedule.list(app).size());
        }
    }
    @Test public void immediateLoopSurvivesNavigationAndStopsOnlySelectedTv()throws Exception{
        Plan first=singleTvVideo();first.save(app);
        Plan.store(app).edit().putBoolean("askedNotify",true).commit();
        Plan other=singleTvVideo();other.tvId="uuid:boardroom";other.tvName="第二台电视";
        other.tvLocation="http://192.168.8.21:8192/description.xml";
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,true);tap(a,"设计划");tap(a,"一直循环");
            tap(a,"开始投屏");confirm();
            assertTrue(TvCastService.busy(first.tvId));
            assertTrue(TvCastService.runs().get(0).plan.unlimited());
            openWizard(a,true);
            assertNotNull(find(root(a),"选择视频"));
            assertTrue(TvCastService.start(app,other,System.currentTimeMillis()));
            a.onNewIntent(new Intent(MainActivity.SHOW_CASTS));
            assertNotNull(find(root(a),"保存时的 IP  192.168.8.21"));
            assertTrue(byDescription(root(a),"结束投放 客厅电视").performClick());
            assertFalse(TvCastService.busy(first.tvId));
            assertTrue(TvCastService.busy(other.tvId));
            assertEquals(0,Schedule.list(app).size());
        }finally{
            for(TvCastService.Run r:TvCastService.runs())TvCastService.stop(r.token);
        }
    }
    @Test public void unlimitedPlaylistCanBeScheduledAndUnsavedEditsAreIsolated()throws Exception{
        Plan p=singleTvVideo();p.items.add(new Plan.Item("https://example.org/second.mp4","二.mp4"));
        p.endMinute=600;p.minutes=15;p.count=2;p.save(app);
        Plan.store(app).edit().putBoolean("askedNotify",true).commit();
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,true);tap(a,"设计划");manualStart(a);tap(a,"一直循环");
            assertTrue(draft(a).unlimited());tap(a,"保存预约");confirm();
            Plan saved=Schedule.list(app).get(0);
            assertTrue(saved.unlimited());assertEquals(2,saved.items.size());
            tap(a,"修改计划");tap(a,"设计划");tap(a,"循环播放列表");
            assertFalse(draft(a).unlimited());assertFalse(draft(a).loop);
            assertTrue(Schedule.list(app).get(0).unlimited());
        }
    }
    private static void manualStart(MainActivity a){
        tap(a,"定时播放");find(modal().getWindow().getDecorView(),"12:30").performClick();confirm();
    }
    @Test public void unlimitedClearsAnyStopAndCanReturnToFinitePlay()throws Exception{
        Plan p=singleTvVideo();p.count=2;p.loop=true;p.endMinute=700;p.minutes=41;p.save(app);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,true);tap(a,"设计划");tap(a,"一直循环");
            Plan live=draft(a);
            assertTrue(live.unlimited() && live.localRepeat());
            assertEquals(0,live.deadline(System.currentTimeMillis()));
            assertNotNull(find(root(a),"立即开始  ·  一直循环，手动停止"));
            tap(a,"2 遍");assertFalse(live.unlimited());assertTrue(live.localRepeat());
            assertEquals(2,live.count);
        }
    }
    @Test public void numericTimeChecksBoundsAndDoesNotChangePlayback()throws Exception{
        singleTvVideo().save(app);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,true);
            tap(a,"下一步 · 选择设备");tap(a,"下一步 · 设置计划");manualNoon(a);
            tap(a,"开始时间");
            View window=modal().getWindow().getDecorView();
            TextView h=(TextView)byDescription(window,"小时"),m=(TextView)byDescription(window,"分钟");
            h.setText("24");assertFalse(modal().getButton(-1).isEnabled());
            h.setText("23");m.setText("60");assertFalse(modal().getButton(-1).isEnabled());
            m.setText("59");byDescription(window,"增加一分钟").performClick();
            assertEquals("00",h.getText().toString());assertEquals("00",m.getText().toString());
            byDescription(window,"减少一分钟").performClick();
            assertEquals("23",h.getText().toString());assertEquals("59",m.getText().toString());
            h.setText("16");m.setText("33");confirm();
            assertEquals(993,draft(a).startMinute);
            tap(a,"开始时间");
            find(modal().getWindow().getDecorView(),"12:30").performClick();
            modal().getButton(-2).performClick();shadowOf(Looper.getMainLooper()).idle();
            assertEquals(993,draft(a).startMinute);
            tap(a,"其他结束条件");tap(a,"结束时刻");
            find(modal().getWindow().getDecorView(),"12:30").performClick();confirm();
            assertEquals(750,draft(a).endMinute);
            tap(a,"结束时刻");modal().getButton(-3).performClick();shadowOf(Looper.getMainLooper()).idle();
            assertEquals(-1,draft(a).endMinute);
            assertTvVideo(draft(a));
            assertTrue(draft(a).daily && draft(a).loop && draft(a).count==2);
            assertEquals(0,Schedule.next(app));
        }
    }
    @Test public void libraryUsesDecimalMbAndHidesInstallers(){
        android.database.MatrixCursor c=new android.database.MatrixCursor(new String[]{"_id","_display_name","_size","duration"});
        c.addRow(new Object[]{1,"timer.APK",90650L,0L});
        c.addRow(new Object[]{2,"Orca.mp4",99440000L,1200000L});
        java.util.List<VideoLibrary.Entry> entries=VideoLibrary.read(c);
        c.close();
        assertEquals(1,entries.size());assertEquals("Orca.mp4",entries.get(0).name);
        assertTrue(entries.get(0).info.contains("99.44 MB"));assertTrue(entries.get(0).info.contains("20:00"));
        assertEquals("大小未知",VideoLibrary.sizeLabel(-1));
        assertEquals("90.65 KB",VideoLibrary.sizeLabel(90650));
        assertEquals("16.13 MB",VideoLibrary.sizeLabel(16130000));
        assertEquals("1.20 GB",VideoLibrary.sizeLabel(1200000000L));
    }
    public static class LibrarySource extends VideoImportTest.Source {
        volatile String downloadsFilter;
        @Override public android.database.Cursor query(android.net.Uri uri,String[] projection,String where,String[] args,String order){
            if(args!=null && args.length>0)downloadsFilter=args[0];
            android.database.MatrixCursor c=new android.database.MatrixCursor(new String[]{"_id","_display_name","_size","duration"});
            c.addRow(new Object[]{3,"Orca.mp4",333333L,1200000L});
            c.addRow(new Object[]{4,"Other.mp4",2000000L,50000L});
            c.addRow(new Object[]{5,"timer.apk",80000L,0L});
            return c;
        }
    }
    @Test public void downloadScreenShowsEnglishSizesBeforeSelection()throws Exception{
        LibrarySource src=Robolectric.setupContentProvider(LibrarySource.class,"media");
        shadowOf((android.app.Application)app).grantPermissions(android.Manifest.permission.READ_MEDIA_VIDEO);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,false);tap(a,"下载文件");
            View root=modal().getWindow().getDecorView();
            android.widget.ListView list=(android.widget.ListView)byDescription(root,"可选视频");
            for(int i=0;i<150 && list.getCount()==0;i++){
                Thread.sleep(15);shadowOf(Looper.getMainLooper()).idle();
            }
            assertEquals("Download/%",src.downloadsFilter);
            assertEquals(3,list.getCount());
            assertNotNull(find(list.getAdapter().getView(0,null,list),"333.33 KB    ·    20:00"));
            assertNotNull(find(list.getAdapter().getView(1,null,list),"2.00 MB    ·    00:50"));
            assertNotNull(find(list.getAdapter().getView(2,null,list),"80.00 KB    ·    安装包"));
            assertFalse(list.getAdapter().isEnabled(2));
            assertTrue(draft(a).items.isEmpty());
        }
    }
    @Test @Config(sdk=35,qualifiers="zh-rCN-w360dp-h640dp-xhdpi",shadows={
        VideoImportTest.Extractor.class,VideoImportTest.Metadata.class,VideoImportTest.Grants.class})
    public void librarySearchAndSelectUsesOriginalImporter()throws Exception{
        new VideoImportTest().setup();
        LibrarySource src=Robolectric.setupContentProvider(LibrarySource.class,"media");
        src.file=new java.io.File(app.getCacheDir(),"fixture");
        shadowOf((android.app.Application)app).grantPermissions(android.Manifest.permission.READ_MEDIA_VIDEO);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,false);tap(a,"浏览手机视频");
            View window=modal().getWindow().getDecorView();
            for(int i=0;i<100 && find(window,"最近添加  ·  2 个视频")==null;i++){
                Thread.sleep(15);shadowOf(Looper.getMainLooper()).idle();
            }
            assertNotNull(find(window,"最近添加  ·  2 个视频"));
            android.widget.EditText search=(android.widget.EditText)byDescription(window,"搜索视频文件名");
            search.setText("orca");
            android.widget.ListView list=(android.widget.ListView)byDescription(window,"可选视频");
            assertEquals(1,list.getCount());
            View row=list.getAdapter().getView(0,null,list);
            assertNotNull(find(row,"Orca.mp4"));assertNotNull(find(row,"333.33 KB    ·    20:00"));
            list.performItemClick(row,0,0);
            for(int i=0;i<100 && draft(a).items.isEmpty();i++){
                Thread.sleep(15);shadowOf(Looper.getMainLooper()).idle();
            }
            assertEquals(1,draft(a).items.size());
            assertEquals("Orca.mp4",draft(a).items.get(0).name);
            assertTrue(src.opens>0);
            assertTrue(draft(a).tv);
        }
    }
    @Test public void removalIsConfirmedAndDoesNotModifySavedPlan()throws Exception{
        singleTvVideo().save(app);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,true);tap(a,"移除");
            modal().getButton(-2).performClick();shadowOf(Looper.getMainLooper()).idle();
            assertTvVideo(draft(a));
            tap(a,"移除");confirm();
            assertTrue(draft(a).items.isEmpty());assertTvVideo(Plan.load(app));
            tap(a,"浏览手机视频");
            modal().getButton(-2).performClick();shadowOf(Looper.getMainLooper()).idle();
            assertEquals(Intent.ACTION_OPEN_DOCUMENT,shadowOf(a).getNextStartedActivityForResult().intent.getAction());
        }
    }
    @Test public void weekdaysAndTwoDailySlotsPersist()throws Exception{
        singleTvVideo().save(app);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,true);tap(a,"下一步 · 选择设备");tap(a,"下一步 · 设置计划");
            tap(a,"工作日 08:40、12:30 · 各播 2 遍");
            Plan p=draft(a);
            assertArrayEquals(new int[]{520,750},p.slots());
            assertTrue(p.daily && p.localRepeat() && p.days==31);
            tap(a,"周末");assertEquals(96,p.days);
            tap(a,"一");assertEquals(97,p.days);
            tap(a,"每天");assertEquals(127,p.days);
            tap(a,"工作日");
            tap(a,"＋ 添加时间");find(modal().getWindow().getDecorView(),"12:00").performClick();confirm();
            assertArrayEquals(new int[]{520,720,750},p.slots());
            byDescription(root(a),"移除时段 12:00").performClick();
            Schedule.arm(app,p);
            Plan loaded=Schedule.list(app).get(0);
            assertArrayEquals(new int[]{520,750},loaded.slots());
            assertTrue(loaded.daily && loaded.days==31 && loaded.loop && loaded.count==2);
            long next=Schedule.next(app);Schedule.restore(app,true);assertEquals(next,Schedule.next(app));
            assertTvVideo(loaded);
        }
    }
    @Test public void firstStepOpensSingleUnfilteredDocumentPicker() {
        try (ActivityController<MainActivity> ui = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = ui.get();
            openWizard(activity,false);
            assertPage(activity);
            assertNotNull(find(root(activity), "选择视频"));
            tap(activity, "系统文件选择器");
            ShadowActivity.IntentForResult request = shadowOf(activity).getNextStartedActivityForResult();
            assertNotNull("No system file picker launched", request);
            Intent intent = request.intent;
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.getAction());
            assertEquals("*/*", intent.getType());
            assertTrue(intent.hasCategory(Intent.CATEGORY_OPENABLE));
            assertFalse(intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false));
            int read = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
            assertEquals(read, intent.getFlags() & read);
            assertEquals(0, intent.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        }
    }

    @Test @Config(sdk=35,qualifiers="zh-rCN-w360dp-h640dp-xhdpi",shadows={
        VideoImportTest.Extractor.class, VideoImportTest.Metadata.class, VideoImportTest.Grants.class})
    public void downloadsCallbackToSavedReservation() throws Exception {
        VideoImportTest fixture=new VideoImportTest();
        fixture.setup();
        Field sf=VideoImportTest.class.getDeclaredField("source");
        sf.setAccessible(true);
        VideoImportTest.Source src=(VideoImportTest.Source)sf.get(fixture);
        src.name="Orca.mp4";src.type="application/octet-stream";
        Plan preset=singleTvVideo();
        preset.items.clear();
        preset.save(app);
        Plan.store(app).edit().putBoolean("askedNotify",true).commit();
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,true);
            tap(a,"系统文件选择器");
            ShadowActivity.IntentForResult pick=shadowOf(a).getNextStartedActivityForResult();
            ui.pause();
            a.onActivityResult(pick.requestCode,android.app.Activity.RESULT_OK,
                new Intent().setData(android.net.Uri.parse("content://test.downloads/123")));
            ui.resume();
            for(int i=0;i<150 && draft(a).items.isEmpty();i++){
                Thread.sleep(20);shadowOf(Looper.getMainLooper()).idle();
            }
            assertEquals(1,draft(a).items.size());
            assertTrue(VideoImport.isCopy(draft(a).items.get(0).uri));
            assertNotNull(find(root(a),"Orca.mp4"));
            tap(a,"下一步 · 选择设备");
            tap(a,"下一步 · 设置计划");
            manualNoon(a);
            tap(a,"保存预约");
            android.app.AlertDialog dialog=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(dialog);
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertNotNull(find(root(a),"修改计划"));
            assertTrue(Schedule.next(app)>System.currentTimeMillis());
            Plan saved=Schedule.list(app).get(0);
            assertTrue(saved.loop && saved.daily && saved.cast());
            assertEquals(720,saved.startMinute);assertEquals(2,saved.count);
            assertEquals("Orca.mp4",saved.items.get(0).name);
            assertEquals(TV_ID,saved.tvId);
        }
    }

    @Test public void manualNoonLoopsTwiceAndCanReturnToOnePlay() throws Exception {
        singleTvVideo().save(app);
        assertEquals(0, Schedule.next(app));
        try (ActivityController<MainActivity> ui = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = ui.get();
            openWizard(activity,true);
            assertPage(activity);
            tap(activity, "下一步 · 选择设备");
            assertPage(activity);
            tap(activity, "下一步 · 设置计划");
            assertPage(activity);
            manualNoon(activity);
            Plan twice = draft(activity);
            assertTvVideo(twice);
            assertTrue(twice.daily);
            assertEquals(720, twice.startMinute);
            assertEquals(2, twice.count);
            assertTrue(twice.loop);
            assertEquals(-1, twice.endMinute);
            assertEquals(0, twice.minutes);
            tap(activity, "1 遍");
            Plan once = draft(activity);
            assertTvVideo(once);
            assertEquals(1, once.count);
            assertFalse(once.loop);
            assertTrue(once.daily);
            assertEquals(720, once.startMinute);
            assertEquals("Editing must not silently arm a plan", 0, Schedule.next(app));
        }
    }
    @Test public void scanConfirmationDoesNotFabricateAConnection() throws Exception {
        Plan noTv=singleTvVideo();
        noTv.tvId="";noTv.tvName="";noTv.tvLocation="";noTv.save(app);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity a=ui.get();
            openWizard(a,true);
            tap(a,"下一步 · 选择设备");tap(a,"扫描电视二维码");
            ShadowActivity.IntentForResult req=shadowOf(a).getNextStartedActivityForResult();
            assertEquals(ScanActivity.class.getName(),req.intent.getComponent().getClassName());
            a.onActivityResult(req.requestCode,android.app.Activity.RESULT_OK,new Intent().putExtra("address","192.168.47.192"));
            shadowOf(Looper.getMainLooper()).idle();
            android.app.AlertDialog dialog=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(find(dialog.getWindow().getDecorView(),"192.168.47.192"));
            assertTrue(draft(a).tvId.isEmpty());
            dialog.dismiss();
            tap(a,"手动输入设备 IP");
            dialog=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(dialog.isShowing());
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick();
            assertTrue(dialog.isShowing());
            assertTrue(draft(a).tvId.isEmpty());
        }
    }
    @Test public void photoFallbackOpensWithoutCameraPermission(){
        try(ActivityController<ScanActivity> ui=Robolectric.buildActivity(ScanActivity.class).setup()){
            ScanActivity activity=ui.get();
            View pick=find(activity.findViewById(android.R.id.content),"从电视照片识别");
            assertNotNull(pick);
            pick.performClick();
            Intent opened=shadowOf(activity).getNextStartedActivityForResult().intent;
            assertEquals("image/*",opened.getType());
        }
    }

    @Test public void editingAnExistingReservationKeepsItsSettingsAndAlarm() throws Exception {
        Plan old = singleTvVideo();
        LocalTime later = LocalTime.now().plusHours(2);
        old.startMinute = later.getHour() * 60 + later.getMinute();
        old.endMinute = (old.startMinute + 43) % 1440;
        old.minutes = 39;
        old.count = 3;
        old.daily = true;
        old.loop = true;
        long when = Schedule.arm(app, old);
        assertTrue(when > System.currentTimeMillis());
        try (ActivityController<MainActivity> ui = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = ui.get();
            assertPage(activity);
            tap(activity, "修改计划");
            assertPage(activity);
            assertNotNull(find(root(activity), "选择视频"));
            Plan restored = draft(activity);
            assertTvVideo(restored);
            assertEquals(old.startMinute, restored.startMinute);
            assertEquals(old.endMinute, restored.endMinute);
            assertEquals(39, restored.minutes);
            assertEquals(3, restored.count);
            assertTrue(restored.loop);
            assertTrue(restored.daily);
            assertEquals(when, Schedule.next(app));
            assertEquals(1, shadowOf(app.getSystemService(AlarmManager.class)).getScheduledAlarms().size());
            assertEquals(old.toJson(), Schedule.list(app).get(0).toJson());
        }
    }

    @Test public void preTvPlanDefaultsToPhoneAndPreservesOldFields() {
        // Keep the fixture independent of the current serializer.
        String old = "{\"external\":false,\"daily\":true,\"loop\":true,\"keepScreen\":true,"
                + "\"start\":721,\"end\":801,\"minutes\":60,\"count\":2,"
                + "\"items\":[{\"uri\":\"" + URI + "\",\"name\":\"" + NAME + "\"}]}";
        Plan.store(app).edit().putString("plan", old).commit();
        Plan restored = Plan.load(app);
        assertFalse(restored.tv);
        assertFalse(restored.external);
        assertTrue(restored.keepScreen);
        assertTrue(restored.daily);
        assertTrue(restored.loop);
        assertEquals(721, restored.startMinute);
        assertEquals(801, restored.endMinute);
        assertEquals(60, restored.minutes);
        assertEquals(2, restored.count);
        assertEquals(URI, restored.items.get(0).uri);
        assertEquals(NAME, restored.items.get(0).name);
    }
}
