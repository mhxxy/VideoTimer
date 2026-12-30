package cn.orca.vtimer;

import android.app.Application;
import android.content.Intent;
import android.os.Looper;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Two independent loopback AVTransport receivers. Only discovery and time are simulated. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="zh-rCN-w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public class PhotoSessionTest {
    private static final String AV="urn:schemas-upnp-org:service:AVTransport:1";
    private Application app;
    private final List<Screen> screens=new ArrayList<>();
    private ServiceController<VideoService> controller;
    public static class VideoService extends TvCastService{
        TvDiscovery.Device screen;
        @Override TvSession makeSession(Run job,TvSession.Listener listener){
            return new TvSession(this,job.plan,job.token,job.deadline,job.elapsedEnd,listener,true){
                @Override TvDiscovery.Device locate(){return screen;}
            };
        }
    }
    private final class Screen {
        final HttpServer http;
        final PhotoPlan picture;
        final PhotoSession worker;
        final TvDiscovery.Device device;
        final List<String> actions=new CopyOnWriteArrayList<>();
        volatile String uri="";
        volatile boolean online,expire;
        volatile int stoppedReplies;
        volatile int attempts,videoChecks,failures,stops;
        Screen(String id)throws Exception{
            screens.add(this);
            Inet4Address ip=(Inet4Address)InetAddress.getByName("127.0.0.1");
            http=HttpServer.create(new InetSocketAddress(ip,0),0);
            http.createContext("/control",this::handle);
            http.start();
            String address="http://127.0.0.1:"+http.getAddress().getPort()+"/control";
            device=new TvDiscovery.Device("uuid:"+id,id,address,address,AV,ip,ip);
            picture=new PhotoPlan(app,id,UUID.randomUUID().toString(),"picture",device.id,id,address,480,1140,true,id);
            picture.movie.getParentFile().mkdirs();
            PhotoAvc.write(picture.movie,picture.duration(),320,180,(top,count,pixels)->Arrays.fill(pixels,0xff8825aa));
            worker=new PhotoSession(app,picture,1000,()->{}){
                @Override TvDiscovery.Device connect()throws IOException{
                    attempts++;
                    if(!online)throw new IOException("TV offline");
                    return device;
                }
                @Override long now(){return expire?1000:0;}
                @Override void pause(long millis)throws InterruptedException{Thread.sleep(8);}
            };
            worker.start();
        }
        void handle(HttpExchange ex)throws IOException{
            try{
                String request=new String(ex.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
                String method=ex.getRequestHeaders().getFirst("SOAPAction").replace("\"","").split("#")[1];
                String data="";
                switch(method){
                    case "SetAVTransportURI":
                        uri=request.split("<CurrentURI>")[1].split("</CurrentURI>")[0];
                        videoChecks=0;
                        break;
                    case "Play":
                        if(uri.startsWith("http://127.0.0.1:")){
                            HttpURLConnection media=(HttpURLConnection)new URL(uri).openConnection(Proxy.NO_PROXY);
                            media.setRequestProperty("Range","bytes=4-7");
                            media.setReadTimeout(1800);
                            try(InputStream stream=media.getInputStream()){
                                String header=new String(stream.readAllBytes(),StandardCharsets.UTF_8);
                                if(!"ftyp".equals(header) || media.getResponseCode()!=206)throw new IOException("Bad MP4");
                            }finally{media.disconnect();}
                            actions.add("photo");
                        }else actions.add("video");
                        break;
                    case "GetTransportInfo":
                        if(failures>0){failures--;ex.sendResponseHeaders(503,-1);return;}
                        boolean done=uri.contains("example.invalid") && ++videoChecks>1;
                        if(stoppedReplies>0){stoppedReplies--;done=true;}
                        data="<CurrentTransportState>"+(done?"STOPPED":"PLAYING")+"</CurrentTransportState>";
                        break;
                    case "GetPositionInfo":
                        data="<TrackURI>"+uri+"</TrackURI><TrackDuration>00:00:03</TrackDuration><RelTime>00:00:02</RelTime>";
                        break;
                    case "Stop":stops++;actions.add("stop");break;
                    default:throw new IOException("Unexpected control "+method);
                }
                String xml="<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:"+method
                    +"Response xmlns:u=\""+AV+"\">"+data+"</u:"+method+"Response></s:Body></s:Envelope>";
                byte[] out=xml.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200,out.length);
                ex.getResponseBody().write(out);
            }finally{ex.close();}
        }
    }

    @Before public void setup(){
        app=RuntimeEnvironment.getApplication();
        controller=Robolectric.buildService(VideoService.class).create();
    }
    @After public void close()throws Exception{
        controller.destroy();
        for(Screen s:screens){
            s.worker.cancelDisplay();s.worker.join(4000);s.http.stop(0);s.picture.removeMedia();
        }
    }
    private void await(BooleanSupplier condition)throws Exception{
        long end=System.nanoTime()+12_000_000_000L;
        while(!condition.getAsBoolean() && System.nanoTime()<end){
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(15);
        }
        assertTrue("Waiting for TV / phone events",condition.getAsBoolean());
    }
    private void video(Screen s,int passes){
        Plan p=new Plan();p.tv=true;p.tvId=s.device.id;p.tvLocation=s.device.location;p.tvName=s.device.name;
        p.count=passes;p.loop=true;
        p.items.add(new Plan.Item("https://example.invalid/clip.mp4","clip"));
        assertTrue(TvCastService.start(app,p,0));
        Intent sent=shadowOf(app).getNextStartedService();
        assertEquals(TvCastService.class.getName(),sent.getComponent().getClassName());
        VideoService service=controller.get();service.screen=s.device;
        service.onStartCommand(sent,0,1);
    }

    @Test public void twoDisplaysLateStartThreeSlotsAndReturnOnlyAfterLastPass()throws Exception{
        Screen a=new Screen("lobby"),b=new Screen("side");
        b.online=true;
        await(()->a.attempts>=2 && b.actions.size()==1);
        assertTrue(a.actions.isEmpty());
        a.online=true;
        await(()->a.actions.size()==1 && b.worker.status.contains("展示"));
        List<String> expected=new ArrayList<>(Collections.singletonList("photo"));
        for(int count:new int[]{2,2,1}){
            video(a,count);
            await(()->a.worker.status.contains("视频优先"));
            for(int i=0;i<count;i++)expected.add("video");
            expected.add("photo");
            await(()->a.actions.size()>=expected.size());
            assertEquals(expected,a.actions);
            assertEquals(Collections.singletonList("photo"),b.actions);
        }
        a.expire=true;
        await(()->a.stops==1);
        assertEquals(0,b.stops);
        b.expire=true;
        await(()->b.stops==1);
        await(()->!a.worker.isAlive() && !b.worker.isAlive());
        List<PhotoLog.Record> history=PhotoLog.list(app);
        assertEquals(2,history.size());
        for(PhotoLog.Record record:history){
            assertFalse(record.active);
            if(record.tvId.equals(a.device.id)){
                assertTrue(record.events.stream().anyMatch(e->e.text.contains("等待电视上线")));
                assertTrue(record.events.stream().anyMatch(e->e.text.contains("视频优先")));
            }else{
                assertEquals(b.device.id,record.tvId);
                assertEquals("时段结束",record.status);
                assertFalse(record.events.stream().anyMatch(e->e.text.contains("视频优先")));
            }
        }
    }
    @Test public void photoEndDuringVideoNeverStopsItOrReopensImage()throws Exception{
        Screen a=new Screen("single");a.online=true;
        await(()->a.actions.contains("photo"));
        video(a,1);
        await(()->a.actions.contains("video"));
        a.expire=true;
        await(()->!a.worker.isAlive() && !TvCastService.busy(a.device.id));
        assertEquals(Arrays.asList("photo","video"),a.actions);
    }
    @Test public void movieRecoveryOnlyResetsTheAffectedTvAndRetainsItsLog()throws Exception{
        Screen a=new Screen("lobby"),b=new Screen("side");
        a.online=b.online=true;
        await(()->a.worker.status.contains("展示") && b.worker.status.contains("展示"));
        String first=a.uri;
        a.stoppedReplies=3;
        await(()->a.actions.size()>=3 && a.worker.status.contains("展示"));
        assertEquals(Arrays.asList("photo","stop","photo"),a.actions);
        assertNotEquals(first,a.uri);
        assertEquals(Collections.singletonList("photo"),b.actions);
        assertEquals(2,PhotoLog.list(app).size());
        await(()->PhotoLog.list(app).stream().anyMatch(r->r.active && r.tvId.equals(a.device.id)
            && r.events.stream().anyMatch(e->e.text.equals("恢复展示图片"))));
    }

    @Test public void cutoffDuringRetryDelayDoesNotRestartTheImage()throws Exception{
        Screen a=new Screen("lobby");a.online=true;
        await(()->a.worker.status.contains("展示"));
        a.stoppedReplies=3;
        await(()->a.worker.status.contains("等待自动重投"));
        a.expire=true;
        await(()->!a.worker.isAlive());
        assertEquals(Arrays.asList("photo","stop"),a.actions);
    }

    @Test public void transientQueryFailureDoesNotRestartAndStopIgnoresForeignUri()throws Exception{
        Screen a=new Screen("third");a.online=true;
        await(()->a.worker.status.contains("展示"));
        a.failures=2;
        await(()->a.failures==0 && a.worker.status.contains("展示"));
        a.uri="http://other.invalid/someone-else";
        a.worker.cancelDisplay();
        a.worker.join(4000);
        assertEquals(Collections.singletonList("photo"),a.actions);
    }
}
