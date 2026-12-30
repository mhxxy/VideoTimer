package cn.orca.vtimer;

import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.util.Collections;

/** Never follow links from QR codes. Return only a literal LAN IP. */
final class TvQr {
    static String address(String raw) throws IOException {
        if(raw==null || raw.length()>4096)throw unsupported();
        String result=raw.trim();
        if(result.matches("[0-9.]{7,15}"))return TvDiscovery.literal(result).getHostAddress();
        try {
            URI uri=new URI(result);
            if(!"https".equalsIgnoreCase(uri.getScheme()) || !"tcast.api.my7v.com".equalsIgnoreCase(uri.getHost())
                    || uri.getUserInfo()!=null || uri.getPort()!=-1 || !"/h5-tcast/index.html".equals(uri.getPath()))
                throw unsupported();
            String query=uri.getRawQuery();
            String fragment=uri.getRawFragment();
            if(query==null && fragment!=null && fragment.contains("?"))query=fragment.substring(fragment.indexOf('?')+1);
            if(query==null)throw unsupported();
            String ip=null;
            for(String arg:query.split("&")){
                if(!arg.startsWith("ip="))continue;
                if(ip!=null)throw unsupported();
                ip=URLDecoder.decode(arg.substring(3),"UTF-8");
            }
            if(ip!=null)return TvDiscovery.literal(ip).getHostAddress();
        }catch(Exception e){throw unsupported();}
        throw unsupported();
    }
    private static IOException unsupported(){
        return new IOException("这个码没有可用的 TCL 投屏地址。请扫「多屏互动 APP」绑定码，或直接输入电视上的设备 IP。");
    }
    static String read(LuminanceSource source) throws IOException{
        try{
            Result r=new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source)),
                Collections.singletonMap(DecodeHintType.TRY_HARDER,Boolean.TRUE));
            return address(r.getText());
        }catch(ReaderException missing){return null;}
    }
    static String photo(int[] pixels,int w,int h) throws IOException{
        String result=read(new RGBLuminanceSource(w,h,pixels));
        if(result!=null)return result;
        byte[] data=new byte[w*h];
        // Screens photographed at an angle can have strongly tinted whites.
        for(int t:new int[]{215,170,130,195,150,100,230}){
            if(Thread.currentThread().isInterrupted())return null;
            for(int i=0;i<data.length;i++)data[i]=(byte)(((pixels[i]>>16)&255)<t?0:255);
            result=read(new PlanarYUVLuminanceSource(data,w,h,0,0,w,h,false));
            if(result!=null)return result;
        }
        return null;
    }
}
