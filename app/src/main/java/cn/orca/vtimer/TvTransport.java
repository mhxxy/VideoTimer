package cn.orca.vtimer;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.SAXParserFactory;

/** Synchronous UPnP AVTransport client. Call on the TV worker, not the main looper. */
final class TvTransport {
    private static final int MAX_REPLY = 256 * 1024;
    private static final Pattern TIME = Pattern.compile("(\\d{1,7}):([0-5]\\d):([0-5]\\d)(?:\\.(\\d+))?");
    private static final String SET = "SetAVTransportURI";
    private final String control, service;

    TvTransport(String control, String service) {
        this.control = control;
        this.service = service;
    }

    static final class Position {
        final String uri;
        final long elapsedMs, durationMs;

        Position(String uri, long elapsedMs, long durationMs) {
            this.uri = uri;
            this.elapsedMs = elapsedMs;
            this.durationMs = durationMs;
        }
    }

    void load(String url, String name, String mime) throws IOException {
        if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) {
            throw new IOException("电视需要可访问的视频网址");
        }
        if (mime == null || !mime.matches("[a-zA-Z0-9.+_-]+/[a-zA-Z0-9.+_*-]+")) mime = "video/mp4";
        String source = escape(url);
        String title = name == null || name.trim().isEmpty() ? "视频" : name;
        String metadata = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\""
                + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\""
                + " xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
                + "<item id=\"0\" parentID=\"-1\" restricted=\"1\"><dc:title>" + escape(title)
                + "</dc:title><upnp:class>object.item.videoItem</upnp:class>"
                + "<res protocolInfo=\"http-get:*:" + mime + ":*\">" + source + "</res></item></DIDL-Lite>";
        String args = "<CurrentURI>" + source + "</CurrentURI><CurrentURIMetaData>";
        try {
            // DIDL-Lite is a string inside SOAP, so both layers need XML escaping.
            call(SET, args + escape(metadata) + "</CurrentURIMetaData>");
        } catch (Refused rejected) {
            // Some renderers only implement the optional metadata as an empty string.
            call(SET, args + "</CurrentURIMetaData>");
        }
    }

    /** Photo metadata deliberately has no duration or movie class. */
    void loadPhoto(String url) throws IOException {
        String source=escape(url);
        String metadata="<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\""
                + " xmlns:dc=\"http://purl.org/dc/elements/1.1/\""
                + " xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
                + "<item id=\"0\" parentID=\"-1\" restricted=\"1\"><dc:title>图片投放</dc:title>"
                + "<upnp:class>object.item.imageItem.photo</upnp:class>"
                + "<res protocolInfo=\"http-get:*:image/jpeg:*\">" + source + "</res></item></DIDL-Lite>";
        call(SET,"<CurrentURI>"+source+"</CurrentURI><CurrentURIMetaData>"
                +escape(metadata)+"</CurrentURIMetaData>");
    }

    // A still image may have no timed track. Check the current media instead,
    // but never override an explicit track belonging to another sender.
    String photoUri() throws IOException {
        try {
            String track=position().uri;
            if(!track.isEmpty())return track;
        } catch(IOException noTrack) { /* No track information for this photo. */ }
        String media=call("GetMediaInfo","").uri.trim();
        return "NOT_IMPLEMENTED".equalsIgnoreCase(media)?"":media;
    }

    void play() throws IOException { call("Play", "<Speed>1</Speed>"); }
    void stop() throws IOException { call("Stop", ""); }

    String state() throws IOException {
        String value = call("GetTransportInfo", "").state.trim().toUpperCase(Locale.ROOT);
        if (!value.matches("[A-Z_]{1,48}"))
            throw new Failure("电视未返回播放状态","返回数据异常（播放状态缺失或无效）");
        return value;
    }

    Position position() throws IOException {
        Reply data = call("GetPositionInfo", "");
        String uri = data.uri.trim();
        long duration = millis(data.duration);
        return new Position("NOT_IMPLEMENTED".equalsIgnoreCase(uri) ? "" : uri,
                millis(data.elapsed), duration > 0 ? duration : -1);
    }

    private static long millis(String value) {
        Matcher match = TIME.matcher(value.trim());
        if (!match.matches()) return -1;
        String fraction = match.group(4);
        return Long.parseLong(match.group(1)) * 3600000L
                + Long.parseLong(match.group(2)) * 60000L + Long.parseLong(match.group(3)) * 1000L
                + (fraction == null ? 0 : Integer.parseInt((fraction + "000").substring(0, 3)));
    }

    private static String escape(String value) {
        return value.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\uFFFE\\uFFFF]", "")
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    // Diagnostics contain only local labels and numeric status codes. Never
    // persist server text, request URLs, exception messages or response bodies.
    private static class Failure extends IOException {
        final String reason;
        Failure(String message,String reason){super(message);this.reason=reason;}
    }
    static final class Refused extends Failure {
        Refused(){this("电视拒绝请求（SOAP 故障）");}
        Refused(String reason){super("电视未接受投屏指令",reason);}
    }
    static String queryReason(IOException error){
        return error instanceof Failure?((Failure)error).reason:"电视状态查询失败（原因未知）";
    }
    static String networkReason(Exception error,boolean connected){
        if(error instanceof SocketTimeoutException)return connected?"响应超时":"连接超时";
        if(error instanceof java.net.NoRouteToHostException)return "无法到达电视";
        if(error instanceof java.net.ConnectException)return "无法建立连接";
        if(error instanceof java.net.UnknownHostException)return "无法解析电视地址";
        if(error instanceof java.io.EOFException || error instanceof java.net.SocketException)
            return connected?"连接意外断开":"建立连接失败";
        return "与电视通信失败";
    }
    private static String httpReason(int status){
        if(status<100 || status>599)return "返回数据异常（无效 HTTP 状态）";
        String label=status==400 || status==401 || status==403 || status==405 || status==415?
                "电视拒绝请求":status==503?"电视服务暂不可用":"电视接口返回错误";
        return label+"（HTTP "+status+"）";
    }

    private Reply call(String action, String args) throws IOException {
        if (service == null || !service.matches("(?i)urn:schemas-upnp-org:service:AVTransport:[1-9][0-9]{0,3}")) {
            throw new IOException("电视投屏服务无效，请重新搜索");
        }
        return soap(control, service, action, args, false);
    }

    /** Only these four optional master-channel operations may use RenderingControl. */
    static String render(String control, String service, String action, int desired) throws IOException {
        if (service == null || !service.matches("(?i)urn:schemas-upnp-org:service:RenderingControl:[1-9][0-9]{0,2}"))
            throw new IOException("电视音量服务无效");
        String args = "<Channel>Master</Channel>";
        if ("SetVolume".equals(action) && desired >= 0 && desired <= 65535) {
            args += "<DesiredVolume>" + desired + "</DesiredVolume>";
        } else if ("SetMute".equals(action) && (desired == 0 || desired == 1)) {
            args += "<DesiredMute>" + desired + "</DesiredMute>";
        } else if (!"GetVolume".equals(action) && !"GetMute".equals(action)) {
            throw new IOException("音量操作无效");
        }
        Reply reply = soap(control, service, action, args, true);
        return reply.audioValue == null ? "" : reply.audioValue.trim();
    }

    private static Reply soap(String control, String service, String action, String args, boolean audio)
            throws IOException {
        byte[] request = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\""
                + " s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                + "<u:" + action + " xmlns:u=\"" + service + "\"><InstanceID>0</InstanceID>"
                + args + "</u:" + action + "></s:Body></s:Envelope>").getBytes(StandardCharsets.UTF_8);
        byte[] received = exchange(control, "\"" + service + "#" + action + "\"", request, audio);
        Reply reply = new Reply(action, audio);
        if (received.length == 0 && !action.startsWith("Get")) return reply;
        String xml = new String(received, StandardCharsets.UTF_8);
        if (xml.startsWith("\ufeff")) xml = xml.substring(1);
        try {
            // Use a character stream (no secondary encoding detection). No DTD,
            // entities, or runtime-specific parser features are needed by SOAP.
            if (xml.contains("<!DOCTYPE") || xml.contains("<!ENTITY") || xml.indexOf('\0') >= 0)
                throw new SAXException();
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.newSAXParser().parse(new InputSource(new StringReader(xml)), reply);
            if (!reply.response && !reply.fault) throw new SAXException();
        } catch (Exception invalid) {
            throw new Failure("无法识别电视的投屏响应","返回数据异常（无法解析电视响应）");
        }
        if (reply.fault) throw new Refused();
        return reply;
    }

    static byte[] description(String scpd) throws IOException {
        return exchange(scpd, null, null, true);
    }

    private static byte[] exchange(String control, String soapAction, byte[] request, boolean audio)
            throws IOException {
        HttpURLConnection conn = null;
        boolean connected=false;
        try {
            if (Thread.currentThread().isInterrupted()) throw new IOException();
            URL endpoint = new URL(control);
            if ((!endpoint.getProtocol().equals("http") && !endpoint.getProtocol().equals("https"))
                    || endpoint.getUserInfo() != null) throw new IOException();
            // Discovery already pinned the renderer. Do not route to a proxy or a redirected host.
            conn = (HttpURLConnection) endpoint.openConnection(Proxy.NO_PROXY);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(audio ? 900 : 2000);
            conn.setReadTimeout(audio ? 1200 : 2500);
            conn.setRequestProperty("Accept-Encoding", "identity");
            if (request != null) {
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
                conn.setRequestProperty("SOAPAction", soapAction);
                conn.setFixedLengthStreamingMode(request.length);
                conn.setDoOutput(true);
                try (OutputStream out = conn.getOutputStream()) { connected=true;out.write(request); }
            }
            int status = conn.getResponseCode();
            if (status == 400 || status == 415 || status == 500) throw new Refused(httpReason(status));
            if (status < 200 || status >= 300)
                throw new Failure("无法与电视通信，请检查投屏和网络",httpReason(status));
            if (conn.getContentLengthLong() > MAX_REPLY)
                throw new Failure("无法与电视通信，请检查投屏和网络","返回数据异常（响应过大）");
            long until = System.nanoTime() + (audio ? 1500000000L : 3000000000L);
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) != -1) {
                    if (Thread.currentThread().isInterrupted() || System.nanoTime() - until > 0)
                        throw new SocketTimeoutException();
                    if (bytes.size() + n > MAX_REPLY)
                        throw new Failure("无法与电视通信，请检查投屏和网络","返回数据异常（响应过大）");
                    bytes.write(chunk, 0, n);
                }
                return bytes.toByteArray();
            }
        } catch (Failure classified) {
            throw classified;
        } catch (SocketTimeoutException timeout) {
            throw new Failure("电视响应超时，请检查连接",networkReason(timeout,connected));
        } catch (IOException | RuntimeException error) {
            throw new Failure("无法与电视通信，请检查投屏和网络",networkReason(error,connected));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Accept fields only as direct children of the requested SOAP body response. */
    private static final class Reply extends DefaultHandler {
        final String responseName;
        final boolean audio;
        boolean body, response, fault;
        int depth;
        final StringBuilder value = new StringBuilder();
        String state = "", elapsed = "", duration = "", uri = "";
        String audioValue;

        Reply(String action, boolean audio) { responseName = action + "Response"; this.audio = audio; }

        @Override public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
            throw new SAXException();
        }

        @Override public void startElement(String ns, String name, String qName, Attributes attrs)
                throws SAXException {
            if (++depth > 24 || (depth == 1 && !"Envelope".equals(name))) throw new SAXException();
            if (depth == 2) body = "Body".equals(name);
            if (depth == 3 && body) {
                if (audio && (response || fault)) throw new SAXException();
                if ("Fault".equals(name)) fault = true;
                else if (responseName.equals(name)) response = true;
                else throw new SAXException();
            }
            if (audio && body && response && depth > 4) throw new SAXException();
            if (depth == 4) value.setLength(0);
        }

        @Override public void characters(char[] chars, int start, int length) {
            if (body && response && depth == 4) value.append(chars, start, length);
        }

        @Override public void endElement(String ns, String name, String qName) throws SAXException {
            if (body && response && depth == 4) {
                if (audio && (("GetVolumeResponse".equals(responseName) && "CurrentVolume".equals(name))
                        || ("GetMuteResponse".equals(responseName) && "CurrentMute".equals(name)))) {
                    if (audioValue != null) throw new SAXException();
                    audioValue = value.toString();
                }
                if ("CurrentTransportState".equals(name)) state = value.toString();
                if ("TrackURI".equals(name) || ("GetMediaInfoResponse".equals(responseName)
                        && "CurrentURI".equals(name))) uri = value.toString();
                if ("TrackDuration".equals(name)) duration = value.toString();
                if ("RelTime".equals(name)) elapsed = value.toString();
            }
            depth--;
        }
    }
}
