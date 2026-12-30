package cn.orca.vtimer;

import android.content.*;
import android.os.Looper;
import java.util.concurrent.TimeUnit;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.*;
import org.robolectric.shadows.ShadowMediaPlayer;
import org.robolectric.shadows.util.DataSource;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="zh-rCN-w393dp-h851dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public class PlaybackSmoke {
    private ServiceController<PlaybackService> controller;
    private PlaybackService service;
    private Plan plan;
    @Before public void setup(){
        controller=Robolectric.buildService(PlaybackService.class).create();
        service=controller.get();
        plan=new Plan();
        for (int i=0;i<4;i++) {
            String path="https://example.org/mock"+i+".mp4";
            ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(path),new ShadowMediaPlayer.MediaInfo(10000,10));
            plan.items.add(new Plan.Item(path,"clip-"+i));
        }
    }
    @After public void clean(){
        for(TvCastService.Run run:TvCastService.runs())TvCastService.stop(run.token);
        Schedule.cancel(service);
        PlaybackService.stopPlayback();controller.destroy();
    }
    private void advance(long ms){shadowOf(Looper.getMainLooper()).idleFor(ms,TimeUnit.MILLISECONDS);}
    private void start(){
        plan.save(service);
        service.onStartCommand(new Intent(service,PlaybackService.class).setAction("play")
              .putExtra("start",System.currentTimeMillis()),0,1);
        advance(70);
        assertTrue(PlaybackService.status(),PlaybackService.active());
        assertEquals("clip-0",PlaybackService.title());
    }
    private Intent armPlan(boolean daily){
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true);
        java.time.LocalTime soon=java.time.LocalTime.now().plusMinutes(2);
        plan.startMinute=soon.getHour()*60+soon.getMinute();
        plan.daily=daily;
        plan.count=3;
        long next=Schedule.arm(service,plan);
        assertTrue(next>System.currentTimeMillis());
        assertEquals(next,Schedule.next(service));
        return nextBroadcast();
    }
    private Intent nextBroadcast(){
        android.app.AlarmManager am=service.getSystemService(android.app.AlarmManager.class);
        assertEquals(1,shadowOf(am).getScheduledAlarms().size());
        return shadowOf(shadowOf(am).peekNextScheduledAlarm().operation).getSavedIntent();
    }
    private void simulateDue(Intent alarm){
        long due=System.currentTimeMillis()-1000;
        Plan.store(service).edit().putLong("next:"+plan.id,due).apply();
        new AlarmReceiver().onReceive(service,alarm);
        Intent play=shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService();
        assertNotNull(play);
        assertEquals("play",play.getAction());
        assertEquals(due,play.getLongExtra("start",0L));
        service.onStartCommand(play,0,1);
        advance(70);
        assertTrue(PlaybackService.active());
        assertEquals("clip-0",PlaybackService.title());
    }
    @Test public void oneShotFiresOnce(){
        Intent alarm=armPlan(false);
        simulateDue(alarm);
        assertEquals(0L,Schedule.next(service));
        new AlarmReceiver().onReceive(service,alarm);
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService());
    }
    @Test public void alarmSchedulesTheNextTimeAndIgnoresDuplicateDelivery(){
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true);
        java.time.ZonedDateTime t=java.time.ZonedDateTime.now();
        int current=t.getHour()*60+t.getMinute();
        plan.startMinute=current;
        plan.daily=true;plan.count=2;
        plan.additional.add((current+40)%1440);
        Schedule.arm(service,plan);
        Intent first=nextBroadcast();
        simulateDue(first);
        long expected=t.withSecond(0).withNano(0).plusMinutes(40).toInstant().toEpochMilli();
        assertEquals(expected,Schedule.next(service));
        Intent next=nextBroadcast();assertNotEquals(first.getData(),next.getData());
        new AlarmReceiver().onReceive(service,first);
        assertEquals(expected,Schedule.next(service));
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService());
        PlaybackService.stopPlayback();
        assertEquals(expected,Schedule.next(service));
        Schedule.cancel(service);
    }
    @Test public void dailyRearms(){
        Intent alarm=armPlan(true);
        simulateDue(alarm);
        assertTrue(Schedule.next(service)>System.currentTimeMillis());
        assertNotEquals(alarm.getData(),nextBroadcast().getData());
    }
    @Test public void restoreThenCancel(){
        Intent old=armPlan(false);
        long when=Schedule.next(service);
        AlarmReceiver receiver=new AlarmReceiver();
        receiver.onReceive(service,new Intent(Intent.ACTION_BOOT_COMPLETED));
        Intent restored=nextBroadcast();
        assertEquals(when,Schedule.next(service));
        assertNotEquals(old.getData(),restored.getData());
        Schedule.cancel(service);
        assertEquals(0L,Schedule.next(service));
        assertTrue(shadowOf(service.getSystemService(android.app.AlarmManager.class)).getScheduledAlarms().isEmpty());
        receiver.onReceive(service,old);
        receiver.onReceive(service,restored);
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService());
    }
    @Test public void editCancelAndRestoreDoNotReplaceOtherPlans(){
        Intent old=armPlan(true);
        long local=Schedule.nextLocal(service);
        Plan tv=Plan.fromJson(plan.toJson());
        assertEquals(plan.id,tv.id);
        tv.id="";tv.tv=true;tv.tvId="uuid:lobby";
        tv.startMinute=(plan.startMinute+60)%1440;
        long other=Schedule.arm(service,tv);
        assertNotEquals(plan.id,tv.id);
        assertTrue(other>local);
        assertEquals(plan.id,Schedule.localPlan(service).id);
        assertEquals(2,Schedule.list(service).size());
        assertEquals(plan.id,Schedule.list(service).get(0).id);
        Plan edit=Schedule.list(service).get(0);
        edit.count=5;
        Schedule.arm(service,edit);
        assertEquals(5,Schedule.localPlan(service).count);
        assertEquals(2,Schedule.list(service).size());
        assertEquals(other,Schedule.next(service,tv.id));
        assertTrue(Plan.load(service).items.isEmpty());
        AlarmReceiver receiver=new AlarmReceiver();
        receiver.onReceive(service,old);
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService());
        receiver.onReceive(service,new Intent(Intent.ACTION_BOOT_COMPLETED));
        assertEquals(2,shadowOf(service.getSystemService(android.app.AlarmManager.class)).getScheduledAlarms().size());
        assertEquals(local,Schedule.next(service,plan.id));
        assertEquals(other,Schedule.next(service,tv.id));
        Schedule.cancel(service,plan.id);
        assertNull(Schedule.localPlan(service));
        assertEquals(0L,Schedule.nextLocal(service));
        assertEquals(1,Schedule.list(service).size());
        assertEquals(other,Schedule.next(service));
        assertNotNull(nextBroadcast());
    }
    @Test public void packageUpgradeMigratesLegacyReservationOnce(){
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true);
        java.time.ZoneId zone=java.time.ZoneId.systemDefault();
        plan.daily=true;plan.days=31;plan.startMinute=520;plan.additional.add(750);
        plan.tv=true;plan.tvId="uuid:legacy";plan.count=2;plan.save(service);
        long when=plan.firstSlot(System.currentTimeMillis(),zone);
        Plan.store(service).edit().putLong("next",when).putLong("day",ClockLogic.day(when,zone))
                .putString("startId","legacy").apply();
        new AlarmReceiver().onReceive(service,new Intent(Intent.ACTION_MY_PACKAGE_REPLACED));
        Plan migrated=Schedule.list(service).get(0);
        assertFalse(migrated.id.isEmpty());
        assertEquals(when,Schedule.next(service,migrated.id));
        assertEquals(plan.tvId,migrated.tvId);
        assertArrayEquals(plan.slots(),migrated.slots());
        assertFalse(Plan.store(service).contains("next"));
        assertTrue(Plan.load(service).items.isEmpty());
        Schedule.restore(service,true);
        assertEquals(1,Schedule.list(service).size());
        assertEquals(migrated.id,Schedule.list(service).get(0).id);
        assertNotNull(nextBroadcast());
    }
    @Test public void pendingLegacyAlarmCanArriveBeforeTheUpgradeBroadcast() throws org.json.JSONException {
        // v1.7 used the same pending-intent URI but had no persistent plan ID.
        java.time.ZoneId zone=java.time.ZoneId.systemDefault();
        long due=System.currentTimeMillis()-500;
        java.time.ZonedDateTime time=java.time.Instant.ofEpochMilli(due).atZone(zone);
        plan.startMinute=time.getHour()*60+time.getMinute();
        plan.tv=true;plan.tvId="uuid:legacy";plan.count=2;
        org.json.JSONObject legacy=new org.json.JSONObject(plan.toJson());
        legacy.remove("id");
        Plan.store(service).edit().putString("plan",legacy.toString())
                .putLong("next",due).putLong("day",ClockLogic.day(due,zone)).putString("startId","pending").apply();
        AlarmReceiver receiver=new AlarmReceiver();
        Intent pending=new Intent(service,AlarmReceiver.class).setAction(Schedule.START)
                .setData(android.net.Uri.parse("videotimer://alarm/pending"));
        receiver.onReceive(service,pending);
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService());
        assertEquals(1,TvCastService.runs().size());
        assertEquals(due,TvCastService.runs().get(0).start);
        assertTrue(Schedule.list(service).isEmpty());
        TvCastService.stop(TvCastService.runs().get(0).token);
        receiver.onReceive(service,new Intent(Intent.ACTION_MY_PACKAGE_REPLACED));
        receiver.onReceive(service,pending);
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService());
        assertFalse(Plan.store(service).contains("startId"));
    }
    @Test public void immediatePlaybackAndEditingLeaveReservationsAndPlayingCopyIndependent(){
        Intent old=armPlan(true);
        long next=Schedule.next(service);
        Plan immediate=Plan.fromJson(plan.toJson());
        immediate.startMinute=-1;
        immediate.items.get(0).name="now";
        assertEquals(0,Schedule.arm(service,immediate));
        assertEquals("",Plan.load(service).id);
        assertEquals("now",Plan.load(service).items.get(0).name);
        assertEquals("clip-0",Schedule.localPlan(service).items.get(0).name);
        assertEquals(next,Schedule.next(service));
        assertEquals(old.getData(),nextBroadcast().getData());
        service.onStartCommand(new Intent(service,PlaybackService.class).setAction("play")
                .putExtra("start",System.currentTimeMillis()),0,1);
        advance(70);
        assertTrue(PlaybackService.busy());
        plan.count=5;
        Schedule.arm(service,plan);
        Intent edited=nextBroadcast();
        Plan.store(service).edit().putLong("next:"+plan.id,System.currentTimeMillis()-100).apply();
        new AlarmReceiver().onReceive(service,old);
        assertTrue(Schedule.next(service)<System.currentTimeMillis());
        new AlarmReceiver().onReceive(service,edited);
        assertTrue(Schedule.next(service)>System.currentTimeMillis());
        assertEquals("now",Plan.load(service).items.get(0).name);
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService());
    }
    @Test public void scheduledTvUsesOnlyTheFiredSlotsVolumeAndRetainsOtherLevels(){
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true);
        java.time.ZonedDateTime t=java.time.ZonedDateTime.now();
        int current=t.getHour()*60+t.getMinute(),other=(current+30)%1440;
        plan.tv=true;plan.tvId="uuid:room";plan.tvName="电视";
        plan.daily=true;plan.startMinute=Math.min(current,other);plan.additional.add(Math.max(current,other));
        plan.setVolume(30);plan.adjustVolume(current,50);
        Schedule.arm(service,plan);
        long due=t.withSecond(0).withNano(0).toInstant().toEpochMilli();
        Plan.store(service).edit().putLong("next:"+plan.id,due)
            .putLong("day:"+plan.id,t.toLocalDate().toEpochDay()).apply();
        new AlarmReceiver().onReceive(service,nextBroadcast());
        assertEquals(1,TvCastService.runs().size());
        assertEquals(50,TvCastService.runs().get(0).plan.volume);
        Plan persisted=Schedule.list(service).get(0);
        assertEquals(30,persisted.volumeAt(other));assertEquals(50,persisted.volumeAt(current));
    }
    @Test public void twoTvsAtTheSameTimeStartOnceEachWithoutUsingPhonePlayback(){
        plan.tv=true;plan.tvId="uuid:lobby";plan.tvName="大厅";plan.setVolume(25);
        Intent alarm=armPlan(true);
        Plan second=Plan.fromJson(plan.toJson());
        second.id="";second.tvId="uuid:meeting";second.tvName="会议室";
        second.items.get(0).name="meeting";second.setVolume(55);
        Schedule.arm(service,second);
        long due=System.currentTimeMillis()-100;
        Plan.store(service).edit().putLong("next:"+plan.id,due).putLong("next:"+second.id,due).apply();
        new AlarmReceiver().onReceive(service,alarm);
        assertEquals(2,TvCastService.runs().size());
        assertTrue(TvCastService.busy(plan.tvId));
        assertTrue(TvCastService.busy(second.tvId));
        for(TvCastService.Run run:TvCastService.runs()){
            Intent play=shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService();
            assertNotNull(play);
            assertEquals(TvCastService.class.getName(),play.getComponent().getClassName());
            assertEquals(due,run.start);
            assertEquals(run.plan.tvId.equals(plan.tvId)?"clip-0":"meeting",run.plan.items.get(0).name);
            assertEquals(run.plan.tvId.equals(plan.tvId)?25:55,run.plan.volume);
            assertTrue(Schedule.next(service,run.plan.id)>System.currentTimeMillis());
        }
        assertFalse(PlaybackService.active());
        assertTrue(Plan.load(service).items.isEmpty());
        new AlarmReceiver().onReceive(service,alarm);
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService());
    }
    @Test public void phoneSlotCanRepeatEvenWhenFirstSlotPlaysOnlyOnce(){
        org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true);
        java.time.ZoneId zone=java.time.ZoneId.systemDefault();
        long day=ClockLogic.day(System.currentTimeMillis(),zone)+2;
        long noon=ClockLogic.at(day,750,zone);
        plan.items.subList(1,plan.items.size()).clear();
        plan.startMinute=520;plan.daily=true;plan.count=1;plan.loop=false;
        plan.additional.add(750);plan.adjustCount(750,3);
        assertEquals(noon,Schedule.armAt(service,plan,noon-60000));
        Schedule.onStartAt(service,nextBroadcast().getData().getLastPathSegment(),noon);
        Intent cmd=shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService();
        assertNotNull(cmd);assertEquals(PlaybackService.class.getName(),cmd.getComponent().getClassName());
        Plan running=Plan.load(service);assertEquals(3,running.count);assertTrue(running.loop);
        service.onStartCommand(cmd,0,1);
        advance(20500);assertTrue(PlaybackService.progressText().contains("3 / 3"));
        advance(10000);assertFalse(PlaybackService.active());
        assertEquals(ExecutionLog.State.DONE,ExecutionLog.rows(service).get(0).state);
        Plan saved=Schedule.list(service).get(0);
        assertEquals(1,saved.countAt(520));assertEquals(3,saved.countAt(750));
        assertEquals(ClockLogic.at(day+1,520,zone),Schedule.next(service,saved.id));
    }
    @Test public void stopsAtThird(){
        plan.count=3;start();
        advance(20500);assertEquals("clip-2",PlaybackService.title());
        assertTrue(PlaybackService.progressText().contains("2 / 3"));
        advance(10000);assertFalse(PlaybackService.active());
        assertTrue(PlaybackService.status().contains("3 条"));
        assertEquals(ExecutionLog.State.DONE,ExecutionLog.rows(service).get(0).state);
    }
    @Test public void historyDistinguishesSkippedItemsFromCompletedPlayback(){
        plan.count=4;plan.loop=false;start();
        PlaybackService.next();advance(31000);
        assertFalse(PlaybackService.active());
        assertEquals(ExecutionLog.State.PARTIAL,ExecutionLog.rows(service).get(0).state);
    }
    @Test public void skipDoesNotCount(){
        plan.count=1;start();
        PlaybackService.next();advance(100);
        assertEquals("clip-1",PlaybackService.title());
        assertTrue(PlaybackService.progressText().contains("0 / 1"));
        advance(10200);assertFalse(PlaybackService.active());
    }
    @Test public void pausedTimerStillStops(){
        plan.minutes=1;plan.loop=true;start();
        PlaybackService.toggle();advance(50000);assertTrue(PlaybackService.active());
        advance(10100);assertFalse(PlaybackService.active());
        assertEquals(ExecutionLog.State.TIMED,ExecutionLog.rows(service).get(0).state);
    }
    @Test public void countCanCrossListBoundary(){
        plan.count=5;plan.loop=true;start();advance(41000);
        assertEquals("clip-0",PlaybackService.title());
        advance(9900);assertFalse(PlaybackService.active());
    }
}
