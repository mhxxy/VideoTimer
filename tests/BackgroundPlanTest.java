package cn.orca.vtimer;

import android.app.AlarmManager;
import android.app.Application;
import android.content.Intent;
import android.os.Looper;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.TreeSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.shadows.ShadowAlarmManager;
import org.robolectric.shadows.ShadowAlarmManager.ScheduledAlarm;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Exercise saved TV reservations from the OS alarm through the foreground service.
 * Hold only the TV I/O open so that edits can occur while the run is live. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="zh-rCN-w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public class BackgroundPlanTest {
    public static final class Harness extends TvCastService {
        final Map<Long,TvSession.Listener> active=new HashMap<>();
        int cancellations;
        @Override TvSession makeSession(Run r,TvSession.Listener callback){
            return new TvSession(this,r.plan,r.token,r.deadline,r.elapsedEnd,callback,true){
                @Override public synchronized void start(){assertNull(active.put(r.token,callback));}
                @Override void cancelRun(String reason){cancellations++;}
            };
        }
    }

    private Application app;
    private ShadowAlarmManager alarms;
    private ServiceController<Harness> controller;
    private Harness service;
    private int deliveries;

    @Before public void setup(){
        app=RuntimeEnvironment.getApplication();
        Plan.store(app).edit().clear().commit();
        TvCastService.records(app).edit().clear().commit();
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        alarms=shadowOf(app.getSystemService(AlarmManager.class));
        controller=Robolectric.buildService(Harness.class).create();
        service=controller.get();
    }

    @After public void cleanup(){
        for(TvCastService.Run r:TvCastService.runs()){
            if(service.active.containsKey(r.token))finish(r);
            else TvCastService.stop(r.token);
        }
        Schedule.cancel(app);
        controller.destroy();
        Plan.store(app).edit().clear().commit();
    }

    private Plan plan(String tv,int minute){
        Plan p=new Plan();
        p.tv=true;p.tvId="uuid:"+tv;p.tvName=tv;p.tvLocation="http://192.168.47.192/device.xml";
        p.startMinute=minute;p.daily=true;p.count=2;p.loop=true;p.setVolume(25);
        p.items.add(new Plan.Item("content://movies/first","Orca.mp4"));
        return p;
    }

    private ScheduledAlarm alarm(Plan p){
        String id=Plan.store(app).getString("startId:"+p.id,null);
        assertNotNull(id);
        for(ScheduledAlarm a:alarms.getScheduledAlarms()){
            Intent stored=shadowOf(a.operation).getSavedIntent();
            if(Schedule.START.equals(stored.getAction()) && id.equals(stored.getData().getLastPathSegment())){
                assertEquals(AlarmReceiver.class.getName(),stored.getComponent().getClassName());
                assertEquals(AlarmManager.RTC_WAKEUP,a.getType());
                assertTrue(a.isAllowWhileIdle());
                assertEquals(ShadowAlarmManager.WINDOW_EXACT,a.getWindowLengthMs());
                assertEquals(Schedule.next(app,p.id),a.getTriggerAtMs());
                return a;
            }
        }
        throw new AssertionError("No alarm for "+p.tvName);
    }

    private Intent fire(Plan p){
        ScheduledAlarm a=alarm(p);
        // Schedule reads the real wall clock. Move only this occurrence into its
        // due window, retaining its actual registered identity and PendingIntent.
        Plan.store(app).edit().putLong("next:"+p.id,System.currentTimeMillis()-500).apply();
        alarms.fireAlarm(a);
        shadowOf(Looper.getMainLooper()).idle();
        List<Intent> broadcasts=shadowOf(app).getBroadcastIntents();
        Intent sent=broadcasts.get(broadcasts.size()-1);
        assertEquals(Schedule.START,sent.getAction());
        // The standalone Robolectric runner has no manifest to dispatch receivers.
        new AlarmReceiver().onReceive(app,sent);
        return sent;
    }

    private TvCastService.Run deliver(Plan expected){
        Intent command=shadowOf(app).getNextStartedService();
        assertNotNull(command);
        assertEquals(TvCastService.class.getName(),command.getComponent().getClassName());
        service.onStartCommand(command,0,++deliveries);
        shadowOf(Looper.getMainLooper()).idle();
        long token=command.getLongExtra("token",0);
        assertTrue(service.active.containsKey(token));
        for(TvCastService.Run r:TvCastService.runs())if(r.token==token){
            assertEquals(expected.id,r.plan.id);
            assertEquals(expected.tvId,r.plan.tvId);
            return r;
        }
        throw new AssertionError("Missing active run");
    }

    private void finish(TvCastService.Run r){
        service.active.remove(r.token).done("正常播完",false);
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void triggerAt(Plan p,long at){
        ScheduledAlarm registered=alarm(p);
        assertEquals(at,registered.getTriggerAtMs());
        String id=shadowOf(registered.operation).getSavedIntent().getData().getLastPathSegment();
        Schedule.onStartAt(app,id,at);
    }

    @Test public void weekdaySlotsDeliverTwoTwoOneThenResetToTwoOnMonday(){
        ZoneId zone=ZoneId.systemDefault();
        long friday=java.time.LocalDate.now(zone)
                .with(java.time.temporal.TemporalAdjusters.next(java.time.DayOfWeek.FRIDAY)).toEpochDay();
        Plan p=plan("TCL",520);p.days=31;
        p.additional.add(750);p.additional.add(1112);
        p.adjustVolume(750,48);p.adjustVolume(1112,15);
        p.adjustCount(1112,1);
        long morning=ClockLogic.at(friday,520,zone);
        assertEquals(morning,Schedule.armAt(app,p,morning-60000));
        int[] slots={520,750,1112,520},counts={2,2,1,2},volumes={25,48,15,25};
        for(int i=0;i<slots.length;i++){
            long at=ClockLogic.at(i==3?friday+3:friday,slots[i],zone);
            triggerAt(p,at);
            TvCastService.Run run=deliver(p);
            assertEquals(at,run.start);
            assertEquals(counts[i],run.plan.count);
            assertEquals(counts[i]>1,run.plan.loop);
            assertEquals(counts[i]>1,run.plan.localRepeat());
            assertEquals(volumes[i],run.plan.volume);
            String goal=counts[i]+" 遍";
            assertTrue(ExecutionLog.rows(app).stream().anyMatch(r->r.planned==at && goal.equals(r.goal)));
            finish(run);
            assertEquals(1,Schedule.list(app).size());
            Plan saved=Schedule.list(app).get(0);
            assertEquals(31,saved.days);
            assertArrayEquals(new int[]{520,750,1112},saved.slots());
            for(int j=0;j<3;j++){
                assertEquals(counts[j],saved.countAt(slots[j]));
                assertEquals(volumes[j],saved.volumeAt(slots[j]));
            }
        }
        assertEquals(ClockLogic.at(friday+3,750,zone),alarm(p).getTriggerAtMs());
        assertEquals(4,deliveries);
        assertEquals(0,service.cancellations);
    }

    @Test public void editingCountsDuringPlaybackSkipsOnlyTheOverlapAndKeepsNextCount(){
        ZoneId zone=ZoneId.systemDefault();
        long day=ClockLogic.day(System.currentTimeMillis(),zone)+2;
        long first=ClockLogic.at(day,520,zone),overlap=ClockLogic.at(day,535,zone),noon=ClockLogic.at(day,750,zone);
        Plan p=plan("TCL",520);p.additional.add(535);p.additional.add(750);
        Schedule.armAt(app,p,first-60000);
        triggerAt(p,first);
        TvCastService.Run active=deliver(p);
        Plan edit=Schedule.list(app).get(0);
        edit.adjustCount(520,3);edit.adjustCount(535,1);edit.adjustCount(750,4);
        assertEquals(overlap,Schedule.armAt(app,edit,first+60000));
        triggerAt(edit,overlap);
        assertNull(shadowOf(app).getNextStartedService());
        assertEquals(2,active.plan.count);
        assertEquals(0,service.cancellations);
        assertTrue(ExecutionLog.rows(app).stream().anyMatch(r->r.planned==overlap &&
                r.state==ExecutionLog.State.SKIPPED && "1 遍".equals(r.goal)));
        finish(active);
        assertNull(shadowOf(app).getNextStartedService());
        triggerAt(edit,noon);
        TvCastService.Run later=deliver(edit);
        assertEquals(4,later.plan.count);assertTrue(later.plan.loop);
        finish(later);
        triggerAt(edit,ClockLogic.at(day+1,520,zone));
        assertEquals(3,deliver(edit).plan.count);
        assertEquals(3,deliveries);
    }

    @Test public void at0850Move0840To1010KeepingTodays1230AndTomorrowsTwoSlots(){
        ZoneId zone=ZoneId.systemDefault();
        long day=ClockLogic.day(System.currentTimeMillis(),zone)+2;
        long first=ClockLogic.at(day,520,zone),second=ClockLogic.at(day,610,zone),noon=ClockLogic.at(day,750,zone);
        Plan p=plan("TCL",520);
        p.additional.add(750);p.adjustVolume(750,48);
        assertEquals(first,Schedule.armAt(app,p,first-60000));
        triggerAt(p,first);
        TvCastService.Run morning=deliver(p);
        assertEquals(noon,Schedule.next(app,p.id));
        String superseded=shadowOf(alarm(p).operation).getSavedIntent().getData().getLastPathSegment();
        Plan edit=Schedule.list(app).get(0);
        edit.replaceSlots(new TreeSet<>(Arrays.asList(610,750)),520,610);
        assertEquals(second,Schedule.armAt(app,edit,ClockLogic.at(day,530,zone)));
        assertEquals(first,morning.start);
        assertEquals(520,morning.plan.startMinute);
        assertEquals(2,morning.plan.count);
        assertEquals(25,morning.plan.volume);
        assertEquals(0,service.cancellations);
        finish(morning);
        assertNull(shadowOf(app).getNextStartedService());
        triggerAt(edit,second);
        TvCastService.Run updated=deliver(edit);
        assertEquals(second,updated.start);
        assertEquals(25,updated.plan.volume);
        assertEquals(2,updated.plan.count);
        finish(updated);
        Schedule.onStartAt(app,superseded,noon);
        assertNull(shadowOf(app).getNextStartedService());
        triggerAt(edit,noon);
        TvCastService.Run afternoon=deliver(edit);
        assertEquals(noon,afternoon.start);
        assertEquals(48,afternoon.plan.volume);
        assertEquals(2,afternoon.plan.count);
        finish(afternoon);
        assertEquals(ClockLogic.at(day+1,610,zone),alarm(edit).getTriggerAtMs());
        assertArrayEquals(new int[]{610,750},Schedule.list(app).get(0).slots());
        assertEquals(3,deliveries);
        assertEquals(0,service.cancellations);
    }

    @Test public void homeThenActivityDestructionKeepsAlarmAndStartsBackgroundCastOnce(){
        ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup();
        Plan p=plan("TCL",520);
        long when=Schedule.arm(ui.get(),p);
        ScheduledAlarm registered=alarm(p);
        ui.pause().stop().destroy();
        assertEquals(when,Schedule.next(app,p.id));
        assertEquals(registered.operation,alarm(p).operation);
        Intent first=fire(p);
        TvCastService.Run job=deliver(p);
        assertTrue(shadowOf(service).isLastForegroundNotificationAttached());
        assertEquals(p.toJson(),job.plan.toJson());
        ScheduledAlarm next=alarm(p);
        assertNotEquals(registered.operation,next.operation);
        new AlarmReceiver().onReceive(app,first);
        assertNull(shadowOf(app).getNextStartedService());
        assertEquals(next.operation,alarm(p).operation);
        assertEquals(0,service.cancellations);
        finish(job);
        assertEquals(next.operation,alarm(p).operation);
    }

    @Test public void editsPreservePlayingVideoVolumeCountAndDeadlineUntilNextStart(){
        Plan p=plan("TCL",520);p.minutes=55;
        Schedule.arm(app,p);
        fire(p);
        TvCastService.Run job=deliver(p);
        Intent obsolete=new Intent(shadowOf(alarm(p).operation).getSavedIntent());
        Plan edit=Schedule.list(app).get(0);
        edit.startMinute=750;edit.count=3;edit.setVolume(40);edit.minutes=80;
        edit.items.set(0,new Plan.Item("content://movies/replacement","Next.mp4"));
        Schedule.arm(app,edit);
        assertEquals(1,Schedule.list(app).size());
        assertEquals(p.toJson(),job.plan.toJson());
        assertEquals(job.start+55*60000L,job.deadline);
        assertEquals(job.deadline,TvCastService.records(app).getLong(job.token+"/end",0));
        assertEquals(0,service.cancellations);
        ScheduledAlarm updated=alarm(edit);
        finish(job);
        new AlarmReceiver().onReceive(app,obsolete);
        assertNull(shadowOf(app).getNextStartedService());
        assertEquals(updated.operation,alarm(edit).operation);
        fire(edit);
        TvCastService.Run next=deliver(edit);
        assertNotEquals(job.token,next.token);
        assertEquals(edit.toJson(),next.plan.toJson());
        assertEquals(next.start+80*60000L,next.deadline);
    }

    @Test public void movingSamePlanToAnotherTvWaitsForCompletionWithoutBlockingOtherPlans(){
        Plan p=plan("Lobby",520);
        Schedule.arm(app,p);
        fire(p);
        TvCastService.Run original=deliver(p);
        Plan changed=plan("Hall",540);
        changed.id=p.id;
        Schedule.arm(app,changed);
        fire(changed);
        assertNull("A live plan cannot move to another TV mid-run",shadowOf(app).getNextStartedService());
        assertEquals(1,TvCastService.runs().size());
        assertEquals(0,service.cancellations);
        assertEquals(p.toJson(),original.plan.toJson());
        ScheduledAlarm pending=alarm(changed);
        Plan independent=plan("Office",555);
        Schedule.arm(app,independent);
        fire(independent);
        TvCastService.Run parallel=deliver(independent);
        assertEquals(2,TvCastService.runs().size());
        finish(original);
        assertEquals(pending.operation,alarm(changed).operation);
        fire(changed);
        deliver(changed);
        assertTrue(TvCastService.busy(parallel.plan.tvId));
        assertEquals(0,service.cancellations);
    }

    @Test public void sameTvOverlapSkipsOnlyConflictingSlotAndDoesNotReplayItAtCompletion(){
        Plan p=plan("TCL",520);
        Schedule.arm(app,p);
        fire(p);
        TvCastService.Run playing=deliver(p);
        Plan edited=Schedule.list(app).get(0);
        edited.startMinute=535;edited.additional.add(750);edited.count=3;
        Schedule.arm(app,edited);
        Intent overlap=fire(edited);
        assertNull(shadowOf(app).getNextStartedService());
        assertEquals(p.toJson(),playing.plan.toJson());
        assertEquals(0,service.cancellations);
        ScheduledAlarm later=alarm(edited);
        finish(playing);
        new AlarmReceiver().onReceive(app,overlap);
        assertNull(shadowOf(app).getNextStartedService());
        assertEquals(later.operation,alarm(edited).operation);
        fire(edited);
        assertEquals(3,deliver(edited).plan.count);
    }

    @Test public void movingSamePlanToPhoneDoesNotLaunchLocalPlayerUntilANewSlotAfterCompletion(){
        Plan p=plan("TCL",520);
        Schedule.arm(app,p);
        fire(p);
        TvCastService.Run playing=deliver(p);
        Plan edited=Schedule.list(app).get(0);
        edited.tv=false;edited.tvId="";edited.tvName="";edited.tvLocation="";
        edited.startMinute=540;edited.count=4;edited.setVolume(-1);
        Schedule.arm(app,edited);
        fire(edited);
        assertNull(shadowOf(app).getNextStartedService());
        assertFalse(PlaybackService.busy());
        assertTrue(Plan.load(app).items.isEmpty());
        assertEquals(p.toJson(),playing.plan.toJson());
        assertEquals(0,service.cancellations);
        ScheduledAlarm later=alarm(edited);
        finish(playing);
        assertNull(shadowOf(app).getNextStartedService());
        assertEquals(later.operation,alarm(edited).operation);
        fire(edited);
        Intent cmd=shadowOf(app).getNextStartedService();
        assertNotNull(cmd);
        assertEquals(PlaybackService.class.getName(),cmd.getComponent().getClassName());
        assertEquals(edited.toJson(),Plan.load(app).toJson());
        assertTrue(TvCastService.runs().isEmpty());
    }
}
