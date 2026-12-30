package cn.orca.vtimer;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Looper;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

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

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Exercise the foreground service and pending deliveries without sending packets to a TV. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="zh-rCN-w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public class TvCastServiceTest {
    private Application app;
    private ServiceController<Harness> controller;
    private Harness service;
    private int deliveries;
    private long start;
    private Plan a,b;

    /** Hold the transport open until the test reports a completion, including delayed stops. */
    private static final class HeldSession extends TvSession {
        final Listener callback;
        int starts,stops,reads,level=-1,mute=-1;
        HeldSession(Harness context,TvCastService.Run job,Listener listener){
            super(context,job.plan,job.token,job.deadline,job.elapsedEnd,listener,true);
            callback=listener;
        }
        @Override public synchronized void start(){starts++;}
        @Override void readVolume(){reads++;}
        @Override void setVolume(int value){level=value;}
        @Override void setMute(boolean value){mute=value?1:0;}
        @Override void cancelRun(String reason){stops++;}
        void complete(){callback.done("播放已结束",false);idle();}
    }

    public static class Harness extends TvCastService {
        final Map<Long,HeldSession> sessions=new HashMap<>();
        @Override TvSession makeSession(TvCastService.Run job,TvSession.Listener listener){
            HeldSession session=new HeldSession(this,job,listener);
            assertNull("service started a run twice",sessions.put(job.token,session));
            return session;
        }
    }

    @Before public void setup(){
        app=RuntimeEnvironment.getApplication();
        Plan.store(app).edit().clear().commit();
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        controller=Robolectric.buildService(Harness.class).create();
        service=controller.get();
        start=System.currentTimeMillis();
        a=plan(1);b=plan(2);
    }

    @After public void tearDown(){
        for(TvCastService.Run r:new ArrayList<>(TvCastService.runs())){
            TvCastService.stop(r.token);
            HeldSession session=service.sessions.get(r.token);
            if(session!=null)session.complete();
        }
        controller.destroy();
        idle();
        Plan.store(app).edit().clear().commit();
    }

    private static Plan plan(int number){
        Plan p=new Plan();
        p.id=UUID.randomUUID().toString();
        p.tv=true;
        p.tvId="uuid:12345678-1234-4321-8888-1234567890a"+number;
        p.tvName="TCL"; // Two matching display names must not conflict.
        p.tvLocation="http://192.168.47.19"+number+"/device.xml";
        p.count=number+1;
        p.loop=true;
        p.items.add(new Plan.Item("content://samples/"+number,"movie-"+number+".mp4"));
        return p;
    }
    private static void idle(){shadowOf(Looper.getMainLooper()).idle();}
    private Intent reserve(Plan plan){
        assertTrue(TvCastService.start(app,plan,start));
        Intent i=shadowOf(app).getNextStartedService();
        assertNotNull(i);
        assertEquals(TvCastService.class.getName(),i.getComponent().getClassName());
        assertTrue(TvCastService.busy(plan.tvId));
        return i;
    }
    private static TvCastService.Run find(Plan plan){
        for(TvCastService.Run r:TvCastService.runs())if(r.plan.tvId.equalsIgnoreCase(plan.tvId))return r;
        throw new AssertionError("Missing TV "+plan.tvId);
    }
    private void deliver(Intent i){
        assertEquals(Service.START_NOT_STICKY,service.onStartCommand(i,0,++deliveries));
        idle();
    }

    private Notification foregroundControls(){
        assertFalse(shadowOf(service).isStoppedBySelf());
        assertFalse(shadowOf(service).isForegroundStopped());
        assertTrue(shadowOf(service).isLastForegroundNotificationAttached());
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,service.getForegroundServiceType());
        int id=shadowOf(service).getLastForegroundNotificationId();
        Notification n=shadowOf(app.getSystemService(NotificationManager.class)).getNotification(id);
        assertNotNull(n);
        assertTrue((n.flags&Notification.FLAG_ONGOING_EVENT)!=0);
        assertEquals(MainActivity.SHOW_CASTS,shadowOf(n.contentIntent).getSavedIntent().getAction());
        return n;
    }

    @Test public void leavingForHomeDoesNotStopLongCastOrRemoveItsControls(){
        deliver(reserve(a));
        long token=find(a).token;
        HeldSession held=service.sessions.get(token);
        ActivityController<MainActivity> ui=Robolectric.buildActivity(MainActivity.class).setup();
        ui.pause().stop();
        shadowOf(Looper.getMainLooper()).idleFor(6,TimeUnit.MINUTES);
        held.callback.status(0,0,"电视仍在播放");idle();
        assertEquals("电视仍在播放",find(a).progress);
        assertEquals(0,held.stops);
        Notification n=foregroundControls();
        assertEquals(1,n.actions.length);
        Intent stop=shadowOf(n.actions[0].actionIntent).getSavedIntent();
        assertEquals(TvCastService.STOP,stop.getAction());
        assertEquals(token,stop.getLongExtra("token",0));
        ui.destroy();
        assertEquals(0,held.stops);
        new AlarmReceiver().onReceive(app,stop);
        assertEquals(1,held.stops);
        held.complete();
        assertTrue(shadowOf(service).isForegroundStopped());
    }

    @Test public void removingRecentTaskKeepsBothWorkersAndTheNotification(){
        a.count=0;
        deliver(reserve(a));deliver(reserve(b));
        HeldSession one=service.sessions.get(find(a).token),two=service.sessions.get(find(b).token);
        service.onTaskRemoved(new Intent(app,MainActivity.class));
        shadowOf(Looper.getMainLooper()).idleFor(35,TimeUnit.MINUTES);
        assertEquals(1,one.starts);assertEquals(1,two.starts);
        assertEquals(0,one.stops);assertEquals(0,two.stops);
        assertEquals(2,TvCastService.runs().size());
        foregroundControls();
        one.complete();
        assertEquals(0,two.stops);
        Intent stop=shadowOf(foregroundControls().actions[0].actionIntent).getSavedIntent();
        assertEquals(find(b).token,stop.getLongExtra("token",0));
    }

    @Test public void identicalTvNamesKeepSeparateLiveControlsEvenAfterRestartingOne(){
        deliver(reserve(a));deliver(reserve(b));
        long ta=find(a).token,tb=find(b).token;
        HeldSession one=service.sessions.get(ta),two=service.sessions.get(tb);
        TvCastService.readVolume(ta);TvCastService.setVolume(ta,0);
        TvCastService.setVolume(tb,100);TvCastService.setMute(tb,true);
        assertEquals(1,one.reads);assertEquals(0,two.reads);
        assertEquals(0,one.level);assertEquals(100,two.level);
        assertEquals(-1,one.mute);assertEquals(1,two.mute);
        TvCastService.setVolume(tb,101);assertEquals(100,two.level);
        one.callback.volume(0,0,"first");two.callback.volume(100,1,"second");idle();
        assertEquals(0,find(a).volume);assertEquals(1,find(b).mute);
        TvCastService.stop(ta);TvCastService.setVolume(ta,60);assertEquals(0,one.level);
        one.complete();deliver(reserve(a));
        TvCastService.setMute(ta,true);one.callback.volume(15,1,"old");idle();
        assertEquals(-1,find(a).volume);assertEquals(-1,service.sessions.get(find(a).token).mute);
        assertEquals(100,find(b).volume);assertEquals("second",find(b).volumeStatus);
    }

    @Test public void simultaneousDifferentTvsCanFinishIndependently(){
        Intent first=reserve(a),second=reserve(b);
        long ta=find(a).token,tb=find(b).token;
        assertNotEquals(ta,tb);
        assertEquals(2,TvCastService.runs().size());
        a.items.get(0).name="edited.mp4";
        a.count=9;
        deliver(second);deliver(first);
        HeldSession one=service.sessions.get(ta),two=service.sessions.get(tb);
        assertEquals(1,one.starts);assertEquals(1,two.starts);
        assertEquals(2,find(a).plan.count);assertEquals(3,find(b).plan.count);
        assertEquals("movie-1.mp4",find(a).plan.items.get(0).name);
        assertEquals("movie-2.mp4",find(b).plan.items.get(0).name);
        one.callback.status(0,1,"第一台正在播放");idle();
        assertEquals("第一台正在播放",find(a).progress);
        assertNotEquals(find(a).progress,find(b).progress);
        TvCastService.stop(ta);idle();
        assertEquals(1,one.stops);assertEquals(0,two.stops);
        one.complete();
        assertFalse(TvCastService.busy(a.tvId));
        assertTrue(TvCastService.busy(b.tvId));
        assertEquals(tb,find(b).token);
        TvCastService.stop(ta);idle();
        assertEquals(0,two.stops);
        two.complete();
        assertTrue(TvCastService.runs().isEmpty());
    }

    @Test public void deadlineBroadcastOnlyStopsTheDueTv(){
        a.minutes=3;b.minutes=7;
        deliver(reserve(a));deliver(reserve(b));
        long ta=find(a).token,tb=find(b).token;
        SharedPreferences times=TvCastService.records(app);
        assertEquals(start+180000,times.getLong(ta+"/end",0));
        assertEquals(start+420000,times.getLong(tb+"/end",0));
        AlarmReceiver receiver=new AlarmReceiver();
        Intent expire=new Intent(app,AlarmReceiver.class).setAction(TvCastService.EXPIRE)
            .putExtra("token",ta);
        receiver.onReceive(app,expire);
        assertEquals(0,service.sessions.get(ta).stops);
        // Simulate the first alarm coming due without moving the wall clock for the other TV.
        times.edit().putLong(ta+"/end",System.currentTimeMillis()-1).apply();
        receiver.onReceive(app,expire);idle();
        assertEquals(1,service.sessions.get(ta).stops);
        service.sessions.get(ta).complete();
        assertFalse(times.contains(ta+"/end"));
        assertEquals(start+420000,times.getLong(tb+"/end",0));
        assertEquals(0,service.sessions.get(tb).stops);
        assertTrue(TvCastService.busy(b.tvId));
    }

    @Test public void sameTvConflictBlockedDuringHandoffAndPlayback(){
        Intent first=reserve(a);
        Plan duplicate=plan(1);
        duplicate.tvId=a.tvId.toUpperCase(java.util.Locale.ROOT);
        assertFalse(TvCastService.start(app,duplicate,start));
        deliver(first);
        assertFalse(TvCastService.start(app,duplicate,start));
        assertEquals(1,TvCastService.runs().size());
        long old=find(a).token;
        service.sessions.get(old).complete();
        deliver(reserve(duplicate));
        long fresh=find(duplicate).token;
        assertNotEquals(old,fresh);
        TvCastService.stop(old);idle();
        assertEquals(0,service.sessions.get(fresh).stops);
        assertTrue(TvCastService.busy(a.tvId));
    }

    @Test public void cancelledHandoffCannotRestartFromLateIntent(){
        Intent stale=reserve(a);
        long cancelled=find(a).token;
        TvCastService.stop(cancelled);idle();
        assertFalse(TvCastService.busy(a.tvId));
        deliver(reserve(b));
        deliver(stale);
        assertFalse(service.sessions.containsKey(cancelled));
        assertEquals(1,TvCastService.runs().size());
        assertTrue(TvCastService.busy(b.tvId));
    }

    private File importedCopy(Plan p)throws Exception{
        File directory=new File(app.getFilesDir(),"video-imports");
        Files.createDirectories(directory.toPath());
        File f=new File(directory,UUID.randomUUID().toString().replace("-","")+".mp4");
        Files.write(f.toPath(),new byte[]{1,2,3});
        p.items.get(0).uri="content://cn.orca.vtimer.imports/"+f.getName();
        assertTrue(VideoImport.isCopy(p.items.get(0).uri));
        return f;
    }
    @Test public void cleanupPreservesPendingAndPlayingVideos()throws Exception{
        File fa=importedCopy(a),fb=importedCopy(b),orphan=importedCopy(plan(3));
        Intent pending=reserve(a);
        deliver(reserve(b));
        new Plan().save(app);
        VideoImport.cleanup(app);
        assertTrue(fa.isFile());assertTrue(fb.isFile());assertFalse(orphan.exists());
        deliver(pending);
        service.sessions.get(find(a).token).complete();
        VideoImport.cleanup(app);
        assertFalse(fa.exists());assertTrue(fb.isFile());
        service.sessions.get(find(b).token).complete();
        VideoImport.cleanup(app);
        assertFalse(fb.exists());
    }
}
