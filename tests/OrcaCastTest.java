package cn.orca.vtimer;

import android.app.Application;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.*;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;
import static org.robolectric.Shadows.shadowOf;

/**
 * Opt in with -Dorca.fixture=<local MP4> -Dorca.ffmpeg=<FFmpeg executable>.
 * Optional -Dorca.realtime=true, -Dorca.freeze=true and -Dorca.glitches=true.
 * Use -Dorca.edit=true for an 08:40 scheduled start and an edit at 08:50.
 * For the two-pass Orca fixture use -Dorca.cachedRetry=true to simulate a
 * buffered renderer that fails one status request at media time 35:12.
 * Only the app opens the original. The simulated renderer decodes the app's
 * HTTP response to a null sink on loopback. No media or stills are exported.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="zh-rCN-w393dp-h851dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public class OrcaCastTest {
    private static final int PASSES=Integer.getInteger("orca.passes",3);
    private static final String AV="urn:schemas-upnp-org:service:AVTransport:1";
    private static final String ID="uuid:local-renderer";
    private final boolean realtime=Boolean.getBoolean("orca.realtime");
    private final boolean freeze=Boolean.getBoolean("orca.freeze");
    private final boolean glitches=Boolean.getBoolean("orca.glitches");
    private final boolean cachedRetry=Boolean.getBoolean("orca.cachedRetry");
    private long bufferedAt,retryAt;
    private boolean reconfirmed;
    private final CountDownLatch started=new CountDownLatch(1),done=new CountDownLatch(1);
    private final List<Integer> passes=new CopyOnWriteArrayList<>();
    private volatile int loads,plays,stops,droppedReplies,frozenReplies;
    private volatile long videoFrames,audioFrames,decodedMs;
    private volatile Process decoder;
    private volatile boolean decoded,failed;
    private volatile String problem,result;
    private long startNanos,passMs,frozenAt;
    private String media;
    private boolean finalPositionRead;

    private static void register(Application app,File original){
        ContentProvider provider=new ContentProvider(){
            public boolean onCreate(){return true;}
            public String getType(Uri uri){return "video/mp4";}
            public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException{
                if(!"/source".equals(uri.getPath()) || !"r".equals(mode))throw new FileNotFoundException();
                return ParcelFileDescriptor.open(original,ParcelFileDescriptor.MODE_READ_ONLY);
            }
            public Cursor query(Uri u,String[] p,String s,String[] a,String sort){return null;}
            public Uri insert(Uri u,ContentValues values){return null;}
            public int update(Uri u,ContentValues v,String s,String[] a){return 0;}
            public int delete(Uri u,String s,String[] a){return 0;}
        };
        ProviderInfo info=new ProviderInfo();
        info.authority="localfixture";
        provider.attachInfo(app,info);
        ShadowContentResolver.registerProviderInternal(info.authority,provider);
    }

    /** Actual foreground service and worker, replacing only LAN discovery and observing callbacks. */
    public static class Harness extends TvCastService {
        OrcaCastTest test;
        TvSession worker;
        @Override TvSession makeSession(Run r,TvSession.Listener delegate){
            worker=new TvSession(this,r.plan,r.token,r.deadline,r.elapsedEnd,new TvSession.Listener(){
                @Override public void status(int item,int n,String message){
                    delegate.status(item,n,message);
                    // A recovered status poll may repeat the current pass without reloading it.
                    if(message.contains("连续播放第") &&
                            (test.passes.isEmpty() || test.passes.get(test.passes.size()-1)!=n+1)){
                        test.passes.add(n+1);
                        test.progress("pass "+(n+1));
                        test.started.countDown();
                    }
                }
                @Override public void done(String message,boolean failure){
                    test.failed=failure;
                    test.result=message;
                    delegate.done(message,failure);
                    test.done.countDown();
                }
            },true){
                @Override TvDiscovery.Device locate()throws IOException{
                    Inet4Address ip=(Inet4Address)InetAddress.getByName("127.0.0.1");
                    String url=r.plan.tvLocation;
                    return new TvDiscovery.Device(ID,r.plan.tvName,url,url,AV,ip,ip);
                }
            };
            return worker;
        }
    }

    private long seconds(){return TimeUnit.NANOSECONDS.toSeconds(System.nanoTime()-startNanos);}
    private void progress(String event){
        System.out.printf(Locale.ROOT,
            "Cast %s elapsed=%ds media=%dms video=%d audio=%d load/play/stop=%d/%d/%d frozen=%d errorsInjected=%d%n",
            event,seconds(),decodedMs,videoFrames,audioFrames,loads,plays,stops,frozenReplies,droppedReplies);
        System.out.flush();
    }
    private static String time(long ms){
        return String.format(Locale.ROOT,"%02d:%02d:%02d.%03d",ms/3600000,ms/60000%60,ms/1000%60,ms%1000);
    }
    private void decode()throws IOException{
        URL url=new URL(media);
        if(!"http".equals(url.getProtocol()) || !"127.0.0.1".equals(url.getHost()))throw new IOException();
        List<String> args=new ArrayList<>(Arrays.asList(System.getProperty("orca.ffmpeg"),
            "-nostdin","-hide_banner","-nostats","-loglevel","error","-xerror",
            "-stats_period","0.25","-progress","pipe:1","-protocol_whitelist","http,tcp"));
        if(realtime)args.add("-re");
        Collections.addAll(args,"-i",media,"-map","0:v:0","-map","0:a:0","-fps_mode","passthrough",
            "-stats_mux_pre:a:0","pipe:2","-stats_mux_pre_fmt:a:0","audio={n}","-f","null","-");
        ProcessBuilder pb=new ProcessBuilder(args);
        pb.environment().put("no_proxy","127.0.0.1");
        Process p=pb.start();
        decoder=p;
        Thread audio=new Thread(()->{
            try(BufferedReader reader=new BufferedReader(new InputStreamReader(p.getErrorStream(),StandardCharsets.UTF_8))){
                String line;
                while((line=reader.readLine())!=null){
                    if(line.startsWith("audio="))audioFrames=Long.parseLong(line.substring(6).trim())+1;
                    else if(!line.isEmpty() && problem==null)
                        problem="FFmpeg: "+line.replace(media,"<loopback stream>");
                }
            }catch(Exception e){problem="FFmpeg audio pipe: "+e.getClass().getSimpleName();}
        },"audio-counter");
        audio.setDaemon(true);audio.start();
        Thread video=new Thread(()->{
            try(BufferedReader reader=new BufferedReader(new InputStreamReader(p.getInputStream(),StandardCharsets.UTF_8))){
                String line;
                while((line=reader.readLine())!=null){
                    if(line.startsWith("frame="))videoFrames=Long.parseLong(line.substring(6).trim());
                    if(line.startsWith("out_time_us=") && !line.endsWith("N/A"))
                        decodedMs=Math.max(decodedMs,Long.parseLong(line.substring(12).trim())/1000);
                }
                int exit=p.waitFor();
                audio.join(5000);
                if(exit!=0 && problem==null)problem="FFmpeg exit "+exit;
                if(audio.isAlive())problem="audio pipe not closed";
                decoded=true;
            }catch(Exception e){problem="FFmpeg video pipe: "+e.getClass().getSimpleName();}
        },"decoder-progress");
        video.setDaemon(true);video.start();
    }

    private void soap(HttpExchange x)throws IOException{
        try{
            String header=x.getRequestHeaders().getFirst("SOAPAction").replace("\"","");
            String action=header.substring(header.indexOf('#')+1);
            String request=new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
            String data="";
            switch(action){
                case "SetAVTransportURI":
                    if(++loads!=1)throw new IOException("unexpected second load");
                    media=request.split("<CurrentURI>")[1].split("</CurrentURI>")[0];
                    break;
                case "Play":
                    if(++plays!=1)throw new IOException("unexpected second play");
                    decode();break;
                case "GetTransportInfo":
                    if(cachedRetry && bufferedAt!=0 && retryAt==0 && seconds()-bufferedAt>=94){
                        // No more HTTP data has been sent for over the 90s freshness window.
                        retryAt=System.nanoTime();droppedReplies++;
                        progress("one missing status, simulated position 35:12");
                        x.sendResponseHeaders(503,-1);return;
                    }
                    if(glitches && decodedMs>=260000 && droppedReplies<4){
                        droppedReplies++;
                        x.sendResponseHeaders(503,-1);return;
                    }
                    data="<CurrentTransportState>"+(finalPositionRead?"STOPPED":"PLAYING")+"</CurrentTransportState>";
                    break;
                case "GetPositionInfo":
                    // Publish the final decoded timestamp once before reporting EOF. In accelerated
                    // mode a single normal poll interval can cover dozens of seconds of video.
                    boolean ended=decoded;
                    long position=decodedMs;
                    if(cachedRetry && !reconfirmed){
                        // Decode the complete source first, independently simulating
                        // the TV display catching up to the end of its buffer.
                        if(ended && bufferedAt==0)bufferedAt=seconds();
                        position=Math.min(position,2_018_000L+(ended?(seconds()-bufferedAt)*1000:0));
                        ended=false;
                        if(retryAt!=0){
                            reconfirmed=true;
                            System.out.println("Second pass reconfirmed after "+
                                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-retryAt)+"ms");
                        }
                    }
                    if(freeze && position>=5000 && position<passMs && !ended){
                        if(frozenAt==0)frozenAt=position;
                        if(position-frozenAt<240000){position=frozenAt;frozenReplies++;}
                    }
                    data="<TrackURI>"+media+"</TrackURI><TrackDuration>"+time(passMs*PASSES)
                        +"</TrackDuration><RelTime>"+time(position)+"</RelTime>";
                    if(ended)finalPositionRead=true;
                    break;
                case "Stop":stops++;break;
                default:throw new IOException("unexpected service action");
            }
            String xml="<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:"
                +action+"Response xmlns:u=\""+AV+"\">"+data+"</u:"+action+"Response></s:Body></s:Envelope>";
            byte[] bytes=xml.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200,bytes.length);
            x.getResponseBody().write(bytes);
        }catch(Exception e){
            problem="renderer: "+e.getClass().getSimpleName();
            x.sendResponseHeaders(500,-1);
        }finally{x.close();}
    }

    @Test public void decodedThreePassesWithPhoneInBackground()throws Exception{
        String input=System.getProperty("orca.fixture",""),ffmpeg=System.getProperty("orca.ffmpeg","");
        assumeTrue("local fixture and FFmpeg are opt-in",!input.isEmpty() && !ffmpeg.isEmpty());
        File file=new File(input);
        assertTrue("fixture missing",file.isFile());
        try(FileInputStream in=new FileInputStream(file)){
            RepeatedMovie movie=RepeatedMovie.tryOpen(in.getChannel(),0,file.length(),PASSES);
            assertNotNull("fixture unsupported for continuous playback",movie);
            passMs=movie.passMillis;
        }
        Application app=RuntimeEnvironment.getApplication();
        register(app,file);
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/tv",this::soap);
        server.start();
        ActivityController<MainActivity> activity=Robolectric.buildActivity(MainActivity.class).setup();
        ServiceController<Harness> controller=Robolectric.buildService(Harness.class).create();
        Harness service=controller.get();service.test=this;
        boolean background=false;
        boolean schedule=Boolean.getBoolean("orca.edit"),changed=false;
        java.time.ZoneId zone=java.time.ZoneId.systemDefault();
        long day=ClockLogic.day(System.currentTimeMillis(),zone)+2;
        long morning=ClockLogic.at(day,520,zone),nextStart=ClockLogic.at(day,610,zone);
        try{
            Plan p=new Plan();
            p.tv=true;p.tvId=ID;p.tvName="Local TV";p.loop=true;p.count=PASSES;
            p.tvLocation="http://127.0.0.1:"+server.getAddress().getPort()+"/tv";
            p.items.add(new Plan.Item("content://localfixture/source","Sample.mp4"));
            startNanos=System.nanoTime();
            if(schedule){
                org.robolectric.shadows.ShadowAlarmManager.setCanScheduleExactAlarms(true);
                p.daily=true;p.startMinute=520;p.additional.add(750);
                assertEquals(morning,Schedule.armAt(app,p,morning-60000));
                activity.pause().stop();background=true;
                Schedule.onStartAt(app,Plan.store(app).getString("startId:"+p.id,""),morning);
                assertEquals(ClockLogic.at(day,750,zone),Schedule.next(app,p.id));
            }else assertTrue(TvCastService.start(app,p,System.currentTimeMillis()));
            Intent i=shadowOf(app).getNextStartedService();
            assertNotNull(i);
            service.onStartCommand(i,0,1);
            assertNotNull(service.worker);
            for(int iWait=0;iWait<20 && !started.await(1,TimeUnit.SECONDS);iWait++){
                assertNull(problem);assertNull("early end: "+result,result);
            }
            assertEquals("continuous playback never started",0,started.getCount());
            shadowOf(Looper.getMainLooper()).idle();
            if(!background){activity.pause().stop();background=true;}
            assertTrue(TvCastService.busy(ID));
            ExecutionLog.Row logged=ExecutionLog.rows(app).get(0);
            assertEquals(ExecutionLog.State.PLAYING,logged.state);
            assertTrue(logged.started>0);
            long next=60,limit=realtime?Math.max(4200,passMs*PASSES/1000+300):210;
            while(!done.await(1,TimeUnit.SECONDS)){
                assertNull(problem);
                long elapsed=seconds();
                if(schedule && !changed && decodedMs>=600000){
                    activity.restart().start().resume().visible();background=false;
                    Plan edit=Schedule.list(app).get(0);
                    edit.replaceSlots(new TreeSet<>(Arrays.asList(610,750)),520,610);
                    edit.count=2;
                    assertEquals(nextStart,Schedule.armAt(app,edit,ClockLogic.at(day,530,zone)));
                    assertEquals(PASSES,TvCastService.runs().get(0).plan.count);
                    assertTrue(TvCastService.runningPlan(p.id));
                    activity.pause().stop();background=true;changed=true;
                    progress("schedule-edited-while-playing");
                }
                assertTrue("decode timeout",elapsed<=limit);
                if(elapsed>=next){progress("background");next+=60;}
            }
            progress("finished");
            shadowOf(Looper.getMainLooper()).idle();
            activity.restart().start().resume().visible();background=false;
            assertNull(problem);assertFalse(result,failed);assertTrue(result,decoded);
            assertTrue(result,result.contains("播完 "+PASSES+" 遍"));
            assertEquals(PASSES==2?Arrays.asList(1,2):Arrays.asList(1,2,3),passes);
            assertEquals(1,loads);assertEquals(1,plays);assertEquals(0,stops);
            assertFalse(TvCastService.busy(ID));
            ExecutionLog.Row finalRow=ExecutionLog.rows(app).get(0);
            assertEquals(logged.id,finalRow.id);
            assertEquals(ExecutionLog.State.DONE,finalRow.state);
            assertTrue(finalRow.ended>=logged.started);
            assertTrue(finalRow.detail.contains("播完 "+PASSES+" 遍"));
            assertTrue(finalRow.events.toString().contains("第 2"));
            if(PASSES==3)assertTrue(finalRow.events.toString().contains("第 3"));
            System.out.println("Execution log: "+finalRow.state+" · "+finalRow.detail+" · events="+finalRow.events.length());
            if(schedule){
                assertTrue(changed);
                assertEquals(nextStart,Schedule.next(app,p.id));
                assertEquals(2,Schedule.list(app).get(0).count);
                assertArrayEquals(new int[]{610,750},Schedule.list(app).get(0).slots());
            }
            assertTrue("missing video/audio",videoFrames>0 && audioFrames>0);
            assertEquals("decoded media duration",passMs*PASSES,decodedMs,1000);
            if(freeze)assertTrue(frozenReplies>1);
            if(glitches)assertEquals(4,droppedReplies);
            if(cachedRetry){
                assertEquals(1,droppedReplies);
                assertTrue(reconfirmed);
                String second="正在「Local TV」连续播放第 2 / 2 遍";
                List<String> messages=new ArrayList<>();
                for(int j=0;j<finalRow.events.length();j++)messages.add(finalRow.events.getJSONArray(j).getString(1));
                int check=messages.indexOf("正在重新确认电视播放状态");
                assertTrue(messages.toString(),check>0 && check+1<messages.size());
                assertEquals(second,messages.get(check-1));assertEquals(second,messages.get(check+1));
                System.out.println("Recorded events: "+messages);
                List<HistoryTimeline.Step> steps=HistoryTimeline.steps(finalRow);
                assertEquals(5,steps.size());
                assertEquals(HistoryTimeline.Kind.RECOVERED,steps.get(3).kind);
                assertEquals("查询已恢复，仍在播第 2 遍",steps.get(3).note);
                assertEquals("已播完 2 遍",steps.get(4).title);
                for(HistoryTimeline.Step s:steps)System.out.println(s.title+"  "+s.note);
            }
            if(realtime)assertTrue(seconds()>=passMs*PASSES/1000-5);
        }finally{
            if(service.worker!=null && service.worker.isAlive()){
                service.worker.cancelRun("test teardown");service.worker.join(5000);
            }
            if(decoder!=null && decoder.isAlive())decoder.destroyForcibly().waitFor(5,TimeUnit.SECONDS);
            server.stop(0);
            shadowOf(Looper.getMainLooper()).idle();
            controller.destroy();
            if(schedule)Schedule.cancel(app);
            if(!background)activity.pause().stop();
            activity.destroy();
        }
    }
}
