package cn.orca.vtimer;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;

/** Description fixtures and loopback SOAP only. No LAN discovery or real TV. */
public final class TvVolumeTest {
    private static final String RC = "urn:schemas-upnp-org:service:RenderingControl:2";
    private static final String AV = "urn:schemas-upnp-org:service:AVTransport:1";
    private static final String PLAYER = service(AV, "/av", "");
    private static final String VOLUME = service(RC, "audio/control", "/service.xml");
    private static final URI LOCATION = URI.create("http://192.168.47.192:8111/device/info.xml");

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
    private interface Request { void run() throws IOException; }
    private static void reject(Request r) {
        try { r.run(); }
        catch (IOException expected) { return; }
        throw new AssertionError("Expected operation to be rejected");
    }
    private static String service(String type, String control, String scpd) {
        return "<service><serviceType>" + type + "</serviceType><controlURL>" + control +
                "</controlURL><SCPDURL>" + scpd + "</SCPDURL></service>";
    }
    private static String device(String id, String services, String children) {
        return "<device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType><UDN>uuid:"
                + id + "</UDN><serviceList>" + services + "</serviceList><deviceList>" + children
                + "</deviceList></device>";
    }
    private static List<TvDiscovery.Device> parse(String xml, boolean repair) throws IOException {
        Inet4Address local = TvDiscovery.literal("192.168.47.184");
        Inet4Address tv = TvDiscovery.literal("192.168.47.192");
        byte[] data = ("<root>" + xml + "</root>").getBytes(StandardCharsets.UTF_8);
        return repair ? TvDiscovery.parseForPlayback(data, LOCATION, local, 24, tv, null, true)
                : TvDiscovery.parse(data, LOCATION, local, 24, tv);
    }
    private static void discovery() throws IOException {
        List<TvDiscovery.Device> devices = parse(device("parent", VOLUME,
                device("first", PLAYER, "") + device("second", PLAYER + VOLUME, "")), false);
        check(devices.size() == 2 && devices.get(0).volume == null, "do not inherit a sibling or parent service");
        TvVolume v = devices.get(1).volume;
        check("http://192.168.47.192:8111/device/audio/control".equals(v.controls[0]), "relative RC path");
        check("http://192.168.47.192:8111/service.xml".equals(v.descriptions[0]), "SCPD path");
        check(parse(device("one", VOLUME + PLAYER, ""), false).get(0).volume != null, "RC listed before AV");
        check(parse(device("one", VOLUME, ""), true).isEmpty(), "RC alone cannot play media");
        String malformed = device("one", PLAYER + service(RC, "http://0.0.0.0:99/audio",
                "http://another.tv:88/info.xml"), "");
        check(parse(malformed, false).get(0).volume == null, "strict parser rejects other endpoints");
        TvVolume repaired = parse(malformed, true).get(0).volume;
        check(repaired.controls.length == 2 && repaired.controls[0].endsWith(":99/audio"), "TCL alternate ports");
        for (String url : repaired.controls) check(LOCATION.getHost().equals(URI.create(url).getHost()), "control pinned");
        for (String url : repaired.descriptions) check(LOCATION.getHost().equals(URI.create(url).getHost()), "SCPD pinned");
        for (String path : new String[]{"file:///tmp/audio", "", "http://user@tv/audio", "ftp://tv/rc"}) {
            List<TvDiscovery.Device> found = parse(device("one", PLAYER + service(RC, path, ""), ""), true);
            check(found.size() == 1 && found.get(0).volume == null, "invalid RC never breaks playback");
        }
    }

    private static String scpd(int min, int max, int step) {
        return "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><serviceStateTable>"
                + "<stateVariable><name>VolumeDB</name><allowedValueRange><minimum>-60</minimum>"
                + "</allowedValueRange></stateVariable><stateVariable><name>Volume</name><dataType>ui2</dataType>"
                + "<allowedValueRange><minimum>" + min + "</minimum><maximum>" + max + "</maximum>"
                + "<step>" + step + "</step></allowedValueRange></stateVariable></serviceStateTable></scpd>";
    }

    private static volatile Throwable serverFailure;
    private static volatile String range = scpd(10, 210, 5), volume = "110", mute = "false";
    private static volatile int descriptions, writes, reads, rejected;
    private static String field(Document d, String name) {
        check(d.getElementsByTagNameNS("*", name).getLength() == 1, name);
        return d.getElementsByTagNameNS("*", name).item(0).getTextContent();
    }
    private static void handle(HttpExchange x) throws IOException {
        try {
            String path = x.getRequestURI().getPath();
            String body;
            if (path.equals("/range")) {
                check(x.getRequestMethod().equals("GET"), "SCPD requires a GET");
                descriptions++;
                body = range;
            } else if (path.equals("/missing")) {
                rejected++;
                x.sendResponseHeaders(500, -1);
                return;
            } else if (path.equals("/redirect")) {
                x.getResponseHeaders().set("Location", "/never");
                x.sendResponseHeaders(302, -1);
                return;
            } else {
                check(path.equals("/audio") && x.getRequestMethod().equals("POST"), "unexpected request " + path);
                DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
                f.setNamespaceAware(true);
                Document d = f.newDocumentBuilder().parse(x.getRequestBody());
                check(field(d, "InstanceID").equals("0") && field(d, "Channel").equals("Master"), "instance/channel");
                String action = d.getElementsByTagNameNS(RC, "*").item(0).getLocalName();
                check(("\"" + RC + "#" + action + "\"").equals(x.getRequestHeaders().getFirst("SOAPAction")), "SOAPAction");
                String payload = "";
                switch (action) {
                    case "GetVolume": reads++; payload = "<CurrentVolume>" + volume + "</CurrentVolume>"; break;
                    case "SetVolume": writes++; volume = field(d, "DesiredVolume"); break;
                    case "GetMute": reads++; payload = "<CurrentMute>" + mute + "</CurrentMute>"; break;
                    case "SetMute": writes++; mute = field(d, "DesiredMute"); break;
                    default: throw new AssertionError("unexpected action " + action);
                }
                body = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>"
                        + "<u:" + action + "Response xmlns:u=\"" + RC + "\">" + payload
                        + "</u:" + action + "Response></s:Body></s:Envelope>";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, bytes.length);
            x.getResponseBody().write(bytes);
        } catch (Throwable e) {
            serverFailure = e;
            x.sendResponseHeaders(500, -1);
        } finally { x.close(); }
    }

    private static void controls(String host) throws Exception {
        String endpoint = host + "/audio", scpd = host + "/range";
        TvVolume v = new TvVolume(endpoint, RC, scpd);
        check(descriptions == 0 && reads == 0, "constructing an optional service must be lazy");
        check(v.getVolume() == 110 && v.toPercent(110) == 50, "scale from native units");
        check(v.toRaw(-5) == 10 && v.toRaw(101) == 210 && v.toRaw(32) == 75, "clamp and snap to step");
        v.setVolume(v.toRaw(32));
        check(v.getVolume() == 75 && descriptions == 1, "volume round trip and SCPD cache");
        reject(() -> v.setVolume(71));
        reject(() -> v.setVolume(215));
        check(!v.getMute(), "boolean false");
        v.setMute(true);
        check(v.getMute() && mute.equals("1"), "mute on");
        v.setMute(false);
        check(!v.getMute() && mute.equals("0"), "mute off");
        mute = "unknown";
        reject(v::getMute);
        reject(() -> v.setMute(true));
        check(writes == 3, "never write unvalidated values");

        volume = "30";
        TvVolume fallback = new TvVolume(endpoint, RC, "");
        fallback.setVolume(42);
        check(fallback.getVolume() == 42 && fallback.toPercent(42) == 42 && descriptions == 1, "no SCPD");
        TvVolume corrected = new TvVolume(new String[]{host + "/missing", endpoint}, RC, new String[]{host + "/redirect"});
        check(corrected.getVolume() == 42 && rejected == 1, "only read-only retries, no redirect");
        corrected.setVolume(50);
        check(rejected == 1 && volume.equals("50"), "write confined to validated endpoint");
        range = scpd(0, 100, 0);
        reject(() -> new TvVolume(endpoint, RC, scpd).setVolume(20));
        reject(() -> new TvVolume(endpoint, AV, "").getVolume());
        reject(() -> new TvVolume(host + "/redirect", RC, "").getVolume());
        for (String bad : new String[]{"101", "-1", "9999999", "12.0", "", "<nested>20</nested>",
                "15</CurrentVolume><CurrentVolume>20"}) {
            volume = bad;
            reject(() -> new TvVolume(endpoint, RC, "").setVolume(20));
        }
        check(writes == 5, "no writes for unsupported controls or implausible readings");
    }

    public static void main(String[] args) throws Exception {
        discovery();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", TvVolumeTest::handle);
        server.start();
        try { controls("http://127.0.0.1:" + server.getAddress().getPort()); }
        finally {
            server.stop(0);
            if (serverFailure != null) throw new AssertionError(serverFailure);
        }
        System.out.println("TvVolume: discovery and loopback master-channel tests passed");
    }
}
