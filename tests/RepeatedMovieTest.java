package cn.orca.vtimer;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.util.Arrays;

public class RepeatedMovieTest {
    public static void main(String[] args)throws Exception{
        Inet4Address loop=(Inet4Address)InetAddress.getByName("127.0.0.1");
        int passes=Integer.parseInt(args[2]);
        try(FileInputStream in=new FileInputStream(args[0]);
            TvFile stream=new TvFile(loop,loop,in,0,-1,"video/mp4",passes)){
            RepeatedMovie movie=stream.movie;
            if(movie==null)throw new AssertionError("unsupported");
            URL url=new URL(stream.url());
            HttpURLConnection c=(HttpURLConnection)url.openConnection(Proxy.NO_PROXY);
            if(c.getContentLengthLong()!=movie.length)throw new AssertionError();
            try(InputStream net=c.getInputStream();OutputStream out=new BufferedOutputStream(new FileOutputStream(args[1]))){
                net.transferTo(out);
            }
            try(RandomAccessFile output=new RandomAccessFile(args[1],"r")){
                if(output.length()!=movie.length)throw new AssertionError();
                for(long start:new long[]{0,33,847,1129,2941,7247,9237,24667,67203,movie.length/2,movie.length-17}){
                    if(start>=movie.length)continue;
                    HttpURLConnection get=(HttpURLConnection)url.openConnection(Proxy.NO_PROXY);
                    get.setRequestProperty("Range","bytes="+start+"-"+Math.min(start+2047,movie.length-1));
                    if(get.getResponseCode()!=206)throw new AssertionError();
                    byte[] expected=new byte[(int)Math.min(2048,movie.length-start)];
                    output.seek(start);output.readFully(expected);
                    try(InputStream src=get.getInputStream()){
                        if(!Arrays.equals(expected,src.readAllBytes()))throw new AssertionError();
                    }
                }
            }
            System.out.println("HTTP OK, pass "+movie.passMillis+" ms, total bytes "+movie.length);
        }
    }
}
