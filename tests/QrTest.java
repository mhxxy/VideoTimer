package cn.orca.vtimer;
import org.junit.Test;
import static org.junit.Assert.*;
import java.net.*;
import java.io.*;
import com.google.zxing.*;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.common.BitMatrix;
public class QrTest {
    static final String BASE="https://tcast.api.my7v.com/h5-tcast/index.html?";
    @Test public void localQr()throws Exception{
        String uri=BASE+"tvtype=1&ip=192.168.47.192&deviceType=TCL-TV&qrtype=1";
        BitMatrix qr=new QRCodeWriter().encode(uri,BarcodeFormat.QR_CODE,400,400);
        int[] px=new int[400*400];byte[] y=new byte[400*400];
        for(int i=0;i<px.length;i++){boolean on=qr.get(i%400,i/400);px[i]=on?0xff000000:0xffffffff;y[i]=(byte)(on?0:255);}
        assertEquals("192.168.47.192",TvQr.photo(px,400,400));
        assertEquals("192.168.47.192",TvQr.read(new PlanarYUVLuminanceSource(y,400,400,0,0,400,400,false)));
        assertEquals("10.0.0.9",TvQr.address("10.0.0.9"));
    }
    @Test public void ignoreOtherUrlsAndUnsafeAddresses(){
        for(String s:new String[]{"https://example.com/?ip=192.168.0.1",BASE+"ip=127.0.0.1",BASE+"ip=8.8.8.8",
            BASE+"ip=192.168.0.1&ip=192.168.0.2",BASE+"ip=192.168.0.1:9000","file:///foo","10.0.0.001"}){
            try{TvQr.address(s);fail();}catch(IOException good){}
        }
    }
    @Test public void directedDiscoveryUsesUnicastHost()throws Exception{
        Inet4Address ip=TvDiscovery.literal("192.168.47.192");
        String req=TvDiscovery.request(ip,"ssdp:all");
        assertTrue(req.contains("HOST: 192.168.47.192:1900\r\n"));
        assertFalse(req.contains("MX:"));
        assertTrue(TvDiscovery.request(null,"ssdp:all").contains("239.255.255.250:1900"));
    }
}
