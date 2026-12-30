package cn.orca.vtimer;

import android.app.Application;
import android.os.Looper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import javax.imageio.ImageIO;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.SQLiteMode;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** A renderer that accepts stills, rejects them, or says PLAYING without fetching one. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public final class PhotoDirectTest {
    private static final String AV="urn:schemas-upnp-org:service:AVTransport:1";
    private enum Mode { ACCEPT, REFUSE, STOPPED, NO_GET, MEDIA_URI, NO_URI, FOREIGN_URI, BROKEN_MOVIE, VIDEO_TAKEOVER }
    private final List<String> plays=new CopyOnWriteArrayList<>();
    private HttpServer tv;
    private PhotoPlan plan;
    private PhotoSession worker;
    private volatile String uri="",metadata="";
    private volatile boolean video,expired;
    private volatile int attempts,checks,stops,downloads;
    private volatile int failedQueries,stoppedReplies;
    private volatile Throwable error;

    private void start(Mode mode)throws Exception{
        Application app=RuntimeEnvironment.getApplication();
        Inet4Address ip=(Inet4Address)InetAddress.getByName("127.0.0.1");
        tv=HttpServer.create(new InetSocketAddress(ip,0),0);
        tv.createContext("/control",ex->{
            try{handle(ex,mode);}
            catch(Throwable failure){error=failure;}
            finally{ex.close();}
        });
        tv.start();
        String address="http://127.0.0.1:"+tv.getAddress().getPort()+"/control";
        TvDiscovery.Device device=new TvDiscovery.Device("uuid:screen","TV",address,address,AV,ip,ip);
        plan=new PhotoPlan(app,"poster",UUID.randomUUID().toString(),"poster.png",device.id,
                "TV",address,480,1140,true,"rev",true);
        plan.image.getParentFile().mkdirs();
        assertTrue(ImageIO.write(new BufferedImage(80,60,BufferedImage.TYPE_INT_RGB),"png",plan.image));
        PhotoAvc.write(plan.movie,plan.duration(),320,180,(top,n,pixels)->Arrays.fill(pixels,0xff8825aa));
        worker=new PhotoSession(app,plan,1000,()->{}){
            @Override TvDiscovery.Device connect(){return device;}
            @Override long now(){return expired?1000:0;}
            @Override void pause(long millis)throws InterruptedException{Thread.sleep(5);}
            @Override boolean video(){return video;}
        };
        worker.start();
    }

    private void handle(HttpExchange ex,Mode mode)throws Exception{
        String request=new String(ex.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
        String method=ex.getRequestHeaders().getFirst("SOAPAction").replace("\"","").split("#")[1];
        String data="";
        switch(method){
            case "SetAVTransportURI":
                uri=request.split("<CurrentURI>")[1].split("</CurrentURI>")[0];
                if(uri.endsWith(".jpg")){
                    attempts++;
                    if(metadata.isEmpty())metadata=request;
                    if(mode==Mode.REFUSE){ex.sendResponseHeaders(415,-1);return;}
                }
                break;
            case "Play":
                boolean jpeg=uri.endsWith(".jpg");
                if(!jpeg || mode!=Mode.NO_GET)fetch(jpeg);
                plays.add(jpeg?"jpg":"mp4");
                break;
            case "GetTransportInfo":
                checks++;
                if(failedQueries>0){failedQueries--;ex.sendResponseHeaders(503,-1);return;}
                boolean stopped=mode==Mode.STOPPED && uri.endsWith(".jpg")
                    || mode==Mode.BROKEN_MOVIE && uri.endsWith(".mp4");
                if(stoppedReplies>0){
                    stopped=true;
                    if(--stoppedReplies==0 && mode==Mode.VIDEO_TAKEOVER)video=true;
                }
                String result=stopped?"STOPPED":"PLAYING";
                data="<CurrentTransportState>"+result+"</CurrentTransportState>";
                break;
            case "GetPositionInfo":
                String track=mode==Mode.MEDIA_URI || mode==Mode.NO_URI?"NOT_IMPLEMENTED":
                    mode==Mode.FOREIGN_URI?"http://other.invalid/video.mp4":uri;
                data="<TrackURI>"+track+"</TrackURI>";break;
            case "GetMediaInfo":
                assertTrue(mode==Mode.MEDIA_URI || mode==Mode.NO_URI);
                data="<CurrentURI>"+(mode==Mode.MEDIA_URI?uri:"")+"</CurrentURI>";break;
            case "Stop":stops++;break;
            default:throw new AssertionError(method);
        }
        String xml="<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body><u:"+method
                +"Response xmlns:u=\""+AV+"\">"+data+"</u:"+method+"Response></s:Body></s:Envelope>";
        byte[] out=xml.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200,out.length);
        ex.getResponseBody().write(out);
    }

    private void fetch(boolean jpeg)throws IOException{
        assertTrue(uri.startsWith("http://127.0.0.1:"));
        HttpURLConnection media=(HttpURLConnection)new URL(uri).openConnection(Proxy.NO_PROXY);
        media.setConnectTimeout(1800);
        media.setReadTimeout(1800);
        try(InputStream in=media.getInputStream()){
            assertEquals(200,media.getResponseCode());
            assertEquals(jpeg?"image/jpeg":"video/mp4",media.getContentType());
            byte[] bytes=in.readAllBytes();
            assertEquals(media.getContentLength(),bytes.length);
            if(jpeg){
                assertEquals("Interactive",media.getHeaderField("transferMode.dlna.org"));
                assertEquals(0xff,bytes[0]&255);
                assertEquals(0xd8,bytes[1]&255);
                assertNotNull(ImageIO.read(new ByteArrayInputStream(bytes)));
                downloads++;
            }else{
                assertTrue(uri.endsWith(".mp4"));
                assertEquals("ftyp",new String(bytes,4,4,StandardCharsets.US_ASCII));
            }
        }finally{media.disconnect();}
    }

    private void await(BooleanSupplier done)throws Exception{
        long limit=System.nanoTime()+12_000_000_000L;
        while(error==null && !done.getAsBoolean() && System.nanoTime()<limit){
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(12);
        }
        if(error!=null)throw new AssertionError(error);
        assertTrue(worker.status+" "+plays+" checks="+checks,done.getAsBoolean());
    }

    @After public void close()throws Exception{
        if(worker!=null){worker.cancelDisplay();worker.join(4000);}
        if(tv!=null)tv.stop(0);
        if(plan!=null)plan.removeMedia();
        if(error!=null)throw new AssertionError(error);
    }

    @Test public void sendsOneRealJpegThenReturnsToJpegOnlyWhenVideoEnds()throws Exception{
        start(Mode.ACCEPT);
        await(()->checks>=3 && worker.status.contains("展示"));
        assertTrue(metadata.contains("object.item.imageItem.photo"));
        assertTrue(metadata.contains("http-get:*:image/jpeg:"));
        assertFalse(metadata.contains("duration="));
        assertFalse(metadata.contains("videoItem"));
        assertEquals(Arrays.asList("jpg"),plays);
        assertEquals(1,downloads);
        video=true;
        await(()->worker.status.contains("视频优先"));
        assertEquals(0,stops);
        assertEquals(1,attempts);
        video=false;
        await(()->downloads==2 && worker.status.contains("展示"));
        assertEquals(Arrays.asList("jpg","jpg"),plays);
        assertEquals(0,stops);
        expired=true;
        await(()->!worker.isAlive());
        assertEquals(1,stops);
        assertTrue(record().events.stream().anyMatch(e->e.text.equals("恢复图片直投")));
    }

    private PhotoLog.Record record(){
        return PhotoLog.list(RuntimeEnvironment.getApplication()).get(0);
    }

    // A previously confirmed JPEG drops out. Any compatibility movie also fails,
    // so recovery requires a new JPEG transfer without touching the saved plan.
    private void recoverConfirmedPhoto(boolean queryErrors)throws Exception{
        start(Mode.BROKEN_MOVIE);
        await(()->checks>=3 && worker.status.equals("正在展示图片"));
        String original=uri,session=record().id;
        if(queryErrors)failedQueries=5;
        else stoppedReplies=3;
        await(()->downloads>=2 && worker.status.equals("正在展示图片")
            && record().events.stream().anyMatch(e->e.text.contains("恢复")));
        assertNotEquals(original,uri);
        assertTrue(uri.endsWith(".jpg"));
        assertEquals(2,downloads);
        assertEquals(0,failedQueries+stoppedReplies);
        assertEquals(1,PhotoLog.list(RuntimeEnvironment.getApplication()).size());
        assertEquals(session,record().id);
        assertTrue(record().active);
        assertEquals(queryErrors?0:1,stops);
        assertEquals(Arrays.asList("jpg","jpg"),plays);
        assertTrue(record().events.stream().anyMatch(e->e.text.contains(queryErrors?"5 次未查到":"3 次未确认")));
        expired=true;
        await(()->!worker.isAlive());
        assertEquals("时段结束",record().status);
    }

    @Test public void confirmedPhotoRecoversAfterThreeStoppedReplies()throws Exception{
        recoverConfirmedPhoto(false);
    }

    @Test public void confirmedPhotoRecoversAfterFiveFailedQueries()throws Exception{
        recoverConfirmedPhoto(true);
    }

    @Test public void failedFallbackDoesNotLockOutTheWorkingDirectMode()throws Exception{
        start(Mode.BROKEN_MOVIE);
        await(()->checks>=3 && worker.status.equals("正在展示图片"));
        // The first JPEG drops out. The next JPEG cannot start and the movie fails too.
        stoppedReplies=6;
        await(()->downloads>=3 && worker.status.equals("正在展示图片")
            && record().events.stream().anyMatch(e->e.text.equals("恢复图片直投")));
        assertEquals(Arrays.asList("jpg","jpg","mp4","jpg"),plays);
        assertEquals(2,stops);
        assertEquals(1,PhotoLog.list(RuntimeEnvironment.getApplication()).size());
    }

    @Test public void unverifiedTrackIsNeverStoppedByRecovery()throws Exception{
        start(Mode.FOREIGN_URI);
        await(()->checks>=3 && worker.status.equals("正在展示图片"));
        stoppedReplies=3;
        await(()->worker.status.contains("等待自动重投"));
        worker.cancelDisplay();
        worker.join(4000);
        assertFalse(worker.isAlive());
        assertEquals(0,stops);
        assertEquals(Arrays.asList("jpg"),plays);
    }

    @Test public void briefStatusProblemsKeepTheOriginalJpeg()throws Exception{
        start(Mode.ACCEPT);
        await(()->checks>=3 && worker.status.equals("正在展示图片"));
        stoppedReplies=2;
        await(()->stoppedReplies==0);
        int afterStops=checks;
        await(()->checks>=afterStops+2 && worker.status.equals("正在展示图片"));
        failedQueries=4;
        await(()->failedQueries==0);
        int afterFailures=checks;
        await(()->checks>=afterFailures+2 && worker.status.equals("正在展示图片"));
        assertEquals(Arrays.asList("jpg"),plays);
        assertEquals(1,downloads);
        assertEquals(0,stops);
    }

    @Test public void videoStartingAtThirdStoppedReplyTakesPriorityOverRecovery()throws Exception{
        start(Mode.VIDEO_TAKEOVER);
        await(()->checks>=3 && worker.status.equals("正在展示图片"));
        stoppedReplies=3;
        await(()->video && worker.status.contains("视频优先"));
        expired=true;
        await(()->!worker.isAlive());
        assertEquals(Arrays.asList("jpg"),plays);
        assertEquals(1,attempts);
        assertEquals(0,stops);
    }

    private void end(Mode mode)throws Exception{
        start(mode);
        await(()->downloads==1 && worker.status.contains("展示"));
        expired=true;
        await(()->!worker.isAlive());
    }
    @Test public void imageWithoutTrackCanBeStoppedUsingCurrentMedia()throws Exception{
        end(Mode.MEDIA_URI);
        assertEquals(1,stops);
        assertEquals("时段结束",record().status);
    }
    @Test public void unidentifiableImageReportsStopUnconfirmed()throws Exception{
        end(Mode.NO_URI);
        assertEquals(0,stops);
        assertEquals("停止未确认",record().status);
    }
    @Test public void neverStopsForeignMediaAtCutoff()throws Exception{
        end(Mode.FOREIGN_URI);
        assertEquals(0,stops);
    }

    @Test public void videoAtCutoffGetsNeitherStopNorFallback()throws Exception{
        start(Mode.ACCEPT);
        await(()->downloads==1 && worker.status.contains("展示"));
        video=true;
        await(()->worker.status.contains("视频优先"));
        expired=true;
        await(()->!worker.isAlive());
        assertEquals(Arrays.asList("jpg"),plays);
        assertEquals(0,stops);
    }

    private void fallback(Mode mode)throws Exception{
        start(mode);
        await(()->plays.contains("mp4") && worker.status.contains("展示"));
        int baseline=checks;
        await(()->checks>=baseline+6);
        assertTrue("JPEG must be attempted first",attempts>0);
        assertEquals(mode==Mode.REFUSE?Arrays.asList("mp4"):Arrays.asList("jpg","mp4"),plays);
        assertEquals(mode==Mode.STOPPED?1:0,downloads);
        assertTrue(record().events.stream().anyMatch(e->e.text.contains("改用兼容方式")));
    }

    @Test public void rejectedJpegFallsBackToOriginalMovie()throws Exception{fallback(Mode.REFUSE);}
    @Test public void stoppedPhotoFallsBackToOriginalMovie()throws Exception{fallback(Mode.STOPPED);}
    @Test public void playingWithoutImageDownloadIsNotConfirmation()throws Exception{fallback(Mode.NO_GET);}
}
