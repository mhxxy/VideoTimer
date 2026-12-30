package cn.orca.vtimer;

import android.content.Context;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.database.Cursor;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.shadows.ShadowContentResolver;
import java.io.File;
import java.io.FileNotFoundException;
import java.nio.file.Files;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Phone-side scheduler + renderer interaction, using loopback only. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="zh-rCN-w393dp-h851dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public class TvSessionTest {
    private HttpServer server;
    private Context app;
    private Plan plan;
    private String current="";
    private volatile String mode="", result;
    private volatile boolean failed;
    private volatile int polls, stops, plays, lookups;
    private TvSession session;
    private final CountDownLatch begun=new CountDownLatch(1);
    private final CountDownLatch thirdPass=new CountDownLatch(1);
    private final List<String> loads=new CopyOnWriteArrayList<>();
    private final List<String> samples=new CopyOnWriteArrayList<>();
    private final List<Integer> passNumbers=new CopyOnWriteArrayList<>();
    private int clipSeconds=6;
    // Optional per-poll media positions in seconds. A negative entry fails that state query.
    private volatile int[] repeatTimeline;
    private volatile long advertised;
    private final List<File> clips=new ArrayList<>();
    private static final String RENDERING="urn:schemas-upnp-org:service:RenderingControl:1";
    private final List<String> actions=new CopyOnWriteArrayList<>();
    private final BlockingQueue<Integer> reportedLevels=new LinkedBlockingQueue<>();
    private final BlockingQueue<Integer> reportedMute=new LinkedBlockingQueue<>();
    private volatile int level=64,volumeAttempts;
    private volatile boolean muted;
    private boolean volumeSupported,rejectVolume;
    private volatile int levelOnPlay=-1;
    private volatile boolean rejectBeforePlay,ignoreAfterPlay,muteQueryFailsAfterPlay,staleTrackBeforePlay;
    private final List<Integer> playingReads=new CopyOnWriteArrayList<>();
    private final CountDownLatch sixthPoll=new CountDownLatch(6);

    /** Separate RenderingControl endpoint on the same simulated TV. */
    private void render(HttpExchange exchange)throws IOException{
        try{
            String head=exchange.getRequestHeaders().getFirst("SOAPAction").replace("\"","");
            String raw=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
            if(!head.startsWith(RENDERING+"#") || !raw.contains("<Channel>Master</Channel>")){
                exchange.sendResponseHeaders(400,-1);return;
            }
            String action=head.substring(head.indexOf('#')+1);
            String data="";
            switch(action){
                case "GetVolume":
                    if(plays>0 && stops==0)playingReads.add(level);
                    data="<CurrentVolume>"+level+"</CurrentVolume>";break;
                case "GetMute":
                    if(plays>0 && muteQueryFailsAfterPlay){exchange.sendResponseHeaders(500,-1);return;}
                    data="<CurrentMute>"+(muted?1:0)+"</CurrentMute>";break;
                case "SetVolume":
                    volumeAttempts++;
                    if(rejectVolume || (rejectBeforePlay && plays==0)){exchange.sendResponseHeaders(500,-1);return;}
                    if(ignoreAfterPlay && plays>0)break; // Successful reply, unchanged hardware volume.
                    level=Integer.parseInt(raw.split("<DesiredVolume>")[1].split("</DesiredVolume>")[0]);
                    actions.add("volume="+level);break;
                case "SetMute":
                    String value=raw.split("<DesiredMute>")[1].split("</DesiredMute>")[0];
                    muted=value.equals("1") || Boolean.parseBoolean(value);
                    actions.add("mute="+muted);break;
                default: exchange.sendResponseHeaders(500,-1);return;
            }
            String xml="<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:"
                +action+"Response xmlns:u=\""+RENDERING+"\">"+data+"</u:"+action+"Response></s:Body></s:Envelope>";
            byte[] bytes=xml.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,bytes.length);
            exchange.getResponseBody().write(bytes);
        }finally{exchange.close();}
    }
    private void registerClips() throws Exception {
        for(int i=0;i<2;i++){
            File file=new File(app.getCacheDir(),"local-"+i+".mp4");
            Files.write(file.toPath(),("SAMPLE-VIDEO-"+i).getBytes(StandardCharsets.US_ASCII));
            clips.add(file);
            plan.items.get(i).uri="content://samples/"+i;
        }
        ContentProvider files=new ContentProvider(){
            public boolean onCreate(){return true;}
            public String getType(Uri uri){return mode.equals("repeat")?"video/quicktime":"video/mp4";}
            public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException{
                return ParcelFileDescriptor.open(clips.get(Integer.parseInt(uri.getLastPathSegment())),ParcelFileDescriptor.MODE_READ_ONLY);
            }
            public Cursor query(Uri uri,String[] p,String s,String[] a,String sort){return null;}
            public int delete(Uri uri,String s,String[] a){return 0;}
            public int update(Uri uri,ContentValues v,String s,String[] a){return 0;}
            public Uri insert(Uri uri,ContentValues cv){return null;}
        };
        android.content.pm.ProviderInfo info=new android.content.pm.ProviderInfo();
        info.authority="samples";
        files.attachInfo(app,info);
        ShadowContentResolver.registerProviderInternal("samples",files);
    }
    private void handle(HttpExchange exchange) throws IOException {
        try {
            String head=exchange.getRequestHeaders().getFirst("SOAPAction").replace("\"","");
            String action=head.substring(head.indexOf('#')+1);
            String raw=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
            String data="";
            switch(action){
                case "SetAVTransportURI":
                    current=raw.split("<CurrentURI>")[1].split("</CurrentURI>")[0];
                    loads.add(current);
                    polls=0;
                    break;
                case "Play":
                    plays++;
                    if(levelOnPlay>=0)level=levelOnPlay;
                    actions.add("play");
                    if(mode.equals("repeat")){
                        HttpURLConnection response=(HttpURLConnection)new URL(current).openConnection(Proxy.NO_PROXY);
                        response.setRequestMethod("HEAD");
                        advertised=response.getContentLengthLong();
                        response.disconnect();
                    }
                    if(mode.equals("local") || mode.equals("mixed")){
                        URL endpoint=new URL(current);
                        if(!"127.0.0.1".equals(endpoint.getHost()))throw new IOException();
                        HttpURLConnection http=(HttpURLConnection)endpoint.openConnection(Proxy.NO_PROXY);
                        http.setConnectTimeout(700);http.setReadTimeout(1500);
                        http.setRequestProperty("Range","bytes=7-");
                        try(java.io.InputStream video=http.getInputStream()){
                            samples.add(http.getResponseCode()+":"+new String(video.readAllBytes(),StandardCharsets.US_ASCII));
                        }finally{http.disconnect();}
                    }
                    break;
                case "GetTransportInfo":
                    sixthPoll.countDown();
                    boolean playing;
                    if(repeatTimeline!=null){
                        int poll=polls++;
                        playing=poll<repeatTimeline.length;
                        if(playing && repeatTimeline[poll]<0){
                            exchange.sendResponseHeaders(503,-1);return;
                        }
                    }else{
                        playing=polls++<(mode.equals("repeat")?plan.count:1) || mode.equals("hold")
                            || (plan.loop && plan.count==0 && (mode.equals("repeat") || plays>=3));
                    }
                    data="<CurrentTransportState>"+(playing?"PLAYING":"STOPPED")+"</CurrentTransportState>";
                    break;
                case "GetPositionInfo":
                    if(mode.equals("repeat")){
                        int duration=clipSeconds*plan.count;
                        int pos=repeatTimeline==null?clipSeconds*polls-1:repeatTimeline[polls-1];
                        data=String.format(Locale.ROOT,"<TrackURI>%s</TrackURI><TrackDuration>00:%02d:%02d</TrackDuration><RelTime>00:%02d:%02d</RelTime>",
                            current,duration/60,duration%60,pos/60,pos%60);
                        break;
                    }
                    boolean other=mode.equals("alreadySwitched") || (mode.equals("switch") && plays>0)
                            || (staleTrackBeforePlay && plays==0);
                    data="<TrackURI>"+(other?"http://other.invalid/tv.mp4":current)+"</TrackURI>"
                        +"<TrackDuration>"+(mode.equals("early")?"00:05:00":"00:00:03")+"</TrackDuration><RelTime>00:00:02</RelTime>";
                    break;
                case "Stop": stops++;actions.add("stop");break;
                default: throw new IOException();
            }
            String xml="<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:"+action+"Response xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"+data+"</u:"+action+"Response></s:Body></s:Envelope>";
            byte[] reply=xml.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,reply.length);
            exchange.getResponseBody().write(reply);
        }finally{exchange.close();}
    }
    @Before public void prepare() throws Exception {
        app=RuntimeEnvironment.getApplication();
        // A mock direct-link source on a separate listener, like an existing online MP4.
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/tv",this::handle);
        server.createContext("/volume",this::render);
        source=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        source.createContext("/second.mp4",x->{
            byte[] data="DIRECT".getBytes(StandardCharsets.US_ASCII);
            x.sendResponseHeaders(200,data.length);
            try(java.io.OutputStream stream=x.getResponseBody()){stream.write(data);}
            finally{x.close();}
        });
        source.start();
        server.start();
        plan=new Plan();
        plan.tv=true; plan.tvId="uuid:living-room";plan.tvName="客厅";
        plan.tvLocation="http://127.0.0.1:"+server.getAddress().getPort()+"/tv";
        for(int n=1;n<=3;n++)plan.items.add(new Plan.Item("https://example.invalid/"+n+".mp4","片段 "+n));
        plan.daily=true;plan.count=2;plan.startMinute=720;
        makeSession();
    }
    private void makeSession(){
        plan.save(app);
        Plan loaded=Plan.load(app);
        assertTrue(loaded.cast());assertEquals(plan.tvId,loaded.tvId);
        assertEquals(plan.count,loaded.count);assertEquals(720,loaded.startMinute);assertTrue(loaded.daily);
        assertEquals(plan.volume,loaded.volume);assertEquals(plan.restoreVolume,loaded.restoreVolume);
        boolean unlimited=loaded.loop && loaded.count==0;
        session=new TvSession(app,loaded,441,unlimited?0:System.currentTimeMillis()+90000L,0,new TvSession.Listener(){
            public void status(int i,int n,String message){
                if(message.contains("播放第"))begun.countDown();
                if(message.contains("连续播放第"))passNumbers.add(n+1);
                if(n==2 && message.contains("播放第"))thirdPass.countDown();
            }
            public void done(String msg,boolean failure){result=msg;failed=failure;}
            @Override public void volume(int percent,int mute,String status){
                reportedLevels.offer(percent);reportedMute.offer(mute);
            }
        },unlimited){
            @Override TvDiscovery.Device locate() throws IOException{
                if(++lookups==1 && mode.equals("booting"))throw new IOException("TV still starting");
                Inet4Address ip=(Inet4Address)InetAddress.getByName("127.0.0.1");
                TvVolume volume=volumeSupported?
                    new TvVolume("http://127.0.0.1:"+server.getAddress().getPort()+"/volume",RENDERING,""):null;
                return new TvDiscovery.Device(loaded.tvId,loaded.tvName,loaded.tvLocation,loaded.tvLocation,
                    "urn:schemas-upnp-org:service:AVTransport:1",ip,ip,volume);
            }
        };
    }
    @After public void teardown() throws Exception {
        if(session!=null && session.isAlive()){session.cancelRun("清理");session.join(3500);}
        server.stop(0);
        source.stop(0);
        for(File f:clips)Files.deleteIfExists(f.toPath());
    }
    private void awaitDone() throws Exception {
        session.join(12000);
        assertFalse("TV task did not terminate",session.isAlive());
        assertNotNull(result);
        assertFalse(Plan.store(app).contains("tvUri"));
        assertFalse(Plan.store(app).contains("tvRun"));
    }
    private File prepareRepeat(int passes)throws Exception{
        mode="repeat";registerClips();
        File fixture=new File(System.getProperty("repeat.fixture","tests/blank.mov"));
        clipSeconds=Integer.getInteger("repeat.seconds",6);
        Files.copy(fixture.toPath(),clips.get(0).toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        plan.items.subList(1,plan.items.size()).clear();
        plan.loop=true;plan.count=passes;makeSession();
        return fixture;
    }
    private void repeatInOneSession(int passes)throws Exception{
        File fixture=prepareRepeat(passes);
        session.start();awaitDone();
        assertFalse(result,failed);
        assertTrue(result,result.contains("播完 "+passes+" 遍"));
        assertEquals(1,loads.size());assertEquals(1,plays);assertEquals(0,stops);
        assertTrue(advertised>fixture.length());
        assertEquals(passes,passNumbers.size());
        for(int p=0;p<passes;p++)assertEquals(p+1,(int)passNumbers.get(p));
        System.out.println("MOV passes="+passes+", loads="+loads.size()+", plays="+plays+", stops="+stops);
    }
    @Test public void twoContinuousPasses()throws Exception{repeatInOneSession(2);}
    @Test public void threeContinuousPasses()throws Exception{repeatInOneSession(3);}

    /** Keep the service, worker and execution log real. Only replace LAN discovery. */
    public static class LoopbackService extends TvCastService {
        TvSession worker;
        @Override TvSession makeSession(Run run,TvSession.Listener listener){
            worker=new TvSession(this,run.plan,run.token,run.deadline,run.elapsedEnd,listener,true){
                @Override TvDiscovery.Device locate()throws IOException{
                    Inet4Address ip=(Inet4Address)InetAddress.getByName("127.0.0.1");
                    String url=run.plan.tvLocation;
                    return new TvDiscovery.Device(run.plan.tvId,run.plan.tvName,url,url,
                        "urn:schemas-upnp-org:service:AVTransport:1",ip,ip);
                }
            };
            return worker;
        }
    }
    @Test public void oneFailedStatePollDuringSecondPassDoesNotRestartPlayback()throws Exception{
        File fixture=prepareRepeat(2);
        // The renderer only issues HEAD, so no recent payload masks the status-query failure.
        repeatTimeline=new int[]{clipSeconds-1,clipSeconds,-1,2*clipSeconds-1};
        ServiceController<LoopbackService> controller=Robolectric.buildService(LoopbackService.class).create();
        try{
            assertTrue(TvCastService.start(app,plan,System.currentTimeMillis()));
            Intent start=shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService();
            assertNotNull(start);
            controller.get().onStartCommand(start,0,1);
            session=controller.get().worker;
            assertNotNull(session);
            session.join(12000);
            assertFalse("TV task did not terminate",session.isAlive());
            shadowOf(Looper.getMainLooper()).idle();
            assertFalse(TvCastService.busy(plan.tvId));
            assertEquals(repeatTimeline.length+2,polls); // Two final STOPPED confirmations.
            assertEquals(1,loads.size());assertEquals(1,plays);assertEquals(0,stops);
            assertTrue(advertised>fixture.length());
            List<ExecutionLog.Row> rows=ExecutionLog.rows(app);
            assertEquals(1,rows.size());
            ExecutionLog.Row row=rows.get(0);
            assertEquals(row.detail,ExecutionLog.State.DONE,row.state);
            assertTrue(row.rawEvents().toString().contains("电视服务暂不可用（HTTP 503）"));
            List<String> events=new ArrayList<>();
            for(int i=0;i<row.events.length();i++)events.add(row.events.getJSONArray(i).getString(1));
            String first="正在「客厅」连续播放第 1 / 2 遍",second="正在「客厅」连续播放第 2 / 2 遍";
            assertTrue(events.toString(),events.contains(first));
            List<String> playback=events.subList(events.indexOf(first),events.size());
            assertEquals(Arrays.asList(first,second,"正在重新确认电视播放状态",second,"电视已播完 2 遍，投放已结束"),
                playback);
            System.out.println("GetTransportInfo 503, load/play/stop="+loads.size()+"/"+plays+"/"+stops
                +", "+row.state+" "+playback);
        }finally{
            controller.destroy();
            shadowOf(Looper.getMainLooper()).idle();
        }
    }
    private void stopDuringThirdPass()throws Exception{
        session.start();
        assertTrue("did not reach third pass",thirdPass.await(10,TimeUnit.SECONDS));
        assertTrue(session.isAlive());assertEquals(0,stops);
        session.cancelRun("手动结束");awaitDone();
        assertFalse(result,failed);assertEquals("手动结束",result);assertEquals(1,stops);
    }
    @Test public void unlimitedLocalRepeatKeepsOneStreamUntilManualStop()throws Exception{
        File fixture=prepareRepeat(0);
        stopDuringThirdPass();
        assertEquals(1,loads.size());assertEquals(1,plays);
        assertTrue(advertised>fixture.length());
        assertEquals(Arrays.asList(1,2,3),passNumbers.subList(0,3));
    }
    @Test public void unlimitedDirectRepeatStartsThirdPassAndStopsOnRequest()throws Exception{
        mode="mixed";
        String direct="http://127.0.0.1:"+source.getAddress().getPort()+"/second.mp4";
        plan.items.clear();plan.items.add(new Plan.Item(direct,"同一条视频"));
        plan.loop=true;plan.count=0;makeSession();
        stopDuringThirdPass();
        assertEquals(Arrays.asList(direct,direct,direct),loads);assertEquals(3,plays);
    }
    @Test public void unlimitedRepeatDoesNotTakeOverAnotherShow()throws Exception{
        mode="switch";
        plan.items.subList(1,plan.items.size()).clear();
        plan.loop=true;plan.count=0;makeSession();
        session.start();awaitDone();
        assertTrue(result,failed);assertTrue(result,result.contains("其他内容"));
        assertEquals(1,loads.size());assertEquals(1,plays);assertEquals(0,stops);
    }
    @Test public void unsupportedLocalClipStillPlaysTwice() throws Exception {
        mode="local";registerClips();
        plan.items.subList(1,plan.items.size()).clear();
        plan.loop=true;plan.count=2;makeSession();
        session.start();awaitDone();
        assertFalse(result,failed);assertTrue(result,result.contains("播完 2 遍"));
        assertEquals(Arrays.asList("206:VIDEO-0","206:VIDEO-0"),samples);
        assertEquals(2,loads.size());assertEquals(2,plays);
    }
    @Test public void sameDirectClipExactlyTwice() throws Exception {
        mode="mixed";
        String direct="http://127.0.0.1:"+source.getAddress().getPort()+"/second.mp4";
        plan.items.clear();plan.items.add(new Plan.Item(direct,"同一条视频"));
        plan.loop=true;plan.count=2;makeSession();
        session.start();awaitDone();
        assertFalse(result,failed);assertTrue(result,result.contains("播完 2 遍"));
        assertEquals(Arrays.asList("200:DIRECT","200:DIRECT"),samples);
        assertEquals(Arrays.asList(direct,direct),loads);assertEquals(2,plays);
    }
    @Test public void tvStartingAtScheduledTimeIsRetriedAndPlaysExactlyOnce() throws Exception {
        mode="booting";
        plan.items.subList(1,plan.items.size()).clear();
        plan.count=1;
        makeSession();
        session.start();awaitDone();
        assertFalse(result,failed);
        assertEquals(2,lookups);
        assertEquals(Collections.singletonList(plan.items.get(0).uri),loads);
        assertEquals(1,plays);
        assertEquals(0,stops);
    }
    @Test public void sendsTwoThenFinishes() throws Exception {
        session.start();awaitDone();
        assertFalse(result,failed);assertTrue(result,result.contains("播完 2 条"));
        assertEquals(Arrays.asList(plan.items.get(0).uri,plan.items.get(1).uri),loads);
        assertEquals(2,plays);assertEquals(0,stops);
    }
    @Test public void servesLocalFilesAndReleasesUrls() throws Exception {
        mode="local";registerClips();makeSession();
        Inet4Address loopback=(Inet4Address)InetAddress.getByName("127.0.0.1");
        try(TvFile preflight=TvFile.open(app,loopback,loopback,plan.items.get(0).uri)){
            assertEquals("video/mp4",preflight.mime());
        }
        session.start();awaitDone();
        assertFalse(result,failed);
        assertEquals(Arrays.asList("206:VIDEO-0","206:VIDEO-1"),samples);
        for(String url:loads){
            HttpURLConnection c=(HttpURLConnection)new URL(url).openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(500);c.setReadTimeout(500);
            try{c.getResponseCode();fail("video still accessible");}catch(IOException expected){}
            finally{c.disconnect();}
        }
    }
    private HttpServer source;
    @Test public void localThenDirect() throws Exception {
        mode="mixed";registerClips();
        String direct="http://127.0.0.1:"+source.getAddress().getPort()+"/second.mp4";
        plan.items.get(1).uri=direct;
        makeSession();
        session.start();awaitDone();
        assertFalse(result,failed);
        assertEquals(Arrays.asList("206:VIDEO-0","200:DIRECT"),samples);
        assertEquals(direct,loads.get(1));
        assertEquals(2,plays);
    }
    @Test public void doesNotInterruptOtherShow() throws Exception {
        mode="switch";session.start();awaitDone();
        assertTrue(result,failed);assertEquals(1,plays);assertEquals(0,stops);
        assertTrue(result,result.contains("其他内容"));
    }
    @Test public void earlyStopNeverStartsNext() throws Exception {
        mode="early";session.start();awaitDone();
        assertTrue(result,failed);assertEquals(1,plays);assertEquals(0,stops);
        assertTrue(result,result.contains("提前停止"));
    }
    @Test public void manualCancelStopsTarget() throws Exception {
        mode="hold";session.start();
        assertTrue(String.valueOf(result),begun.await(6,TimeUnit.SECONDS));
        session.cancelRun("手动结束");awaitDone();
        assertFalse(result,failed);assertEquals(1,plays);assertEquals(1,stops);
    }

    private void startWithVolume(int percent)throws Exception{
        plan.items.subList(1,plan.items.size()).clear();
        plan.loop=true;plan.volume=percent;
        makeSession();session.start();
        if(mode.equals("hold"))assertTrue("playback never started",begun.await(6,TimeUnit.SECONDS));
    }
    @Test public void volumeSetBeforeFirstPlayOnlyAndRestoredAfterLastPass()throws Exception{
        volumeSupported=true;
        startWithVolume(30);awaitDone();
        assertFalse(result,failed);
        assertEquals(Arrays.asList("volume=30","play","play","volume=64"),actions);
        assertEquals(64,level);
    }
    // Keep the simulated TV in PLAYING through the delayed volume check.
    // Verify actual SOAP reads before Stop, excluding the restoration read.
    private void beginVolumeCheck(int target,int firstReport)throws Exception{
        volumeSupported=true;mode="hold";level=8;
        startWithVolume(target);
        awaitReport(reportedLevels,firstReport);
    }
    private void endVolumeCheck()throws Exception{
        assertTrue("playback stopped during volume check",session.isAlive());
        assertEquals(1,plays);assertEquals(0,stops);
        session.cancelRun("手动结束");awaitDone();
        assertFalse(result,failed);assertEquals(1,stops);assertEquals(8,level);
    }
    @Test public void playResetIsCorrectedOnceVerifiedAndRestored()throws Exception{
        levelOnPlay=8;
        beginVolumeCheck(22,22);
        assertTrue(sixthPoll.await(10,TimeUnit.SECONDS));
        assertEquals(Arrays.asList(8,22),playingReads);
        assertEquals(22,level);
        endVolumeCheck();
        assertEquals(Arrays.asList("volume=22","play","volume=22","stop","volume=8"),actions);
    }
    @Test public void matchingVolumeIsCheckedWithoutAnotherWrite()throws Exception{
        beginVolumeCheck(22,22);
        assertTrue(sixthPoll.await(10,TimeUnit.SECONDS));
        assertEquals(Collections.singletonList(22),playingReads);
        endVolumeCheck();
        assertEquals(Arrays.asList("volume=22","play","stop","volume=8"),actions);
    }
    @Test public void manualVolumeTakesPriorityOverPendingCheck()throws Exception{
        beginVolumeCheck(32,32);
        session.setVolume(22);awaitReport(reportedLevels,22);
        assertTrue(sixthPoll.await(10,TimeUnit.SECONDS));
        assertEquals(22,level);
        endVolumeCheck();
        assertEquals(Arrays.asList("volume=32","play","volume=22","stop","volume=8"),actions);
        assertEquals(32,Plan.load(app).volume);
    }
    @Test public void volumeRejectedBeforePlayIsAppliedAfterPlay()throws Exception{
        rejectBeforePlay=true;
        beginVolumeCheck(22,8);
        awaitReport(reportedLevels,22);
        assertEquals(Arrays.asList(8,22),playingReads);
        assertEquals(2,volumeAttempts);assertEquals(22,level);
        endVolumeCheck();
        assertEquals(Arrays.asList("play","volume=22","stop","volume=8"),actions);
    }
    @Test public void delayedCheckNeverUnmutesOrRaisesMutedTv()throws Exception{
        muted=true;muteQueryFailsAfterPlay=true;
        beginVolumeCheck(22,8);
        assertTrue(sixthPoll.await(10,TimeUnit.SECONDS));
        endVolumeCheck();
        assertTrue(muted);assertEquals(0,volumeAttempts);
        assertEquals(Arrays.asList("play","stop"),actions);
    }
    @Test public void staleTrackAtLoadCanBeCorrectedAfterPlaybackIsConfirmed()throws Exception{
        staleTrackBeforePlay=true;
        beginVolumeCheck(22,8);
        awaitReport(reportedLevels,22);
        assertEquals(Arrays.asList(8,22),playingReads);
        endVolumeCheck();
        assertEquals(Arrays.asList("play","volume=22","stop","volume=8"),actions);
    }
    @Test public void muteDuringFirstSecondsPreventsAnyCorrection()throws Exception{
        levelOnPlay=8;
        beginVolumeCheck(22,22);
        muted=true;
        assertTrue(sixthPoll.await(10,TimeUnit.SECONDS));
        assertEquals(Collections.singletonList(8),playingReads);
        assertTrue(muted);assertEquals(8,level);
        endVolumeCheck();
        assertEquals(Arrays.asList("volume=22","play","stop"),actions);
    }
    @Test public void ignoredCorrectionShowsMeasuredVolumeAndDoesNotLoop()throws Exception{
        levelOnPlay=8;ignoreAfterPlay=true;
        beginVolumeCheck(22,22);
        awaitReport(reportedLevels,8);
        assertTrue(sixthPoll.await(10,TimeUnit.SECONDS));
        assertEquals(Arrays.asList(8,8),playingReads);
        assertEquals(2,volumeAttempts);
        endVolumeCheck();
        assertEquals(2,volumeAttempts);
    }
    @Test public void mutedTvKeepsItsVolumeAndMuteState()throws Exception{
        volumeSupported=true;muted=true;plan.count=1;
        startWithVolume(30);awaitDone();
        assertFalse(result,failed);assertTrue(muted);assertEquals(64,level);
        assertEquals(Collections.singletonList("play"),actions);
    }
    @Test public void volumeRestoredWhenUserEndsThisCast()throws Exception{
        volumeSupported=true;mode="hold";
        startWithVolume(30);assertEquals(30,level);
        session.cancelRun("手动结束");awaitDone();
        assertFalse(result,failed);assertEquals(1,stops);
        assertEquals(2,volumeAttempts);assertEquals(64,level);
    }
    @Test public void remoteAdjustmentIsNotOverwrittenOnStop()throws Exception{
        volumeSupported=true;mode="hold";
        startWithVolume(30);assertEquals(30,level);
        level=17; // Someone used the physical TV remote.
        session.cancelRun("手动结束");awaitDone();
        assertFalse(result,failed);assertEquals(1,stops);
        assertEquals(1,volumeAttempts);assertEquals(17,level);
    }
    @Test public void volumeNotRestoredAfterTvChangesTrack()throws Exception{
        volumeSupported=true;mode="switch";
        startWithVolume(30);awaitDone();
        assertTrue(result,failed);assertEquals(0,stops);
        assertEquals(Arrays.asList("volume=30","play"),actions);
    }
    @Test public void mismatchedUriBeforeInitialVolumeWriteNeverChangesSound()throws Exception{
        volumeSupported=true;mode="alreadySwitched";
        startWithVolume(30);awaitDone();
        assertTrue(result,failed);assertEquals(0,stops);
        assertEquals(0,volumeAttempts);assertEquals(64,level);
    }
    @Test public void liveVolumeAndMuteRestoreBothWhenEnabled()throws Exception{
        volumeSupported=true;mode="hold";plan.restoreVolume=true;
        startWithVolume(-1);assertEquals(0,volumeAttempts);
        session.setVolume(37);awaitReport(reportedLevels,37);
        session.setMute(true);awaitReport(reportedMute,1);
        session.cancelRun("手动结束");awaitDone();
        assertFalse(result,failed);assertEquals(1,stops);
        assertFalse(muted);assertEquals(64,level);
    }
    @Test public void missingVolumeServiceStillPlays()throws Exception{
        plan.count=1;
        startWithVolume(30);awaitDone();
        assertFalse(result,failed);assertEquals(1,plays);
        assertEquals(0,volumeAttempts);assertEquals(64,level);
    }
    @Test public void rejectedVolumeCommandStillPlays()throws Exception{
        volumeSupported=true;rejectVolume=true;plan.count=1;
        startWithVolume(30);awaitDone();
        assertFalse(result,failed);assertEquals(1,plays);
        assertTrue(volumeAttempts>0);assertEquals(64,level);
    }
    private static void awaitReport(BlockingQueue<Integer> reports,int expected)throws Exception{
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
        for(;;){
            Integer report=reports.poll(until-System.nanoTime(),TimeUnit.NANOSECONDS);
            assertNotNull("missing live TV control update "+expected,report);
            if(report==expected)return;
        }
    }
    @Test public void liveVolumeAndMuteStayAppliedWhenRestorationDisabled()throws Exception{
        volumeSupported=true;mode="hold";plan.restoreVolume=false;
        startWithVolume(-1);
        assertEquals(0,volumeAttempts);
        session.readVolume();awaitReport(reportedLevels,64);
        session.setVolume(47);awaitReport(reportedLevels,47);assertEquals(47,level);
        session.setMute(true);awaitReport(reportedMute,1);assertTrue(muted);
        session.cancelRun("手动结束");awaitDone();
        assertFalse(result,failed);assertEquals(1,stops);
        assertTrue(muted);assertEquals(47,level);
    }
}
