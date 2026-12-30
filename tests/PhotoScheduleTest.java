package cn.orca.vtimer;

import android.app.AlarmManager;
import android.app.Application;
import android.app.Service;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Looper;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.TimeZone;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.shadows.ShadowAlarmManager;
import org.robolectric.shadows.ShadowAlarmManager.ScheduledAlarm;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public class PhotoScheduleTest {
    private Application app;
    private AlarmManager manager;
    private TimeZone originalZone;

    @Before public void setup() {
        originalZone=TimeZone.getDefault();
        localHour(11);
        app=RuntimeEnvironment.getApplication();
        manager=app.getSystemService(AlarmManager.class);
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        app.getSharedPreferences("daily-picture",0).edit().clear().commit();
        Plan.store(app).edit().clear().commit();
    }

    @After public void cleanup() {
        TimeZone.setDefault(originalZone);
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        for(PhotoPlan p:PhotoSchedule.list(app))p.removeMedia();
        app.getSharedPreferences("daily-picture",0).edit().clear().commit();
        Schedule.cancel(app);
        manager.cancelAll();
    }

    // Move local civil time well inside each window without changing the host clock.
    private void localHour(int hour) {
        int shift=hour*60+30-LocalTime.now(ZoneOffset.UTC).toSecondOfDay()/60;
        int minutes=Math.floorMod(shift+720,1440)-720;
        TimeZone.setDefault(TimeZone.getTimeZone(ZoneOffset.ofTotalSeconds(minutes*60)));
    }

    private long at(int days,int hour) {
        return PhotoPlan.at(LocalDate.now().plusDays(days),hour*60,ZoneId.systemDefault());
    }

    private PhotoPlan seed(String tv,int start,int end) throws IOException {
        return seed(tv,start,end,127);
    }

    private PhotoPlan seed(String tv,int start,int end,int days) throws IOException {
        PhotoPlan p=new PhotoPlan(app,UUID.randomUUID().toString(),UUID.randomUUID().toString(),
            tv+".png","uuid:"+tv,tv,"",start*60,end*60,true,UUID.randomUUID().toString(),false,days);
        p.image.getParentFile().mkdirs();
        assertTrue(p.image.createNewFile());
        assertTrue(p.movie.createNewFile());
        assertTrue(app.getSharedPreferences("daily-picture",0).edit().putString(p.id,p.json()).commit());
        return p;
    }

    private ScheduledAlarm alarm(String action) {
        ScheduledAlarm found=null;
        for(ScheduledAlarm a:shadowOf(manager).getScheduledAlarms()){
            Intent saved=shadowOf(a.operation).getSavedIntent();
            if(!action.equals(saved.getAction()))continue;
            assertNull("duplicate "+action,found);
            assertEquals(AlarmManager.RTC_WAKEUP,a.getType());
            assertEquals(ShadowAlarmManager.WINDOW_EXACT,a.getWindowLengthMs());
            assertTrue(a.isAllowWhileIdle());
            Class<?> receiver=Schedule.START.equals(action)?AlarmReceiver.class:PhotoSchedule.class;
            assertEquals(receiver.getName(),saved.getComponent().getClassName());
            found=a;
        }
        return found;
    }

    private void reconcile(String action,long start,long stop) {
        new PhotoSchedule().onReceive(app,new Intent(action));
        assertEquals(start,alarm(PhotoSchedule.START).getTriggerAtMs());
        Intent launch=shadowOf(app).getNextStartedService();
        if(stop==0){
            assertNull(alarm(PhotoSchedule.END));
            assertNull(launch);
        }else{
            assertEquals(stop,alarm(PhotoSchedule.END).getTriggerAtMs());
            assertNotNull(launch);
            assertEquals(PhotoService.class.getName(),launch.getComponent().getClassName());
        }
    }

    @Test public void lateStartAllowedUntilButNotIncludingEveningBoundary() throws Exception {
        PhotoPlan p=seed("lobby",8,19);
        ZoneId zone=ZoneId.of("Asia/Shanghai");
        LocalDate day=LocalDate.of(2026,12,31);
        long open=PhotoPlan.at(day,480,zone),close=PhotoPlan.at(day,1140,zone);
        assertEquals(11*3600000L,p.duration());
        assertEquals(0,p.deadline(open-1,zone));
        assertEquals(close,p.deadline(open,zone));
        assertEquals(close,p.deadline(open+50*60000,zone));
        assertEquals(close,p.deadline(close-1,zone));
        assertEquals(0,p.deadline(close,zone));
        assertEquals(open,p.nextStart(open-1,zone));
        assertEquals(open+86400000,p.nextStart(open,zone));
        assertEquals(open+86400000,p.nextStart(close,zone));
        assertEquals(0,p.enabled(app,false).deadline(open,zone));
    }

    @Test public void weekdaysWeekendsAndCustomDaysGateLateStartsAndWrapToNextWeek() throws Exception {
        PhotoPlan work=seed("office",8,19,31),weekend=seed("lobby",8,19,96);
        PhotoPlan custom=seed("shop",8,19,1|4|64),oncePerWeek=seed("hall",8,19,1);
        assertEquals("周一至周五",work.dayLabel());
        assertEquals("周六、周日",weekend.dayLabel());
        assertEquals("周一、周三、周日",custom.dayLabel());
        ZoneId zone=ZoneId.of("Asia/Shanghai");
        LocalDate mon=LocalDate.of(2026,12,28);
        long fri=PhotoPlan.at(mon.plusDays(4),480,zone);
        long sat=PhotoPlan.at(mon.plusDays(5),480,zone);
        long sun=PhotoPlan.at(mon.plusDays(6),480,zone);
        long nextMon=PhotoPlan.at(mon.plusDays(7),480,zone);
        assertEquals(fri,work.nextStart(fri-1,zone));
        assertEquals(nextMon,work.nextStart(fri,zone));
        assertEquals(fri+work.duration(),work.deadline(fri+50*60000,zone));
        assertEquals(0,work.deadline(sat+50*60000,zone));
        assertEquals(sat,weekend.nextStart(fri,zone));
        assertEquals(sun,weekend.nextStart(sat,zone));
        assertEquals(sun+weekend.duration(),weekend.deadline(sun,zone));
        assertEquals(0,weekend.deadline(nextMon,zone));
        assertEquals(sun,custom.nextStart(fri,zone));
        assertEquals(nextMon,custom.nextStart(sun,zone));
        assertEquals(0,custom.deadline(sat,zone));
        assertEquals(nextMon,oncePerWeek.nextStart(PhotoPlan.at(mon,480,zone),zone));
    }

    @Test public void oldDailyPlanKeepsItsMediaAndCustomDaysSurviveEditsAndToggles() throws Exception {
        PhotoPlan old=seed("lobby",8,19);
        assertFalse(old.json().contains("\"days\""));
        assertEquals("每天",PhotoSchedule.get(app,old.id).dayLabel());
        int days=PhotoPlan.dayBit(LocalDate.now().plusDays(3));
        PhotoPlan changed=PhotoSchedule.save(app,old,null,old.name,old.tvId,old.tvName,"",old.start,old.end,true,days);
        assertEquals(old.mediaId,changed.mediaId);
        assertEquals(at(3,8),alarm(PhotoSchedule.START).getTriggerAtMs());
        assertNull(alarm(PhotoSchedule.END));
        assertEquals(PhotoPlan.dayLabel(days)+" 08:00 开始",PhotoSchedule.status(app,old.id));
        PhotoSchedule.enable(app,old.id,false);
        assertNull(alarm(PhotoSchedule.START));
        PhotoSchedule.enable(app,old.id,true);
        PhotoPlan resumed=PhotoSchedule.get(app,old.id);
        assertEquals(days,resumed.days);
        assertTrue(resumed.direct);
        assertEquals(at(3,8),alarm(PhotoSchedule.START).getTriggerAtMs());
        PhotoPlan edited=PhotoSchedule.save(app,resumed,null,old.name,old.tvId,old.tvName,"",old.start,old.end);
        assertEquals(days,edited.days);
        assertTrue(edited.direct);
        for(int invalid:new int[]{-1,0,128})assertThrows(IOException.class,()->
            PhotoSchedule.save(app,edited,null,old.name,old.tvId,old.tvName,"",old.start,old.end,false,invalid));
        assertEquals(edited.revision,PhotoSchedule.get(app,old.id).revision);
        assertEquals(at(3,8),alarm(PhotoSchedule.START).getTriggerAtMs());
    }

    @Test public void lateBootAndStaleAlarmsSkipUnselectedDaysOnEachTv() throws Exception {
        LocalDate today=LocalDate.now();
        PhotoPlan a=seed("A",8,19,PhotoPlan.dayBit(today));
        PhotoPlan b=seed("B",7,15,PhotoPlan.dayBit(today.plusDays(1)));
        reconcile(Intent.ACTION_BOOT_COMPLETED,at(1,7),at(0,19));
        assertEquals("明天 07:00 开始",PhotoSchedule.status(app,b.id));
        PhotoSchedule.enable(app,a.id,false);
        reconcile(PhotoSchedule.START,at(1,7),0);
        PhotoSchedule.enable(app,b.id,false);
        assertNull(alarm(PhotoSchedule.START));
        PhotoSchedule.enable(app,a.id,true);
        assertEquals(at(7,8),alarm(PhotoSchedule.START).getTriggerAtMs());
        assertEquals(at(0,19),alarm(PhotoSchedule.END).getTriggerAtMs());
    }

    @Test public void bootLateAlarmTimeChangeAndDailyRearmRespectBothDisplays() throws Exception {
        seed("lobby",8,19);
        seed("meeting",10,15);
        localHour(7);
        reconcile(Intent.ACTION_BOOT_COMPLETED,at(0,8),0);
        localHour(9);
        reconcile(PhotoSchedule.START,at(0,10),at(0,19));
        localHour(11);
        reconcile(Intent.ACTION_TIMEZONE_CHANGED,at(1,8),at(0,15));
        manager.cancelAll();
        reconcile(Intent.ACTION_BOOT_COMPLETED,at(1,8),at(0,15));
        localHour(16);
        reconcile(PhotoSchedule.END,at(1,8),at(0,19));
        localHour(20);
        reconcile(Intent.ACTION_TIME_CHANGED,at(1,8),0);
        reconcile(PhotoSchedule.START,at(1,8),0); // Stale trigger after closing.
    }

    @Test public void editingPausingAndDeletingOnePhotoPreservesOtherDisplayAndVideo() throws Exception {
        Plan video=new Plan();
        video.tv=true;
        video.tvId="uuid:video";
        video.tvName="Video";
        video.items.add(new Plan.Item("content://test/1","Orca.mp4"));
        video.daily=true;
        video.startMinute=522;
        long next=Schedule.arm(app,video);
        ScheduledAlarm reserved=alarm(Schedule.START);
        PhotoPlan a=seed("A",8,19),b=seed("B",10,15);
        PhotoSchedule.restore(app);
        assertEquals(2,PhotoSchedule.list(app).size());
        PhotoPlan moved=PhotoSchedule.save(app,a,null,a.name,a.tvId,a.tvName,a.tvLocation,7*60,18*60);
        assertEquals(a.id,moved.id);
        assertEquals(a.mediaId,moved.mediaId);
        assertNotEquals(a.revision,moved.revision);
        assertEquals(7*60,PhotoSchedule.get(app,a.id).start);
        assertEquals(at(1,7),alarm(PhotoSchedule.START).getTriggerAtMs());
        assertEquals(at(0,15),alarm(PhotoSchedule.END).getTriggerAtMs());
        PhotoSchedule.enable(app,b.id,false);
        assertEquals("已暂停",PhotoSchedule.status(app,b.id));
        assertTrue(b.movie.exists());
        assertEquals(at(0,18),alarm(PhotoSchedule.END).getTriggerAtMs());
        PhotoSchedule.enable(app,b.id,true);
        assertEquals(at(0,15),alarm(PhotoSchedule.END).getTriggerAtMs());
        PhotoSchedule.delete(app,a.id);
        assertFalse(a.image.exists());
        assertFalse(a.movie.exists());
        assertTrue(b.image.exists());
        assertTrue(b.movie.exists());
        assertEquals(b.id,PhotoSchedule.list(app).get(0).id);
        assertEquals(at(1,10),alarm(PhotoSchedule.START).getTriggerAtMs());
        PhotoSchedule.delete(app,b.id);
        assertTrue(PhotoSchedule.list(app).isEmpty());
        assertNull(alarm(PhotoSchedule.START));
        assertNull(alarm(PhotoSchedule.END));
        assertEquals(reserved.operation,alarm(Schedule.START).operation);
        assertEquals(next,Schedule.next(app,video.id));
        assertEquals(next,alarm(Schedule.START).getTriggerAtMs());
    }

    @Test public void duplicateTvAndStaleEditorCannotOverwriteExistingPlan() throws Exception {
        PhotoPlan a=seed("first",8,19),b=seed("second",9,18);
        PhotoSchedule.restore(app);
        IOException duplicate=assertThrows(IOException.class,()->PhotoSchedule.save(app,b,null,b.name,
            "UUID:FIRST","renamed","",b.start,b.end));
        assertTrue(duplicate.getMessage().contains("这台电视已有"));
        assertEquals(b.revision,PhotoSchedule.get(app,b.id).revision);
        PhotoSchedule.enable(app,b.id,false);
        assertThrows(IOException.class,()->PhotoSchedule.save(app,b,null,b.name,b.tvId,b.tvName,"",b.start,b.end));
        assertFalse(PhotoSchedule.get(app,b.id).enabled);
        assertEquals(a.revision,PhotoSchedule.get(app,a.id).revision);
        assertEquals(at(0,19),alarm(PhotoSchedule.END).getTriggerAtMs());
    }

    @Test public void deniedExactAlarmCannotEnableOrOverwritePlanAndGrantRestores() throws Exception {
        PhotoPlan p=seed("lobby",8,19);
        ShadowAlarmManager.setCanScheduleExactAlarms(false);
        assertTrue(PhotoSchedule.status(app,p.id).contains("闹钟权限"));
        assertThrows(IOException.class,()->PhotoSchedule.save(app,p,null,p.name,p.tvId,p.tvName,"",7*60,18*60));
        assertEquals(p.revision,PhotoSchedule.get(app,p.id).revision);
        PhotoSchedule.enable(app,p.id,false);
        assertThrows(IOException.class,()->PhotoSchedule.enable(app,p.id,true));
        assertFalse(PhotoSchedule.get(app,p.id).enabled);
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        PhotoSchedule.enable(app,p.id,true);
        shadowOf(app).getNextStartedService();
        manager.cancelAll();
        reconcile(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,at(1,8),at(0,19));
    }

    @Test public void newPictureIsCopiedAndSurvivesPausingAndRemovingADifferentDisplay() throws Exception {
        PhotoPlan a=seed("first",8,19);
        Uri original=Uri.parse("content://picture-test/notice");
        ByteArrayOutputStream png=new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(48,32,BufferedImage.TYPE_INT_RGB),"png",png);
        shadowOf(app.getContentResolver()).registerInputStream(original,new ByteArrayInputStream(png.toByteArray()));
        PhotoPlan b=PhotoSchedule.save(app,null,original,"notice.png","uuid:second","second","",9*60,17*60);
        assertEquals(2,PhotoSchedule.list(app).size());
        assertEquals(png.size(),b.image.length());
        assertTrue(b.movie.length()>0);
        PhotoSchedule.enable(app,a.id,false);
        PhotoSchedule.delete(app,a.id);
        assertEquals(b.revision,PhotoSchedule.get(app,b.id).revision);
        assertEquals(at(1,9),alarm(PhotoSchedule.START).getTriggerAtMs());
        assertEquals(at(0,17),alarm(PhotoSchedule.END).getTriggerAtMs());
        assertThrows(IOException.class,()->PhotoSchedule.save(app,b,null,b.name,b.tvId,b.tvName,"",780,780));
        assertTrue(b.movie.exists());
    }

    @Test public void twoWaitingWorkersCoexistUntilTheirOwnWindowEnds() throws Exception {
        shadowOf(app.getSystemService(ConnectivityManager.class)).setActiveNetworkInfo(null);
        PhotoPlan a=seed("lobby",8,19),b=seed("meeting",9,15);
        PhotoSchedule.restore(app);
        Intent launch=shadowOf(app).getNextStartedService();
        ServiceController<PhotoService> controller=Robolectric.buildService(PhotoService.class).create();
        try{
            PhotoService svc=controller.get();
            assertEquals(Service.START_STICKY,svc.onStartCommand(launch,0,1));
            long until=System.nanoTime()+3_000_000_000L;
            while(System.nanoTime()<until && (!PhotoService.status(a).contains("等待电视") ||
                    !PhotoService.status(b).contains("等待电视")))Thread.sleep(15);
            assertTrue(PhotoService.status(a).contains("等待电视"));
            assertTrue(PhotoService.status(b).contains("等待电视"));
            PhotoSchedule.enable(app,b.id,false);
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(PhotoService.status(a).contains("等待电视"));
            assertEquals("已暂停",PhotoSchedule.status(app,b.id));
            localHour(20);
            new PhotoSchedule().onReceive(app,new Intent(PhotoSchedule.END));
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(shadowOf(svc).isStoppedBySelf());
            assertNull(alarm(PhotoSchedule.END));
            assertEquals(at(1,8),alarm(PhotoSchedule.START).getTriggerAtMs());
        }finally{controller.destroy();}
    }
}
