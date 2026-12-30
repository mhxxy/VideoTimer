package cn.orca.vtimer;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;

/** JVM-only fake renderer. Never discovers a renderer or connects outside loopback. */
public final class TvTransportTest {
    private static final String SERVICE = "urn:schemas-upnp-org:service:AVTransport:1";
    private static final String URL = "http://127.0.0.1/video.mp4?a=1&b=2";
    private static final String TITLE = "片名 <A> & \"B\"";
    private static final Queue<String> actions = new ArrayDeque<>(Arrays.asList(
            "SetAVTransportURI", "SetAVTransportURI", "Play", "GetTransportInfo",
            "GetPositionInfo", "GetPositionInfo", "Stop", "GetTransportInfo",
            "GetTransportInfo", "GetPositionInfo", "GetTransportInfo"));
    private static volatile Throwable serverFailure;
    private static int step;

    private static void check(boolean ok, String test) {
        if (!ok) throw new AssertionError(test);
    }

    private static Document parse(byte[] bytes) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
    }

    private static String text(Document doc, String local) {
        return doc.getElementsByTagNameNS("*", local).item(0).getTextContent();
    }

    private static void handle(HttpExchange x) throws IOException {
        try {
            check("/control".equals(x.getRequestURI().getPath()), "no redirects");
            check("POST".equals(x.getRequestMethod()), "post");
            String action = actions.remove();
            String header = x.getRequestHeaders().getFirst("SOAPAction");
            check(("\"" + SERVICE + "#" + action + "\"").equals(header), "action order");
            InputStream in = x.getRequestBody();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) != -1) bytes.write(buf, 0, n);
            Document document = parse(bytes.toByteArray());
            check(document.getElementsByTagNameNS(SERVICE, action).getLength() == 1, "namespace");
            check(text(document, "InstanceID").equals("0"), "instance");
            int round = ++step;
            String fields = "";
            if (round <= 2) {
                check(URL.equals(text(document, "CurrentURI")), "uri escaped");
                String metadata = text(document, "CurrentURIMetaData");
                if (round == 1) {
                    Document didl = parse(metadata.getBytes(StandardCharsets.UTF_8));
                    check(TITLE.equals(text(didl, "title")), "nested title");
                    check(URL.equals(text(didl, "res")), "nested resource");
                    check("http-get:*:video/mp4:*".equals(didl.getElementsByTagName("res")
                            .item(0).getAttributes().getNamedItem("protocolInfo").getNodeValue()), "mime");
                } else check(metadata.isEmpty(), "metadata fallback");
            }
            if (round == 3) check("1".equals(text(document, "Speed")), "play at normal speed");
            if (round == 4) fields = "<CurrentTransportState> playing </CurrentTransportState>";
            if (round == 5) fields = "<TrackURI>" + URL.replace("&", "&amp;") + "</TrackURI>"
                    + "<RelTime>01:02:03.4567</RelTime><TrackDuration>101:04:05.2</TrackDuration>";
            if (round == 6) fields = "<TrackURI>NOT_IMPLEMENTED</TrackURI>"
                    + "<RelTime>NOT_IMPLEMENTED</RelTime><TrackDuration>0:00:00</TrackDuration>";
            String body = "<u:" + action + "Response xmlns:u=\"" + SERVICE + "\">"
                    + fields + "</u:" + action + "Response>";
            if (round == 1 || round == 8) body = "<s:Fault><faultstring>" + URL.replace("&", "&amp;")
                    + "</faultstring></s:Fault>";
            String xml = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                    + "<s:Body>" + body + "</s:Body></s:Envelope>";
            if (round == 9) x.getResponseHeaders().add("Location", "/must-not-follow");
            if (round == 10) xml = "<!DOCTYPE Envelope>" + xml;
            byte[] reply = round == 11 ? new byte[270000] : xml.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().add("Content-Type", "text/xml; charset=utf-8");
            x.sendResponseHeaders(round == 1 ? 500 : round == 9 ? 302 : 200, reply.length);
            if (round < 11) x.getResponseBody().write(reply);
        } catch (Throwable error) {
            serverFailure = error;
            x.sendResponseHeaders(503, -1);
        } finally {
            x.close();
        }
    }

    interface Request { void run() throws IOException; }
    private static void reject(Request request) {
        try {
            request.run();
            throw new AssertionError("expected rejection");
        } catch (IOException expected) {
            String message = expected.getMessage();
            check(message != null && !message.contains("http") && !message.contains("127.0.0.1"),
                    "safe error message");
        }
    }

    private static void expectReason(TvTransport tv, String reason, String message, boolean refused) {
        try {
            tv.state();
            throw new AssertionError("expected " + reason);
        } catch (IOException error) {
            check(reason.equals(TvTransport.queryReason(error)), "safe query reason: " + reason);
            check(message.equals(error.getMessage()), "unchanged user message: " + reason);
            check((error instanceof TvTransport.Refused) == refused, "unchanged refusal handling: " + reason);
        }
    }

    private static void diagnostics(HttpServer server) {
        // The same exception can occur in either phase. Its text must never enter the log.
        SocketTimeoutException timeout = new SocketTimeoutException(URL + TITLE);
        check("连接超时".equals(TvTransport.networkReason(timeout, false)), "connect timeout");
        check("响应超时".equals(TvTransport.networkReason(timeout, true)), "read timeout");
        check("电视状态查询失败（原因未知）".equals(TvTransport.queryReason(new IOException(URL + TITLE))),
                "unknown error redacted");

        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/diagnostics/";
        String refused = "电视未接受投屏指令";
        String failed = "无法与电视通信，请检查投屏和网络";
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/diagnostics/", x -> {
            try {
                String test = x.getRequestURI().getPath().substring("/diagnostics/".length());
                if ("timeout".equals(test)) {
                    // Accept the request but withhold the reply until the client times out.
                    release.await(8, TimeUnit.SECONDS);
                    return;
                }
                int code = test.startsWith("http") ? Integer.parseInt(test.substring(4)) : 200;
                String body = "<s:Fault><faultstring>" + URL.replace("&", "&amp;") + "</faultstring></s:Fault>";
                if ("invalid".equals(test)) body = "<u:GetTransportInfoResponse xmlns:u=\"" + SERVICE
                        + "\"><CurrentTransportState>private-123</CurrentTransportState></u:GetTransportInfoResponse>";
                String xml = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                        + "<s:Body>" + body + "</s:Body></s:Envelope>";
                if ("malformed".equals(test)) xml = "<broken>private-123";
                byte[] reply = xml.getBytes(StandardCharsets.UTF_8);
                boolean oversized = "large".equals(test);
                x.sendResponseHeaders(code, oversized ? 270000 : reply.length);
                if (!oversized) x.getResponseBody().write(reply);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                x.close();
            }
        });
        expectReason(new TvTransport(endpoint + "fault", SERVICE), "电视拒绝请求（SOAP 故障）", refused, true);
        expectReason(new TvTransport(endpoint + "http500", SERVICE), "电视接口返回错误（HTTP 500）", refused, true);
        expectReason(new TvTransport(endpoint + "http403", SERVICE), "电视拒绝请求（HTTP 403）", failed, false);
        expectReason(new TvTransport(endpoint + "http503", SERVICE), "电视服务暂不可用（HTTP 503）", failed, false);
        expectReason(new TvTransport(endpoint + "invalid", SERVICE), "返回数据异常（播放状态缺失或无效）",
                "电视未返回播放状态", false);
        expectReason(new TvTransport(endpoint + "malformed", SERVICE), "返回数据异常（无法解析电视响应）",
                "无法识别电视的投屏响应", false);
        expectReason(new TvTransport(endpoint + "large", SERVICE), "返回数据异常（响应过大）", failed, false);
        try {
            expectReason(new TvTransport(endpoint + "timeout?token=private-123", SERVICE), "响应超时",
                    "电视响应超时，请检查连接", false);
        } finally {
            release.countDown();
        }
        System.out.println("TvTransport: diagnostics, privacy and legacy error handling passed");
    }

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", TvTransportTest::handle);
        server.start();
        try {
            String control = "http://127.0.0.1:" + server.getAddress().getPort() + "/control";
            TvTransport tv = new TvTransport(control, SERVICE);
            tv.load(URL, TITLE, "video/mp4");
            check(step == 2, "load must not play");
            tv.play();
            check("PLAYING".equals(tv.state()), "state");
            TvTransport.Position pos = tv.position();
            check(URL.equals(pos.uri), "resource URI");
            check(pos.elapsedMs == 3723456L && pos.durationMs == 363845200L, "hours and fractions");
            pos = tv.position();
            check(pos.uri.isEmpty() && pos.elapsedMs == -1 && pos.durationMs == -1, "unsupported values");
            tv.stop();
            reject(tv::state);    // SOAP Fault with HTTP 200
            reject(tv::state);    // 302
            reject(tv::position); // DTD
            reject(tv::state);    // size limit
            reject(() -> new TvTransport(control, "invalid").play());
            check(actions.isEmpty() && step == 11, "all expected requests received");
            System.out.println("TvTransport: 11 loopback exchanges passed");
            diagnostics(server);
        } finally {
            server.stop(0);
            if (serverFailure != null) throw new AssertionError(serverFailure);
        }
    }
}
