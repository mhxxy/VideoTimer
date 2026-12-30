package cn.orca.vtimer;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.*;
import org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder;
import org.robolectric.shadows.ShadowAlarmManager;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import cn.orca.vtimer.ExecutionLog.Row;
import cn.orca.vtimer.ExecutionLog.State;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="zh-rCN-w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public class ExecutionLogTest {
    public static class Harness extends TvCastService {
        final Map<Long,TvSession.Listener> listeners=new HashMap<>();
        int stops;
        @Override TvSession makeSession(Run r,TvSession.Listener cb){
            return new TvSession(this,r.plan,r.token,r.deadline,r.elapsedEnd,cb,true){
                @Override public void start(){listeners.put(r.token,cb);}
                @Override void cancelRun(String message){stops++;cb.done(message,false);}
            };
        }
    }
    private Application app;
    private ServiceController<Harness> controller;
    private Harness service;
    private int commands;
    private Plan p;
    private long start;
    private final String play="正在「客厅」连续播放第 1 / 2 遍";
    private SharedPreferences prefs(String name){return app.getSharedPreferences(name,Context.MODE_PRIVATE);}
    private void idle(){shadowOf(Looper.getMainLooper()).idle();}
    private List<Row> rows(){return ExecutionLog.rows(app);}
    private Row only(){List<Row> result=rows();assertEquals(1,result.size());return result.get(0);}
    @Before public void setup(){
        app=RuntimeEnvironment.getApplication();
        prefs("execution_live").edit().clear().commit();prefs("execution_past").edit().clear().commit();
        Plan.store(app).edit().clear().commit();
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        controller=Robolectric.buildService(Harness.class).create();
        service=controller.get();start=System.currentTimeMillis()-8000;
        p=new Plan();p.tv=true;p.tvId="a";p.tvName="客厅";p.tvLocation="http://192.168.47.192/some/private.xml";
        p.items.add(new Plan.Item("content://private/movies/17558","Orca.mp4"));
        p.loop=true;p.count=2;p.startMinute=520;p.daily=true;p.id="morning";
    }
    @After public void cleanup(){
        for(TvCastService.Run r:TvCastService.runs())TvCastService.stop(r.token);
        idle();Schedule.cancel(app);controller.destroy();
    }
    private long startCast(){
        assertTrue(TvCastService.start(app,p,start));
        Intent i=shadowOf(app).getNextStartedService();assertNotNull(i);
        service.onStartCommand(i,0,++commands);
        return i.getLongExtra("token",0);
    }
    private void status(long token,String text){service.listeners.get(token).status(0,0,text);idle();}
    private void end(long token,String message,boolean failed){service.listeners.get(token).done(message,failed);idle();}
    @Test public void sameNamedTvsHaveSeparateRowsAndEditingDoesNotRenameTheRunningVideo(){
        long a=startCast();status(a,play);
        p.tvId="b";p.id="lunch";p.tvLocation="http://192.168.47.193/secret";
        p.items.get(0).name="Next.mp4";p.count=3;
        long b=startCast();status(b,"正在「客厅」播放第 1 遍");
        end(a,"电视已播完 2 遍，投放已结束",false);
        assertEquals(2,rows().size());Row first=rows().get(1);
        assertEquals(State.DONE,first.state);assertEquals("Orca.mp4",first.file);
        assertEquals("2 遍",first.goal);assertTrue(first.device.contains(".192"));
        assertEquals(start,first.planned);assertTrue(first.started>0 && first.ended>=first.started);
        assertEquals(State.PLAYING,rows().get(0).state);assertTrue(rows().get(0).device.contains(".193"));
        status(a,"迟到的旧回调");
        assertEquals(State.DONE,rows().get(1).state);
        TvCastService.stop(b);idle();
        assertTrue(rows().stream().anyMatch(r->r.state==State.MANUAL));
        assertEquals(1,service.stops);
    }
    @Test public void statusRecoveryThenEarlyStopReportsReasonAndActualDetectionTime(){
        long a=startCast();
        status(a,"正在连接「客厅」");assertEquals(0,only().started);
        status(a,play);long first=only().started;
        status(a,"电视仍在读取视频，正在恢复播放状态查询");
        assertEquals(State.CHECKING,only().state);
        status(a,play);assertEquals(first,only().started);
        status(a,"电视已暂停，等待电视继续播放");assertEquals(State.PAUSED,only().state);
        status(a,"正在「客厅」连续播放第 2 / 2 遍");
        long before=System.currentTimeMillis();
        end(a,"电视提前停止，已取消后续投放",true);
        Row row=only();assertEquals(State.INTERRUPTED,row.state);
        assertTrue(row.ended>=before && row.ended<=System.currentTimeMillis());
        assertTrue(row.detail.contains("提前停止"));assertTrue(row.events.toString().contains("第 2"));
        assertEquals(0,service.stops);
    }
    @Test public void failureBeforePlaybackIsNotCompletion(){
        long a=startCast();status(a,"正在投放第 1 遍到「客厅」");
        end(a,"无法连接电视",true);assertEquals(State.FAILED,only().state);
        assertEquals(0,only().started);
    }
    @Test public void userCancelsBeforeServiceDelivery(){
        assertTrue(TvCastService.start(app,p,start));
        TvCastService.stop(TvCastService.runs().get(0).token);
        assertEquals(State.MANUAL,only().state);assertTrue(TvCastService.runs().isEmpty());
    }
    @Test public void timedStopAndOverlapAreNotReportedAsCompleted(){
        long a=startCast();status(a,play);
        assertFalse(TvCastService.start(app,p,start+1000));
        assertEquals(State.SKIPPED,rows().get(1).state);
        assertEquals(State.PLAYING,rows().get(0).state);
        end(a,"已到结束时间",false);
        assertTrue(rows().stream().anyMatch(r->r.state==State.TIMED));
        assertFalse(rows().stream().anyMatch(r->r.state==State.DONE));
    }
    @Test public void actualAlarmOverlapHasItsOwnEventAndDoesNotStopPlaying(){
        long a=startCast();status(a,play);
        long scheduled=Schedule.arm(app,p);
        String id=Plan.store(app).getString("startId:"+p.id,null);
        Schedule.onStartAt(app,id,scheduled);
        assertTrue(TvCastService.busy(p.tvId));assertEquals(0,service.stops);
        assertEquals(State.PLAYING,rows().get(0).state);
        assertEquals(State.SKIPPED,rows().get(1).state);
        assertEquals(scheduled,rows().get(1).planned);assertTrue(Schedule.next(app,p.id)>scheduled);
    }
    @Test public void lateAlarmHasNoFakePlaybackTimeAndStaleDeliveryIsIgnored(){
        long scheduled=Schedule.arm(app,p);
        String id=Plan.store(app).getString("startId:"+p.id,null);
        Schedule.onStartAt(app,id,scheduled+62000);
        Schedule.onStartAt(app,id,scheduled+65000);
        assertEquals(State.SKIPPED,only().state);
        assertEquals(0,only().started);assertEquals(scheduled,only().planned);
        assertTrue(TvCastService.runs().isEmpty());
    }
    @Test public void staleHeartbeatDoesNotInferAnEndFromTheNextLaunch()throws Exception{
        long seen=System.currentTimeMillis()-80000;
        interruptedProcess(seen,7321);
        Row r=only();assertEquals(State.UNKNOWN,r.state);assertEquals(0,r.ended);
        assertEquals(seen,r.seen);assertTrue(r.detail.contains("未收到"));
        assertTrue(prefs("execution_live").getAll().isEmpty());assertEquals(State.UNKNOWN,only().state);
    }
    private void interruptedProcess(long seen,int pid)throws Exception{
        Row r=new Row();r.file="Orca.mp4";r.goal="2 遍";r.process="last-process";r.pid=pid;
        r.triggered=seen-50000;r.started=seen-48000;r.seen=seen;r.device="客厅";
        r.id="stale";r.state=State.PLAYING;r.detail=play;
        prefs("execution_live").edit().putString(r.id,r.encode()).apply();
    }
    @Test public void processExitEvidenceIsShownWithoutClaimingAConfirmedTvStop()throws Exception{
        long now=System.currentTimeMillis();int pid=738;
        interruptedProcess(now-40000,pid);
        shadowOf(app.getSystemService(ActivityManager.class)).addApplicationExitInfo(
                ApplicationExitInfoBuilder.newBuilder().setProcessName(app.getPackageName()).setPid(pid)
                .setReason(ApplicationExitInfo.REASON_LOW_MEMORY).setTimestamp(now-20000).build());
        Row r=only();assertEquals(State.UNKNOWN,r.state);
        assertTrue(r.detail,r.detail.contains("内存不足"));assertEquals(0,r.ended);
        assertEquals(now-40000,r.seen);assertEquals(now-20000,r.events.getJSONArray(0).getLong(0));
    }
    @Test public void boundedLogDoesNotStoreLinkCredentialsOrMediaUris()throws Exception{
        p.items.set(0,new Plan.Item("https://example.test/secret.mp4?token=private","private.mp4"));
        for(int i=0;i<ExecutionLog.LIMIT+3;i++)ExecutionLog.skipped(app,p,start+i,"时段重叠");
        assertEquals(ExecutionLog.LIMIT,rows().size());
        ExecutionLog live=ExecutionLog.begin(app,p,start);
        for(int i=1;i<=80;i++)live.tv("正在「客厅」播放第 "+i+" 遍");
        Row r=rows().get(0);assertTrue(r.truncated);assertEquals(ExecutionLog.EVENTS,r.events.length());
        assertFalse(r.encode().contains("private"));assertFalse(r.encode().contains("secret"));
        assertFalse(r.encode().contains("https:"));assertTrue(r.events.toString().contains("80 遍"));
        live.finish("已手动结束投放",false);assertEquals(ExecutionLog.LIMIT,rows().size());
    }
    private static View find(View v,String text){
        if(v instanceof TextView && text.equals(((TextView)v).getText().toString()))return v;
        if(v instanceof ViewGroup){
            ViewGroup g=(ViewGroup)v;
            for(int i=0;i<g.getChildCount();i++){View hit=find(g.getChildAt(i),text);if(hit!=null)return hit;}
        }
        return null;
    }
    private static View find(Activity a,String value){return find(a.findViewById(android.R.id.content),value);}
    private static void tap(Activity a,String value){
        View hit=find(a,value);assertNotNull("missing "+value,hit);
        while(!hit.isClickable() && hit.getParent() instanceof View)hit=(View)hit.getParent();
        assertTrue(hit.performClick());
    }
    private void answer(int action){
        AlertDialog d=ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(d);assertTrue(d.isShowing());
        assertTrue(d.getButton(action).performClick());idle();
    }
    @Test public void archiveDeletionOnlyRemovesRequestedIdsAndLeavesTheAlarmAndLiveCastAlone(){
        long due=Schedule.arm(app,p);
        long token=startCast();status(token,play);
        String active=only().id;
        ExecutionLog.skipped(app,p,start+1000,"重叠");
        String first=rows().get(1).id;
        ExecutionLog.skipped(app,p,start+2000,"重叠");
        Map<String,?> saved=new HashMap<>(Plan.store(app).getAll());
        long version=ExecutionLog.revision();
        assertEquals(1,ExecutionLog.deleteArchived(app,Arrays.asList(active,first,first,"missing")));
        assertEquals(version+1,ExecutionLog.revision());
        assertEquals(0,ExecutionLog.deleteArchived(app,Arrays.asList(active,first)));
        assertEquals(version+1,ExecutionLog.revision());
        assertEquals(2,rows().size());assertEquals(active,rows().get(0).id);
        assertEquals(start+2000,rows().get(1).planned);
        assertEquals(saved,Plan.store(app).getAll());assertEquals(due,Schedule.next(app,p.id));
        assertTrue(TvCastService.busy(p.tvId));assertEquals(0,service.stops);
        end(token,"电视已播完 2 遍，投放已结束",false);
        assertTrue(rows().stream().anyMatch(r->r.id.equals(active) && r.state==State.DONE));
    }
    @Test public void detailCanDeleteOnlyAfterFinishAndConfirmation(){
        long token=startCast();status(token,play);
        try(ActivityController<HistoryActivity> ui=Robolectric.buildActivity(HistoryActivity.class).setup()){
            HistoryActivity a=ui.get();
            tap(a,"进行中");tap(a,"详情  ›");assertNull(find(a,"删除记录"));
            end(token,"电视长时间没有播放进度，已结束投放",true);
            shadowOf(Looper.getMainLooper()).idleFor(1100,TimeUnit.MILLISECONDS);
            assertNotNull(find(a,"已中断"));tap(a,"删除记录");answer(AlertDialog.BUTTON_NEGATIVE);
            assertEquals(State.INTERRUPTED,only().state);assertNotNull(find(a,"场次详情"));
            tap(a,"删除记录");answer(AlertDialog.BUTTON_POSITIVE);
            assertTrue(rows().isEmpty());assertNotNull(find(a,"暂无执行记录"));
        }
        try(ActivityController<HistoryActivity> ui=Robolectric.buildActivity(HistoryActivity.class).setup()){
            assertNotNull(find(ui.get(),"暂无执行记录"));
            assertTrue(prefs("execution_past").getAll().isEmpty());
        }
    }
    @Test public void longPressSelectsIndividualRowsAndConfirmedIdsSurviveAConcurrentFinish(){
        long token=startCast();status(token,play);
        ExecutionLog.failed(app,p,start+1000,"记录甲");
        ExecutionLog.failed(app,p,start+2000,"记录乙");
        ExecutionLog.failed(app,p,start+3000,"记录丙");
        try(ActivityController<HistoryActivity> ui=Robolectric.buildActivity(HistoryActivity.class).setup()){
            HistoryActivity a=ui.get();View v=find(a,"记录乙");assertNotNull(v);
            while(!v.isLongClickable() && v.getParent() instanceof View)v=(View)v.getParent();
            assertTrue(v.performLongClick());assertNotNull(find(a,"已选 1 条"));
            assertNotNull(find(a,"不可选"));
            tap(a,"记录甲");tap(a,"记录丙");tap(a,"记录甲");
            assertNotNull(find(a,"已选 2 条"));
            ui.recreate();a=ui.get();assertNotNull(find(a,"已选 2 条"));
            tap(a,"删除（2）");
            end(token,"电视已播完 2 遍，投放已结束",false);
            shadowOf(Looper.getMainLooper()).idleFor(1100,TimeUnit.MILLISECONDS);
            answer(AlertDialog.BUTTON_POSITIVE);
            assertEquals(2,rows().size());assertNotNull(find(a,"记录甲"));
            assertNotNull(find(a,"电视已播完 2 遍，投放已结束"));
            assertNull(find(a,"记录乙"));assertNull(find(a,"记录丙"));
            assertEquals(0,service.stops);
        }
    }
    @Test public void selectAllStaysWithinFilterAndBackOrCancelDoesNotRemoveAnything(){
        for(int i=0;i<15;i++)ExecutionLog.failed(app,p,start+i,"异常 "+i);
        ExecutionLog.skipped(app,p,start+99,"已跳过的记录");
        try(ActivityController<HistoryActivity> ui=Robolectric.buildActivity(HistoryActivity.class).setup()){
            HistoryActivity a=ui.get();tap(a,"异常");tap(a,"选择");
            assertFalse(find(a,"删除").isEnabled());tap(a,"全选（15）");
            tap(a,"取消全选");assertNotNull(find(a,"已选 0 条"));tap(a,"全选（15）");
            a.onBackPressed();assertEquals(16,rows().size());
            tap(a,"选择");tap(a,"全选（15）");tap(a,"取消");assertEquals(16,rows().size());
            tap(a,"选择");tap(a,"全选（15）");tap(a,"删除（15）");
            ExecutionLog.failed(app,p,start+150,"刚加入的记录");
            shadowOf(Looper.getMainLooper()).idleFor(1100,TimeUnit.MILLISECONDS);
            answer(AlertDialog.BUTTON_POSITIVE);
            assertEquals(2,rows().size());assertNotNull(find(a,"刚加入的记录"));
            tap(a,"其他");assertNotNull(find(a,"已跳过的记录"));
        }
    }
    @Test public void logScreenOpensFromPlansAndReflectsLiveChangesWithoutRestartingPlayback(){
        long token=startCast();status(token,play);
        try(ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup()){
            MainActivity m=ui.get();tap(m,"执行记录");
            assertEquals(HistoryActivity.class.getName(),shadowOf(m).getNextStartedActivity().getComponent().getClassName());
            try(ActivityController<HistoryActivity> list=Robolectric.buildActivity(HistoryActivity.class).setup()){
                HistoryActivity a=list.get();assertNotNull(find(a,"播放中"));
                tap(a,"进行中");tap(a,"详情  ›");assertNotNull(find(a,"场次详情"));
                assertNotNull(find(a,"正在播放第 1 遍"));
                assertNotNull(find(a,"播放第 1 遍"));
                tap(a,"查看原始日志  ▾");assertNotNull(find(a,play));
                status(token,"正在「客厅」连续播放第 2 / 2 遍");
                shadowOf(Looper.getMainLooper()).idleFor(1100,TimeUnit.MILLISECONDS);
                assertNotNull(find(a,"正在播放第 2 遍"));
                assertNotNull(find(a,"正在「客厅」连续播放第 2 / 2 遍"));
                assertEquals(0,service.stops);
                end(token,"电视提前停止，已取消后续投放",true);
                shadowOf(Looper.getMainLooper()).idleFor(1100,TimeUnit.MILLISECONDS);
                assertNotNull(find(a,"已中断"));assertNotNull(find(a,"检测到中断"));
                assertNotNull(find(a,"电视提前停止，已取消后续投放"));
                assertNotNull(find(a,"开播后用时"));
                a.onBackPressed();tap(a,"异常");assertNotNull(find(a,"已中断"));
                list.pause().stop().restart().start().resume();
                assertNotNull(find(a,"已中断"));assertEquals(0,service.stops);
            }
        }
    }
    private static final String RETRY="正在重新确认电视播放状态";
    private static final String SECOND="正在「客厅」连续播放第 2 / 2 遍";
    private static final String DONE="电视已播完 2 遍，投放已结束";
    private static final String READING="电视仍在读取视频，正在恢复播放状态查询";

    private Row sevenChecks(){
        long base=java.time.LocalDateTime.of(2026,12,28,16,0).atZone(java.time.ZoneId.systemDefault())
                .toInstant().toEpochMilli();
        Row r=new Row();r.id="screen";r.device="客厅";r.file="Orca.mp4";r.goal="2 遍";
        r.planned=base;r.triggered=base+1000;r.started=base+2000;
        r.state=State.DONE;r.detail=DONE;r.ended=r.seen=base+3200000;
        r.event(r.triggered,"任务已触发，正在启动");
        r.event(r.triggered,"正在连接「客厅」");r.event(r.triggered,"正在投放第 1 遍到「客厅」");
        r.event(r.triggered,"正在连续投放 2 遍");r.event(r.started,play);
        r.event(base+1578000,SECOND);
        int[] offsets={1603,1671,1697,1746,1763,1782,1806},seconds={1,5,45,9,6,8,1};
        for(int i=0;i<offsets.length;i++){
            long at=base+offsets[i]*1000L;
            r.event(at,i==0?RETRY:READING);r.event(at+seconds[i]*1000L,SECOND);
        }
        r.event(r.ended,DONE);
        return r;
    }
    @Test public void sevenRecoveriesShowOneExpandableSummaryAndAllOriginalEvents()throws Exception{
        Row r=sevenChecks();
        String saved=r.encode();prefs("execution_past").edit().putString(r.id,saved).apply();
        Row read=only();assertFalse(read.truncated);
        List<HistoryTimeline.Step> steps=HistoryTimeline.steps(read);
        assertEquals(5,steps.size());assertEquals("播放第 1 遍",steps.get(1).title);
        assertEquals("播放第 2 遍",steps.get(2).title);assertEquals("已播完 2 遍",steps.get(4).title);
        assertEquals(7,steps.get(3).count);assertEquals(45000,steps.get(3).longest);
        org.json.JSONArray raw=read.rawEvents();assertEquals(21,raw.length());
        assertEquals(RETRY,raw.getJSONArray(6).getString(1));
        assertEquals(READING,raw.getJSONArray(18).getString(1));
        assertEquals(SECOND,raw.getJSONArray(19).getString(1));
        assertEquals(DONE,raw.getJSONArray(20).getString(1));
        String longest="16:28:17 – 16:29:02 · 45 秒";
        try(ActivityController<HistoryActivity> ui=Robolectric.buildActivity(HistoryActivity.class).setup()){
            HistoryActivity a=ui.get();tap(a,"详情  ›");
            assertNull(find(a,"暂未查到电视状态"));assertNull(find(a,longest));
            assertNull(find(a,"第 2 遍 · 共 7 次 · 最长 45 秒"));
            tap(a,"查询详情 · 已恢复 7 次  ▾");assertNotNull(find(a,longest));
            assertNotNull(find(a,"第 2 遍 · 共 7 次 · 最长 45 秒"));
            assertNotNull(find(a,"16:26:43 – 16:26:44 · 1 秒"));
            assertNotNull(find(a,"16:30:06 – 16:30:07 · 1 秒"));
            ui.recreate();a=ui.get();assertNotNull(find(a,longest));
            tap(a,"查询详情 · 已恢复 7 次  ▴");assertNull(find(a,longest));
            tap(a,"查看原始日志  ▾");assertNotNull(find(a,READING));assertNotNull(find(a,RETRY));
            assertNotNull(find(a,"16:29:02"));
            assertEquals(saved,prefs("execution_past").getString(r.id,null));
        }
    }
    @Test public void oldTruncatedLogsAreGroupedWithoutInventingTheFirstPass()throws Exception{
        Row r=sevenChecks();org.json.JSONArray raw=r.rawEvents();
        // V1.15 kept the trigger and the latest 15 events.
        for(int i=0;i<4;i++)raw.remove(1);
        raw.remove(raw.length()-1);
        r.events=raw;r.truncated=true;r.state=State.PLAYING;r.detail=SECOND;
        String before=r.encode();
        List<HistoryTimeline.Step> live=HistoryTimeline.steps(r);
        assertEquals(3,live.size());assertEquals("播放第 2 遍",live.get(1).title);
        assertEquals(7,live.get(2).count);assertEquals(before,r.encode());
        r.state=State.DONE;r.detail=DONE;r.event(r.ended,DONE);
        List<HistoryTimeline.Step> done=HistoryTimeline.steps(r);
        assertEquals(3,done.size());assertEquals(7,done.get(1).count);
        assertEquals("已播完 2 遍",done.get(2).title);
    }
    @Test public void repeatedChecksNeverHidePendingChecksPausesPassChangesOrFailures(){
        long token=startCast();status(token,play);
        for(int i=0;i<2;i++){status(token,RETRY);status(token,play);}
        status(token,"电视已暂停，等待电视继续播放");status(token,play);
        status(token,SECOND);
        for(int i=0;i<3;i++){status(token,READING);status(token,SECOND);}
        status(token,RETRY);
        List<HistoryTimeline.Step> steps=HistoryTimeline.steps(only());
        assertEquals(8,steps.size());assertEquals(2,steps.get(2).count);
        assertEquals("电视已暂停",steps.get(3).title);assertEquals("继续播放第 1 遍",steps.get(4).title);
        assertEquals("播放第 2 遍",steps.get(5).title);assertEquals(3,steps.get(6).count);
        assertEquals(HistoryTimeline.Kind.CHECK,steps.get(7).kind);
        end(token,"电视提前停止，已取消后续投放",true);
        steps=HistoryTimeline.steps(only());assertEquals(9,steps.size());
        assertEquals(HistoryTimeline.Kind.CHECK,steps.get(7).kind);
        assertEquals(HistoryTimeline.Kind.END,steps.get(8).kind);
        assertTrue(steps.get(8).title.contains("提前停止"));assertEquals(State.INTERRUPTED,only().state);
    }
    @Test public void repeatedChecksKeepBoundedDetailAndLongestEvenAfterEviction()throws Exception{
        Row r=sevenChecks();r.events=new org.json.JSONArray();
        r.event(0,"任务已触发，正在启动");r.event(1000,play);
        for(int i=1;i<=150;i++){
            r.event(i*60000L,RETRY);r.event(i*60000L+(i==2?45000:1000),play);
        }
        r.event(9200000,SECOND);r.event(9300000,DONE);
        Row read=Row.read(r.encode());List<HistoryTimeline.Step> steps=HistoryTimeline.steps(read);
        assertFalse(read.truncated);assertEquals(5,steps.size());
        assertEquals(150,steps.get(2).count);assertEquals(45000,steps.get(2).longest);
        assertEquals(32,steps.get(2).recoveries.size());assertEquals(68,read.rawEvents().length());
        assertEquals(9001000,steps.get(2).recoveries.get(31)[1]);
    }

    @Test public void historicalTwoPassScreenShowsFiveStepsAndPreservesAllNineSourceEvents()throws Exception{
        long base=java.time.LocalDateTime.of(2026,12,28,14,42).atZone(java.time.ZoneId.systemDefault())
                .toInstant().toEpochMilli();
        Row r=new Row();r.id="dec28";r.device="客厅";r.file="Orca.mp4";r.goal="2 遍";
        r.planned=base;r.triggered=base+1000;r.started=base+2400;r.ended=r.seen=base+2434000;
        r.state=State.DONE;r.detail=DONE;
        r.event(r.triggered,"任务已触发，正在启动");
        r.event(r.triggered,"正在连接「客厅」");r.event(r.triggered,"正在投放第 1 遍到「客厅」");
        r.event(r.triggered,"正在连续投放 2 遍");r.event(r.started,play);
        r.event(base+1219000,SECOND);r.event(base+2114000,RETRY);
        r.event(base+2115200,SECOND);r.event(r.ended,DONE);
        String original=r.encode();prefs("execution_past").edit().putString(r.id,original).apply();
        List<HistoryTimeline.Step> steps=HistoryTimeline.steps(only());
        assertEquals(5,steps.size());assertEquals(base+1219000,steps.get(2).at);
        assertEquals(base+2114000,steps.get(3).at);assertEquals(base+2115200,steps.get(3).replyAt);
        try(ActivityController<HistoryActivity> ui=Robolectric.buildActivity(HistoryActivity.class).setup()){
            HistoryActivity a=ui.get();tap(a,"详情  ›");
            for(String text:Arrays.asList("定时任务触发","播放第 1 遍","播放第 2 遍",
                    "查询详情 · 已恢复 1 次  ▾","已播完 2 遍","开播后 00:40:31",
                    "14:42:01","14:42:02","15:02:19","15:22:34"))
                assertNotNull(text,find(a,text));
            assertNull(find(a,"暂未查到电视状态"));assertNull(find(a,"15:17:14"));
            tap(a,"查询详情 · 已恢复 1 次  ▾");
            assertNotNull(find(a,"15:17:14 – 15:17:15 · 1 秒"));
            assertNull(find(a,SECOND));assertNull(find(a,RETRY));
            tap(a,"查看原始日志  ▾");assertNotNull(find(a,SECOND));assertNotNull(find(a,RETRY));
            ui.recreate();a=ui.get();assertNotNull(find(a,RETRY));
            tap(a,"收起原始日志  ▴");assertNull(find(a,RETRY));
            assertEquals(original,prefs("execution_past").getString(r.id,null));
            assertEquals(9,only().events.length());
        }
    }
    @Test public void unansweredCheckDoesNotClaimRecoveryOrChangeAFailedOutcome(){
        long t=startCast();status(t,play);status(t,RETRY);
        try(ActivityController<HistoryActivity> ui=Robolectric.buildActivity(HistoryActivity.class).setup()){
            HistoryActivity a=ui.get();tap(a,"详情  ›");
            assertNotNull(find(a,"同步中"));assertNull(find(a,"确认中"));
            assertNotNull(find(a,"上次确认播到第 1 遍，正在自动重试"));
            assertNotNull(find(a,"手机会自动重试，无需操作。"));
            end(t,"长时间无法连接电视，请检查手机后台联网和电视投屏状态",true);
            shadowOf(Looper.getMainLooper()).idleFor(1100,TimeUnit.MILLISECONDS);
            assertNotNull(find(a,"已中断"));
            assertNotNull(find(a,"仅凭这次查询无法判断画面是否停止。"));
            assertFalse(HistoryTimeline.steps(only()).stream().anyMatch(s->s.kind==HistoryTimeline.Kind.RECOVERED));
        }
    }
    @Test public void crossingPassDuringRetryPreservesTheNewPassAndPausingIsNotAnotherStart(){
        long t=startCast();status(t,play);status(t,"电视仍在读取视频，正在恢复播放状态查询");
        status(t,SECOND);status(t,"电视已暂停，等待电视继续播放");status(t,SECOND);
        end(t,DONE+"。未能恢复电视音量，请检查电视",false);
        List<HistoryTimeline.Step> steps=HistoryTimeline.steps(only());
        assertEquals(7,steps.size());assertEquals("查询已恢复",steps.get(2).note);
        assertEquals("播放第 2 遍",steps.get(3).title);assertEquals("电视已暂停",steps.get(4).title);
        assertEquals("继续播放第 2 遍",steps.get(5).title);
        assertTrue(steps.get(6).title.contains("未能恢复电视音量"));
    }
    @Test public void noFakePassWhenOnlySetupOrTotalIsReported(){
        long t=startCast();status(t,"正在投放第 1 遍到「客厅」");status(t,"正在连续投放 2 遍");
        status(t,"正在「客厅」连续播放共 2 遍");status(t,RETRY);
        assertEquals("正在同步电视状态，手机会自动重试",HistoryTimeline.summary(only()));
        end(t,"电视提前停止，已取消后续投放",true);
        assertEquals(State.INTERRUPTED,only().state);
        assertFalse(HistoryTimeline.steps(only()).stream().anyMatch(s->s.kind==HistoryTimeline.Kind.PLAY ||
                s.kind==HistoryTimeline.Kind.RECOVERED));
    }
    @Test public void oneSummaryAcrossPassesRetainsSeparateRawCausesAndCounts()throws Exception{
        long t=startCast();status(t,play);
        TvSession.Listener cb=service.listeners.get(t);
        cb.queryFailed("连接超时");status(t,RETRY);
        cb.queryFailed("响应超时");cb.queryFailed("响应超时");status(t,play);
        cb.queryFailed("电视拒绝请求（HTTP 403）");status(t,READING);status(t,play);
        status(t,SECOND);
        cb.queryFailed("返回数据异常（无法解析电视响应）");status(t,RETRY);
        assertEquals("上次确认播到第 2 遍，正在自动重试",TvCastService.runs().get(0).progress);
        status(t,SECOND);end(t,DONE,false);
        assertEquals(0,service.stops);assertEquals(State.DONE,only().state);
        org.json.JSONArray raw=only().rawEvents();
        assertEquals(10,raw.length());
        org.json.JSONObject first=raw.getJSONArray(2).getJSONObject(2);
        assertEquals(1,first.getInt("连接超时"));assertEquals(2,first.getInt("响应超时"));
        assertEquals(1,raw.getJSONArray(4).getJSONObject(2).getInt("电视拒绝请求（HTTP 403）"));
        assertEquals(1,raw.getJSONArray(7).getJSONObject(2).getInt("返回数据异常（无法解析电视响应）"));
        for(int i:new int[]{0,1,3,5,6,8,9})assertEquals(2,raw.getJSONArray(i).length());
        try(ActivityController<HistoryActivity> ui=Robolectric.buildActivity(HistoryActivity.class).setup()){
            HistoryActivity a=ui.get();tap(a,"详情  ›");
            String detail="查询失败 · 连接超时、响应超时 × 2";
            assertNotNull(find(a,"已播完 2 遍"));assertNull(find(a,detail));
            tap(a,"查询详情 · 已恢复 3 次  ▾");assertNull(find(a,detail));
            tap(a,"查看原始日志  ▾");assertNotNull(find(a,detail));
            assertNotNull(find(a,"查询失败 · 电视拒绝请求（HTTP 403）"));
            assertNotNull(find(a,"查询失败 · 返回数据异常（无法解析电视响应）"));
        }
    }
    @Test public void finalTailIsTentativeAndVolumeNotesAreOnlyInRawLog()throws Exception{
        p.setRepeatCount(1);p.setVolume(22);
        long t=startCast();
        TvSession.Listener callback=service.listeners.get(t);
        callback.diagnostic("预约音量 22%");
        status(t,"正在「客厅」播放第 1 遍");
        callback.diagnostic("开播后实测 8% · 已请求补调至 22%");
        callback.diagnostic("补调后实测 22% · 已符合预约");
        idle();
        assertEquals(State.PLAYING,only().state);
        assertEquals(2,only().events.length());
        CastHealth h=new CastHealth(0,true,-1);
        h.position(1217000,1215000,1215000);
        assertTrue(h.stalled(1397000));
        callback.diagnostic("无进度保护 · 电视仍报播放中");
        end(t,TvSession.stallResult(h,true,1),true);
        Row row=only();
        assertEquals(State.LIKELY,row.state);assertFalse(row.state.live());
        assertTrue(row.detail.contains("00:20:15 / 00:20:15"));
        assertEquals(3,row.events.length());assertEquals(7,row.rawEvents().length());
        assertTrue(Row.read(row.encode()).rawEvents().toString().contains("补调后实测 22%"));
        try(ActivityController<HistoryActivity> ui=Robolectric.buildActivity(HistoryActivity.class).setup()){
            HistoryActivity a=ui.get();tap(a,"已完成");assertNull(find(a,"疑似已播完"));
            tap(a,"其他");assertNotNull(find(a,"疑似已播完"));tap(a,"详情  ›");
            assertNotNull(find(a,"检测到超时"));assertNull(find(a,"已中断"));
            assertNull(find(a,"预约音量 22%"));
            tap(a,"查看原始日志  ▾");
            assertNotNull(find(a,"预约音量 22%"));
            assertNotNull(find(a,"开播后实测 8% · 已请求补调至 22%"));
            assertNotNull(find(a,"补调后实测 22% · 已符合预约"));
        }
    }
    @Test public void finalStallAtMidpointRemainsUnconfirmed(){
        long t=startCast();status(t,play);status(t,SECOND);
        CastHealth health=new CastHealth(0,true,2430250);
        health.position(1450000,1450000,2430250);
        assertTrue(health.stalled(2612000));
        end(t,TvSession.stallResult(health,true,2),true);
        assertEquals(State.UNCONFIRMED,only().state);
        assertTrue(only().detail.contains("00:24:10 / 00:40:30"));
    }
    @Test public void separatePassStallCannotMarkRemainingPassesComplete(){
        long t=startCast();status(t,play);
        CastHealth health=new CastHealth(0,true,1215126);
        health.position(1215000,1215000,1215126);
        assertTrue(health.nearEnd(1));
        end(t,TvSession.stallResult(health,false,1),true);
        assertEquals(State.INTERRUPTED,only().state);
    }
    @Test public void syncAfterPauseDoesNotReportStillPlayingAndDoesNotHideInterruption(){
        long t=startCast();status(t,play);status(t,"电视已暂停，等待电视继续播放");
        service.listeners.get(t).queryFailed("响应超时");status(t,READING);
        assertEquals("上次确认为暂停，正在自动重试",HistoryTimeline.summary(only()));
        end(t,"长时间无法连接电视，请检查手机后台联网和电视投屏状态",true);
        assertEquals(State.INTERRUPTED,only().state);assertTrue(only().rawEvents().toString().contains("响应超时"));
        assertFalse(HistoryTimeline.steps(only()).stream().anyMatch(s->s.kind==HistoryTimeline.Kind.RECOVERED));
    }
}
