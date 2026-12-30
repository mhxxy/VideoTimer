package cn.orca.vtimer;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;

/** Synthetic device descriptions only. All HTTP in this test is on loopback. */
public class CapabilityTest {
    private static final String SVC="urn:schemas-upnp-org:service:AVTransport:1";
    private static final String XML="<root><device><deviceType>urn:schemas-upnp-org:device:SmartTV:1</deviceType>"+
        "<UDN>uuid:localfixture</UDN><friendlyName>Virtual television</friendlyName>"+
        "<serviceList><service><serviceType>"+SVC+"</serviceType><controlURL>/av</controlURL></service></serviceList></device></root>";
    private static List<TvDiscovery.Device> parse(String xml,TvDiscovery.Report r)throws Exception{
        return TvDiscovery.parse(xml.getBytes(StandardCharsets.UTF_8),URI.create("http://192.168.47.192/device.xml"),
                TvDiscovery.literal("192.168.47.184"),24,TvDiscovery.literal("192.168.47.192"),r,true);
    }
    @Test public void nonRendererWithDeclaredPlayback()throws Exception{
        TvDiscovery.Report r=new TvDiscovery.Report();
        assertEquals(1,parse(XML,r).size());
        assertTrue(r.details().contains("SmartTV"));
        assertTrue(r.details().contains("AVTransport"));
        assertFalse(r.details().contains("localfixture"));
        String vendor=XML.replace("uuid:localfixture","01020304-ffff-4444-9999-0123456789ab").replace("controlURL","controlUrl");
        assertTrue(parse(vendor,r).get(0).id.startsWith("uuid:"));
        assertEquals(1,parse(vendor.replace("AVTransport","avtransport"),r).size());
    }
    @Test public void unrelatedServicesAreNotAPlayer()throws Exception{
        TvDiscovery.Report r=new TvDiscovery.Report();
        r.response("HTTP/1.1 200 OK\r\nST: urn:dial-multiscreen-org:service:dial:1\r\n");
        assertTrue(parse(XML.replace(SVC,"urn:dial-multiscreen-org:service:dial:1"),r).isEmpty());
        assertTrue(r.responded());
        assertTrue(r.explain().contains("没有 AVTransport"));
        assertTrue(r.explain().contains("dial"));
        assertFalse(r.details().contains("uuid"));
    }
    @Test public void inaccurateOrUnsafeControls()throws Exception{
        TvDiscovery.Report r=new TvDiscovery.Report();
        assertTrue(parse(XML.replace("/av","http://192.168.47.1/av"),r).isEmpty());
        assertTrue(r.explain().contains("无法从电视的描述中取得可用的控制路径"));
        r=new TvDiscovery.Report();
        assertTrue(parse(XML.replace("uuid:localfixture",""),r).isEmpty());
        assertTrue(r.explain().contains("设备标识"));
        r=new TvDiscovery.Report();
        assertTrue(parse(XML.replace("/av",""),r).isEmpty());
        assertTrue(r.explain().contains("没有提供控制地址"));
    }
    private static List<TvDiscovery.Device> play(String path,TvDiscovery.Report report)throws Exception{
        String xml=XML.replace("SmartTV","MediaRenderer").replace("/av",path);
        return TvDiscovery.parseForPlayback(xml.getBytes(StandardCharsets.UTF_8),URI.create("http://192.168.47.192:8111/device.xml"),
            TvDiscovery.literal("192.168.47.184"),24,TvDiscovery.literal("192.168.47.192"),report,true);
    }
    @Test public void repairOnlyOnRespondingTelevision()throws Exception{
        for(String host:new String[]{"localhost","192.168.47.1","0.0.0.0","127.0.0.1","tv.local"}){
            TvDiscovery.Report report=new TvDiscovery.Report();
            List<TvDiscovery.Device> result=play("http://"+host+":9999/av?x=2",report);
            assertEquals(2,result.size());
            assertEquals("http://192.168.47.192:9999/av?x=2",result.get(0).control);
            assertEquals("http://192.168.47.192:8111/av?x=2",result.get(1).control);
            assertTrue(report.details().contains("地址处理"));
        }
    }
    @Test public void repairPathsAndRejectUnsupportedAddresses()throws Exception{
        assertEquals("http://192.168.47.192:8111/av",play("/av",null).get(0).control);
        assertEquals("http://192.168.47.192:8111/av%20abc%25",play("/av abc%",null).get(0).control);
        assertEquals("http://192.168.47.192:8111/upnp/av",play("//upnp/av",null).get(1).control);
        assertEquals("http://192.168.47.192:8111/av",play("http://localhost:0/av",null).get(0).control);
        for(String bad:new String[]{"ftp://tv/av","http://user:pw@host/av","file:///av","","https://tv/av"})
            assertTrue(bad,play(bad,null).isEmpty());
    }
    @Test public void readOnlyCheckTriesMoreThanOneEndpoint()throws Exception{
        Inet4Address local=(Inet4Address)InetAddress.getByName("127.0.0.1");
        HttpServer server=HttpServer.create(new InetSocketAddress(local,0),0);
        AtomicInteger hits=new AtomicInteger();
        AtomicInteger allRequests=new AtomicInteger();
        server.createContext("/",x->{
            allRequests.incrementAndGet();
            String action=x.getRequestHeaders().getFirst("SOAPAction");
            if(action!=null && action.contains("#GetTransportInfo"))hits.incrementAndGet();
            x.getRequestBody().close();
            byte[] response=("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>"+
                "<u:GetTransportInfoResponse xmlns:u=\""+SVC+"\"><CurrentTransportState>STOPPED</CurrentTransportState>"+
                "</u:GetTransportInfoResponse></s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(x.getRequestURI().getPath().equals("/good")?200:500,response.length);
            x.getResponseBody().write(response);x.close();
        });
        server.start();
        try{
            String url="http://127.0.0.1:"+server.getAddress().getPort();
            List<TvDiscovery.Device> list=new ArrayList<>();
            for(String endpoint:new String[]{"/bad","/good"}){
                URI loc=URI.create(url+"/device.xml");
                String control=TvControlAddress.fix(loc,loc,local,"http://0.0.0.0"+endpoint).urls.iterator().next();
                list.add(new TvDiscovery.Device("uuid:test","mock",url,control,SVC,local,local));
            }
            assertSame(list.get(1),TvDiscovery.verify(list,new TvDiscovery.Report()));
            assertEquals(2,hits.get());
            assertEquals(2,allRequests.get());
        }finally{server.stop(0);}
    }
}
