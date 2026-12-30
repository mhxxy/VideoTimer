package cn.orca.vtimer;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.*;

/** Plain Java 8 integration test. Every client and server uses loopback exclusively. */
public final class TvFileTest {
    private static final byte[] DATA = new byte[320000];
    private static final int PREFIX = 29, LENGTH = DATA.length - PREFIX - 21;
    private static Inet4Address loop;

    public static void main(String[] args) throws Exception {
        loop = (Inet4Address) InetAddress.getByAddress(new byte[]{127,0,0,1});
        new Random(1234).nextBytes(DATA);
        Path fixture = Files.createTempFile("fixture", ".bin");
        try {
            Files.write(fixture, DATA);
            String first;
            try (FileInputStream input = new FileInputStream(fixture.toFile());
                 TvFile server = new TvFile(loop, loop, input, PREFIX, LENGTH, "Video/MP4; test")) {
                URI endpoint = URI.create(server.url());
                first = endpoint.getRawPath();
                check(endpoint.getHost().equals("127.0.0.1") && endpoint.getPort() > 0);
                check(first.matches("/[0-9a-f]{48}/video.mp4"));
                check(server.mime().equals("video/mp4"));
                Reply head = request(endpoint, "HEAD", first, "");
                head.status(200).header("Content-Length: " + LENGTH).header("Accept-Ranges: bytes")
                    .header("Content-Type: video/mp4").header("DLNA.ORG_OP=01");
                check(head.body.length == 0);
                check(server.bytesSent()==0);
                request(endpoint, "GET", first, "").status(200).slice(0,LENGTH);
                check(server.bytesSent()==LENGTH);
                request(endpoint, "GET", first, "bytes=12-18").status(206)
                    .header("Content-Range: bytes 12-18/" + LENGTH).slice(12,19);
                check(server.bytesSent()==LENGTH+7);
                request(endpoint, "GET", first, "bytes=4-").status(206).slice(4,LENGTH);
                request(endpoint, "GET", first, "bytes=0-0").status(206).slice(0,1);
                request(endpoint, "GET", first, "bytes=-25").status(206).slice(LENGTH-25,LENGTH);
                request(endpoint, "GET", first, "bytes=2-900000").status(206).slice(2,LENGTH);
                request(endpoint, "GET", endpoint.toString(), "bytes=-999999").status(206).slice(0,LENGTH);
                check(request(endpoint, "HEAD", first, "BYTES=0-12").status(206)
                    .header("Content-Length: 13").body.length == 0);
                for (String range : new String[]{"bytes=4-3","bytes=" + LENGTH + "-", "bytes=-0",
                        "bytes=-", "bytes=0-2,4-8", "bytes=1-4\r\nRange: bytes=1-", "bytes=abc-12",
                        "bytes=9999999999999999999999999-"}) {
                    request(endpoint,"GET",first,range).status(416).header("Content-Range: bytes */" + LENGTH);
                }
                for (String wrong : new String[]{"/", "/video.mp4", "/../video.mp4", first+"?x=2",first+"/.."}) {
                    check(request(endpoint,"GET",wrong,"").status(404).body.length == 0);
                }
                request(endpoint,"POST",first,"").status(405).header("Allow: GET, HEAD");
                try (Socket blank = connect(endpoint)) {
                    blank.getOutputStream().write("\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    BufferedReader header = new BufferedReader(new InputStreamReader(blank.getInputStream(),
                            StandardCharsets.US_ASCII));
                    check("HTTP/1.1 400 Bad Request".equals(header.readLine()));
                }
                ExecutorService tests = Executors.newFixedThreadPool(3);
                try {
                    for (int n=0; n<4; n++) {
                        Future<?> a=tests.submit(() -> request(endpoint,"GET",first,"bytes=0-99999").slice(0,100000));
                        Future<?> b=tests.submit(() -> request(endpoint,"GET",first,"bytes=-110000").slice(LENGTH-110000,LENGTH));
                        Future<?> c=tests.submit(() -> request(endpoint,"GET",first,"bytes=77000-200000").slice(77000,200001));
                        a.get(5,TimeUnit.SECONDS); b.get(5,TimeUnit.SECONDS); c.get(5,TimeUnit.SECONDS);
                    }
                } finally { tests.shutdownNow(); }
                try (Socket probe = connect(endpoint)) {
                    probe.getOutputStream().write(("GET "+first+" HTTP/1.1\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                }
                request(endpoint,"GET",first,"bytes=101-140").slice(101,141);
                try (Socket stalled = connect(endpoint)) {
                    stalled.getOutputStream().write("GET /".getBytes(StandardCharsets.US_ASCII));
                    long stop = System.nanoTime();
                    server.close();
                    server.close();
                    check((System.nanoTime()-stop) < TimeUnit.SECONDS.toNanos(1));
                    check(!input.getChannel().isOpen());
                    check(disconnected(stalled));
                }
            }
            Inet4Address different = (Inet4Address) InetAddress.getByAddress(new byte[]{127,0,0,2});
            try (FileInputStream input = new FileInputStream(fixture.toFile());
                 TvFile blocked = new TvFile(loop, different, input, 0, -1, "video/x-matroska")) {
                URI endpoint = URI.create(blocked.url());
                check(!endpoint.getPath().equals(first));
                check(endpoint.getPath().endsWith(".mkv"));
                try (Socket no = connect(endpoint)) { check(disconnected(no)); }
            }
            try (FileInputStream input = new FileInputStream(fixture.toFile())) {
                try {
                    new TvFile(loop, loop, input, PREFIX, DATA.length, "video/mp4").close();
                    throw new AssertionError("out-of-bounds segment accepted");
                } catch (IOException expected) {}
            }
            System.out.println("PASS TvFile loopback: segment isolation, headers, Range, reconnect, concurrency, peer checks, shutdown");
        } finally {
            Files.deleteIfExists(fixture);
        }
    }

    private static Socket connect(URI uri) throws IOException {
        Socket s = new Socket();
        s.bind(new InetSocketAddress(loop, 0));
        s.connect(new InetSocketAddress(loop,uri.getPort()), 3000);
        s.setSoTimeout(3000);
        return s;
    }

    private static boolean disconnected(Socket s) throws IOException {
        try { return s.getInputStream().read() == -1; }
        catch (SocketException reset) { return true; }
    }

    private static Reply request(URI endpoint, String method, String path, String range) throws IOException {
        try (Socket socket=connect(endpoint)) {
            String req=method+" "+path+" HTTP/1.1\r\nHost: "+endpoint.getRawAuthority()+"\r\n" +
                (range.isEmpty() ? "" : "rAnGe: "+range+"\r\n") + "\r\n";
            socket.getOutputStream().write(req.getBytes(StandardCharsets.US_ASCII));
            ByteArrayOutputStream output=new ByteArrayOutputStream();
            byte[] buffer=new byte[8192];
            int n;
            while ((n=socket.getInputStream().read(buffer))!=-1) output.write(buffer,0,n);
            return new Reply(output.toByteArray());
        }
    }

    private static class Reply {
        final String headers;
        final byte[] body;
        Reply(byte[] response) {
            String text=new String(response,StandardCharsets.ISO_8859_1);
            int split=text.indexOf("\r\n\r\n");
            check(split>0);
            headers=text.substring(0,split);
            body=Arrays.copyOfRange(response,split+4,response.length);
        }
        Reply status(int code) { check(headers.startsWith("HTTP/1.1 "+code+" ")); return this; }
        Reply header(String s) { check(headers.contains(s)); return this; }
        Reply slice(int from,int to) {
            header("Content-Length: "+(to-from));
            check(Arrays.equals(body,Arrays.copyOfRange(DATA,PREFIX+from,PREFIX+to)));
            return this;
        }
    }
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
}
